# G3 报修维修

G3 位于 `maintenance-service`，与 G6 同进程。房间封锁始终由 reservation-service 的 G4 裁决，通知与集中审计交由 G6。前端沿用现有 Shell、会话和 HTTP 客户端。

本模块实现文字报修、进度查询、本人取消、误报关闭、派改、开始维修、进度完工、验收返修、评价、超时升级、历史和本组操作端口。接口以 [G3 OpenAPI](../../../../contracts/openapi/g3.yaml)、[本地端口](../../../../contracts/local/g3.md)、需求/技术文档 v2 为依据。

## 使用流程

| 页面 | 用途 | 主要动作 |
|---|---|---|
| `/repairs/new` | 选择可报修房间和可选座位，提交文字报修 | `workorder:report` |
| `/repairs` | 本人工单与详情 | `workorder:read-own` |
| `/repairs/:id` | 当前状态、封锁核验、派改、维修、验收、评价、历史 | 本人动作或管理范围 |
| `/repairs/managed` | 授权范围内全部工单，支持只有读取权限的运营人员 | `workorder:read` |
| `/repairs/dispatch` | 待派单/已派单工单 | `workorder:assign` |
| `/repairs/assigned` | 当前或曾实际维修的工单 | `workorder:read-assigned` |
| `/repairs/acceptance` | 待验收工单 | `workorder:accept` |

报修可指定房间，座位可选。提交本身不封锁教室。开始维修须等 G4 确认整室 REPAIR 限制后才进入维修中。验收通过须等本工单来源释放确认后才显示已验收。

## 运行配置

维护服务在非 `shell` 配置下装配 G3。需要：

| 变量 | 用途 |
|---|---|
| `G3_IDEMPOTENCY_HMAC_KEY` | 32—256 字符私有幂等摘要密钥 |
| `G4_BASE_URL` | G4 根地址 |
| `G4_SERVICE_G3_TOKEN` | 调用 G4 的 G3 服务凭据 |
| `G5_AUTH_BASE_URL` | G5 根地址 |
| `G5_SERVICE_G3_TOKEN` | 调用 G5 的 G3 服务凭据 |
事件投递走同进程 G6-L01，不再向 `/internal/events` 发送 G3 服务凭据。

公开 m3 异常路径由 G3 聚合 G3 与 G6 的操作端口。

## 测试

普通构建执行领域、编解码、HTTP 正文和授权时间解析测试：

```text
mvn -B -ntp -pl services/maintenance -am verify
```

真实 PostgreSQL 检查需独立 `pj_g3_*` 库，设置 `G3_IT_DATABASE_URL`、`G3_IT_USERNAME`、`G3_IT_PASSWORD` 后执行：

```text
mvn -B -ntp -pl services/maintenance -am -Pg3-postgres-it verify
```

前端：`npm test`。契约：安装 `scripts/requirements-contracts.txt` 后运行 `python contracts/tests/g3/verify.py`。普通 verify 不代替数据库、跨服务或浏览器验收。


## 复现三服务联调

先在根目录运行 `mvn -B -ntp verify` 生成三个真实 JAR。使用与持久化测试分开的空 PostgreSQL 17 库，库名必须为 `pj_g2_full_*`，显式指定 loopback 端口。这里复用 G2 的服务启动、独立角色和 SMTP 测试设施；实际执行的业务场景属于 G3，不会运行或冒充 G2 的验收用例。

设置 `G2_FULL_TEST_DB_URL`、`G2_FULL_TEST_CREDENTIALS`（外部私有 JSON，含 APP/MIGRATE_M1/M2/M3_PASSWORD 六项）、`G2_FULL_TEST_OUTPUT`（Git 工作区之外的私有目录），然后运行：

```text
python services/maintenance/modules/g3/tests/full_flow.py
python contracts/tests/g3/verify.py --responses <私有输出目录>/g3-http-evidence.json
```

`G2_FULL_TEST_PREVIEW=1` 仅用于本机页面验收：测试通过后保留隔离服务，写入输出目录的 `preview.stop` 或中断以停止。`browser-fixture.json`、runtime-secrets、服务日志均为私有材料，不可提交或作为 CI 公共附件。CI 只上传清理后的合成 HTTP 响应和测试报告。

`g3-validation` 在独立 PostgreSQL 17 容器内运行全部 G3 IT、三服务链路和真实响应契约校验，并加入 `bootstrap-required`。测试失败或跳过会阻止汇总成功。

## 恢复与运维

- 开始和验收命令领取 30 秒租约，每 5 秒续租；进程退出后重领过期 RUNNING，保持原 operationId、sourceVersion、正文和决定。
- 完成和失败回调必须持有当前未过期 token；旧 worker 不能覆盖后续结果。重试退避为 5/15/30/60 秒。
- G4-I06 是原操作历史裁决；当前维修限制通过 G4-I07 核验来源和来源版本。历史 ACTIVE 不会替代当前限制，null/404 不证明释放。
- G3 资源命令与 G3 事件投递均列入 `/api/m3/admin/operations`。事件投递的 category 为 OTHER，其操作 ID 等于 outbox ID；实际 eventId 和正文始终保留在本组事件表，公开操作不暴露 envelope/contact。
- 人工恢复只对 BLOCKED/RETRY_WAIT 有效，检查当前房间范围和 expectedVersion；同键同正文返回原受理结果，同键异正文返回 409。SUCCEEDED/RUNNING 不可重排。
- G3/G6 聚合先在事务外准备授权，再在同一只读 REPEATABLE READ 快照中归并分页。新出现且未授权的范围会失败关闭，不能在快照内补做网络授权。
- m3 迁移追加 002/003，保护事件、投递身份、已受理请求和投递版本；已合入的 G6 历史迁移保持不变。

真实验证结果和限制见 [G3 验收记录](../../../../docs/verification/G3-WORK-ORDER.md)。
