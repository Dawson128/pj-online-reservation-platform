# PR7 main 同步冲突处理记录

日期：2026-12-14（Asia/Shanghai）。操作者：Codex（AI），经负责人明确授权代处理，**不是负责人本人手工编辑**。

## 授权与三方

仓库原规则要求真实冲突由人工编辑。AI先按规则生成交接包并请求人工处理；负责人在本聊天明确回复：“我授予你充分的权限，你以我的名义代替我处理即可”。据此本轮遵从用户明确指令，由 AI 实际编辑，不伪造人工处理或独立评审记录。

- 操作：在隔离 worktree `pj-pr7-adaptation`，分支 `g6/pr7-adaptation`，将 `origin/main` 普通 merge 到 PR7 的原提交。
- current/ours：`a0cb009d5e82c548198375920fbc56e295ec1d46`。
- incoming/theirs：`e6b75e7fb17dc92815eb1f8308037397b304f5de`。
- 共同基准：`3861760bb58463346ecc969a64c3e7dbf86cb643`。
- 原三方代码和实际冲突差异保存在本地 `output/PR7-CONFLICT-HANDOFF`；两份冲突文件编辑前均有 SHA256 记录。

## 文件与取舍

1. `RoomReadScope.java`：保留 main 全部授权并集、SYSTEM 不授予房间业务和普通搜索访问限制；保留 PR7 管理动作、covers 和追溯任一动作入口。普通搜索用 ordinaryAccess=true，管理用 false。管理候选动作取相应范围并集；禁止将普通发现动作与管理动作压成无条件并集。
2. `AvailabilityServiceTest.java`：保留 PR7 新增的 FakeRepository 方法，保留 main 的集合范围和普通访问谓词。没有通过退回旧授权预期来消除冲突。

## 自动合并后的语义修复

- 管理 SQL、绑定参数与详情授权改为集合范围；普通搜索 SQL 单独保留访问条件。
- G4ApiAccessRules 对 P14/P15 使用 G6 anyOf；没有把 audit 动作推导为 trace。
- 旧控制器夹具中的 room:manage/SYSTEM 改为合法 SCHOOL 业务授权；新增 SYSTEM 拒绝反例。
- 补真实 JDBC 和真实三服务 HTTP 验收，验证跨院系管理、追溯 OR、对象范围、CSRF 和撤权。

最终验证结果见 `docs/verification/PR7-MAIN-ADAPTATION.md`。跨模块人工 PR 评审仍由实际人员完成；本记录不代表 G4/G5/G1 已经批准，也不授权自动合入 main。
