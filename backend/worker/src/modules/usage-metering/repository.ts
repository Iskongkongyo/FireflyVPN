import type { AuthenticatedDevice } from "../secure-delivery/authenticator";
import type { UsageReportInput } from "./models";

export async function recordUsage(
  db: D1Database,
  device: AuthenticatedDevice,
  report: UsageReportInput,
  period: { reportedAt: string; day: string; month: string },
): Promise<boolean> {
  // Keep these writes adjacent in one transaction. changes() refers to the
  // immediately preceding write on this connection: a new marker writes one
  // row, each successful aggregate writes one row, and a duplicate propagates
  // zero changes through both guarded aggregates. No compensating delete is
  // needed if execution fails or is interrupted before the batch commits.
  const results = await db.batch([
    db.prepare(`
      INSERT OR IGNORE INTO usage_sessions (
        device_id, session_id, account_id, reported_at
      ) VALUES (?1, ?2, ?3, ?4)
    `).bind(device.deviceId, report.sessionId, device.accountId, period.reportedAt),
    db.prepare(`
      INSERT INTO usage_daily (
        account_id, day, upload_bytes, download_bytes
      ) SELECT ?1, ?2, ?3, ?4 WHERE changes() = 1
      ON CONFLICT(account_id, day) DO UPDATE SET
        upload_bytes = upload_bytes + excluded.upload_bytes,
        download_bytes = download_bytes + excluded.download_bytes
    `).bind(device.accountId, period.day, report.uploadBytes, report.downloadBytes),
    db.prepare(`
      INSERT INTO usage_monthly (
        account_id, month, upload_bytes, download_bytes
      ) SELECT ?1, ?2, ?3, ?4 WHERE changes() = 1
      ON CONFLICT(account_id, month) DO UPDATE SET
        upload_bytes = upload_bytes + excluded.upload_bytes,
        download_bytes = download_bytes + excluded.download_bytes
    `).bind(device.accountId, period.month, report.uploadBytes, report.downloadBytes),
  ]);
  return (results[0]?.meta.changes ?? 0) === 1;
}
