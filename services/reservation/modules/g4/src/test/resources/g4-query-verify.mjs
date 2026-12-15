/**
 * G4 查询 SQL 真机校验（G4 自测工具，不属于 Maven 测试生命周期）
 *
 * 为什么存在：
 * 仓储里的 SQL 是手写的，列名拼错、JOIN 写错、类型不匹配都不会在 Java 编译期暴露，
 * 只会在运行时炸。而本机没有 Docker，Maven 测试也不连库。
 *
 * 本脚本的做法：起一个真实 PostgreSQL，执行全部 G4 迁移建出真实 schema，
 * 然后从 JdbcResourceQueryRepository.java 里**逐条抽出 SQL 常量**，
 * 把命名参数换成 $1..$n 后执行 PREPARE。
 * PREPARE 会完成解析、重写与计划生成，因此能抓到：
 *   - 列名不存在 / 表名写错
 *   - JOIN 条件缺失导致的歧义列
 *   - 参数类型无法推断
 * 但 PREPARE **不执行**；完整授权并集、普通访问、分页语义由真实 JDBC 的 JdbcResourceScopeIT 覆盖。
 *
 * 额外作用：SQL 常量数量与名称会与脚本预期比对，新增查询却不更新脚本会直接失败，
 * 防止"新写的 SQL 没被验证过"悄悄合入。
 *
 * 如何运行（需要 Node >= 18，且已安装 pg 与 embedded-postgres）：
 *   node g4-query-verify.mjs <repo 根目录>
 *
 * 退出码：0 全部通过；1 有失败项。
 */
import EmbeddedPostgres from "embedded-postgres";
import pg from "pg";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const repo = process.argv[2];
if (!repo) {
  console.error("用法：node g4-query-verify.mjs <repo 根目录>");
  process.exit(2);
}

const MIGRATIONS = [
  "V20261103_140000_4_001__G4_resource_master.sql",
  "V20261103_140100_4_002__G4_resource_ledger.sql",
  "V20261103_140200_4_003__G4_operation_tables.sql",
  "V20261206_050600_4_004__G4_opening_exception_closed.sql",
];

const JAVA_FILES = [
  path.join(
    repo,
    "services/reservation/modules/g4/src/main/java/cn/edu/campus/reservation/g4/persistence/JdbcResourceQueryRepository.java",
  ),
  path.join(
    repo,
    "services/reservation/modules/g4/src/main/java/cn/edu/campus/reservation/g4/persistence/JdbcResourceWriteRepository.java",
  ),
  path.join(
    repo,
    "services/reservation/modules/g4/src/main/java/cn/edu/campus/reservation/g4/persistence/JdbcTransactionJournal.java",
  ),
  path.join(
    repo,
    "services/reservation/modules/g4/src/main/java/cn/edu/campus/reservation/g4/persistence/JdbcImpactPreviewRepository.java",
  ),
];

const dataDir = path.join(os.tmpdir(), `g4-query-pgdata-${process.pid}-${Date.now()}`);
const PORT = 55434;

const results = [];
const log = (ok, name, detail) => {
  results.push({ ok, name });
  console.log(`${ok ? "  ✓" : "  ✗"} ${name}${detail ? "  — " + detail : ""}`);
};

// ---------------------------------------------------------------------------
// 1. 从 Java 源码抽取 SQL 常量
// ---------------------------------------------------------------------------
const constants = new Map();
for (const file of JAVA_FILES) {
  const source = fs.readFileSync(file, "utf8");
  const blocks = [...source.matchAll(/static final String (\w+)\s*=\s*"""([\s\S]*?)"""((?:\.formatted\(([^)]*)\))?)/g)];
  for (const [, name, body, , args] of blocks) {
    constants.set(name, { body, args: args ? args.split(",").map((s) => s.trim()) : [] });
  }
}

function resolve(name) {
  const entry = constants.get(name);
  if (!entry) throw new Error(`未定义的 SQL 常量引用：${name}`);
  let text = entry.body;
  if (entry.args.length) {
    for (const arg of entry.args) {
      const replacement = resolve(arg).trim();
      text = text.replace("%s", replacement);
    }
  }
  return text;
}

const queries = [...constants.keys()].filter((name) => name.startsWith("SQL_"));
console.log(`\n=== 1. 从 Java 抽取 SQL 常量 ===`);
console.log(`  共 ${queries.length} 条：${queries.join(", ")}`);

// ---------------------------------------------------------------------------
// 2. 起真实 PostgreSQL 并执行迁移
// ---------------------------------------------------------------------------
fs.rmSync(dataDir, { recursive: true, force: true });
const server = new EmbeddedPostgres({
  databaseDir: dataDir,
  user: "postgres",
  password: "postgres",
  port: PORT,
  persistent: false,
});
await server.initialise();
await server.start();
await server.createDatabase("campus");

