# G2 整室申请与两级审批

G2 位于 `approval-service`，与 G5 同进程；房间占用始终由 reservation-service 的 G4 裁决，通知与集中审计交由 maintenance-service 的 G6。前端沿用现有 Shell、会话和 HTTP 客户端。

本模块实现申请、一级/二级审批、驳回、本人撤销、管理员终止、审批截止、使用结束释放、维护失效、历史、操作恢复及当前规则查询。接口和约束以 [G2 OpenAPI](../../../../contracts/openapi/g2.yaml)、[本地端口](../../../../contracts/local/g2.md)、需求/技术文档 v2 为依据。实际验证和剩余验收见 [G2 验收记录](../../../../docs/verification/G2-FULL-APPROVAL.md)。

## 使用流程

| 页面 | 用途 | 主要动作 |
|---|---|---|
| `/applications/new` | 读当前规则、发现有权申请的房间、填写用途/人数/联系人 | `room:apply` |
| `/applications` | 本人申请与详情 | `application:read-own` |
| `/applications/:id` | 当前状态、资源核验、审批决定、历史、撤销/终止 | 本人动作或管理范围 |
| `/approval/tasks?level=1` / `level=2` | 自动排除自审和同人双审的待办 | `approval:level1/2` |
| `/admin/applications` | 当前管理范围内的申请 | `application:read` |
| `/admin/operations?module=m2` | G2/G5 操作清单、错误、原操作恢复 | `operation:read/recover` |

只有 `room:apply` 的账号也能调用 G4 APPLICATION catalog，不额外要求 `room:read`。只有本人撤销权限的申请人可从本人详情完成撤销，无须审批权限。没有 read-own 动作的自定义申请账号提交后显示申请编号。

申请必须整点开始、持续1—8小时、至少提前1小时、在当前 `applicationAdvanceDays` 内、人数不超过容量，且房间有效、授权和开放范围覆盖。申请阶段不预占，维修或已有预约不直接阻止提交；最终批准会重新核验申请人当前资格并与实际台账比较。

一级同意只进入二级待办。二级同意返回 `202 {data:{record,operation},traceId}`，不是批准凭据。只有当前 G4 ACTIVE 已核验、批准生效早于 deadline、来源版本匹配且 phase=NONE，页面才展示有效占用。网络未知显示核验中。

## 状态与恢复

总截止为 `min(createdAt+24h,start)`。数据库时钟在取得实际锁后读取；新审批到截止拒绝，新撤销从开始时刻起拒绝。已受理操作可在之后恢复。

- 二级同意：ACQUIRING → G4 实际裁决 → APPROVED / RESOURCE_CONFLICT / REJECTED / EXPIRED。
- 驳回：先持久 RELEASING，再释放本来源或写墓碑，最后 REJECTED。
- 撤销/终止：WITHDRAWING / TERMINATING → 只释放本来源 → WITHDRAWN / TERMINATED。
- 截止：VERIFYING → G4 原子 EXPIRE_IF_NOT_APPROVED；查询404本身不证明可以释放。
- 结束：FINISHING → 原来源释放 → FINISHED。
- 维护：G4 失效事实 → CANCELLED_SYSTEM；历史 ACTIVE 不得复活终态。

幂等键作用域为当前用户、method、规范路径。完整响应保留24小时，长期意图继续防止重复创建或重做决定。未知写仅用原键原正文重试，前端不自动生成新决定。版本冲突需刷新并由使用者重新决定。

资源命令、事件目的地及收件均持久化。资源/outbox 采用30秒租约和5秒心跳，各保留一个独立工作槽，适配现有两连接数据库池，为用户请求及 G5 回调保留能力；网络调用在数据库事务外且不占调度线程。技术故障按5/15/30/60秒退避；超过5分钟标记 needsAttention，不假报失败终态。确定的400/403或快照不一致进入 BLOCKED。管理员恢复保留原 operation/event/sourceVersion/正文；未知申请的失效收件也可查询和受控重排。

## 运行配置

本地 Compose 已启用 `G2_ENABLED=true`。手工启动 JAR 需按 `infra/compose.yaml` 为各服务分别设置环境，JAR 不会自动加载根 `.env`。

