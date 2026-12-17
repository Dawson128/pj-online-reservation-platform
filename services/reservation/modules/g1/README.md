# 自习座位预约 · 本地联调

学生从「自习空间」选择整点时段，筛选房间、插座与座号，确认后到「我的预约」核对。开始前可取消。再次预约会保留座位并要求重选时间。管理端从「预约统计」下钻明细，从「申诉管理」查看依据、决定保留或冲正，也可从「违约纠错」直接更正。处理决定保留原违约时间及证据。

以下脚本仅为隔离测试环境准备数据，正常启动不会创建这些测试用户。

## 启动独立演示环境

从仓库根目录运行。示例使用 Bash、OpenSSL、Docker Compose、JDK 21、Maven 3.9、Node 24、Python 3 和 PowerShell。端口 8080、8025 需要空闲。使用新建、无其他数据的本地测试项目。初始化脚本检测到已有 .env 时会拒绝覆盖，可用 -AddServiceTokens 只补缺项。不要复用正式系统凭据。

```sh
pwsh -File infra/scripts/init-env.ps1
export G5_BOOTSTRAP_ENABLED=true
# G5 接受 8–24 个字符。使用 20 位随机十六进制串及 4 个后缀字符。
G5_BOOTSTRAP_PASSWORD="$(openssl rand -hex 10)" || exit 1
export G5_BOOTSTRAP_PASSWORD="${G5_BOOTSTRAP_PASSWORD}"'Az9!'
docker compose -p g1demo --env-file .env -f infra/compose.yaml up --build -d --wait
D=services/reservation/modules/g1/tests/round2
docker compose -p g1demo --env-file .env -f infra/compose.yaml exec -T postgres \
  psql -U postgres -d campus -v g1_demo=1 < "infra/test/g1/demo.sql"
docker compose -p g1demo --env-file .env -f infra/compose.yaml exec -T postgres \
  psql -U postgres -d campus -v g1_demo=1 < "infra/test/g1/due.sql"
```

打开 http://127.0.0.1:8080 ，开发邮箱在 http://127.0.0.1:8025 。G5 初始账号默认为 admin。demo.sql 仅允许空房间、只有初始管理员的库，五个合成账号使用该临时管理员的密码散列，便于独立浏览器会话登录。用完即关闭隔离环境。开发邮箱和测试账号均不得接入生产。

| 账号 | 验收操作 |
|---|---|
| g1student、g1other | 选择相同座位并发提交，确认只有一名成功。取消后另一名可重新预约。 |
| g1room | 用单独的浏览器会话从教室列表展示当日签到码，不记录、截图或外发。 |
| g1student | 每小时第 45 至 58 分钟预约下一整点，打开详情，用当日编码签到并刷新核对。 |
| g1review | 在申诉管理和违约纠错查看证据，检查状态、理由与统计变化。 |
| g1ops | 查看系统级通知和运行状态。查看房间审计须另授对应房间的 audit:read。 |

due.sql 插入 5 条过期待处理预约及对应占用，不直接写入违约或通知。等后台处理后，检查五条未签到取消、五条违约、零条原有效占用以及 Mailpit 收件数。普通预约仅可提前 7 天、最长 4 小时，实际取 G5 当前设置。签到窗口为开始前 15 分钟至开始后 15 分钟之前。连续错码触发冷却。到期由后台或迟到签到路径结算，恢复时重新检查状态。

## 模块、契约与迁移

- [G1 HTTP 契约](../../../../contracts/openapi/g1/openapi.yaml) 覆盖 P01–P18 和内部查询。P18 按房间和日期展示统计依据，使用统计权限并校验房间范围。已取消预约不计入预约数，取消前的有效占用仍计入使用时长。[本地端口](../../../../contracts/local/g1.md) 说明创建意图、状态流转、影响回调和运维分派。G1 自有表由 [m1/g1](../../../../db/m1/g1) 迁移，预约、变更历史、意图、签到码、申诉和发件箱均归 G1。
- G4 持有房间、座位、开放规则、来源台账和可用性。创建先锁用户再锁房间，签到、取消和到期先定位再进房间事务。G1 写预约，G4 在同一事务写 PERSONAL 来源和历史。确认维修或停用时分批处理影响，失败整笔回滚。当天编码只在授权页面解密。
- 当前 G4-L02 对应 [ResourceTransactionCoordinator](../g4/src/main/java/cn/edu/campus/reservation/g4/api/ResourceTransactionCoordinator.java)，由 [ReservationCoordinator](../../integration/src/main/java/cn/edu/campus/reservation/integration/ReservationCoordinator.java) 实现。创建调用 `create`，若缺少配置，先释放用户锁，再读取 G5 配置并用原键重入。取消、签到和系统到期结算调用 `apply`，管理变更与维修通过 `withLockedRoom` 在既有事务内锁房。G4 契约早期的 `execute` 签名是设计记录。
- 本人有成功签到记录且预约已完成时，使用新键和当前版本重签返回 200，保留首次签到时间、版本和完成状态。取消后的预约即使保留了签到时间，再次签到仍返回 409。
- G5 提供会话、CSRF、动作、目标范围复核和预约配置。G6 负责公共鉴权装配及 [m3/g6](../../../../db/m3/g6) 的事件接收、审计、收件人复核和投递。业务状态与待发事件一起提交，通知失败不逆转预约。邮件结果不明时先查尝试历史，人工重试前核对重复投递风险。
- G1_SECRET 与各服务令牌由环境注入。已有数据升级时保留原密钥和数据库账号。更换签到密钥需要先处理旧密文及指纹，不能每次重启重新生成。
- 先备份并验证可恢复性，再用迁移账号启动三服务，核查各 schema 的 flyway_schema_history、健康检查和未投递记录。本轮 G1 两条迁移包括建表、索引与新增可空的恢复计时列 recovered_at，G6 通知单独迁移，不改已合并的迁移。回退时暂停写入与扫描并排空或登记待发事件，恢复同批镜像和配置。旧包遇到较新迁移应先在副本验证，不能识别 PERSONAL 时禁止恢复写入。优先前向修复，必要时整体恢复同一备份点并对账，避免删除表或清空卷。跨版本回退演练仍待完成。