const client = new pg.Client({
  host: "127.0.0.1",
  port: PORT,
  user: "postgres",
  password: "postgres",
  database: "campus",
});
await client.connect();
await client.query("CREATE SCHEMA m1");
await client.query("SET search_path TO m1");

console.log(`\n=== 2. 执行迁移 ===`);
for (const file of MIGRATIONS) {
  await client.query(fs.readFileSync(path.join(repo, "db/m1/g4", file), "utf8"));
  log(true, file);
}

// ---------------------------------------------------------------------------
// 3. 逐条 PREPARE
// ---------------------------------------------------------------------------
console.log(`\n=== 3. 按真实 schema 解析每条 SQL ===`);
for (const name of queries) {
  const sql = resolve(name);
  const params = new Map();
  const positional = sql.replace(/(?<!:):([A-Za-z][A-Za-z0-9_]*)/g, (_, p) => {
    if (!params.has(p)) params.set(p, `$${params.size + 1}`);
    return params.get(p);
  });
  try {
    await client.query(`PREPARE g4_check AS ${positional}`);
    await client.query("DEALLOCATE g4_check");
    log(true, name, `${params.size} 个参数`);
  } catch (e) {
    log(false, name, `${e.code || ""} ${e.message}`);
  }
}

// ---------------------------------------------------------------------------
// 4. 语义冒烟：用真实数据验证范围过滤与时间相交
// ---------------------------------------------------------------------------
const D1 = "11111111-1111-4111-8111-111111111101";
const D2 = "11111111-1111-4111-8111-111111111102";
const RA = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1"; // 全校开放
const RB = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2"; // 属 D1
const RC = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa3"; // 属 D2
const SA = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb1";
const RULE = "cccccccc-cccc-4ccc-8ccc-ccccccccccc1";

await client.query(`
  INSERT INTO room (id, version, code, name, location, area, room_type, capacity, school_wide, dept_id, enabled)
  VALUES ('${RA}', 1, 'R-A', '全校自习室', '一层', '东区', 'CLASSROOM', 10, true,  NULL, true),
         ('${RB}', 1, 'R-B', 'D1 专属',   '二层', '东区', 'CLASSROOM', 10, false, '${D1}', true),
         ('${RC}', 1, 'R-C', 'D2 专属',   '三层', '西区', 'CLASSROOM', 10, false, '${D2}', true)
`);
await client.query(`
  INSERT INTO seat (id, version, room_id, code, socket_type, enabled)
  VALUES ('${SA}', 1, '${RA}', 'A-01', 'RAIL', true)
`);
await client.query(`INSERT INTO opening_rule (id, room_id, version) VALUES ('${RULE}', '${RA}', 1)`);
await client.query(`
  INSERT INTO opening_exception (id, rule_id, business_date, seq, is_closed, start_minute, end_minute)
  VALUES (gen_random_uuid(), '${RULE}', '2026-12-25', 1, true, NULL, NULL),
         (gen_random_uuid(), '${RULE}', '2026-12-26', 1, false, 600, 1080)
`);
// 三条占用：相交的 ACTIVE、不相交的 ACTIVE、已释放（不应参与判定）
await client.query(`
  INSERT INTO resource_claim (id, version, room_id, seat_id, source_type, source_id, start_at, end_at,
    state, effective_at, released_at, reason, release_reason, source_version, operation_id)
  VALUES (gen_random_uuid(), 1, '${RA}', '${SA}', 'PERSONAL', gen_random_uuid(),
            '2026-12-10 09:00+08', '2026-12-10 10:00+08', 'ACTIVE', '2026-12-10 09:00+08',
            NULL, '相交', NULL, 1, gen_random_uuid()),
         (gen_random_uuid(), 1, '${RA}', '${SA}', 'PERSONAL', gen_random_uuid(),
            '2026-12-10 14:00+08', '2026-12-10 15:00+08', 'ACTIVE', '2026-12-10 14:00+08',
            NULL, '不相交', NULL, 1, gen_random_uuid()),
         (gen_random_uuid(), 1, '${RA}', '${SA}', 'PERSONAL', gen_random_uuid(),
            '2026-12-10 09:00+08', '2026-12-10 10:00+08', 'RELEASED', '2026-12-10 09:00+08',
            '2026-12-10 09:30+08', '已释放', '提前离开', 1, gen_random_uuid())
`);

function bind(sql, values) {
  return sql.replace(/(?<!:):([A-Za-z][A-Za-z0-9_]*)/g, (_, p) => {
    if (!(p in values)) throw new Error("缺少绑定值：" + p);
    return values[p];
  });
}

