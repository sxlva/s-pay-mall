-- Existing-install migration for reliable payment-event delivery.
-- Apply after backing up MySQL; this adds the Outbox table without changing existing orders.
USE `s-pay-mall`;

CREATE TABLE IF NOT EXISTS `order_event_outbox` (
 `event_id` char(36) NOT NULL COMMENT '事件唯一 ID；重投时保持不变',
 `event_type` varchar(64) NOT NULL COMMENT '领域事件类型',
 `topic` varchar(128) NOT NULL COMMENT 'RocketMQ Topic',
 `aggregate_id` varchar(64) NOT NULL COMMENT '订单号',
 `payload` text NOT NULL COMMENT '持久化的消息体 JSON',
 `status` varchar(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING、PROCESSING、DONE',
 `retry_count` int NOT NULL DEFAULT 0 COMMENT '投递失败重试次数',
 `next_retry_time` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '下次可领取时间',
 `owner_token` varchar(64) DEFAULT NULL COMMENT '当前投递者随机令牌',
 `lease_expire_time` datetime(3) DEFAULT NULL COMMENT '投递租约截止时间',
 `last_error` varchar(1000) DEFAULT NULL COMMENT '最近一次投递错误',
 `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
 PRIMARY KEY (`event_id`),
 UNIQUE KEY `uq_order_event_aggregate` (`event_type`,`aggregate_id`),
 KEY `idx_order_event_due` (`status`,`next_retry_time`,`lease_expire_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
