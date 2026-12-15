# PR #7 写接口与 Maven 限流修复

基准：`1ed51c57a71463c44f917dca71dab32a09a70b9e`，目标 `main@e6b75e7`。
负责人在聊天授权补齐创建权限、已开放写接口幂等，并修复 Maven 下载限流问题。
本文件记录 AI 的实现和验证，不代签人工验收、非作者评审或远程 CI。

## 改动与依据

- 技术文档 §5.4、G4-P02：按拟建归属匹配 SCHOOL/DEPARTMENT；拒绝任意 ROOM/SYSTEM 授权新建，重放仍须通过当前授权及当前对象范围。
- 技术文档 §4.1、OpenAPI P02/P13：幂等作用域为 actor + POST + 规范路径。单个 UUID 键必填；规范化 DTO 使用独立服务密钥 HMAC-SHA256 摘要。
- 同键同正文：P02 首次 201/false，24 小时内 200/true 与原信封；过期或响应缓存被清理后由长期创建意图返回原对象当前状态。异正文 409 IDEMPOTENCY_CONFLICT。
- P13 返回原键已接受结果，先判断当前权限，再重放，重放不重新检查旧 expectedVersion。终态响应按业务保留期持久保留，不因 expires_at 到期删除其唯一结果；尚无清理任务。
- 新的幂等键行先 INSERT ON CONFLICT，再 SELECT FOR UPDATE。同键并发只执行一次；业务写入、历史、操作、响应和创建意图在同一个 Spring 数据库事务提交。不同键竞争同一房间编号，唯一约束冲突映射 409 DUPLICATE_CODE，失败事务整体回滚。
- 复用既有 g4_idempotency/g4_creation_intent，无新增或改写迁移。P09/P12 等未开放接口不在本批交付范围。

## 配置与使用

reservation 新增必需配置 `G4_IDEMPOTENCY_HMAC_KEY`：独立、稳定、至少 32 字节随机值。
新环境执行 `pwsh -File infra/scripts/init-env.ps1`；已有 `.env` 执行 `-AddServiceTokens` 只补缺失项。
命令行启动 JAR 需安全载入该变量；shell profile 不启用业务组件，无须该密钥。
该密钥须与业务库共同备份和保留，直接更换会使长期摘要不匹配；未来轮换需专门方案。

客户端未知结果时仅用原键和原正文重试，收到重放响应后可按原 ID 读取当前详情。不得换键规避重复结果。

## Maven 限流

已保存的 Compose 失败日志显示 Maven Central 对 Spring Boot parent POM 返回 HTTP 429。
原流水线在 backend 已完成构建后，又在三个 Docker 构建中重复下载编译。

- backend 将本轮构建并测试的三个服务 JAR 上传为 `backend-jars`；Compose 仅下载当前 workflow 的该制品，以 `infra/compose.ci.yaml` 选择 Dockerfile 的 prebuilt 阶段。
- prebuilt 阶段只复制指定服务 JAR，没有 Maven 指令；缺制品时构建失败，不回退到未验证源码。既有三个服务、私网边界、数据库验证及健康检查保留。
- 本地默认源码构建保留；BuildKit 使用共享且加锁的 Maven 缓存。
- `.mvn/maven.config` 将下载线程设为 2，429/502/503/504 最多重试 5 次，遵循 Retry-After，重试等待上限 60 秒；不切换第三方镜像、不关闭 TLS/校验、不吞掉失败。
- 同时设置 Resolver 1.x 的 connector.http 与新版 transport.http 参数，避免运行器升级后静默回退默认次数。数据库验收作业依赖 backend 成功并完成缓存保存后才启动，减少多个空缓存同时向 Central 下载。
- 四个 Maven 作业使用相同的缓存输入：全部 POM、`.mvn/maven.config` 和 CI workflow。构建/缓存策略变化时产生新键，由完整 backend 首先填充，避免一直命中早期局部构建生成且无法覆盖的缺失依赖缓存。
- 三个集成验收作业另加入 `.mvn/integration-cache-key`，与普通 backend 缓存区分。G4 在 backend 后先执行真实 PostgreSQL 验收、保存包含 Failsafe 及其运行时 provider 的缓存；认证和 G5 随后复用该精确缓存并行执行。没有新增空壳测试或跳过业务验收。
- `python3 scripts/verify-maven-retry.py` 通过本机 HTTP 服务测试真实 Maven resolver：两次 429 后恢复，持续 429 有界失败。测试单独隔离 global/user settings，不修改用户配置、不访问 Central。

