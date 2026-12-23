# G3 报修维修

G3 位于 `maintenance-service`，与 G6 同进程。房间封锁始终由 reservation-service 的 G4 裁决，通知与集中审计交由 G6。前端沿用现有 Shell、会话和 HTTP 客户端。

本模块实现文字报修、进度查询、本人取消、误报关闭、派改、开始维修、进度完工、验收返修、评价、超时升级、历史和本组操作端口。接口以 [G3 OpenAPI](../../../../contracts/openapi/g3.yaml)、[本地端口](../../../../contracts/local/g3.md)、需求/技术文档 v2 为依据。

## 使用流程

| 页面 | 用途 | 主要动作 |
|---|---|---|
| `/repairs/new` | 选择可报修房间和可选座位，提交文字报修 | `workorder:report` |
| `/repairs` | 本人工单与详情 | `workorder:read-own` |
| `/repairs/:id` | 当前状态、封锁核验、派改、维修、验收、评价、历史 | 本人动作或管理范围 |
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
mvn -B -ntp -pl services/maintenance -am -Dtest=WorkPersistenceIT,WorkServiceFlowIT -Dsurefire.failIfNoSpecifiedTests=false test
```

前端：`npm test`。契约：安装 `scripts/requirements-contracts.txt` 后运行 `python contracts/tests/g3/verify.py`。普通 verify 不代替数据库、跨服务或浏览器验收。
