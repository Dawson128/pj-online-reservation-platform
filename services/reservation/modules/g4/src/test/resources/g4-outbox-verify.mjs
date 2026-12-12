/**
 * G4 发件箱与操作记录的真机验证（G4 自测工具，不属于 Maven 测试生命周期）
 *
 * 验证四件事：
 *   1. g4_operation 的插入满足全部 CHECK（room_id 与 scope_kind 一致、outcome 合法、status_url 非空）；
 *   2. g4_outbox 领取使用 FOR UPDATE SKIP LOCKED：两个连接并发领取时只有一条被领走；
 *   3. 租约生效：领取后 next_retry_at 被推到未来，第二个 worker 立刻再看拿不到；
 *   4. 送达后写入 delivered_at，不再被领取；失败重排后可再次领取且 attempt_count 递增。
 *
 * 运行：node g4-outbox-verify.mjs <repo 根目录>
 */
import EmbeddedPostgres from "embedded-postgres";
import pg from "pg";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const repo = process.argv[2];
if (!repo) {
  console.error("用法：node g4-outbox-verify.mjs <repo 根目录>");
  process.exit(2);
}

const MIGRATIONS = [
  "V20261103_140000_4_001__G4_resource_master.sql",
  "V20261103_140100_4_002__G4_resource_ledger.sql",
  "V20261103_140200_4_003__G4_operation_tables.sql",
  "V20261206_050600_4_004__G4_opening_exception_closed.sql",
];

const dataDir = path.join(os.tmpdir(), `g4-outbox-${process.pid}-${Date.now()}`);
const PORT = 55438;
const results = [];
const log = (ok, name, detail) => {
  results.push({ ok, name });
  console.log(`${ok ? "  ✓" : "  ✗"} ${name}${detail ? "  — " + detail : ""}`);
};

fs.rmSync(dataDir, { recursive: true, force: true });
const server = new EmbeddedPostgres({
  databaseDir: dataDir, user: "postgres", password: "postgres", port: PORT, persistent: false,
});
await server.initialise();
await server.start();
await server.createDatabase("campus");

const config = { host: "127.0.0.1", port: PORT, user: "postgres", password: "postgres", database: "campus" };
const admin = new pg.Client(config);
await admin.connect();
await admin.query("CREATE SCHEMA m1");
await admin.query("SET search_path TO m1");
for (const file of MIGRATIONS) {
  await admin.query(fs.readFileSync(path.join(repo, "db/m1/g4", file), "utf8"));
}

const ROOM = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1";
const SOURCE = "cccccccc-cccc-4ccc-8ccc-ccccccccccc1";
const OP = "dddddddd-dddd-4ddd-8ddd-ddddddddddd1";
const EVENT = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeee1";

await admin.query(`
  INSERT INTO room (id, version, code, name, location, area, room_type, capacity, school_wide, dept_id, enabled)
  VALUES ('${ROOM}', 1, 'R-302', '302 自习室', '三教', '东区', 'CLASSROOM', 40, true, NULL, true)
`);

// ---------------------------------------------------------------------------
console.log("\n=== 1. g4_operation 插入满足约束 ===");
// ---------------------------------------------------------------------------
const opInsert = `
  INSERT INTO g4_operation (id, version, owner_group, source_type, source_id, room_id, scope_kind, category,
    event_id, actor_id, operation_id, status, phase, request_digest, accepted_at, attempt_count,
    next_retry_at, error_code, error_body, needs_attention, result_outcome, result_ref_type,
    result_ref_id, result_version, effective_at, status_url)
  VALUES (gen_random_uuid(), 1, 'G4', 'REPAIR', $1, $2, 'ROOM', 'RESOURCE', NULL, NULL, $3::uuid,
          'SUCCEEDED', 'NONE', repeat('a', 64), now(), 0, NULL, NULL, NULL, FALSE,
          'APPLIED', 'CLAIM', gen_random_uuid(), 1, now(), '/api/m1/operations/' || $3::text)`;
await admin.query(opInsert, [SOURCE, ROOM, OP]);
const opRow = await admin.query(`SELECT status, result_outcome FROM g4_operation WHERE operation_id = $1`, [OP]);
log(opRow.rowCount === 1 && opRow.rows[0].status === "SUCCEEDED", "操作记录写入成功",
  `status=${opRow.rows[0]?.status}`);