## 测试入口

```sh
npm ci --no-audit --no-fund
npm run check && npm test && npm run build
mvn -B -ntp verify
python3 -m pip install -r scripts/requirements-contracts.txt
python3 contracts/tests/g1/verify.py
python3 scripts/verify-config-contracts.py
python3 scripts/verify-auth-contracts.py
```

真实数据库测试要求独立 PostgreSQL 17 空库。运行 G5 的 postgres-it 前，在单独终端移除演示用 G5_BOOTSTRAP_ENABLED、G5_BOOTSTRAP_ACCOUNT 和 G5_BOOTSTRAP_PASSWORD，避免提前创建默认管理员。遵循 [.github/workflows/ci.yml](../../../../.github/workflows/ci.yml) 中的库名白名单、环境变量与执行顺序。auth-it 和 g4-scope-it 使用不同库，NotificationPostgresIT 也须单独建库，禁止指向演示数据。[round2-final 测试说明](tests/round2-final/README.md)、[用例](tests/round2-final/cases.md)和[阻断清单](tests/round2-final/blockers.json)记录上轮冻结快照。后续变更按当前代码重测，冻结结果不能作为新版本通过率。[旧轮报告](tests/round2/报告.md)仅供追溯。P07-22 以独立的 `p07_completed.py` 为准，必须使用可销毁的 g1verify 测试栈，不要在演示库运行受控时钟。

浏览器与 HTTP 脚本固定使用本机端口。在临时目录保存以下 Compose 覆盖文件，仅供本机使用。将其作为第二个 -f 参数加到上面的启动命令。

```yaml
services:
  reservation:
    ports: ["127.0.0.1:18481:8081"]
  approval:
    ports: ["127.0.0.1:18482:8082"]
  maintenance:
    ports: ["127.0.0.1:18483:8083"]
```

或使用独立本地 JAR 和相同环境配置。前端另起开发进程，测试口令只传给测试进程。

```sh
RESERVATION_PROXY_TARGET=http://127.0.0.1:18481 APPROVAL_PROXY_TARGET=http://127.0.0.1:18482 \
MAINTENANCE_PROXY_TARGET=http://127.0.0.1:18483 npm run dev --workspace apps/web -- --port 15173
```

在保留临时密码的终端执行下列命令。先等 due.sql 生成五条违约。只在本次新建的独立样本库读取 g1student 的两条未申诉违约 UUID。Playwright 需安装 Chromium，或为签到脚本设置 G1_CHROME，常规用例使用 PLAYWRIGHT_CHROMIUM_EXECUTABLE。真实签到单独在签到窗口执行，常规回归无需等待。下方按测试组选择执行。HTTP、浏览器、可选签到各使用一套新建的样本库，切换组别前重新准备环境、加载样本并读取新库的 UUID。

```sh
D=services/reservation/modules/g1/tests/round2
# 按上面的示例配置 Compose 项目和文件，指向刚启动的同一隔离库。
export COMPOSE_PROJECT_NAME=g1demo COMPOSE_FILE="$PWD/infra/compose.yaml" COMPOSE_ENV_FILES="$PWD/.env"
export G1_REAL_E2E=1 G1_VERIFY_EFFECTS=1
export G1_VIOLATION_IDS
G1_VIOLATION_IDS="$(docker compose --env-file .env exec -T postgres psql -XqAt -U postgres -d campus -v ON_ERROR_STOP=1 -c \
  "select string_agg(v.id::text, ',') from m1.violation v join m2.account a on a.id=v.owner_id where a.user_code='g1student' and v.status='ACTIVE'")" || exit 1
[[ "$G1_VIOLATION_IDS" =~ ^[0-9a-f-]{36},[0-9a-f-]{36}$ ]] || { echo '请核对新建的测试样本是否已完成结算'; exit 1; }
# 可选，在每小时第 45 至 58 分钟运行 node "$D/fixtures/checkin.cjs"
# HTTP 组
python3 -B "$D/fixtures/flow.py"
python3 -B "$D/fixtures/reviews.py"
# 浏览器组，使用另一套新样本
npm exec -- playwright test -c apps/web/playwright.config.ts g1-real.spec.ts --workers=1
```
