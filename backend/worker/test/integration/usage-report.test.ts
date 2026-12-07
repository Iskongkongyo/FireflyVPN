import { convertV4MiniflareOptions, Miniflare } from "miniflare";
import { afterAll, beforeAll, beforeEach, describe, expect, it } from "vitest";

import migrationSql from "../../database/migrations/0001_bootstrap.sql?raw";
import writeOptimizationSql from "../../database/migrations/0006_d1_write_optimization.sql?raw";
import type { Env } from "../../src/app/env";
import { createApp } from "../../src/app/router";
import { encodeBase64Url } from "../../src/foundation/crypto/base64url";
import { authenticateDevice, type AuthenticatedDevice } from "../../src/modules/secure-delivery/authenticator";
import { reportUsage } from "../../src/modules/usage-metering/service";

const DEVICE_ID = "c".repeat(64);

describe("usage reporting", () => {
  let miniflare: Miniflare;
  let env: Env;
  let deviceToken: string;
  let accountId: string;
  let device: AuthenticatedDevice;

  beforeAll(async () => {
    miniflare = new Miniflare(convertV4MiniflareOptions({
      compatibilityDate: "2026-09-06",
      compatibilityFlags: ["nodejs_compat"],
      modules: true,
      script: "export default { fetch() { return new Response('ok') } }",
      d1Databases: ["DB"],
      kvNamespaces: ["CONFIG"],
    }));
    const db = await miniflare.getD1Database("DB");
    const statements = `${migrationSql}\n${writeOptimizationSql}`
      .replace(/^PRAGMA foreign_keys = ON;\s*/u, "")
      .split(";")
      .map((statement) => statement.trim())
      .filter(Boolean);
    for (const statement of statements) await db.prepare(statement).run();
    env = {
      DB: db as unknown as D1Database,
      CONFIG: await miniflare.getKVNamespace("CONFIG") as unknown as KVNamespace,
      APP_ENV: "test",
      ADMIN_ROUTE: "admin-test",
      ADMIN_TOKEN: "admin-token-long-enough-for-tests",
    } as Env;

    const pair = await crypto.subtle.generateKey(
      { name: "ECDH", namedCurve: "P-256" },
      true,
      ["deriveBits"],
    );
    const publicKey = encodeBase64Url(await crypto.subtle.exportKey("spki", pair.publicKey));
    const response = await createApp().request("/api/v2/devices/enroll", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ deviceId: DEVICE_ID, platform: "android", publicKey }),
    }, env);
    const enrollment = await response.json() as {
      data: { deviceToken: string; accountId: string };
    };
    deviceToken = enrollment.data.deviceToken;
    accountId = enrollment.data.accountId;
    device = await authenticateDevice(new Request("https://example.test/protected", {
      headers: { Authorization: `Bearer ${deviceToken}`, "X-Firefly-Device-ID": DEVICE_ID },
    }), env);
  });

  afterAll(async () => miniflare.dispose());

  beforeEach(async () => {
    await env.DB.batch([
      env.DB.prepare("DELETE FROM usage_sessions"),
      env.DB.prepare("DELETE FROM usage_daily"),
      env.DB.prepare("DELETE FROM usage_monthly"),
    ]);
  });

  async function report(body: Record<string, unknown>): Promise<Response> {
    return createApp().request("/api/v2/usage/report", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${deviceToken}`,
        "X-Firefly-Device-ID": DEVICE_ID,
      },
      body: JSON.stringify(body),
    }, env);
  }

  async function state() {
    return env.DB.prepare(`
      SELECT
        (SELECT COUNT(*) FROM usage_sessions) AS sessions,
        (SELECT COUNT(*) FROM usage_daily) AS dailyRows,
        (SELECT COUNT(*) FROM usage_monthly) AS monthlyRows,
        (SELECT COALESCE(SUM(upload_bytes), 0) FROM usage_daily) AS dailyUpload,
        (SELECT COALESCE(SUM(download_bytes), 0) FROM usage_daily) AS dailyDownload,
        (SELECT COALESCE(SUM(upload_bytes), 0) FROM usage_monthly) AS monthlyUpload,
        (SELECT COALESCE(SUM(download_bytes), 0) FROM usage_monthly) AS monthlyDownload
    `).first<{
      sessions: number; dailyRows: number; monthlyRows: number;
      dailyUpload: number; dailyDownload: number; monthlyUpload: number; monthlyDownload: number;
    }>();
  }

  it("counts each session once and ignores a client-supplied account id", async () => {
    const first = await report({
      sessionId: "session-1",
      uploadBytes: 100,
      downloadBytes: 200,
      accountId: "attacker-selected-account",
    });
    expect(await first.json()).toMatchObject({
      ok: true,
      data: { duplicate: false, sessionId: "session-1" },
    });

    const duplicate = await report({
      sessionId: "session-1",
      uploadBytes: 100,
      downloadBytes: 200,
    });
    expect(await duplicate.json()).toMatchObject({
      ok: true,
      data: { duplicate: true, sessionId: "session-1" },
    });

    await report({ sessionId: "session-2", uploadBytes: 7, downloadBytes: 9 });
    const daily = await env.DB.prepare(`
      SELECT account_id AS accountId, upload_bytes AS uploadBytes,
             download_bytes AS downloadBytes
      FROM usage_daily
    `).first<{ accountId: string; uploadBytes: number; downloadBytes: number }>();
    const monthly = await env.DB.prepare(`
      SELECT upload_bytes AS uploadBytes, download_bytes AS downloadBytes
      FROM usage_monthly WHERE account_id = ?1
    `).bind(accountId).first<{ uploadBytes: number; downloadBytes: number }>();

    expect(daily).toMatchObject({ accountId, uploadBytes: 107, downloadBytes: 209 });
    expect(monthly).toMatchObject({ uploadBytes: 107, downloadBytes: 209 });
    expect((await report({ sessionId: "bad", uploadBytes: -1, downloadBytes: 0 })).status)
      .toBe(400);
  });
  it.each(["usage_daily", "usage_monthly"] as const)("rolls back the entire report when %s fails, then accepts a retry", async (table) => {
    const body = { sessionId: "failed-then-retried", uploadBytes: 100, downloadBytes: 200 };
    await env.DB.prepare(`
      CREATE TRIGGER fail_usage_report BEFORE INSERT ON ${table}
      BEGIN SELECT RAISE(ABORT, 'simulated statistics failure'); END
    `).run();
    try {
      expect((await report(body)).status).toBe(500);
      expect(await state()).toMatchObject({ sessions: 0, dailyRows: 0, monthlyRows: 0 });
    } finally {
      await env.DB.prepare("DROP TRIGGER fail_usage_report").run();
    }
    expect(await (await report(body)).json()).toMatchObject({ ok: true, data: { duplicate: false } });
    expect(await (await report(body)).json()).toMatchObject({ ok: true, data: { duplicate: true } });
    expect(await state()).toMatchObject({ sessions: 1, dailyUpload: 100, dailyDownload: 200, monthlyUpload: 100, monthlyDownload: 200 });
  });

  it("leaves no committed marker if storage becomes unavailable and cleanup cannot run", async () => {
    const unavailable = {
      prepare(sql: string) {
        if (/DELETE\s+FROM\s+usage_sessions/iu.test(sql)) throw new Error("cleanup unavailable");
        return env.DB.prepare(sql);
      },
      async batch() { throw new Error("simulated interrupted database request"); },
    } as unknown as Env["DB"];
    const body = { sessionId: "interrupted", uploadBytes: 10, downloadBytes: 20 };
    await expect(reportUsage(unavailable, device, body)).rejects.toThrow("simulated interrupted database request");
    expect(await state()).toMatchObject({ sessions: 0, dailyRows: 0, monthlyRows: 0 });
    expect(await (await report(body)).json()).toMatchObject({ ok: true, data: { duplicate: false } });
    expect(await state()).toMatchObject({ sessions: 1, dailyUpload: 10, monthlyUpload: 10 });
  });

  it("counts concurrent retries exactly once", async () => {
    const body = { sessionId: "concurrent-retry", uploadBytes: 100, downloadBytes: 200 };
    const responses = await Promise.all(Array.from({ length: 8 }, () => report(body)));
    const results = await Promise.all(responses.map(response => response.json() as Promise<{ data: { duplicate: boolean } }>));
    expect(results.filter(result => !result.data.duplicate)).toHaveLength(1);
    expect(results.filter(result => result.data.duplicate)).toHaveLength(7);
    expect(await state()).toMatchObject({ sessions: 1, dailyUpload: 100, dailyDownload: 200, monthlyUpload: 100, monthlyDownload: 200 });
  });

  it("keeps concurrent distinct sessions when updating the same aggregates", async () => {
    const responses = await Promise.all(Array.from({ length: 8 }, (_, i) => report({ sessionId: `concurrent-${i}`, uploadBytes: 3, downloadBytes: 7 })));
    const results = await Promise.all(responses.map(response => response.json() as Promise<{ data: { duplicate: boolean } }>));
    expect(results.every(result => result.data.duplicate === false)).toBe(true);
    expect(await state()).toMatchObject({ sessions: 8, dailyUpload: 24, dailyDownload: 56, monthlyUpload: 24, monthlyDownload: 56 });
  });

  it("does not count a committed report again after a lost response or changed retry payload", async () => {
    const body = { sessionId: "lost-response", uploadBytes: 5, downloadBytes: 9 };
    expect((await report(body)).status).toBe(200);
    expect(await (await report({ ...body, uploadBytes: 999, downloadBytes: 999 })).json())
      .toMatchObject({ ok: true, data: { duplicate: true } });
    expect(await state()).toMatchObject({ sessions: 1, dailyUpload: 5, dailyDownload: 9, monthlyUpload: 5, monthlyDownload: 9 });
  });

  it("does not create a new day or month when a prior session is retried after midnight", async () => {
    const body = { sessionId: "month-boundary", uploadBytes: 5, downloadBytes: 9 };
    const first = new Date("2026-01-31T15:59:59.000Z");
    const retry = new Date("2026-01-31T16:00:01.000Z");
    expect(await reportUsage(env.DB, device, body, first)).toMatchObject({ duplicate: false });
    expect(await reportUsage(env.DB, device, body, retry)).toMatchObject({ duplicate: true });
    expect(await state()).toMatchObject({ sessions: 1, dailyRows: 1, monthlyRows: 1, dailyUpload: 5, monthlyUpload: 5 });
    expect(await env.DB.prepare("SELECT day FROM usage_daily").first()).toEqual({ day: "2026-01-31" });
    expect(await env.DB.prepare("SELECT month FROM usage_monthly").first()).toEqual({ month: "2026-01" });
  });

  it("records zero-byte sessions and still maintains both aggregates", async () => {
    for (const sessionId of ["zero-1", "zero-2"]) {
      expect(await (await report({ sessionId, uploadBytes: 0, downloadBytes: 0 })).json())
        .toMatchObject({ ok: true, data: { duplicate: false } });
    }
    expect(await state()).toMatchObject({ sessions: 2, dailyRows: 1, monthlyRows: 1, dailyUpload: 0, dailyDownload: 0, monthlyUpload: 0, monthlyDownload: 0 });
  });

  it("uses one database batch per report and writes no statistics on duplicates", async () => {
    const batches: Array<Array<{ meta: { changes?: number; rows_written?: number } }>> = [];
    const measured = {
      prepare: (sql: string) => env.DB.prepare(sql),
      async batch(statements: Parameters<Env["DB"]["batch"]>[0]) {
        const result = await env.DB.batch(statements);
        batches.push(result);
        return result;
      },
    } as unknown as Env["DB"];
    const body = { sessionId: "batch-budget", uploadBytes: 3, downloadBytes: 7 };
    expect(await reportUsage(measured, device, body)).toMatchObject({ duplicate: false });
    expect(batches).toHaveLength(1);
    expect(await reportUsage(measured, device, body)).toMatchObject({ duplicate: true });
    expect(batches).toHaveLength(2);
    const duplicateResults = batches[1]!;
    expect(duplicateResults.map(result => result.meta.changes)).toEqual([0, 0, 0]);
    expect(duplicateResults.reduce((sum, result) => sum + (result.meta.rows_written ?? 0), 0)).toBe(0);
  });
});
