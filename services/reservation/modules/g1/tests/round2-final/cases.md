# 增量执行设计

每例具体场景与预期见编号映射.md。所有API写入带当前合成用户会话、X-CSRF-Token和新UUID Idempotency-Key，expectedVersion从该用户可见详情获取；重放场景按说明复用原键或使用新键。实际账号/口令只从隔离环境配置读取。每例建立独立合成对象，不复用用户演示数据。

## H

集成夹具：services/reservation/integration/src/test/java/cn/edu/campus/reservation/integration/ReservationFinalScenario.java。ReservationBasisIT 的 H01_historicalOpening 至 H12_snapshot逐项运行，H13_inputBoundaries另按下列输入矩阵运行，真实PostgreSQL迁移、生产HTTP控制器与G4资源协调器；外部身份边界夹具不能冒充全平台鉴权E2E。按编号场景用hours/claim/release/commit/book/signed/due/at建立房间、座位、开放版本、来源和业务时钟，完整步骤在对应同编号测试方法。通过 GET /api/m1/statistics/basis?roomId={R1}&date={D}&page=1&pageSize=100 获取依据，逐页读取全部 slices；同时 GET /api/m1/statistics?roomId={R1}&startDate={D}&endDate={D}核对汇总。核对openingIntervals、measuredFrom/measuredTo、asOf、分子、分母与occupancyRate，分母0必须null。建立/解除事件另由具有resource:trace/audit:read账号查询，普通统计账号不能读到扩权数据。

页面：390和1280分别以仅授权R1的统计账号进入/admin/statistics，选择D和R1，点击统计行的依据入口；逐页核对全部切片及汇总。H01切换前后日期核对开放规则；H04/H07另以追溯授权账号查看既有Trace记录；H09用R2直达依据、查询R2返回403，普通学生403、未登录401、不可见预约详情404。网络请求响应和可见字段截图均保留，页面断言不能由API替代。

H12当前合成数据：两个开放座位，第一座09:00–11:00已签到，另一用户在第二座10:00–11:00预约；服务端快照09:30。断言分子30、分母60、占用率50%，总预约2、未来预约1，所有measuredTo不超过09:30。未来PERSONAL尚无已发生作用切片，因此不要求其出现在basis切片中；数量及有权限的预约明细保留未来记录。浏览器basis_final.py通过隔离SQL构造合成历史，这只证明真实服务/页面的读取、计算和展示；真实业务写入路径由独立ReservationBasisIT覆盖，两层不能互相替代。

H13使用授权R1、固定日期D、至少两个作用切片的真实PG数据，完整有效查询为GET /api/m1/statistics/basis?roomId={R1}&date={D}&page=1&pageSize=20。每次只变一项，HTTP与PG integration两层均核验以下17个断言：

1. 省略roomId：400 VALIDATION_ERROR。
2. 省略date：400 VALIDATION_ERROR。
3. roomId非UUID：400 VALIDATION_ERROR。
4. date格式非法：400 VALIDATION_ERROR。
5. date=2026-02-30等不存在日历日期：400 VALIDATION_ERROR。
6. page=0：400 VALIDATION_ERROR。
7. pageSize=0：400 VALIDATION_ERROR。
8. pageSize=101：400 VALIDATION_ERROR。
9. roomId、date、page、pageSize各自重复提交：每项400 VALIDATION_ERROR。
10. 添加未知查询参数：400 VALIDATION_ERROR。
11. pageSize=1的第一、第二页：200，各一条、切片无重复、total与summary一致。
12. pageSize=100：200，items至多100，total正确，summary不按页截断。
13. page=1000000：200，小样本下items=[]，total与summary保留。
14. page=1000001：400 VALIDATION_ERROR。
15. 有效UUID但房间不存在：404 NOT_FOUND。
16. 查询日期在房间登记之前：404 NOT_FOUND。
17. 其他合法但超出最后一页的page：200，items=[]，total与summary和首页一致。

H13采用ReservationBasisIT#H13_inputBoundaries；同一方法需真实执行所有子场景，标签或JUnit发现本身不构成通过。

## C

ReservationFinalRegressionIT 的 C01_userCancellation、C02_noShow、C03_systemCancellation、C04_mixed、C05_completed、C06_corrected、C07_checkedCancellation、C08_future、C09_pages提供逐例真实HTTP与PG夹具。POST /api/m1/reservations {seatId,start,end}建立预约；POST /api/m1/reservations/{id}/cancel {expectedVersion,reason}取消；签到使用/check-in {expectedVersion,roomCode}；合成时钟到截止/结束后执行同一DUE命令。维护通过G4协调器建立来源，不能直接改预约状态。冲正 POST /api/m1/admin/violations/{id}/correct {expectedVersion,reason,evidence:[{kind:"RESERVATION",id}]}。查询同H统计接口及 GET /api/m1/reservations?view=MANAGED&date={D}&roomId={R1}&pageSize=1&page={n}全部分页；逐条状态计数复算，原历史、签到、取消原因时间、有效/冲正违约与来源建立解除保持可查。

## W

