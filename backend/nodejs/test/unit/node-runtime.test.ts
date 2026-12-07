import {
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  readdirSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join, relative, resolve } from "node:path";
import { afterEach, describe, expect, it } from "vitest";

import { importCloudflareBackup } from "../../src/node/cloudflare-import";
import { applyMigrations, NodeDatabase } from "../../src/node/database";
import { NodeKvStore } from "../../src/node/kv";

const databases: NodeDatabase[] = [];
const temporaryDirectories: string[] = [];
const migrationsDirectory = resolve(process.cwd(), "database/migrations");

function cloudflareBackup(schemaVersion: number, seedSql = "") {
  const directory = mkdtempSync(join(tmpdir(), "firefly-cloudflare-import-"));
  temporaryDirectories.push(directory);
  const migrationSql = readdirSync(migrationsDirectory)
    .filter((name) => /^\d+.*\.sql$/u.test(name))
    .sort()
    .slice(0, schemaVersion)
    .map((name) => readFileSync(join(migrationsDirectory, name), "utf8"))
    .join("\n");
  const options = {
    d1SqlPath: join(directory, "d1.sql"),
    kvKeyListPath: join(directory, "kv-key-list.json"),
    kvValuesPath: join(directory, "kv-values.json"),
    outputPath: join(directory, "firefly-imported.sqlite"),
    migrationsDirectory,
  };
  writeFileSync(options.d1SqlPath, `${migrationSql}\n${seedSql}`);
  writeFileSync(options.kvKeyListPath, "[]");
  writeFileSync(options.kvValuesPath, "{}");
  return options;
}

afterEach(() => {
  for (const database of databases.splice(0)) database.close();
  for (const directory of temporaryDirectories.splice(0)) {
    const pathFromTemp = relative(resolve(tmpdir()), resolve(directory));
    if (!pathFromTemp.startsWith("..") && pathFromTemp !== "") {
      rmSync(directory, { recursive: true, force: true });
    }
  }
});

function memoryDatabase(): NodeDatabase {
  const database = new NodeDatabase(":memory:");
  databases.push(database);
  return database;
}

