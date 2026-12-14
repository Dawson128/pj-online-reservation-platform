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

## 与堆叠 PR 的关系

本修复基于 PR #6，修复 PR 的目标应为 `g4/a4-persistence`。先把修复合入该分支、重新验证 #6，再考虑 #6 → main。

PR #7 已在相同类中增加管理动作、范围详情及任一动作入口。内部 `ResourceScope` 从单院系/单房间改为集合，#7 必须同时适配其 SQL、调用方和测试；不能只解决文本冲突或把普通搜索的访问限制套到管理动作。按项目规则，真实合并冲突由人工处理，随后重新验证。此修复不代表 #7 已适配或可合并。
