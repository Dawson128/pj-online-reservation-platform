# G1 第二轮非单测执行手册

逐例的具体动作、断言、清理与证据要求保存在 [coverage.json](coverage.json)。以 case ID 检索，按映射回查 [inventory.json](inventory.json) 的文档行号和所属需求。v2 没有独立编号 AC，保留旧锚点与无编号小节的本地 ID。技术 §11.1 是场景补充。仅对 G1 与直接依赖作本轮选择，保留第一轮 A 的独立 55 条规则，重新跑既有测试，不继承通过结论。没有从旧测试反推新分母。

## 运行前置

1. 在专属环境登记候选代码与测试摘要、启动配置、PG17 快照、服务健康及依赖版本。以仓库 README 的真实数据库配置启动三个服务和同源网关，分别设置测试端的 BASE、M1、M2、M3，服务默认端口 8081、8082、8083。shell 模式不能验收。若环境、密钥、隔离时钟或受控邮箱未备妥，相关执行保留未运行并登记具体原因。
2. 用技术 §5.9 L509–540 的 B 系列时间线建立合成夹具。可从 G5 管理入口建学生 U、V，教室管理 D，运营管理 M，授权 D 对 R 有 room:display/manage，M 有对应范围的 statistics:read、violation:read/review/correct。运行案例另授 operation:read/recover。仅某动作场景从空角色单独授予。经 G4 创建 R（全校，东区，08–22 开放）、R2（本院）、R3（外院），A 固定、B 无插座。测试三类时扩容增加导轨座，编号含 12 的场景用 A12、B12、C12。统计例按案例单独设置座位数和开放片段。记录实际 UUID，不把宏作字面量。
3. 时间按 Asia/Shanghai。t0、t1、t2 为 2026-10-24 的 08、09、10 整点，发送 RFC3339 带偏移，查询串中的加号编码为 %2B。创建用 t0 空房。R50 是 P03 成功 ID，初始 RESERVED、version="1"。P06 默认 08:05，P07 默认 08:50，示例码 ABCDEFGH 替换为 P08 取得的当日码。V51 取未签到预约 09:15 经 DUE 生成的 ACTIVE 违约。F52 取 09:20 P10 返回的 PENDING 申诉，处理在 09:30。C80 是有权查且直接关联该预约的历史维护来源。纠错专用快照按技术 §6.1 的历史误记场景创建。O 为原操作 ID，默认 RETRY_WAIT。I01 的 E 为 09:10 已登记的晚提醒事件，L09 的 E 换成对应 outbox 记录 ID。每例独立创建或恢复基准，特殊场景覆盖以上默认值。
4. 前置中的角色后接 HTTP 方法、路径与 JSON 模板。按场景替换字段、身份和时间。公网走 BASE，登录后携带本人会话、POST 加 X-CSRF-Token、Content-Type application/json 和新 UUID Idempotency-Key。版本从最新响应读为十进制字符串。重放沿用原键和正文。内部 I01 走 M1，使用 G6 服务凭据，真实网关不暴露内部路径。凭据只引用秘密变量。
5. 通过 G4 协调器的真实本地调用进入 L01–03、L06–08，集成夹具按技术 §5.8 创建上下文。维护按 G4 预览并确认，维修按核验后的 REPAIR 来源。操作、发件箱样本由隔离夹具经各 owner 写入，禁止业务入口直接改库。并发默认两个独立连接，第二连接就绪后释放双线程屏障，指定先后的案例先锁第一连接，确认第二等待后再提交第一连接。按预约 ID 和来源 ID 核对两方历史与版本，不用接口返回代替 PG 提交事实。
6. 断网仅在指定服务路径阻断，保留其他依赖。丢响应在对端提交、客户端保存前切断，恢复后沿原键或 eventId 重试。回滚在所列故障点抛异常，使用独立连接读提交结果。涉及时间的测试须控制数据库时钟并留取 clock_timestamp() 记录。切换权限通过 G5 配置入口，在下一次请求重新内省。

### 本机验收夹具