隔离真实浏览器页面/study/reservations/{id}/checkin；本人09:00开始预约，授权显示端取得当日编码，仅在输入动作使用，日志不得写完整码。受控服务端业务时钟依次设置08:44:59.999、08:45、09:14:59.999、09:15、09:15:00.001；独立预约分别测试避免成功状态相互污染。W01提前进入并尝试提交；W02预填后等待开窗保留输入；W03不主动刷新等待自动刷新；W04后台再激活；W05本地时钟快/慢5分钟：开窗后获取服务端新allowedActions，合法最后5分钟仍能签到，开始前最后5分钟仍能取消；服务端已截止时保留旧页提交仍被拒绝；W06延迟旧GET响应让新GET先到；W07阻断刷新请求再恢复并点击重试；W08在G5撤销checkin后发起新请求；W09在另一入口系统取消；W10截止前等于后分别提交。每个场景在390和1280独立验证按钮、状态、网络响应和无重复业务副作用；保存逐例断言、请求顺序与前后快照。

UI29原义务保持不改：持有旧授权时仅跳跃本地时钟到截止，应禁用按钮；恢复有效本地窗口后按原流程验证。W05补充新响应授权的使用：收到服务器新的allowedActions后，即使本地时钟偏快/慢也允许合法操作；旧授权到期的本地禁用仍存在。两者分别采证，不把W05成功自动解释为UI29通过。

## R

ReservationFinalRegressionIT 的 R01_completedRepeat、R02_cancelledRepeat(USER/NO_SHOW/SYSTEM三行)、R03_completedCancel、R04_otherUser。先真实创建并签到；推进到end、执行DUE，GET详情获取当前version，再以新键POST /api/m1/reservations/{id}/check-in {expectedVersion,roomCode}。R01期待200并比较首次签到、COMPLETED、来源释放、reservation_history/outbox/violation计数均未新增。R02三种取消状态分别新键签到409；R03完成后cancel409；R04他人对CHECKED_IN及COMPLETED签到404，所有拒绝比较业务副作用前后快照。

### P07-22 完成后重复签到

独立执行 `fixtures/p07_completed.py`。使用一次性 g1verify 栈、PG17、demo 与 due 合成数据，将 `../round2/fixtures` 加入 PYTHONPATH。由后台按受控业务时间结算，禁止在演示环境使用。

1. 为新建本人账号预约 11:00–12:00 的 TEST-1 座位。在 11:00 以当前版本和教室码签到，确认 CHECKED_IN，记录首次时间。
2. 将时钟移至 12:00，等后台完成。GET 本人预约并读取 COMPLETED 的当前版本。用不同的新键向 `POST /api/m1/reservations/{id}/check-in` 提交该 expectedVersion 和 roomCode。预期 200，Idempotency-Replayed 为 false，响应等于提交前后详情，首次时间、版本与终态均不变。
3. 同键同体重放应返回 200 且重放标记为 true。他人新键签到应返回 404 NOT_FOUND，本人取消已完成记录应返回 409 STATE_CONFLICT。
4. 每次写请求前后对照 snapshot.sql 的预约、历史、占用、释放记录、违约和成功事件摘要。留存脱敏请求路径、状态、traceId 和摘要，销毁本例专用栈和卷。取消后重签的三个反例另由 R02 验证。

## 清理与证据

各集成测试的生命周期清理独立PG数据并恢复时钟；浏览器测试结束关闭本例context，恢复路由延迟/故障和时钟，移除本例合成数据。不得修改原测试账号和演示数据。归档JUnit每个testcase名称/类/耗时/failure/error/skipped；若去掉环境字段，记录原XML到脱敏XML的哈希映射。仅测试代码存在或结构校验通过不构成执行证据。

## 实际配置边界

Java命令使用本轮隔离数据库与`mvn -B -ntp -Pg4-scope-it verify`；真实PG及服务参数以该批meta记录为准。浏览器命令分别为`python3 -Bu services/reservation/modules/g1/tests/round2-final/fixtures/basis_final.py`和`window_final.py`，沿用旧ui_full_run.py的环境和PYTHONPATH。所需COMPOSE_FILE、COMPOSE_PROJECT_NAME、G1_E2E_ORIGIN、G1_TEST_M1_PORT、G1_CHROME由执行者配置；origin仅允许本地HTTPS且端口为M1测试端口减8。W脚本内部生成G1_WINDOW_START并禁止遗留G1_UI_AT。受控时钟结束恢复为真实流动时钟并核差小于2秒。G5_BOOTSTRAP_PASSWORD等只引用环境变量，任何证据不写凭据值。H/C/W/R没有新增邮件SLA，旧邮件观察窗口不因本轮null配置而变成不适用。

### R02 的附加反例

`ReservationRecheckAfterRepairIT.R02_signedThenCancelledByRepairRejectsNewCheckIn` 使用真实 PostgreSQL、预约接口和资源协调器。先签到，开始 10 分钟后确认整室维修。确认 CANCELLED_SYSTEM 仍有原签到时间，此时用本人新键和当前版本重签应返回 409 STATE_CONFLICT，详情和业务副作用计数不变。该测试随 reservation 的 g4-scope-it 套件运行，不增加覆盖分母，不代表 G3 工单已接通。
