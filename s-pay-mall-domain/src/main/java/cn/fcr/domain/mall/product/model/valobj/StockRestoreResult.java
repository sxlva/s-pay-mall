package cn.fcr.domain.mall.product.model.valobj;

/**
 * Redis 库存恢复 Lua 脚本的执行结果。
 *
 * @author 傅崇睿
 */
public enum StockRestoreResult {
    ACQUIRED,
    RESTORED,
    ALREADY_DONE,
    INVALID_OWNER,
    CACHE_DEGRADED
}
