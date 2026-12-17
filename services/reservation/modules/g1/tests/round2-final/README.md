# 最终轮独立测试清单及证据门禁

本目录由 T1 独立从需求 v2 §3.3–3.7、6.5–6.6、技术 v2 §4.1、4.2、6.1、9.1 及仓内业务验收补充提取增量，再生成覆盖映射。保留原 round2 全部 489 项义务、518 用例及原必需层级。增量 36 项义务、62 用例，总计 525 项义务、580 用例。完整旧用例设计和脚本仍引用 `../round2/`，不修改历史。样本日期、时间、人数是合成示例；可用可复算的等价样本，不能缩减行为和层级。

## 适用版本

本目录的覆盖率、执行状态和“当前候选”均限于 candidate.json、补充输入和 p07-input.json 标识的冻结版本。后续修订了统计页的未来日期展示、房间归属变更重放和首次维修释放的操作记录。对应回归入口为 g1-real.spec.ts 的 UI-03、ReservationChangesIT 和 ReservationRepairIT。历史证据原样保留。复算归档门禁只能验证该版本，以后发布需用实际交付输入另存快照、重跑受影响用例并重新绑定。请在独立副本执行下文会改写文件的步骤。若工作树父目录没有覆盖工具，请给 gates 显式传入 `--checker /实际路径/test-coverage-workflow/scripts/check_coverage.py`。

## 状态与争议

- 本轮清除全部历史 passed/execution；任何旧通过不能证明当前候选通过。
- `O-P07-22`、`TC-P07-22-api` 按负责人确认的主线 2648414 修订。本人已有成功签到、预约已完成，使用新键与当前版本应返回 200。历史 round2 的 409 只作对照。当前验收必须独立运行 `fixtures/p07_completed.py`，R01 不能代替。
- H 统计依据返回作用切片；精确建立/解除事件须通过既有 Trace 的独立 resource:trace/audit:read 权限。仅 statistics:read 不因统计扩权。H09 越界 statistics/basis 为 403；预约详情不可见 404。
- 新增用例设计见 cases.md。执行状态取自 coverage.json，阻断见 blockers.json。
- 历史 P03-06、P13-21/23、P14-20/22、OPS-02/03/04 没有当前完整证据时继续留在分母。跨组真实流程、连续八日调度、全平台清除不能被局部模拟替代。
- 本轮独立 AI 语义复核见 semantic-review.md。重新生成清单时会重置为 pending。本目录脚本和 Skill 校验通过不代表业务通过或人工验收。

## 执行工作流

在仓库根目录设置 `D=services/reservation/modules/g1/tests/round2-final`。

1. `python3 "$D/build.py"` 重新构建会清空当前绑定；仅初始化用。它先保存 additions-inventory.json 和 inventory.json，再生成 coverage.json。
2. `python3 "$D/evidence.py" snapshot --candidate .local/g1-final/src --files /绝对/文件清单.txt --output /绝对/candidate.json`。文件清单是候选目录相对路径逐行文本或 JSON 数组。清单需包含实际源码、契约、构建、迁移、所有执行测试及夹具。忽略文件不能伪称冻结。
3. `python3 "$D/evidence.py" freeze /绝对/candidate.json`。冻结 SHA256 映射并清除旧执行状态；清单任何文件变化需重新快照及重跑相关验证。
4. 主 Agent/T2/T3 在该候选执行，逐批记录原始 `.log` 和 `.log.meta.json`，XML 也须有对应元数据。meta 必填 executed_at（带时区）、exit_code、command、revision、after、sha256。revision 与 after 必须等于快照。
5. `python3 "$D/auto_bind.py" --runs /绝对/当前日志目录 --candidate .local/g1-final/src --junit /绝对/当前XML目录`。默认只准备绑定包，加入 --apply 才实际绑定。只将原已审核完整断言映射复用到当前冻结脚本和日志，调用旧专门断言校验器；记录 auto-binding-gaps.json。不会仅凭同名测试或 BUILD SUCCESS 通过。
6. 复核真实执行日志、候选清单和绑定缺口。仅在核对后用相同命令加 `--apply`。绑定仅接受验证器在内存中由真实日志、断言和精确方法生成的结果。每个用例的每条断言均关联非空日志标记或 JUnit 方法。一个方法验证多条断言时，共用方法定位并结合用例步骤核对。空标记、缺少断言、证据变更、重复用例和缺少审核来源均不能用于通过。
7. 在仓库根执行 `python3 -B "$D/evidence.py" gates`。结构、设计、执行和通过各自记录真实退出码。门禁未满足时退出非零。独立复核的结论不代替人批准。
8. 最终复验以相同服务端、同一测试方法集和对应前端为准。v2 原文及本轮验收补充有变更时重提清单。任何影响断言的变化均需重新运行对应测试。真实部署、长期任务与缺失服务保持可见。

## 本轮分层指纹与联证

最终 candidate.json 记录 477 个输入文件。`--supplement .local/g1-final/extended.json` 可重复传多个已归档增量版本；各自按相同SHA256算法独立核对，禁止覆盖base中不同哈希的文件。新Java/浏览器证据必须带 `extra_revision==extra_after` 且该版本确实覆盖对应测试文件。已在base中的旧夹具无须extra。不得用事后新增哈希替旧执行补证明。

`--backend-files .local/g1-final/backend`将该路径列表从base投影；mail_full_retry等实际以投影为revision的日志保留原revision，联证记录projection文件与哈希，并核对其确为base子集。投影不是全量检查。

本轮前端时钟调整后，适用的页面用例全部重跑。仅对本轮真实纯后端批次，`--before-ui` 接受已记录的初版清单，精确核对只有 Detail.vue 与 g1-real.spec.ts 发生变化，并逐件核对后端文件和脚本哈希。通知长测仅使用相同后端文件范围。原始 revision、最终 revision、执行时间与范围分别保留。historical round2 只提供设计与映射。

