# 校园资源服务平台

Vue 3 / TypeScript + Java 21 / Spring Boot 4.1.2 + PostgreSQL 17。六人维护六模块，部署为 web 与三个后端服务。

当前代码包含 G1 预约、G2 整室申请与两级审批、G3 报修维修、G4 资源、G5 身份权限以及 G6 通知审计。G2 的流程和验收见 [G2 README](services/approval/modules/g2/README.md) 与 [G2 验收记录](docs/verification/G2-FULL-APPROVAL.md)。G3 的报修、派改、维修、返修验收、评价和恢复见 [G3 README](services/maintenance/modules/g3/README.md) 与 [G3 评审验收记录](docs/verification/G3-WORK-ORDER.md)。代码实现、PR 合并和测试环境部署分别以对应记录及流水线的实际结果为准。

G6已补充预约/维修服务的跨服务认证装配，复用G5真实会话并校验写请求CSRF。各模块以显式动作规则接入接口，未登记路径仍拒绝；对象范围与业务权限仍由对应模块实现。接入方法见 [共享认证客户端](shared/auth-client/README.md)。

PR #7 后续补充了新建房间范围校验、P02/P13 事务内幂等及 Maven 限流缓解。配置、验收及剩余范围见 [本次修复说明](docs/verification/PR7-WRITE-IDEMPOTENCY.md)。CI 容器复用本轮测试后的 JAR；本地默认仍从源码构建。上游持续限流时重试耗尽仍会使构建失败。

## 环境
- Node **24.22.1**（见 `.nvmrc`，不使用本机旧 Node 18）、npm 9 或以上。
- Java 21、Maven 3.9.x；需要 Docker Engine/Desktop 与 Compose v2 才能执行容器验证。
- 镜像及摘要：`infra/images.lock.json`；npm 精确依赖及间接依赖：`package-lock.json`；后端由固定 Spring Boot parent 管理依赖。

## 首次启动：完整本地容器环境
在仓库根目录执行：
```powershell
pwsh -File infra/scripts/init-env.ps1
docker compose --env-file .env -f infra/compose.yaml config --quiet
docker compose --env-file .env -f infra/compose.yaml up --build --wait --wait-timeout 240
node infra/scripts/smoke-compose.mjs
```
打开 http://127.0.0.1:8080 。只发布本机回环入口；数据库和后端未向宿主机发布端口。此配置是开发环境 HTTP，正式环境的 HTTPS、SMTP 和部署凭据需后续配置。

`.env` 自动生成独立数据库密码、各组服务令牌、幂等 HMAC 密钥及 G1_SECRET，已在 Git/Docker 忽略。已有.env执行 `pwsh -File infra/scripts/init-env.ps1 -AddServiceTokens`，仅追加缺失key，不覆盖既有密码或token；G2 新增 G4_SERVICE_G2_TOKEN、G6_SERVICE_G2_TOKEN、G2_IDEMPOTENCY_HMAC_KEY，G3 新增 G3_IDEMPOTENCY_HMAC_KEY。不要把 `docker compose config` 的完整展开结果分享或提交（含密码）；使用 `--quiet` 校验。

停止：`docker compose --env-file .env -f infra/compose.yaml down`，保留数据库卷。不要为了改密码删除数据卷；已有卷不会重跑首次初始化，密码变更应按运维流程完成。

## 前端开发
```powershell
npm ci --no-audit --no-fund
npm run dev
```
打开 https://127.0.0.1:5173（本地自签名证书） 。Vite 仅把 `/api/m1`、`m2`、`m3` 转发到 8081—8083；前端不直接访问内网接口。

