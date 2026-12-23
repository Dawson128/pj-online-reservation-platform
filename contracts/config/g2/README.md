# G2 当前申请规则

唯一可调参数 `applicationAdvanceDays`：整数1—14，默认14天。schema 由 G2 提供，G5 构建时与 G1、G6 片段组合，检查参数全集及与技术文档的一致性；G2片段缺失/漂移时构建失败，不回退到过期基线。

G2-P09 任一有效会话可读，只返回当前申请规则及 configVersion/effectiveAt/asOf，不扩展 system:manage 权限。最少提前60分钟、整点1—8小时、24小时总截止、固定两级为本期常量。

新申请在后端取当前配置再校验并冻结 configVersion/deadline。修改规则不追溯已有申请。前端每次进入、重新激活和 TIME_RULE_VIOLATION 后重新读取，失败暂停新提交，保留表单与原操作查询/原键恢复。

`x-review-status=PENDING_OWNER_REVIEW` 真实保留，机器检查和本地接入不冒充独立人工会签。
