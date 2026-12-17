# T1 增量设计核对记录

2026-12-17，T1 agent 阅读需求v2的取消、签到、历史、违约冲正、统计和资源追溯规则，以及技术v2的身份范围、幂等、签到竞态和页面约束。新增H/C/W/R义务先冻结后生成用例，不从运行成功集合反推分母。

初版记录（本次 P07-22 修订前）：原489条义务逐JSON对象与round2比较完全相等，必需层级未减；原518case的预期保留，清除全部execution和passed。P07-22原409与确认200分歧不覆盖，单列blocked；新增R01不解除旧冲突。新36义务62case均有具体场景、预期、前置、接口或页面步骤及清理。14维仅在新增组中说明增量范围；旧维度判断完整保留。

负责人确认主线后，当前清单仅修订 O-P07-22 及 TC-P07-22-api，原接口层、映射和总数保留。新键重签与同键重放分别核验，并保留 R01–R04 的独立集成证据。

已按原义务阅读ReservationBasisIT、ReservationFinalRegressionIT及ReservationStatisticsIT的对应断言。H按真实PG/HTTP/资源协调器层，页面另有e2e；C/R同时检查HTTP与PG副作用；R02要求三个参数行完整；H09统计权限403与预约详情404分开；H04/H07追溯权限独立。对应源哈希见reviewed-test-sources.json，方法映射见new-methods.json。运行时源变化必须重审哈希，禁止仅凭同名方法。

本记录为设计阶段记录。独立语义复核结论见 semantic-review.md，最终执行结果见 coverage.json。

### H13清单增量

在T2开始H13实现前，先增加O-F-H13与TC-F-H13-api/integration，实际运行build.py及freeze，已通知T2。独立输入依据为技术v2 §4.1和contracts/local/g1.md G1-P18；17项断言含合法/非法页上界及404分支。FINAL-H的invalid和boundaries维度新增明确关联，不再误记invalid不适用。总分母525义务580case，旧489义务及层级保持不变；未apply任何结果。

W05与旧UI29分别说明旧授权到期禁用及接收新服务端授权后的偏差容忍。H12明确两座、两个预约、截至09:30的30/60及未来个人来源尚无切片；浏览器合成历史只覆盖读取展示，真实写入仍由Java集成验证。未将已运行说明写入coverage通过状态。
