# MIG-06 架构检查

2026-12-16 至 17 日，基于 b02418c 的本地工作区，独立审查者 architecture_check。按本轮用户授权，由 AI 模拟人工阅读代码。没有代签，不能替代提交前验收和模块所有者评审。复核对象的内容摘要为 sha256:10cc01645e0468e2d88802da0029eef0154b968ca6c4146ee580edfbd84c3fb4，路径与哈希见 evidence/inputs.json。

| 约束 | 核对位置与结果 |
|---|---|
| SQL 与数据归属 | 检查 G1 生产目录的 28 个 Java 文件。ReservationStore、ReservationEvents、ReservationJobs、ReservationOperations、ReservationWrites、RoomCodes、OutboxDelivery、RecordQueries、ReviewController、StatisticsController 只直读写 G1 表。RecordQueries 使用枚举选表。纠错所需维修事实经 ResourceFactsPort 到 G4 的 ResourceDirectory，统计经公开目录及切片端口。 |
| 外键与导入 | db/m1/g1 第一份迁移 14 表、7 个 REFERENCES，仅指向本组 reservation、violation、g1_operation。第二份仅加本组字段和索引。G1 至 G4 的依赖限 g4.api，跨组编排经 integration/ReservationCoordinator。 |
| 资源写事务 | ReservationController 经 ReservationWrites.run 进入 ReservationCoordinator，外部事务受 NEVER 限制。创建在同一模板事务内锁用户、核对意图、锁房、写预约和激活 PERSONAL。普通动作定位后锁房与预约、重读再同步；ReservationService、PersonalLedger、ReservationStore 参与此事务。SourceClaimCoordinator、MaintenanceLink 调 G1 公开端口批量处理。 |
| 锁与网络 | RemoteSessionFilter 先内省。IdentityGateway 禁止事务中访问鉴权服务。ReviewController 与 OperationController 在持锁前获取授权，事务内 Permit.verify 只读房间与有效期。ReservationScheduler 领取、发送、结果落库分开，当前 OutboxDelivery 调用方无外层事务。 |
| 例外和复查 | ReservationEvents 的 REQUIRES_NEW 只用于拒绝审计。DueSettlement 在创建前或冲突回滚后处理原有预约，未拆分新预约写入。OperationController.retry 在事务外取读与恢复两份许可，事务内都要复验。任一过期则回滚，在事务外重新鉴权一次。 |

结论为 G1 生产边界符合本检查项。集成测试造数与跨表断言不在生产路径。其他组仍有可单独审视的入口，例如 G4 的 AdminRestrictionService 自行锁房释放 ADMIN，ResourceMasterCoordinator 新建教室，MaintenanceLink 位于 G4 应用包。本次未认证整个 reservation 服务只有一个写入口。部署、运行测试另见对应日志。

## 最终增量复审

原审查者在操作分页改动后发现，仅挂起只读事务仍会保留数据库表锁。该中间版本未通过。最终版 OperationController 在候选游标关闭、事务提交后才分批请求 G5。第二遍只读 REPEATABLE READ 快照归并两组，结果与 asOf 来自此快照，新增未判权目标会触发有界重试。恢复权限在快照结束后查询。OperationScanIT 在鉴权回调检查扫描连接的 pg_locks 和快照时间，覆盖 G1 实表。该测试的 G4 和 G5 为边界夹具，真实双组数据另由 HTTP 批次检查。

原审查者重算上一版 482 个输入文件并复核上述增量、G4 本组维修台账查询、前端共享组件及游标契约。G1 范围内未发现新的持锁网络请求或跨组直查。聚合入口的模块归属仍属合入时的评审事项。此记录只代表 AI 代码检查。

### 通知依赖复核

architecture_check 于 23:33:50 至 23:33:55 复算当时的 483 个输入。G6 的 ScopedScan 结束第一遍事务后再按目标鉴权。ScopeChecks 和 ServiceCalls 在事务外处理版本改变，第二遍只读快照仅本地归并。OverviewController 通过 HTTP 查其他服务。NotificationController 等待操作行锁时若授权过期，先回滚再重验。NotificationWorker 的 claim 和 completeRoute 仅读写 G6 表，资格检查和 SMTP 发送位于事务外。复查未发现新增的持锁网络调用、跨组直查、外键或拆分 G1 资源写入。该项 AI 模拟审查通过。

### 表单与签到规则复核

12 月 16 日 23:54:43 至 23:54:54，architecture_check 复查 ReservationController、ReservationService、ReviewController 及前端路由、会话和表单。签到码校验未改变资源协调与事务边界。申诉和纠错在锁外授权、计算摘要，维修事实仍经 G4 公开端口查询。页面复用统一会话和 HTTP 层。12 月 17 日 00:00:07 再次核对当时 483 项摘要与浏览器测试调整，未发现新增的跨组直查、跨库外键、持锁网络请求或拆分资源写入。上述结论仍限于 G1 和本轮依赖变更。

### 拒绝审计和维修参数

12 月 17 日 00:25:51 至 00:26:08 再次由 architecture_check 独立复核。与上次摘要相比变更 8 个生产文件及 4 个夹具。拒绝事件的房间来自服务端已读对象，无法确认的目标使用 SYSTEM。单独事务限拒绝审计。签到码校验在资源协调前，维修版本和原因在锁前检查，G4 继续复用房间锁和原事务。未发现新增跨组直查、内部实体引用、跨 schema 外键、持锁网络调用或拆分资源事务。以上仍为 AI 模拟审查。