## 后端开发
正常运行需要真实 PostgreSQL 及初始化角色。可先仅启动数据库并显式发布本地端口：
```powershell
docker compose --env-file .env -f infra/compose.yaml -f infra/compose.host-db.yaml up -d postgres
mvn -B -ntp verify
```
每个服务设置 `DATABASE_PASSWORD`（对应 APP_MN_PASSWORD）和 `MIGRATION_PASSWORD`（对应 MIGRATE_MN_PASSWORD）；reservation 另需设置独立稳定的 `G4_IDEMPOTENCY_HMAC_KEY`（至少 32 字节随机值，可从本机 `.env` 安全载入）。还需按 [Compose 的各服务环境变量](infra/compose.yaml) 注入对应令牌、密钥和服务地址。JAR 不自动载入根目录的 .env。reservation 必须保留同一 G1_SECRET，缺少该值会导致预约或签到码服务不可用。仅在本机联调时将容器主机名改为本机对应服务地址，并在使用 HTTP 的调用方显式设置 G5_AUTH_ALLOW_HTTP=true。参见 [G1 联调与测试](services/reservation/modules/g1/README.md)。

准备好环境变量后启动预约服务。

```powershell
java -jar services/reservation/target/reservation-service-0.1.0-SNAPSHOT.jar
```
approval/maintenance 以各自 jar 和 m2/m3 的独立密码启动。默认 URL 是 localhost:5432/campus?currentSchema=mN。若使用非默认端口，设置 `DATABASE_URL`。

**没有数据库，只验证装配时**：
```powershell
java -jar services/reservation/target/reservation-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=shell
```
三个服务默认端口 8081、8082、8083，默认只绑定 127.0.0.1；approval 的 health 位于独立回环端口 18082。`/actuator/health/liveness` 表示进程存活；不表示已通过 G5 鉴权、资源依赖或完整业务就绪检查。shell profile 禁用数据库和迁移，严禁用于发布验收。

## 验证
```powershell
npm run check
npm test
npm run build
mvn -B -ntp verify
```
GitHub `Bootstrap CI` 会运行上述检查、构建全部容器，在独立 PostgreSQL 验证启动/角色/迁移历史，并测试网关边界。汇总检查名 `bootstrap-required`，服务器 required 设置才会强制阻止合并。已有 G5/G4/认证/部署检查，另有 `g2-validation` 和 `g3-validation`：分别运行真实 PostgreSQL、三服务 HTTP 审批/维修流程、故障恢复及实际响应契约检查，均纳入汇总。G2/G3 等待 G4 的真实 PostgreSQL 检查完成后复用同一集成缓存，减少并发下载限流；重试耗尽仍会失败。远端结果需关联本次精确提交，本地验证记录不替代远端检查。

## CodeArts 测试环境 CI/CD

新加坡 CodeArts 构建并向广州 Ubuntu 测试机自动部署完整组件。访问 https://139.9.101.3 。脚本、控制台步骤、管理员登录、凭据保留、故障恢复边界及操作命令见 [CodeArts 部署说明](infra/codearts/README.md)；实际证据见 [G6 CI/CD 验收记录](docs/verification/G6-CODEARTS-CICD.md)。后续成员通过正常 PR 合入 main，勿将手动流水线成功当成 main push 自动触发的证据。

## 六人接入与协作
阅读 [模块接入指南](docs/collaboration/module-onboarding.md)、[G6 启动包计划](docs/tasks/G6-BOOTSTRAP.md) 与 [实施验证记录](docs/verification/G6-BOOTSTRAP.md)。

`AGENTS.md` 是项目约束；`github-team-workflow/` 是团队协作 skill。Git 分支 `gN/<task>`，通过 PR 持续合并。首次 CODEOWNERS 及各组真实账号、相关方评审、主干保护和发布环境仍需配置，不以示例文件代替实际执行。

## G5 迁入版验收与独立预览

详见 [迁入范围](docs/tasks/G5-MIGRATE-main-framework.md)、[验证记录](docs/verification/G5-MIGRATE-main-framework.md)、[前端指南](apps/web/README.md)、[服务指南](services/approval/README.md) 和 [建表/迁移指南](db/README.md)。本地迁入预览默认 5177/18102/18182，独立开发库 pj_g5_migration_dev；原 G5 预览不受影响。Windows 使用 scripts/Start-CampusLocal.ps1，需传入本机 JDK 和私有数据库凭据路径。

## PR11 integration repair
See [G4/G6 repair and acceptance notes](docs/reviews/PR11-REPAIR-20261218.md) for independent G2/G6 event delivery, historical audit links, strict repair validation, and G6 failure auditing.
