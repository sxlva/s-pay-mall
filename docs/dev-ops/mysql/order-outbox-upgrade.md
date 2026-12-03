# 支付 Outbox 数据库升级

> **适用范围**：将已有数据库升级到包含支付 Outbox 的版本。
> **顺序要求**：先备份并执行数据库迁移，再部署应用代码；不要在缺少 Outbox 表的情况下运行新版本支付回调。

---

## 一、升级步骤

1. 备份 MySQL，并确认备份可用于恢复。
2. 在维护窗口执行 `docs/dev-ops/mysql/sql/2026-12-02-order-outbox-migration.sql`。
3. 确认 `order_event_outbox` 表、`event_id` 主键及 `(event_type, aggregate_id)` 唯一索引已创建。
4. 部署新版本应用。支付成功事务会同时写入 Outbox，`OrderOutboxDispatchJob` 每 5 秒扫描待处理记录。
5. 检查应用日志中的 `SEND_OK` 确认，并检查 Outbox 记录状态、重试次数和最近错误。发送失败记录应保留并等待下一次重试，不要手工删除。

全新安装使用 `docs/dev-ops/mysql/sql/s-pay-mall.sql`，不要再执行存量升级脚本。

## 二、运行语义与故障边界

- 支付状态、支付单状态、MySQL 库存扣减和 Outbox 事件在同一数据库事务中提交；任一步骤失败都应回滚。
- RocketMQ 只有返回 `SEND_OK` 才视为发送成功。失败按指数退避重试，不设置重试次数上限。
- Broker 已接收消息但数据库未能将 Outbox 标记为 `DONE` 时，任务租约到期后可能再次投递；这是 at-least-once 语义，消费者必须幂等。
- 不要因为 Outbox 状态仍是处理中就直接重置或删除记录；先确认租约是否过期、Broker 是否已接收，并保留稳定的 `event_id`。
