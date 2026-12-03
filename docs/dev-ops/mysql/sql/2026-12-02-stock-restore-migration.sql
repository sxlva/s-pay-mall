-- Existing-install migration for persistent Redis stock restoration.
-- Stop every application instance and stock writer before applying this migration.
-- The READY seed is valid only after operators have verified the existing Redis
-- stock keys and backed up the Redis data; do not use this script on a fresh DB.
USE `s-pay-mall`;

CREATE TABLE IF NOT EXISTS `stock_restore_task` (
 `task_id` char(36) NOT NULL COMMENT '库存恢复任务 UUID',
 `order_no` varchar(32) NOT NULL COMMENT '关联订单号',
 `order_item_id` bigint unsigned NOT NULL COMMENT '订单项 ID；唯一约束防止重复创建',
 `product_id` bigint unsigned NOT NULL COMMENT '待恢复商品 ID',
 `quantity` int NOT NULL COMMENT '待恢复数量',
 `status` varchar(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING、PROCESSING、DONE',
 `retry_count` int NOT NULL DEFAULT 0 COMMENT '已重试次数',
 `next_retry_time` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '下次可领取时间',
 `owner_token` varchar(64) DEFAULT NULL COMMENT '当前处理者随机令牌',
 `lease_expire_time` datetime(3) DEFAULT NULL COMMENT '处理租约截止时间',
 `last_error` varchar(1000) DEFAULT NULL COMMENT '最近一次处理错误',
 `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
 PRIMARY KEY (`task_id`),
 UNIQUE KEY `uq_stock_restore_order_item` (`order_item_id`),
 KEY `idx_stock_restore_due` (`status`,`next_retry_time`,`lease_expire_time`),
 KEY `idx_stock_restore_order` (`order_no`,`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `stock_cache_state` (
 `id` tinyint NOT NULL COMMENT '固定为 1 的单例记录',
 `status` varchar(16) NOT NULL COMMENT 'UNINITIALIZED、READY、DEGRADED',
 `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
 PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Existing installations are seeded READY, not UNINITIALIZED: startup must
-- verify existing Redis keys and must never full-rebuild them from MySQL.
INSERT IGNORE INTO `stock_cache_state` (`id`, `status`) VALUES (1, 'READY');
