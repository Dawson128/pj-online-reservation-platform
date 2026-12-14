# PR #6 读范围修复验证

日期：2026-12-14，Asia/Shanghai。用户明确要求代 G4/G5 修复并提交 PR；不代签其人工评审。

基准：`g4/a4-persistence@3861760bb58463346ecc969a64c3e7dbf86cb643`。修复分支 `g6/fix-g4-read-scope`，隔离 worktree `pj-pr6-scope-fix`。提交前验收待负责人完成。

## 改动及依据

需求 §2.2/§2.3、技术 §4.2：将授权范围并集与普通访问条件分离。去掉 SYSTEM 全房间分支；保留所有院系、房间和混合授权，不再取排序首项；部门授权不自动包含全校开放房间。列表、计数、房座查询在 SQL 中使用同一权限谓词，之后分页。

保留 AvailabilityPort 对外签名。内部 ResourceScope 改用不可变集合与账户院系。没有新增或修改业务迁移、G5 身份定义、生产凭据或真实用户数据。

## 本地执行

- `mvn -B -ntp -Pg4-scope-it verify`：整个 Maven reactor 构建通过，78 项单元/安全链和 8 项真实 PostgreSQL 集成测试通过，无失败或跳过。本机实际命令附带离线模式及既有 Maven 缓存路径。
- PostgreSQL 17.9：每次创建独立临时集群及专用新库，执行真实 G4 四份迁移、真实生产 JDBC 查询及 AvailabilityService；验收结束后停止该集群。没有访问日常开发库或生产库。
- `npm ci --no-audit --no-fund`、`npm run check`、`npm test`、`npm run build`：通过；10 份迁移检查、前端 9 项测试及生产构建通过。
- CI YAML 解析及新作业纳入 required 汇总检查通过；既有查询校验工具已同步新 SQL 参数，Node 语法检查通过。

## 负向实验

1. 临时去掉 SQL 的普通访问条件：8 项真实 JDBC 测试中 5 项断言失败，涵盖跨院系、显式房间筛选及无院系访问；没有用初始化失败冒充有效实验。
2. 临时只绑定排序首个授权：3 项真实 JDBC 断言失败，涵盖多院系、多房间/混合授权和分页计数。

实验脚本始终恢复原始源码，恢复后完整 8 项真实数据库验收重新通过。没有把故意破坏的代码作为交付。

日志保存在工作区外层 tmp：`pr6-scope-baseline.log`、`pr6-web.log`、`pr6-mutation-*.log`、`pr6-scope-restored.log`。机器日志不含密码。

## 过程问题与边界

- Windows 沙箱账户不能初始化 PostgreSQL；使用原用户运行测试，并把已有 PostgreSQL 测试程序复制到临时 ASCII 路径，避免中文路径导致的 UTF-8 初始化失败。
- 首轮新 profile 使用继承的 Failsafe 3.5.6，本机离线缓存缺插件而失败；已显式固定为现有验收模块使用的 3.5.4，随后成功。
- 本机没有执行 Docker，新 GitHub CI 作业尚待验收提交后远程执行；原 G5 全量 PostgreSQL/浏览器及跨服务 auth-it 本轮未额外运行，既有 CI 作业完整保留。
- 查询工具只执行了语法检查；新增真实 JDBC 集成测试直接验证被改 SQL 和绑定，不以 PREPARE 代替行为。
- PR #7 尚未适配本修复。它修改同一范围类，并新增管理用途；需人工同步冲突和语义，详见 G4 README。

## 提交与回退

负责人验收当前完整差异后提交，修复 PR 目标为 PR #6 分支，不直接合入 main。G4/G5 仍需核对权限规则，G1 确认消费契约，G6 核对 CI。无业务数据变更，代码回退通过后续 revert PR；不得删除数据库卷充当回退。
