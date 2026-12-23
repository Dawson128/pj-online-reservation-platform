# G3 报修维修验收记录

分支 `g3/work-order`。本记录只陈述本轮已执行的检查，不代替人工会签、远端 CI 或浏览器全链路验收。

## 已实现

- 需求 §5.1—5.7 与技术文档 G3-P01—P13 的工单状态、权限、幂等、历史、升级和评价规则。
- `db/m3/g3` 迁移、G3 Java 模块、前端 `/repairs*` 页面、OpenAPI/事件/本地端口契约。
- 领域测试覆盖报修不建限制、取消/关闭、未知开始、完工保留封锁、自验拒绝、验收冻结、评价窗口、升级一次、改派可见性。

对照技术文档后，主干上确实缺失、且本轮已补的提供端接口：

- G4-P17 `GET /api/m1/rooms/{id}/reportable-seats`
- G4-I03 `GET /internal/seats/{id}/reporting-metadata`
- G4-I06 接受原 G3 调用查询 REPAIR 裁决
- G6-L01 `EventIntakePort`，G3 事务提交后本地收件
- G3-P14 聚合 G3 与 G6 操作端口
- G6-P11 对 m3/G3 调用 G3 `OutboxReadPort`
- 组合部署注入 `G3_IDEMPOTENCY_HMAC_KEY`

G5 面向 G3 的候选、资格和 REPAIR_START 接口主干上已经存在，本轮未改 G5。

这些补齐改动落在 G4、G6 和 `infra` 目录，仍需对应模块负责人评审。

## 其他模块测试对照

G1/G2/G4/G5/G6 在主干上已有单元、契约或数据库测试。G3 因此补了：

- 维护服务普通 `verify` 可运行的 JUnit：领域、编解码、HTTP 正文、线路字段、G5 时间解析、操作恢复规则、m3 聚合
- 前端 Vitest
- `contracts/tests/g3/verify.py`
- 与 G2/G6 同类的 PostgreSQL 集成测试 `WorkPersistenceIT`、`WorkServiceFlowIT`
- G4 新增 P17/I03/I06 的 MockMvc 行为测试

## 审查后修复

提交前审查发现并已修复：

- G3 操作/出站查询原先用空会话调用 G5，现从当前请求的 `PJ_SESSION` 或 `X-Actor-Session` 读取。
- G6 概览合并 G3 指标改到快照事务之外，避免锁内授权调用。
- G4-I06 在台账状态已变化时返回该操作当时的持久裁决，不再用当前 claim 覆盖历史结果。
- 指定座位报修在 G4-I03 核验后，用 G4-P17 读取座位编号快照。
- m3 操作清单不再固定过滤 `NOTIFICATION_ROUTE`，G3 资源操作可恢复。
- `contracts/openapi/g3.yaml` 与 `contracts/tests/g3/verify.py` 补上 G3-P14。

## 本轮实际结果

- `mvn -B -ntp -pl services/reservation -am verify`：306 项通过，其中 G4 报修座位 4 项、I06 裁决 4 项。
- `mvn -B -ntp -pl services/maintenance -am verify`：维护服务 40 项通过，其中 G3 单元 20 项。
- `apps/web`：`npm test` 80 项通过，`npm run typecheck` 通过。
- 根目录 `npm run check` 通过。
- 隔离库 `pj_g3_work_it_local` 上执行 `WorkPersistenceIT` 5 项、`WorkServiceFlowIT` 3 项，全部通过。本机该库是 PostgreSQL 16.15。
- 空库 m3 schema 可依次执行现有 G6 迁移与 G3 迁移。

## 未执行的测试及原因

- `contracts/tests/g3/verify.py`：本机只有 Windows Store 的 Python 占位程序，没有可用的 Python/`jsonschema`。
- PostgreSQL 17：`docker pull postgres:17.9-bookworm` 连接 Docker Hub 超时。G6 `NotificationPostgresIT` 明确要求 server_version 17，因此未跑。G3 集成测试改在本机已有的 PostgreSQL 16.15 上执行。
- `infra/compose.yaml` 全栈：Compose 固定使用上述 PostgreSQL 17 镜像，镜像拉不下来，三服务真实链路没有启动。
- 浏览器全链路：依赖上述 Compose 栈和登录会话，本轮没有可操作的运行环境。
- G6 `NotificationPostgresIT` / `G6DenialAuditIT`：需要独立空库和 PostgreSQL 17，本轮环境不满足。
- 根目录 `npm ci`、`npm test`、`npm run build`：前端在 `apps/web` 执行了 `npm test` 与 `typecheck`，根目录执行了 `npm run check`；完整根构建本轮未再跑。

PostgreSQL 17、真实 G4/G5/G6 联调和浏览器全链路未宣称通过。