仅在已完成三域迁移、首次引导且可销毁的专用 PostgreSQL 实例使用。数据库连接通过隔离环境的 PGHOST、PGPORT、PGDATABASE、PGUSER 和凭据提供，执行前核对目标库。使用独立夹具账户，从仓库根执行以下命令。业务服务不执行这些 SQL。

```sh
psql -X -v g1_demo=1 -f infra/test/g1/demo.sql -f infra/test/g1/due.sql
```

demo.sql 建立五个合成账户和两间全天开放房间，due.sql 必须紧随其后，在任何预约写入前执行。等待后台结算，确认 g1student 有两条、g1other 有三条未申诉违约。通过本人 P09 读取 g1student 的两个违约 ID，按逗号分隔设置 G1_VIOLATION_IDS。用 G1_TEST_M1_PORT 和 G1_TEST_M2_PORT 指向相应本机 HTTP 服务。浏览器走同源 HTTPS，G1_E2E_ORIGIN 设为本批网关的 https://127.0.0.1 加实际端口，与 Playwright baseURL 一致。各进程继承本机隔离账户凭据 G5_BOOTSTRAP_PASSWORD，设置 G1_REAL_E2E=1，命令和日志均不记录口令。

在同一终端设置 G1_VERIFY_EFFECTS=1、COMPOSE_PROJECT_NAME（g1demo 或 g1verify 加数字）及隔离实例的 COMPOSE_FILE。仅在无其他写入的专用库运行。infra/test/g1/snapshot.sql 用独立只读连接计算提交事实摘要，覆盖预约、意图、错码、占用、双方历史、违约、申诉、纠错及成功事件正文。异步投递列与失败审计不参与比较。没有快照标记的日志不能计入重放或 CSRF 通过。P01-05 核对每项起止时间，P15-19 以运行日加三天代替示例日期，核首尾共 31 天。

基础批次运行 fixtures/flow.py、fixtures/reviews.py 和 g1-real.spec.ts。可在北京时间每小时第 45 至 58 分钟使用 fixtures/checkin.cjs 单独核对真实签到，独立日志按该次执行版本判读。基础场景结束后才扩充至 103 间房并执行分页和负载样本。

```sh
psql -X -v g1_demo=1 -f infra/test/g1/scale.sql
G1_REAL_E2E=1 python3 -B services/reservation/modules/g1/tests/round2/fixtures/scale.py
```

三个脚本 flow.py、reviews.py、scale.py 均从仓库根用 python3 -B 运行。按下文元数据规则采集 flow.log、reviews.log、scale.log 及对应 .meta.json。测试后销毁专用数据或恢复专用快照，禁止在共享库运行。

## 结果采集

每步按断言核对状态码、业务码及可见字段。成功读取响应 data 与 traceId，失败检查 details，未授权不得泄露对象。写入前后通过 P04、P05、P09、P12、G4 来源查询、owner 只读 PG 快照和 G6 审计追踪同一对象。对拒绝写入检查无新增业务记录、来源、成功事件，允许独立安全失败审计。保存经脱敏的请求、响应、PG 事务记录和 trace；不得存登录凭据、完整签到码或私人描述。

事件按技术 §8.1 各行逐字段核对 envelope、payload 和收件人。按事件 ID 关联 G6 受理、SMTP 与受控收件箱，单有受理记录不能证明送达。正常时点每秒轮询至 60 秒，恢复从依赖恢复起每秒轮询至 300 秒。无事件断言在对应时点任务及队列完成两轮后观察满 60 秒，按预约 ID、类型、投递人及时间范围核查，积压未排空不能判通过。提前提醒是否精确在 start 失效，v2 未明确，A 阶段采用暂定值，留待确认，不硬编码成通过条件。

每例结束恢复时钟、权限和网络，关闭本例连接，隔离环境恢复快照并核对房座与基线对象。阻断、超时、清理失败分别记入批次结果，不复用污染后的数据。仅使用本地隔离环境，不对共享库执行故障或恢复操作。

## 纳入与缺口

