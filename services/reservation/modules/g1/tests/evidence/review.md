# G1 阶段 A 规则审阅及验证记录

2026-12-16。由实施者整理，独立审阅者为 Agent `g1_stage_a_review`。审阅者只读检查了需求、技术约定、清单、实现、测试断言和结果，未独立运行构建。未代替项目负责人或 G4 会签。

## 范围和结果

依据[清单](../planning/inventory.json)中冻结的需求 v2 §1.4、§3、§6.4、§7.2–7.4，技术 v2 §5.8、§6.1、§7.1，G4 本地契约与 G5 参数基线。分母取自实施前的 20 项创建、26 项动作、9 项维护判定。3 组各审查 14 个维度，共 23 个适用、19 个不适用，原因见清单。没有删除或豁免原有义务。

| 范围 | 已设计 | 已执行 | 已通过 | 证据 |
|---|---:|---:|---:|---|
| 阶段 A 领域规则 | 55/55 | 55/55 | 55/55 | [逐项映射](../planning/coverage.json) · [机器校验](../planning/coverage-summary.json) |
| G1 实际 JUnit 调用 | 86 | 86 | 86 | [正常运行](green.txt) · [恢复运行](restored.txt) |

59 次调用带有清单编号，ACTION-19 和 MAINT-04 分别有三次。另 27 次验证非法配置、错误字段、时间精度、跨日时长、相邻与包含关系、已签到占用、取消和他人记录、锁等待后时刻及提醒有效期。全部使用合成数据与显式时钟，零跳过、零阻断。统计仅适用于已列纯逻辑，不代表代码行覆盖率或整个 G1 验收。

## 独立审查与复核

- 原版本在已签到后重试时直接返回，未处理到期。取 09:00–10:00 的预约在 10:00 和 10:01 重试，[修复前](before-fix.txt)两例都保留 CHECKED_IN，80 次中 2 次失败。技术 §6.1 要求按 end 完成。修正为重试也运行同一结算规则，保留首次签到时刻并按 end 释放，复核通过。
- 核对需求 §3.2 后将时间拒绝细化到 start 或 end 及具体原因，并补充断言。对已取消记录、重复释放、超时违约、维护与完成同刻等结果核查状态和副作用。独立复审确认 55 项均有断言。
- 单独复制源码，把签到检查和快照约束的截止上界都放宽为包含 09:15。正常版退出 0，[变异版](mutant.txt)退出 1，只有 TC-A-ACTION-08 错误地允许签到，恢复源码后退出 0。修复前与变异结果仅作反例，未计入通过数。
- 依据技术 §5.8 复核契约的加锁顺序、G5 事实获取和 DUE 身份。G1-L02 内重读预约，G4 变更入口在事务外准备院系事实。签到超时后独立触发系统结算的方式写入单独的契约送审稿，需 G4 评审。
- 提前提醒暂定开始时失效，迟到提醒在开始后第 10 分钟至截止前有效。提前提醒失效点是本阶段的设计选择，阶段 E 与 G6 联调时核对。

## 复现与限制

在仓库根目录使用 Java 21 和 Maven 3.9.11 执行 `mvn -B -ntp -pl services/reservation -am test`。最终全仓库用本地依赖缓存执行 `mvn -B -ntp -o verify`，退出 0，290 次通过，含 G1 的 40 次创建与 46 次生命周期测试。见 [Maven 结果节选](maven-summary.txt)。前端执行 npm ci、check、test 和 build，9 次测试通过。Node 24.21.0 满足项目主版本约束，与 .nvmrc 指定的 24.22.1 有差异。

[工作树清单](sources.sha256)按仓库相对路径排序，覆盖规则与两份测试。revision 为清单文件的 SHA-256，基准提交另见 [test-input.yaml](../planning/test-input.yaml)。独立运行使用 macOS arm64、Corretto 21.0.13.1 和 JUnit Platform Console Standalone 1.13.4。设置 JUNIT_JAR 为该 jar，CLASSES 为空的临时目录，按下列命令复现。

```sh
G1=services/reservation/modules/g1/src
PKG=cn/edu/campus/reservation/g1/domain
javac --release 21 -encoding UTF-8 -cp "$JUNIT_JAR" -d "$CLASSES" "$G1/main/java/$PKG/"*.java "$G1/test/java/$PKG/"*.java
java -jar "$JUNIT_JAR" execute --class-path "$CLASSES" --scan-class-path --fail-if-no-tests --disable-ansi-colors --details=tree
```

当前未修改表、装配或公共构建。Docker 引擎未运行，未做 Compose 验证。真实数据库锁、并发、幂等持久化、接口鉴权、每日编码生成、发送与页面交互分别留给[后续批次](../../G1-实现计划.md)。当前只判定应否释放或记违约，没有实际写台账、写违约或发送邮件。

## 输出文件校验

JUnit 控制台在每份输出末尾附加一个空行。仓库副本仅去除此行，未改测试输出内容。将下表文件末尾补回一个 LF 字节即可还原原始字节并核对 SHA-256。

| 文件 | 原始输出 SHA-256 |
|---|---|
| before-fix.txt | 1b285715ffc9077c69d9e78187948d45a6109524904259a8a2900ace248989e4 |
| green.txt | 73e5e25c20407df08fbc70af5c7c2c475451df7b1982d077e3e5903739cb7840 |
| mutant.txt | 1ed72d19d92db4d0f2cb420da6b814ef0d0324b6af4b1eddd36a6547c1229f0c |
| restored.txt | 3636672b5f3125a413b52d309afedc7740450f418890d059dc16ac2c3264e171 |


## 2026-12-17: completed check-in regression repair

The leader explicitly authorized AI review, repair and integration. PR10 baseline:
5406b17. Merged current main@3585aa0 (including PR9) without conflicts.

An already checked-in COMPLETED reservation now returns its original successful
result with no repeated release or violation. Cancelled records remain rejected.
Added TC_A_ACTION_15_repeatAfterBackgroundCompletionKeepsSuccessWithoutEffects
and TC_A_ACTION_19_secondRepeatAfterEndRemainsSuccessfulWithoutSecondRelease.
These two invocations extend existing ACTION-15/19 obligations. The original
55-case inventory and historical console logs are preserved, not relabelled.

Full backend mvn -o -B -ntp verify: 292 unit/security invocations passed,
including 88 G1 invocations; zero failures, errors or skips. The independent
review probe exits 1 on original PR code and exits 0 on repaired code for both
settlement orders and a second retry. The probe and outputs are retained in
the leader workspace output/PR9-10-REVIEW.

This changes pure domain rules only. Local frontend, database and Compose
acceptance were not repeated; remote checks must match the new candidate.
sources.sha256 now matches this repair. The original stage-A source manifest
is preserved as sources-before-completed-checkin-fix.sha256; original console
outputs still refer to that earlier source snapshot.