## 临时适配、范围指纹与仓外准备目录

2026-12-17 修订：`auto_bind.py` 的所有准备文件（auto-bindings、evidence-bundles、gaps、适配验证报告、validator专用等价日志）写到仓外 `--output`，默认是 `--runs` 下的 binding-work。仓内只在明确 `--apply` 时归档必要联证及去重后的原始文件，并更新coverage；gates依旧写仓内正式门禁。历史已生成的中间文件由主Agent清理，本脚本不擅自删除。

本次运行示例使用同一工作机的隔离目录。原始输入、日志和适配脚本须在本机保留，仓库中的精简归档可单独复查。新环境需重新建立隔离环境与指纹，禁止直接使用旧轮次的确认文件。

```sh
D=services/reservation/modules/g1/tests/round2-final
X=.local/g1-final
A='../G1 Round2最终收尾验收/03-测试证据'
python3 -B "$D/auto_bind.py" --runs "$A" --candidate "$X/src" --junit "$A/junit" \
  --manifest "$X/candidate.json" --supplement "$X/extended.json" --supplement "$X/ext8.json" --supplement "$D/p07-input.json" \
  --backend-files "$X/backend" --before-ui "$D/before-ui.json" \
  --adapter-attestation "$X/attest.json" --audit-mig06 "$X/a2-binding.json"
```

默认只准备，不修改coverage。检查gaps和适配验证报告后，主Agent可同命令加`--apply`。每个meta引用的extra起点与终点版本均须传入其原始归档manifest；只核对该例实际使用子集：Java采用新增Java/构建XML/properties/SQL子集，浏览器采用对应runner及window_bridge。独立浏览器变化不作废Java结果；同一测试/夹具或其相关输入变化仍阻断。缺少任一版本时不推测旧内容，也不把当前快照追认成运行时证据。

`clock2`默认映射为旧api_matrix_clock。适配必须逐字等于限定wrapper：仅对`('P06-20','P07-22')`把第二个标记改成None，其余调用原函数；要求日志存在BLOCKED声明且没有PASS P07-22。该历史适配器不能用于 P07-22。新用例按 cases.md 单独运行，保存 p07_completed.log 及执行元数据。传入 p07-input.json 核对运行前后脚本摘要，要求新键、重放、越权和已完成取消对照全部满足。

migrations只准g1finish→g1verify180及56472→46032；retention只准容器名和工作目录替换；deadline/mutation只准Git文件枚举替换为固定files清单，且清单无重复并包含base全部文件。适配差异验证通过后才给旧校验器等价命令；deadline仅在验证过适配哈希后生成仓外validator等价日志供旧hash校验，原日志和meta始终保留并用于联证。保留/销毁的局部演练不解除OPS-04全平台阻断。

若原日志或meta已经捕获适配脚本SHA256，直接比对；否则必须由掌握该次执行记录的实际人员/Agent提供确认，不能由绑定器代签。attestation文件键为api_matrix_clock/migrations/mutation/retention，各项格式：

```json
{
  "migrations": {
    "script_sha256": "保留适配脚本真实sha256",
    "log_sha256": "本次原始日志真实sha256",
    "executed_at": "与原meta完全相同的带时区时间",
    "reviewer": "实际核对者身份",
    "statement": "preserved adapter is the executed script"
  }
}
```

该确认只补足保留脚本与实际运行的来源关系，不替代原始日志、退出码、同版本约束和逐例断言。未确认的相关项继续留缺口。不要创建虚假确认。

### MIG-06 显式AI模拟人工检查

传 `--audit-mig06 /仓外/a2-binding.json`，内容含case_id=`TC-MIG-06-manual`、artifact（A2真实报告）、reviewer_type=`agent`、reviewer（真实A2身份）、mode=`AI_SIMULATED_MANUAL`、covers_all_assertions=true、assertion_markers={"A1":"报告中对应完整断言核对的精确定位文本"}。报告配套 `.meta.json`须有真实执行时间/命令/revision/after/exit_code/sha256。必须真实覆盖原MIG-06断言并同时满足本轮MIG-01迁移证据。记录明确为AI模拟人工检查，不声称负责人签字或人工批准；普通审计摘要不足以自动通过。

归档时按内容哈希和文件类型去重，同一原始日志不因多case重复复制。发现会话令牌或私钥内容则拒绝归档，要求提供独立记录哈希及来源的脱敏捕获，不能静默改写已有证据。

## H13增量冻结

新增O-F-H13，必需api与integration两层，分别17条子断言；不新增e2e。对应ReservationBasisIT#H13_inputBoundaries，具体矩阵见cases.md。来源除业务补充外，独立冻结contracts/local/g1.md G1-P18。生成顺序仍为inventory先于coverage，随后freeze本轮candidate；T2获冻结通知后才开始实现。当前总数525义务580case；这次build/freeze会清除此前执行绑定，需对冻结后候选重新核对证据，禁止沿用旧passed。

UI29仍保留原断言。W05区分旧授权到期与服务器新授权：本地跳时不延长旧资格，新allowedActions可允许真实窗口内操作；后端截止仍生效。H12未来记录保留数量/明细，其尚未发生的PERSONAL不要求出现在basis切片。测试输入已填写真实命令和配置键，环境具体值以各批meta为准。

## 归档校验

原始文本日志逐行存入 `*-lines.json` 以保留换行和空格。按顺序连接所有行并按 UTF-8 编码，得到与 metadata.sha256 对应的原始脱敏字节。每条用例关联对应方法、日志标记和执行批次。gates 命令同时核验归档文件摘要与还原内容摘要。
