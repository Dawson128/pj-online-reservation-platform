/**
 * G4 台账写入的并发验证（G4 自测工具，不属于 Maven 测试生命周期）
 *
 * 为什么单独存在：
 * Java 单测用内存假仓储，只能证明"逻辑分支对"；房间锁是否真的串行化、
 * 唯一约束是否真的挡住重复建立、版本条件更新是否真的返回 0 行，
 * 只有在真实 PostgreSQL 上开两个连接才能证明。
 *
 * 本脚本模拟协调器的 SQL 序列（与 JdbcResourceWriteRepository 的常量一一对应），
 * 验证四件事：
 *   1. 两个并发建立同房重叠整室占用：后到者被房间锁挡住，直到前者提交，然后判定冲突；
 *   2. 同 (source_type, source_id) 重复插入被唯一约束拒绝（23505）；
 *   3. 版本不符的释放更新返回 0 行；
 *   4. 拒绝墓碑写入后，晚到的更高版本建立仍读到终态（不能复活）。
 *
 * 注意：本脚本验证的是<b>数据库层保证</b>，不替代 Java 编排测试。
 *
 * 运行：node g4-claim-concurrency.mjs <repo 根目录>
 * 退出码：0 全部通过；1 有失败项。
 */
import EmbeddedPostgres from "embedded-postgres";
import pg from "pg";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const repo = process.argv[2];
if (!repo) {
  console.error("用法：node g4-claim-concurrency.mjs <repo 根目录>");
  process.exit(2);
}

const MIGRATIONS = [
  "V20261103_140000_4_001__G4_resource_master.sql",
  "V20261103_140100_4_002__G4_resource_ledger.sql",
  "V20261103_140200_4_003__G4_operation_tables.sql",
  "V20261206_050600_4_004__G4_opening_exception_closed.sql",
];

const dataDir = path.join(os.tmpdir(), `g4-conc-${process.pid}-${Date.now()}`);
const PORT = 55436;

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
const SEAT = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb1";
const SRC_A = "cccccccc-cccc-4ccc-8ccc-ccccccccccc1";
const SRC_B = "cccccccc-cccc-4ccc-8ccc-ccccccccccc2";
const OP_A = "dddddddd-dddd-4ddd-8ddd-ddddddddddd1";
const OP_B = "dddddddd-dddd-4ddd-8ddd-ddddddddddd2";

await admin.query(`
  INSERT INTO room (id, version, code, name, location, area, room_type, capacity, school_wide, dept_id, enabled)
  VALUES ('${ROOM}', 1, 'R-302', '302 自习室', '三教', '东区', 'CLASSROOM', 40, true, NULL, true)
`);
await admin.query(`
  INSERT INTO seat (id, version, room_id, code, socket_type, enabled)
  VALUES ('${SEAT}', 1, '${ROOM}', 'A-01', 'FIXED', true)
`);

const LOCK_ROOM = "SELECT id, version FROM room WHERE id = $1 FOR UPDATE";
const FIND_CLAIM = `SELECT id, version, state, source_version FROM resource_claim
                    WHERE source_type = $1 AND source_id = $2`;
const FIND_ACTIVE_WHOLE = `SELECT id FROM resource_claim
  WHERE room_id = $1 AND state = 'ACTIVE' AND seat_id IS NULL
    AND (end_at IS NULL OR end_at > $2::timestamptz)
    AND ($3::timestamptz IS NULL OR start_at < $3::timestamptz)`;
const INSERT_CLAIM = `
  INSERT INTO resource_claim (id, version, room_id, seat_id, source_type, source_id,
    start_at, end_at, state, effective_at, released_at, reason, release_reason, source_version, operation_id)
  VALUES (gen_random_uuid(), 1, $1, NULL, $2, $3, $4::timestamptz, $5::timestamptz,
          'ACTIVE', now(), NULL, '整室批准', NULL, $6, $7)
  ON CONFLICT DO NOTHING RETURNING id`;

// ---------------------------------------------------------------------------
console.log("\n=== 1. 两个并发建立：房间锁必须串行化 ===");
// ---------------------------------------------------------------------------
const c1 = new pg.Client(config);
const c2 = new pg.Client(config);
await c1.connect();
await c2.connect();
// search_path 是连接级设置，新连接必须显式指定 schema，否则会去 public 找表
await c1.query("SET search_path TO m1");
await c2.query("SET search_path TO m1");