本轮全选 B–H 新增行为及对接路径，未选其他模块独立业务、平台远程发布和无关 CI 改造。以 G1-实现计划的 B–H 表查路径和依赖，按 coverage 的 mappings 查 case 与义务。v2 未承诺旧技能示例的查询 p95，不把该值加入判定。

## 证据与核验

[测试输入](test-input.yaml) 保留起点提交。39 条需求、546 项维度判断下，原 474 项义务保留，独立复核新增 L03-19、L03-20、P03-44、P03-45、L05-07 至 09、P15-26 和 P02-22。后续全量审计再补 P15-27 和 MAIL-15。另拆出 UI-29 至 32 的截止和身份恢复场景。现有 489 项义务，另有 29 条配套单测，共 518 条分层用例。方法映射数与 JUnit 执行数分别统计。

A3-04 核对技术文档 L99、138、276、284、286、402–410、811、939 后新增 P08-09、P13-25、P14-24 三项仅有其他房间权限的直接请求，P13-26 和 P14-25 两项 20 项有效证据上界，MAIL-09 至 MAIL-12 四项路由积压、权限收缩、retryLimit 快照和零重试。OPS-01 对应恢复重放，OPS-02 对应运行版本，OPS-03 至 06 对应备份及保留。已同步修订维度引用，原判定目标和层级均保留。

T1 的 53 项见 [设计复核](design-review.md)。后续 A3 补充 L03-16 至 18、P14-27、UI-28，分别覆盖空间注销、座位注销、缩短开放与已有预约冲突、P13 CORRECT 与 P14 同时处置、管理页面直接纠错。逐步断言及证据要求见 coverage.json。P13 选 CORRECT 的目的是让两个请求竞争同一次冲正。KEEP 后的独立纠错不适用这一判定。

最新逐项方法、联合断言和依赖条件见 [集成映射](it-map.md)。缺失完整同版证据的九项仍保留在分母，逐项条件见 [本轮报告](报告.md)。
G1-UI-05 同时支撑两项不同判断。UI-04 在已选座的确认页注入规则接口 503，确认禁止新提交、原输入保留、恢复前后提交次数为零。UI-17 对比查询空集与断网的提示，恢复后修改条件重新查询。两项均要求 390px 和 1280px 成功记录。

