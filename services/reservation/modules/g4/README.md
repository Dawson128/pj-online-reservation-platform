# G4 资源查询与范围校验

`AvailabilityPort.search` 是 G4-L01 普通搜索入口。身份来自 G5 的当前 `CampusPrincipal`，接口签名保持不变。

## 授权口径

依据需求 §2.2/§2.3 和技术 §4.2：

- 只收集 `room:read` 的授权；SCHOOL 匹配所有房间，DEPARTMENT 仅匹配该院系专属房间，ROOM 精确匹配。
- 同动作的全部院系和房间授权取并集，SYSTEM 不产生房间业务授权。
- 普通搜索还须满足全校开放或当前账户院系相同。授权院系不能替代账户院系。
- SQL 在分页、计数之前完成上述两层过滤。房间和座位查询复用同一个范围谓词。
- 没有有效房间读授权返回拒绝；授权存在但与访问条件没有交集时返回空集合。

此口径仅用于普通搜索。后续管理动作按自己的动作与范围判断，不套用普通访问条件；明确 ROOM 授权的跨院系管理应保留。

## 真实 PostgreSQL 验收

准备一个全新、专用、空的本机 PostgreSQL 数据库，名称以 `pj_g4_scope_it_` 开头。设置：

```powershell
$env:G4_SCOPE_TEST_DB_URL = 'jdbc:postgresql://127.0.0.1:5432/pj_g4_scope_it_local'
$env:G4_SCOPE_TEST_DB_USERNAME = '<测试账户>'
# 从受控配置注入 G4_SCOPE_TEST_DB_PASSWORD，不把密码写进仓库或日志。
mvn -B -ntp -pl services/reservation -am -Pg4-scope-it verify
```

测试账户必须能创建 schema 和执行 G4 迁移。测试创建 `m1`，不会删除既有 schema；重复运行应使用另一个空库。禁止指向开发日常库或生产库。缺配置或库不符合要求时失败，不跳过。

`JdbcResourceScopeIT` 使用真实迁移、JDBC 仓储及 AvailabilityService，验证授权并集、普通访问、SYSTEM 拒绝、房座查询、总数、分页、显式房间筛选和停用房间。CI 的 `g4-scope-validation` 自动使用隔离 PostgreSQL 17.9，并纳入 `bootstrap-required`。

## 管理、追溯与 main 适配

PR #6/#8 已合入 main。本批以 `main@e6b75e7` 适配 PR #7：普通搜索保留院系访问条件；管理范围使用 `ordinaryAccess=false`，显式 ROOM 授权可跨院系，不把 SYSTEM 当成房间授权。

追溯接口用 G6 `ApiAccessRule.anyOf` 在单条规则中声明 `resource:trace` 或 `audit:read`。应用层继续逐对象判断相应动作的范围；多个候选动作在不同房间的授权取并集，不丢掉第二动作。

`JdbcResourceScopeIT` 除普通搜索外，还验证管理跨院系、授权并集、列表/计数/分页一致及普通搜索范围不能误传管理查询。`CrossServiceAuthIT` 通过真实 G5 登录、三个独立 jar、真实 PostgreSQL，验证只持 trace、只持 audit、两者都有、两者均无、CSRF、撤权以及 G4 的 P14/P15 实际对象范围。

真实冲突原文已在工作区 `output/PR7-CONFLICT-HANDOFF` 留存。负责人在聊天明确授权 AI 代处理冲突，记录为 AI 经授权执行，不记作负责人本人手工编辑；不代签独立人工评审。

尚未实现的 G1 个人预约协作、部分变更提交入口及严格幂等重放仍保留原缺口，不因编译和权限测试通过而视为完整业务交付。详见 `contracts/local/g4.md`。
