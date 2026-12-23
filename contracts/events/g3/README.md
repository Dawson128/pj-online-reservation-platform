# G3 事件契约

G3 产生 `WorkOrderAssigned`、`WorkOrderRepairStarted`、`WorkOrderCompletionSubmitted`、`WorkOrderEscalated`、`WorkOrderAccepted`、`WorkOrderReturned`、`WorkOrderClosed` 以及关键 `AuditRecorded`。信封沿用 `contracts/events/g5/IncomingNotificationEvent.schema.json`，producer 固定为 G3，aggregate/source 为 REPAIR。

G6 消费注册表已包含上述业务事件。G3 在业务事务中写入 `g3_event`/`g3_outbox`，提交后再投递。收件确认只表示 G6 已持久化，不表示邮件已送达。