- [工作树快照](evidence/inputs.json) 记录候选源码、测试、迁移和主要构建输入的路径及摘要，含未提交文件、fixtures 下的 Python 与 CJS 脚本及 infra/test/g1 下的 SQL。revision 是对 `files` 按键排序后用 Python 默认 JSON 编码计算的 SHA-256。该摘要不涵盖运行时密钥、数据库内容及未登记的部署配置。
- [真实 HTTP](evidence/flow.txt) 和 [申诉及纠错](evidence/reviews.txt) 使用本机三个服务，执行脚本分别为 fixtures/flow.py、fixtures/reviews.py。脚本先输出自身摘要，再逐一记录成功断言的编号。随机工单 ID 验证失败拒绝，未替代已有工单越权对照。最终版在双宽度受控时间窗口签到，见 [UI-10](evidence/ui_full_run.txt)。[checkin-live.txt](evidence/checkin-live.txt) 为同一候选于 12 月 17 日 00:45 在新栈另测的真实时钟记录。额外测试结果不自动填充严格门禁。
- [批次索引](evidence/runs.json) 记录原日志与脱敏副本摘要。严格执行结果仅取同名 `.log.meta.json` 中的实际退出码、带时区起始时间、命令及前后内容摘要。执行前后版本和当前版本必须相同，原日志必须匹配摘要。reference_command 属于复现参考。路径中机器特有的 Maven 安装位置用 TOOLCHAIN 代替。无元数据的历史输出仅作旁证。
- [JUnit 方法](evidence/junit.json) 只从 Surefire 与 Failsafe 取测试名、类名及耗时等属性，排除环境属性及系统输出。用 `target.symbol` 在测试文件中定位，结合 [Maven 日志](evidence/maven.txt) 的类级结果和 XML 摘要核对。预约并发集成测试要求 G4_SCOPE_TEST_DB_URL、G4_SCOPE_TEST_DB_USERNAME、G4_SCOPE_TEST_DB_PASSWORD 指向本机隔离库。每例创建新 schema，使用两线程屏障并在结束后删除该 schema。
- [G5 鉴权](evidence/auth.txt) 中的 CrossServiceAuthIT、[前端构建](evidence/web.txt) 及 [浏览器](evidence/ui.txt) 保留为独立批次。Playwright 使用本机 HTTPS（端口由本次运行配置指定）、测试学生、教室管理、审核账户、指定违约和两间全天开放的测试房间。设置 G1_REAL_E2E、G5_BOOTSTRAP_PASSWORD 和 G1_VIOLATION_IDS（两个互异且未申诉的合成违约 ID，按逗号分隔），单 worker 在 390 和 1280 宽度运行 g1-real.spec.ts。脚本清理所建预约，每个宽度单独发起申诉、审核并回读结果，执行结束由隔离环境负责人恢复快照。UI 用例编号与义务编号不一一对应。
- 历史对照另存，未计入本批。上一轮[原版](evidence/before-mutation.txt) ReservationRulesTest 的 25 例通过。[变异](evidence/mutant.txt) 在隔离副本把 StatisticsController.measure 的 `active[2]==0` 改为 `active[2]>=0`，P15_02、P15_05、P15_overlap 三例失败。[恢复](evidence/restored.txt) 后同一类 25 例通过。这组对照只验证占用分钟和限制区间的单测敏感性。
- 历史旁证 [G6 修复前](evidence/g6-before.txt) 记录 SMTP 恢复后未及时重投，预期 1 实收 0。[修复后](evidence/g6.txt) 记录 NotificationPostgresIT 成功。该测试包含合成事件及投递替身，本轮 MAIL-08 须另查 [真实邮件重试批次](evidence/mail_full_retry.txt)。

### 刷新与复核

在仓库根目录执行。RUN 指向本批次日志目录。MAIL-15 必须同时提供 g6final.log 和 deadline.log；可用 --g6 指定主测试日志。--g6-before 仅用于另存历史失败。每次运行前后均从仓库根以 Python 导入本目录 refresh.revision() 记录源码摘要，记录 started 时刻、实际命令、进程退出码、原日志 SHA-256。元数据字段依次为 revision、after、executed_at、command、exit_code、sha256。先执行 auth-it，最后执行 g4-scope-it，确保 target 中的 XML 属于待导入批次。日志文件名变化时逐项传参。脚本不会执行 Maven、启动服务或修改数据库。

```sh
D=services/reservation/modules/g1/tests/round2
python3 "$D/refresh.py" "$RUN" --maven backend.log --auth authfinal.log \
  --web web3.log --ui ui/browser.log
python3 "$D/refresh.py" --check
```

[四级门禁](evidence/gates.json) 分别记录原校验器退出码。0 表示所选门禁通过，1 表示结构有效但未达到门禁，2 表示数据错误。[严格报告](coverage-summary.json) 逐项列出未完成层级和 case。导入与 `--check` 均按 passed 门禁返回退出码。返回 1 时结果已生成，完整验收仍未通过。语义设计复核已完成，执行门禁单独判断。

### 隔离批次与执行顺序

每行重新准备独立 PG、三个服务、Mailpit 和 Web，载入 infra/test/g1/demo.sql 和 due.sql。所有连接限定本地，登录凭据由环境注入。设置 G1_REAL_E2E=1，故障实验另设 G1_OPS_DISPOSABLE 为专属 Compose 项目名。按各夹具文件头配置端口和环境，使用 [命令索引](evidence/runs.json) 中的实际命令。切勿对共享库、演示栈或生产执行时间调整、暂停或清理。

