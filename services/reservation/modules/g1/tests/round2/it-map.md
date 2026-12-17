# 本地集成证据的认领范围

下表列出原有 18 项绑定。新一轮的 100 项方法绑定单列在 [扩展映射](it-full.json)，含带参数的并发先后顺序和 P15-26 统计回归。具体 JUnit 行见 [方法索引](evidence/junit.json)。一个方法可以支撑多个独立断言，一个参数化场景也可能需要多行全部通过。义务数不能当作实际执行次数。

## 导入与复查

在仓库根目录按 cases.md 的步骤运行，先执行 auth-it，再执行 g4-scope-it。保留后者的原日志、同名 .meta.json 和 services/reservation/target 下的 Surefire、Failsafe XML。导入前不要用其他命令覆盖这批 XML。refresh.py 检查 XML 修改时间落在批次起始到日志最后修改后一秒的区间内、类名及用例总数一致、结果无失败错误跳过或重跑。只在源码与数据库夹具摘要匹配、方法及参数行完整、进程退出码为 0、前后与当前工作树同版时绑定。

导入后用 `python3 services/reservation/modules/g1/tests/round2/refresh.py --check` 复查。归档保留 XML 的 SHA-256 和 testcase 属性索引，不复制含环境变量的 XML 原文。离线复核按索引、类级日志、方法名、源码和摘要交叉检查，不能用本地另一批 XML 替换历史索引。程序不启动服务、不执行测试。

## G1 事务与 PostgreSQL

表中编号省略 TC- 前缀及 -integration 后缀。方括号是 Failsafe XML 的参数行号。时间由独立 schema 的 fixture_time 控制。维护先后由夹具预设事务顺序，未经过 G4 协调器。统计测试执行真实控制器、只读事务和 G1 查询，G4 目录及切片为边界夹具。P15-06 的集成断言覆盖 30 秒占用换算为 0.5 分钟，单测中另有分母 60 的独立样本。P15-09 预设纠错状态，仅用于分类计数。E03 仅映射取消事件的发件箱记录，SMTP 送达需另验。

| 类 | XML testcase | 用例 |
|---|---|---|
| ReservationCheckinIT | `cooldownEndsFiveMinutesAfterFifthFailure` | P07-09 |
| ReservationCheckinIT | `oldDueSnapshotDoesNotOverrideCheckInAndRetrySettlesAtEnd` | DUE-05 |
| ReservationCheckinIT | `delayedCompetingScannersReleaseOnceAtDeadline` | E03-03 |
| ReservationMaintenanceIT | `lastMillisecondCancellationSurvivesMaintenanceAndScan` | DUE-06, E03-01 |
| ReservationMaintenanceIT | `firstMaintenanceSourceSurvivesAnotherRestrictionAndUserAttempt` | DUE-07, E03-02 |
| ReservationStatisticsIT | `checkedSeatAndEmptySeatOnSeparateHistoryPages` | P15-01 |
| ReservationStatisticsIT | `maintenancePreservesUsedMinutes(String, int, String)[1]` | P15-02 |
| ReservationStatisticsIT | `closedDayStillHasRow` | P15-03 |
| ReservationStatisticsIT | `currentDisabledRoomStillHasHistoricalOpening` | P15-04 |
| ReservationStatisticsIT | `overlappingRestrictionsAcrossPagesCountOnlyOnce` | P15-05 |
| ReservationStatisticsIT | `maintenancePreservesUsedMinutes(String, int, String)[2]` | P15-06 |
| ReservationStatisticsIT | `futureDayHasOnlyCounts` | P15-07 |
| ReservationStatisticsIT | `currentDayTruncatedAtSnapshotTime` | P15-08 |
| ReservationStatisticsIT | `correctedAndActiveViolationsRemainSeparate` | P15-09 |
| ReservationStatisticsIT | `failedSecondSlicePageCannotReturnPartialUsage` | P15-11 |
| ReservationStatisticsIT | `failedSecondDirectoryPageCannotReturnPartialCount` | P15-12 |

## 扩展映射与组合条件

查 [扩展映射](it-full.json) 时按义务编号定位类和方法，方括号表示必须核对的具体参数行。涉及真实协调器的场景单列，不能用上表中的预置状态替换。授权范围变化、列表翻页、故障回滚、维修限制叠加和统计分母等场景分别按各自断言判断。

[脚本映射](suite-map.json) 含 21 组 228 条关联。E03-04 需要 window 的爽约记录和 supplement 的用户与系统记录。I01-05、I01-06 要求 eligibility 的 EARLY 与 supplement 的 LATE 两种边界。单批通过不足以判定组合成立。实际计数以 [逐例结果](coverage.json) 为准。

本地 P03-06 使用合成待批数据验证真实预约。P13-21、P13-23、P14-20、P14-22 只有维修来源和权限对照。收齐真实证据须从 G2 申请进入待批，另从 G3 创建关联目标房间的有效工单 W，以 WORK_ORDER 类型和 W 的真实编号提交证据，分别用有和没有 workorder:read 的账号走申诉裁定及直接纠错，比较响应、纠错状态、日志与可见字段。仅有 G4 限制或随机工单号不能补齐这五项。

OperationScanIT 另用于检查列表与指标，205 个 G1 操作、2 个 G4 边界记录，按 100、100、5 个不同房间分批。用另一连接验证 G5 回调时扫描连接没有继续持有 G1 表的 ACCESS SHARE 锁。归并结果应采用鉴权后的第二遍快照时间。该类留在方法索引内，不单独增加通过计数。

### MAIL-15 通知恢复

分别在两个独立空库运行 NotificationPostgresIT 的 G6_POSTGRES_concurrentReceiptBudgetCrashRecoveryAndManualRetry 和 [即时观测脚本](mail_deadline.py)。[原测试](evidence/g6.txt)覆盖三次尝试后没有恢复信号、后续成功信号、预算耗尽。[同版探针](evidence/deadline.txt)只在临时副本增加恢复前观测，核查 2 个 eventId、3 次尝试、900 秒定时、BLOCKED 原因和清单可见性。保留原有无信号分支。在服务恢复前和模拟恢复 360 秒后各取一次样。该项不验证真实提醒的发送资格，资格见 I01。
