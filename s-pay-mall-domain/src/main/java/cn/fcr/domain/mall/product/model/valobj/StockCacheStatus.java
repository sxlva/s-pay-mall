package cn.fcr.domain.mall.product.model.valobj;

/**
 * 库存 Redis 缓存全局保护状态。
 *
 * @author 傅崇睿
 */
public enum StockCacheStatus {
    UNINITIALIZED,
    READY,
    DEGRADED
}
