# G2 事件

`notifications.schema.json` 引用现有 G6 消费的 G5 IncomingNotificationEvent 基线，并限制 producer=G2、eventType=ApprovalTaskOpened / ApprovalStatusChanged / AuditRecorded。不复制另一套事件枚举或更改公共基线。相对 `$ref` 按文件 URI 解析，避免用 URN 作相对路径基址。

`examples.json` 为明确的合成规范样例，含待办、批准结果及未知范围的失败审计；不冒充真实运行日志。`contracts/tests/g2/verify.py` 校验它们及越权producer/私密字段反例，真实联调结果另记。

G2-E01 开启一级/二级待办，excludedActorIds 包括申请人和已完成一级决定者；G6 按当前权限解析收件人。G2-E02 仅在最终批准/终态确认后发结果，处理中不发送成功通知。AuditRecorded 保存最小前后状态及已登记 action/errorCode，不带联系人、用途正文、审批理由正文、密码或会话。授权业务历史仍保存审批理由。

信封中的 eventId、aggregate、room、producer、actor、trace、operation 与 audit 逐项绑定。G2-I01 另外消费 G4-E01，核验 aggregate.id=applicationId、ledgerVersion、sourceVersion、claimId/房间绑定及同 eventId 正文一致；重复不再产生业务效果。

事件与业务历史同事务写入 outbox；投递使用原 eventId，丢确认则重传。未知申请的失效事件持久保留并进入可见退避，不伪造“已应用”。迁移003保护事件、目的地和恢复请求不可变。

`full_flow.py` 通过真实 G4 → G2 → G6 及 SMTP sink 验证投递，并在真实接收提交后主动丢回执验证重复收件。具体运行结果见 G2 验收记录；本文件不代表独立人工签字。