| approval 配置 | 含义 |
|---|---|
| `G2_ENABLED=true` | 启用 G2 业务和后台任务 |
| `G2_G4_BASE_URL` | G4 根地址 |
| `G4_SERVICE_G2_TOKEN` | G2 调用 G4 的独立服务凭据 |
| `G2_SERVICE_G4_TOKEN` | G4 失效回调 G2 的独立凭据 |
| `G6_BASE_URL` / `G6_SERVICE_G2_TOKEN` | G6 收件地址与独立凭据 |
| `G2_IDEMPOTENCY_HMAC_KEY` | 稳定私密请求摘要密钥；重启及发布保留 |
| `G2_ALLOW_INTERNAL_HTTP` | 仅显式内网/本机联调允许 HTTP；默认关闭 |

reservation 同时需要 `G2_ENABLED=true`、`G4_SERVICE_G2_TOKEN`；maintenance 需要 `G6_SERVICE_G2_TOKEN`。现有 G5 会话/服务令牌仍按原部署配置。`init-env.ps1 -AddServiceTokens` 和 CodeArts 初始化器只补缺失新密钥，不覆盖已存在凭据。不要输出展开后的 Compose 环境。

新增迁移归属 `db/m2/g2`，G4 提供方迁移归属 `db/m1/g4`，仍是一服务一套 Flyway 历史。已经执行的迁移不可改写，不使用 outOfOrder 掩盖顺序。应用账号仅 DML，迁移账号负责 DDL。

## 验证

```text
npm run check
npm test
npm run build
mvn -B -ntp verify
python contracts/tests/g2/verify.py
```

契约检查先安装 `scripts/requirements-contracts.txt`。普通 Maven verify 不替代真实 PostgreSQL 和完整 HTTP 联调。

G2 持久化/应用集成：准备专用 `pj_g2_*` 数据库及隔离 m1/m2/m3 角色，设置 `G2_TEST_DB_URL`、`G2_TEST_DB_PASSWORD`、`G2_TEST_MIGRATION_PASSWORD`，执行：

```text
mvn -B -ntp -pl services/approval -am -Pg2-postgres-it verify
```

完整真实三服务、G5 管理 API、G4 占用、G6 审计/SMTP 联调：先构建三个 JAR，设置 `JAVA_HOME`、`G2_FULL_TEST_DB_URL`（独立 `pj_g2_full_*` 库）、`G2_FULL_TEST_CREDENTIALS`（六个测试数据库密码的私密 JSON）、`G2_FULL_TEST_OUTPUT`（Git 外私密目录），执行：

```text
python -u services/approval/modules/g2/tests/full_flow.py
python contracts/tests/g2/verify.py --responses <G2_FULL_TEST_OUTPUT>/g2-http-evidence.json
```

测试使用合成账户、loopback 服务和 SMTP sink；拒绝业务数据库、Git 内私密输出及缺少依赖时的静默跳过。G4 自有受限 JDBC 测试夹具只用于测试座位初始化及真实房间锁等待，不进入产品 JAR。脚本 finally 停止自己启动的进程。GitHub `g2-validation` 创建独立数据库并执行上述检查，结果纳入 `bootstrap-required`；具体提交的远端结果仍需回读。

如需本机页面验收，显式设置 `G2_FULL_TEST_PREVIEW=1` 再运行完整测试；仅全部通过后保留隔离服务，输出 PREVIEW_READY。在另一终端运行 `python services/approval/modules/g2/tests/preview_gateway.py --fixture <G2_FULL_TEST_OUTPUT>/browser-fixture.json`，访问 `http://localhost:5173`，由操作者查看私密fixture并登录合成测试管理员。该网关只服务已构建的 dist 与三个回环API，不提供凭据下载或私密路径。它不替代正式 Nginx/TLS 部署。

在私密输出目录建立 `preview.stop` 文件或中断测试进程会停止其服务；网关另行 Ctrl+C 停止。预览最长保留2小时。不要上传 runtime-secrets.json、browser-fixture.json、服务日志或整个私密输出目录；CI只上传明确选定的公开测试报告/合成响应。

仅在真正完成使用者验收、相关接口复核及精确提交 CI 后合并。不要把本地测试、PR合并、线上部署或生产审批混为一个状态。