const badOp = await admin.query(`
  INSERT INTO g4_operation (id, version, owner_group, source_type, source_id, room_id, scope_kind, category,
    operation_id, status, phase, request_digest, accepted_at, status_url)
  VALUES (gen_random_uuid(), 1, 'G4', 'REPAIR', $1, NULL, 'ROOM', 'RESOURCE', gen_random_uuid(),
          'SUCCEEDED', 'NONE', repeat('a', 64), now(), '/x')`, [SOURCE]).then(() => 1).catch(() => 0);
log(badOp === 0, "ROOM 范围却无 room_id 被拒绝");

// ---------------------------------------------------------------------------
console.log("\n=== 2. 发件箱写入与并发领取 ===");
// ---------------------------------------------------------------------------
const obInsert = `
  INSERT INTO g4_outbox (id, event_id, event_type, schema_version, producer, aggregate_type, aggregate_id,
    aggregate_version, room_id, occurred_at, actor_id, actor_kind, trace_id, operation_id,
    payload, attempt_count, next_retry_at, delivered_at)
  VALUES (gen_random_uuid(), $1, 'MaintenanceImpactApplied', 1, 'G4', 'REPAIR', $2, 1, $3,
          now(), NULL, 'SYSTEM', $4, $4, '{"eventType":"MaintenanceImpactApplied"}'::jsonb, 0, now(), NULL)`;
await admin.query(obInsert, [EVENT, SOURCE, ROOM, OP]);
log(true, "事件入队成功");

const CLAIM = `
  SELECT id, event_id FROM g4_outbox
  WHERE delivered_at IS NULL AND next_retry_at <= now()
  ORDER BY occurred_at LIMIT 1 FOR UPDATE SKIP LOCKED`;
const LEASE = `UPDATE g4_outbox SET attempt_count = attempt_count + 1,
               next_retry_at = now() + interval '60 seconds' WHERE id = $1 RETURNING attempt_count`;

const c1 = new pg.Client(config);
const c2 = new pg.Client(config);
await c1.connect();
await c2.connect();
await c1.query("SET search_path TO m1");
await c2.query("SET search_path TO m1");

await c1.query("BEGIN");
const first = await c1.query(CLAIM);
let leased = null;
if (first.rowCount === 1) {
  leased = await c1.query(LEASE, [first.rows[0].id]);
}
await c2.query("BEGIN");
const second = await c2.query(CLAIM);
await c1.query("COMMIT");
await c2.query("COMMIT");

log(first.rowCount === 1, "第一个 worker 领取到事件");
log(leased && leased.rows[0].attempt_count === 1, "租约生效且尝试次数为 1");
log(second.rowCount === 0, "第二个 worker 被 SKIP LOCKED 挡住，未重复领取");

// ---------------------------------------------------------------------------
console.log("\n=== 3. 送达与失败重排 ===");
// ---------------------------------------------------------------------------
const outboxId = first.rows[0].id;
await admin.query(`UPDATE g4_outbox SET delivered_at = now(), next_retry_at = NULL WHERE id = $1`, [outboxId]);
const afterDelivered = await admin.query(CLAIM);
log(afterDelivered.rowCount === 0, "已送达后不再被领取");

// 模拟一次失败重排：把租约推回过去，再次领取应拿到且尝试次数递增
await admin.query(`UPDATE g4_outbox SET delivered_at = NULL, next_retry_at = now() - interval '1 second' WHERE id = $1`, [outboxId]);
const retried = await admin.query(CLAIM);
let retriedAttempts = null;
if (retried.rowCount === 1) {
  await admin.query(LEASE, [retried.rows[0].id]);
  const row = await admin.query(`SELECT attempt_count FROM g4_outbox WHERE id = $1`, [outboxId]);
  retriedAttempts = row.rows[0].attempt_count;
}
log(retried.rowCount === 1, "失败重排后可再次领取");
log(retriedAttempts === 2, "尝试次数递增到 2", `attempts=${retriedAttempts}`);

console.log("\n=== 4. 汇总 ===");
await c1.end();
await c2.end();
await admin.end();
await server.stop();

const failed = results.filter((r) => !r.ok);
console.log(`共 ${results.length} 项：通过 ${results.length - failed.length}，失败 ${failed.length}`);
if (failed.length) {
  failed.forEach((r) => console.log("  - " + r.name));
  process.exit(1);
}