1. 用 `python3 -Bu "$D/retry_probe.py"` 单独运行 mail_full_retry，记录为 mail_full_retry.log。另起一套运行 mail_full_ops faults。
2. review_races、pending、eligibility 依次运行。reminder_window 和 supplement 分别用独立环境。
3. api_matrix_ 下的 socket、sessions、booking、reviews、stale 顺序执行，载入 scale.sql 后执行 scope。operations 单独使用 `python3 -Bu "$D/operations_probe.py"`，记录为 api_matrix_operations.log。另一环境运行 audit、clock、mail。
4. flow、reviews、浏览器原套件依次运行，加载 scale.sql 后运行 scale。ui_full_run 使用两套独立 HTTPS 环境。真实时钟 checkin.cjs 独占一套，整点前 15 至 2 分钟内启动。
5. ops_full_probe、ops_full、reference 共用独立环境。另在一次性库运行保留期检查。迁移与变异分别使用隔离数据库及源码副本。

### 审计增补复测

在全新 demo 与 due 隔离栈配置 fixtures 目录为 PYTHONPATH，执行 python3 -B "$D/opening_probe.py"。该脚本读取统计与目录，缺少历史开放字段时记录 GAP。按 P15-27 步骤的完整回查仍受阻。不得据此将端到端场景置为通过。

MAIL-15 在两个独立的 G6 空库各跑一次。先按 G6 批次执行 NotificationPostgresIT，再换空库运行 python3 -B "$D/mail_deadline.py"。后者在临时副本为同一测试增加故障解除前的逐事件观测，打印插桩前后、探针与生产任务的 SHA-256。两个批次均须命中精确标记和同版摘要。MAIL-09 和 MAIL-10 的受控时钟仅在专属 m3 测试 schema 中临时定义，覆盖事务快照时间，退出恢复。MAIL-08 仍要求真实收件箱和已送达重排检查。

OPS-01 的运行监视和故障模拟会并发输出。若一行完整的 no notification or mail 在 OPS 参数之间插入，refresh.py 仅在内存中识别并分离该行。原日志保留。按两条独立事件编号分别核对第 0 至 300 秒的完整序列，不能用一个事件的重复样本补另一个的缺失。

## 最后一次独立复核新增场景

UI-29 由 ui_full_run.py 在两种宽度下检查本地签到截止。另在独立环境执行 `python3 -Bu "$D/cutoff_probe.py"`，输出 cutoff.log。临时副本依次检查等于截止、提前 1 毫秒、超过 1 毫秒，每次都必须切换按钮状态，再还原浏览器时间完成签到。UI-30、31 分别绑定 g1-real.spec.ts 中的 G1-UI-02、06，两种宽度都需要通过。UI-32 需用同版、独立测试学生的 HTTPS 环境，运行 `node "$D/identity_probe.cjs"`，输出 identity.log。只核对浏览器行为和请求次数，无需记录凭据。503 为受控响应，切换时使用两次真实本地登录获得的不同会话。

提醒复验在单独加载 demo 和 due 的环境执行 `python3 -Bu "$D/reminder_window.py"`，输出 window.log。以它作为唯一的提醒时限验收入口，按实际应到期时刻加 60 秒计算事件等待上限，核对收件时间和第 0 至 90 秒的完整采样。旧版 notice_clock.py 从到期前 30 秒起固定等 35 秒，可能提前报错，未用它判定结果。三个独立探针与 mail_deadline.py 一样由 refresh.py 单独核对源码摘要及运行日志，不计入 483 个通用候选输入。

## 审计拒绝和投递复验

operations_probe.py 等待真实的 G4-P16a 拒绝审计投递完毕，确认对应目标仍阻塞，才开始构造积压。retry_probe.py 调用 mail_full_retry.py 的原始流程，逐次检查查询错误的 traceId 是有效 UUID，仅剔除本次查询生成的该字段。其他投递字段全部保留。两者的命令、脚本和日志摘要单独核对。

拒收阶段检查第 0 至 370 秒的 371 个采样，恢复后重试检查第 0 至 300 秒的 301 个采样，再观察 80 秒。两条积压事件分别核验 301 个采样。采样时间相对计划偏差须小于 1 秒。若同机负载导致超限，保留失败记录，重新准备隔离环境复测，不插值、不补写。