配置依据：[Maven Resolver 1.9.24](https://maven.apache.org/resolver-archives/resolver-1.9.24/configuration.html)。
新版名称依据：[Maven Resolver 当前配置](https://maven.apache.org/resolver/configuration.html)。
制品参数依据：[upload-artifact](https://github.com/actions/upload-artifact)、[download-artifact](https://github.com/actions/download-artifact)。Actions 均固定到核实过的 v4 提交。
这些措施减少重复下载并缓解瞬时限流，不能保证上游永不返回 429；耗尽重试后仍阻断 CI。

首次推送 f04077f 后，两轮 Compose 均验证成功；PR 轮 auth-integration 在业务测试前因 Central 持续 429 失败，push 轮同项成功。日志显示新版 Resolver 使用默认 3 次重试，促成本节版本兼容与缓存顺序修复；模拟测试也收紧为必须恰好 6 次请求后失败，避免默认次数误通过。最终 CI 以追加提交为准。
追加 ef9c123 的 GitHub Maven 3.10.2 已通过精确 6 请求测试。后续认证作业仍从旧局部缓存缺少 exec-maven-plugin 3.5.0；backend 日志确认命中主键后不再保存已补齐的依赖，因而增加构建配置作为缓存键输入。没有以重跑测试或跳过插件掩盖该问题。
9614b3e 的通用插件缺失已消除；push 轮在下载 Failsafe 3.5.4 时连续 6 次 429 后失败，PR 轮全部 15 项真实 HTTP 成功，两轮 PostgreSQL/Compose 成功。由于普通 backend 不加载 IT 插件，进一步区分并按真实 G4 验收先填充集成缓存。最终候选仍须等待两轮全部门禁。

## 验证

```text
mvn -B -ntp -Pg4-scope-it,auth-it verify
python3 scripts/verify-maven-retry.py
```

本机 Maven 使用完整既有缓存以离线执行业务验收，PostgreSQL 17 为独立临时实例，使用空测试库。
新增 JdbcIdempotentWritesIT 使用真实控制器、事务代理、业务服务和 JDBC，验证范围、重放、过期/已清理缓存、权限变化、缺失/非法/重复头、六线程同键竞争、不同键同编号竞争、提交故障回滚、P13 精确重放和 actor/path 隔离。
CrossServiceAuthIT 新增真实 G5 会话下 P02/P13 的入口、CSRF、原键重放、正文冲突和撤权验证。

最终结果、准确差异摘要和本机日志见工作区 `output/PR7-WRITE-IDEMPOTENCY/README.md`。
本机未提供 Docker Engine/CLI，Compose 容器运行及 CI 制品传递仍须推送后在 GitHub 验证，不能记作已通过。

## 剩余范围

G1 协作、未开放的管理变更入口及完整业务链仍未交付。新增结果保留与既有业务数据沿用同一保留策略；未来清理任务须覆盖幂等响应、长期意图和 HMAC 密钥，不能单独删结果导致再次执行。
负责人收到本批完整差异、文件摘要及测试结果后，在聊天明确回复“我授予你充分的权限”，授权 AI 继续提交并推送到原 PR 分支。此记录不冒充人工逐行验收或非作者评审；非作者评审和新 head 的 CI 全部通过后再决定合并。