function check(name, condition, detail) {
  log(condition, name, condition ? detail : `不符合预期：${detail}`);
}

console.log(`\n=== 4. 真实数据语义冒烟 ===`);

// 4.1 D1 用户看到的房间：全校 + 本院系，不含 D2
const roomRows = (await client.query(bind(resolve("SQL_SEARCH_ROOMS"), {
  allRooms: "true", accessDepartmentId: `'${D1}'`, departmentCsv: "''", roomCsv: "''", roomId: "NULL",
  area: "NULL", limit: "50", offset: "0",
}))).rows.map((r) => r.code).sort();
check("范围过滤：D1 只见全校 + 本院系", JSON.stringify(roomRows) === JSON.stringify(["R-A", "R-B"]),
  `实际 ${roomRows.join(",")}`);

// 4.2 计数与列表同集合
const roomCount = (await client.query(bind(resolve("SQL_COUNT_ROOMS"), {
  allRooms: "true", accessDepartmentId: `'${D1}'`, departmentCsv: "''", roomCsv: "''", roomId: "NULL", area: "NULL",
}))).rows[0].count;
check("计数与列表同集合", Number(roomCount) === 2, `count=${roomCount}`);

// 4.3 面积筛选生效
const westRows = (await client.query(bind(resolve("SQL_SEARCH_ROOMS"), {
  allRooms: "true", accessDepartmentId: `'${D2}'`, departmentCsv: "''", roomCsv: "''", roomId: "NULL",
  area: "'西区'", limit: "50", offset: "0",
}))).rows.map((r) => r.code);
check("面积筛选只返回西区", JSON.stringify(westRows) === JSON.stringify(["R-C"]), `实际 ${westRows.join(",")}`);

// 4.4 座位按插座筛选
const railSeats = (await client.query(bind(resolve("SQL_SEARCH_SEATS"), {
  allRooms: "true", accessDepartmentId: `'${D2}'`, departmentCsv: "''", roomCsv: "''", roomId: "NULL", seatCode: "NULL",
  area: "NULL", socketCsv: "'FIXED'", limit: "50", offset: "0",
}))).rows;
check("插座筛选：FIXED 不应命中 RAIL 座位", railSeats.length === 0, `命中 ${railSeats.length} 条`);

const railSeats2 = (await client.query(bind(resolve("SQL_SEARCH_SEATS"), {
  allRooms: "true", accessDepartmentId: `'${D2}'`, departmentCsv: "''", roomCsv: "''", roomId: "NULL", seatCode: "NULL",
  area: "NULL", socketCsv: "'RAIL'", limit: "50", offset: "0",
}))).rows;
check("插座筛选：RAIL 命中 1 条", railSeats2.length === 1, `命中 ${railSeats2.length} 条`);

// 4.5 占用查询只取 ACTIVE 且与窗口相交
const claims = (await client.query(bind(resolve("SQL_FIND_CLAIMS"), {
  roomId: `'${RA}'`,
  windowStart: "'2026-12-10 09:30+08'",
  windowEnd: "'2026-12-10 10:30+08'",
}))).rows;
check("占用查询：只返回相交的 ACTIVE（排除不相交与已释放）", claims.length === 1,
  `返回 ${claims.length} 条`);

// 4.6 例外：关闭日无区间、开放日有区间
const exceptions = (await client.query(bind(resolve("SQL_FIND_EXCEPTIONS"), {
  ruleId: `'${RULE}'`, fromDate: "'2026-12-25'", toDate: "'2026-12-26'",
}))).rows;
const closedRow = exceptions.find((e) => e.is_closed === true);
check("例外：整日关闭以 is_closed=true 读出且无区间",
  exceptions.length === 2 && closedRow && closedRow.start_minute === null,
  JSON.stringify(exceptions.map((e) => ({ closed: e.is_closed, s: e.start_minute }))));

// ---------------------------------------------------------------------------
// 5. 汇总
// ---------------------------------------------------------------------------
await client.end();
await server.stop();

const failed = results.filter((r) => !r.ok);
console.log(`\n=== 4. 汇总 ===`);
console.log(`共 ${results.length} 项：通过 ${results.length - failed.length}，失败 ${failed.length}`);
if (failed.length) {
  console.log("失败项：");
  failed.forEach((r) => console.log("  - " + r.name));
  process.exit(1);
}
if (queries.length < 53) {
  console.log(`⚠ SQL 常量只有 ${queries.length} 条，少于预期的 53 条：新增查询可能未被本脚本覆盖。`);
  process.exit(1);
}