await c1.query("BEGIN");
await c1.query(LOCK_ROOM, [ROOM]);

await c2.query("BEGIN");
const waitStart = Date.now();
const blocked = c2.query(LOCK_ROOM, [ROOM]);           // 应阻塞
await new Promise((r) => setTimeout(r, 400));

const insertedA = await c1.query(INSERT_CLAIM,
  [ROOM, "WHOLE", SRC_A, "2026-12-20 09:00+08", "2026-12-20 11:00+08", 1, OP_A]);
await c1.query("COMMIT");

await blocked;
const waited = Date.now() - waitStart;

// 后到者拿到锁后复查冲突
const conflict = await c2.query(FIND_ACTIVE_WHOLE,
  [ROOM, "2026-12-20 10:00+08", "2026-12-20 12:00+08"]);
let insertedB = { rowCount: 0 };
if (conflict.rowCount === 0) {
  insertedB = await c2.query(INSERT_CLAIM,
    [ROOM, "WHOLE", SRC_B, "2026-12-20 10:00+08", "2026-12-20 12:00+08", 1, OP_B]);
}
await c2.query("COMMIT");

log(insertedA.rowCount === 1, "先到者成功建立", `rows=${insertedA.rowCount}`);
log(waited >= 300, "后到者被房间锁阻塞到前者提交", `等待 ${waited}ms`);
log(conflict.rowCount === 1, "后到者在锁后复查到重叠占用", `命中 ${conflict.rowCount} 条`);
log(insertedB.rowCount === 0, "后到者未被写入（应转拒绝墓碑）", `rows=${insertedB.rowCount}`);

// ---------------------------------------------------------------------------
console.log("\n=== 2. 唯一约束：同来源不得两条占用 ===");
// ---------------------------------------------------------------------------
const dup = await admin.query(INSERT_CLAIM,
  [ROOM, "WHOLE", SRC_A, "2026-12-21 09:00+08", "2026-12-21 11:00+08", 2, OP_A]);
log(dup.rowCount === 0, "同 (source_type, source_id) 第二次插入被 ON CONFLICT 挡住",
  `rows=${dup.rowCount}`);

// ---------------------------------------------------------------------------
console.log("\n=== 3. 版本条件更新：过期版本必须 0 行 ===");
// ---------------------------------------------------------------------------
const wrongVersion = await admin.query(
  `UPDATE resource_claim SET state = 'RELEASED', released_at = now(), release_reason = '撤销',
     version = version + 1, updated_at = now()
   WHERE source_type = 'WHOLE' AND source_id = $1 AND version = 99 AND state = 'ACTIVE'`, [SRC_A]);
log(wrongVersion.rowCount === 0, "版本不符时释放更新影响 0 行", `rows=${wrongVersion.rowCount}`);

const rightVersion = await admin.query(
  `UPDATE resource_claim SET state = 'RELEASED', released_at = now(), release_reason = '撤销',
     version = version + 1, updated_at = now()
   WHERE source_type = 'WHOLE' AND source_id = $1 AND version = 1 AND state = 'ACTIVE'`, [SRC_A]);
log(rightVersion.rowCount === 1, "版本正确时释放成功", `rows=${rightVersion.rowCount}`);

// ---------------------------------------------------------------------------
console.log("\n=== 4. 墓碑保护：终态来源不能被更高版本复活 ===");
// ---------------------------------------------------------------------------
await admin.query(`
  INSERT INTO resource_claim (id, version, room_id, seat_id, source_type, source_id,
    start_at, end_at, state, effective_at, released_at, reason, release_reason, source_version, operation_id)
  VALUES (gen_random_uuid(), 1, $1, NULL, 'REPAIR', $2, '2026-12-22 09:00+08', NULL,
          'REJECTED', now(), NULL, '冲突拒绝', NULL, 1, $3)
`, [ROOM, SRC_B, OP_B]);

const terminal = await admin.query(FIND_CLAIM, ["REPAIR", SRC_B]);
log(terminal.rows[0]?.state === "REJECTED", "拒绝墓碑已保留", `state=${terminal.rows[0]?.state}`);

const revive = await admin.query(INSERT_CLAIM,
  [ROOM, "REPAIR", SRC_B, "2026-12-22 09:00+08", null, 2, OP_B]);
log(revive.rowCount === 0, "更高版本的建立无法复活终态来源", `rows=${revive.rowCount}`);

// ---------------------------------------------------------------------------
console.log("\n=== 5. 汇总 ===");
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