describe("Node.js runtime adapters", () => {
  it("applies migrations once and preserves D1 indexed parameter semantics", async () => {
    const database = memoryDatabase();
    const migrationsDirectory = resolve(process.cwd(), "database/migrations");

    expect(applyMigrations(database, migrationsDirectory)).toHaveLength(8);
    expect(applyMigrations(database, migrationsDirectory)).toEqual([]);

    const row = await database.asDatabase().prepare(`
      SELECT ?2 AS second, ?1 AS first, ?2 AS repeated
    `).bind("one", "two").first<{ first: string; second: string; repeated: string }>();
    expect(row).toEqual({ first: "one", second: "two", repeated: "two" });

    const now = new Date().toISOString();
    const results = await database.asDatabase().batch([
      database.asDatabase().prepare(`
        INSERT INTO accounts (id, status, created_at, updated_at)
        VALUES (?1, 'active', ?2, ?2)
      `).bind("account-one", now),
      database.asDatabase().prepare(`
        UPDATE accounts SET display_name = ?2 WHERE id = ?1
      `).bind("account-one", "Node account"),
    ]);
    expect(results.map((result) => result.meta.changes)).toEqual([1, 1]);
  });

  it("persists KV text, JSON, and metadata in SQLite", async () => {
    const database = memoryDatabase();
    const kv = new NodeKvStore(database.sqlite).asKeyValueStore();

    await kv.put("runtime:config", JSON.stringify({ enabled: true }), {
      metadata: { revision: 3 },
    });
    expect(await kv.get("runtime:config")).toBe('{"enabled":true}');
    expect(await kv.get("runtime:config", "json")).toEqual({ enabled: true });
    expect(await kv.getWithMetadata("runtime:config")).toMatchObject({
      value: '{"enabled":true}',
      metadata: { revision: 3 },
    });

    await kv.delete("runtime:config");
    expect(await kv.get("runtime:config")).toBeNull();
  });

  it("converts D1 SQL and Wrangler KV JSON into a fresh database", async () => {
    const directory = mkdtempSync(join(tmpdir(), "firefly-cloudflare-import-"));
    temporaryDirectories.push(directory);
    const migrationsDirectory = resolve(process.cwd(), "database/migrations");
    const migrationSql = readdirSync(migrationsDirectory)
      .filter((name) => /^\d+.*\.sql$/u.test(name))
      .sort()
      .map((name) => readFileSync(join(migrationsDirectory, name), "utf8"))
      .join("\n");
    const d1Path = join(directory, "d1.sql");
    const keyListPath = join(directory, "kv-key-list.json");
    const valuesPath = join(directory, "kv-values.json");
    const outputPath = join(directory, "firefly-imported.sqlite");
    writeFileSync(d1Path, `${migrationSql}\nINSERT INTO accounts (
      id, status, created_at, updated_at
    ) VALUES ('imported-account', 'active', '2026-09-12T00:00:00.000Z', '2026-09-12T00:00:00.000Z');`);
    writeFileSync(keyListPath, JSON.stringify([
      { name: "runtime:config", metadata: { revision: 2 } },
      { name: "subscription:managed:main" },
    ]));
    writeFileSync(valuesPath, JSON.stringify({
      "runtime:config": '{"notice":{"enabled":false}}',
      "subscription:managed:main": { value: "vless://imported@example.com:443" },
    }));

    const dryRun = await importCloudflareBackup({
      d1SqlPath: d1Path,
      kvKeyListPath: keyListPath,
      kvValuesPath: valuesPath,
      outputPath,
      migrationsDirectory,
      dryRun: true,
    });
    expect(dryRun).toMatchObject({ dryRun: true, outputPath: null, kvEntries: 2 });
    expect(existsSync(outputPath)).toBe(false);

    const report = await importCloudflareBackup({
      d1SqlPath: d1Path,
      kvKeyListPath: keyListPath,
      kvValuesPath: valuesPath,
      outputPath,
      migrationsDirectory,
    });
    expect(report).toMatchObject({
      dryRun: false,
      outputPath,
      kvEntries: 2,
      integrityCheck: "ok",
      tableRows: { accounts: 1 },
    });
    const imported = new NodeDatabase(outputPath);
    databases.push(imported);
    expect(applyMigrations(imported, migrationsDirectory)).toEqual([]);
    expect(imported.sqlite.prepare("SELECT value FROM node_kv WHERE key = ?").get("subscription:managed:main"))
      .toEqual({ value: "vless://imported@example.com:443" });
    expect(imported.sqlite.prepare("SELECT COUNT(*) AS count FROM node_schema_migrations").get())
      .toEqual({ count: 8 });
  });

  it.each([6, 7, 8])("imports schema version %i into a database ready for startup", async (schemaVersion) => {
    const healthSql = schemaVersion >= 7 ? `
      UPDATE subscription_sources
      SET external_health_enabled = 0, external_health_status = 'disabled',
          external_last_success_at = '2026-09-12T00:00:00.000Z';
    ` : "";
    const mergeSql = schemaVersion >= 8
      ? "UPDATE subscription_sources SET merge_mode = 'managed_first';"
      : "";
    const options = cloudflareBackup(schemaVersion, `
      INSERT INTO subscription_sources (
        id, name, source_type, source_url, created_at, updated_at
      ) VALUES ('main', 'Imported source', 'external', 'https://example.com/subscription',
                '2026-09-12T00:00:00.000Z', '2026-09-12T00:00:00.000Z');
      ${healthSql}
      ${mergeSql}
    `);

    await expect(importCloudflareBackup({ ...options, dryRun: true }))
      .resolves.toMatchObject({ dryRun: true, integrityCheck: "ok" });
    expect(existsSync(options.outputPath)).toBe(false);
    await importCloudflareBackup(options);

    const imported = new NodeDatabase(options.outputPath);
    databases.push(imported);
    expect(imported.sqlite.prepare("SELECT COUNT(*) AS count FROM node_schema_migrations").get())
      .toEqual({ count: 8 });
    expect(applyMigrations(imported, migrationsDirectory)).toEqual([]);
    expect(imported.sqlite.prepare(`
      SELECT external_health_enabled, external_health_status, external_last_success_at, merge_mode
      FROM subscription_sources WHERE id = 'main'
    `).get()).toEqual({
      external_health_enabled: schemaVersion >= 7 ? 0 : 1,
      external_health_status: schemaVersion >= 7 ? "disabled" : "unknown",
      external_last_success_at: schemaVersion >= 7 ? "2026-09-12T00:00:00.000Z" : null,
      merge_mode: schemaVersion >= 8 ? "managed_first" : "external_first",
    });
    expect(imported.sqlite.pragma("integrity_check", { simple: true })).toBe("ok");
  });

  it("rejects a partially applied source-health migration without publishing a database", async () => {
    const options = cloudflareBackup(6, `
      ALTER TABLE subscription_sources
      ADD COLUMN external_health_enabled INTEGER NOT NULL DEFAULT 0;
    `);

    await expect(importCloudflareBackup(options)).rejects.toThrow(/incomplete.*0007/iu);
    expect(existsSync(options.outputPath)).toBe(false);
    expect(readdirSync(join(options.outputPath, "..")).some((name) => name.includes(".importing-")))
      .toBe(false);
  });

  it("rejects a source-merge schema missing the preceding source-health migration", async () => {
    const options = cloudflareBackup(6,
      readFileSync(join(migrationsDirectory, "0008_subscription_merge_mode.sql"), "utf8"));

    await expect(importCloudflareBackup(options)).rejects.toThrow(/0008.*0007/iu);
    expect(existsSync(options.outputPath)).toBe(false);
  });

  it("checks pending migrations during dry-run and discards a failed import", async () => {
    const options = cloudflareBackup(6);
    const failingMigrations = join(options.outputPath, "..", "migrations");
    // Use a temporary copy so the repository's migrations remain unchanged.
    mkdirSync(failingMigrations);
    for (const name of readdirSync(migrationsDirectory)) {
      writeFileSync(join(failingMigrations, name), readFileSync(join(migrationsDirectory, name)));
    }
    writeFileSync(join(failingMigrations, "0009_invalid.sql"), "INVALID MIGRATION SQL;");

    await expect(importCloudflareBackup({
      ...options, migrationsDirectory: failingMigrations, dryRun: true,
    })).rejects.toThrow();
    expect(existsSync(options.outputPath)).toBe(false);
    expect(readdirSync(join(options.outputPath, "..")).some((name) => name.includes(".importing-")))
      .toBe(false);
  });

  it.each([true, false])("restores a dump with an explicit BEGIN (committed: %s)", async (committed) => {
    const options = cloudflareBackup(8, `
      INSERT INTO accounts (id, status, created_at, updated_at)
      VALUES ('transaction-account', 'active', '2026-09-12T00:00:00.000Z', '2026-09-12T00:00:00.000Z');
    `);
    const sql = readFileSync(options.d1SqlPath, "utf8");
    writeFileSync(options.d1SqlPath, `BEGIN TRANSACTION;\n${sql}\n${committed ? "COMMIT;" : ""}`);

    await expect(importCloudflareBackup(options)).resolves.toMatchObject({
      tableRows: { accounts: 1 }, integrityCheck: "ok",
    });
    const imported = new NodeDatabase(options.outputPath);
    databases.push(imported);
    expect(applyMigrations(imported, migrationsDirectory)).toEqual([]);
    expect(imported.sqlite.prepare("SELECT status FROM accounts WHERE id = ?").get("transaction-account"))
      .toEqual({ status: "active" });
  });
});
