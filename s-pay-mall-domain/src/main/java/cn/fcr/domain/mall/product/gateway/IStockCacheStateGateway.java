package cn.fcr.domain.mall.product.gateway;

import cn.fcr.domain.mall.product.model.valobj.StockCacheStatus;

/**
 * 库存缓存状态的持久化网关。
 *
 * @author 傅崇睿
 */
public interface IStockCacheStateGateway {

    /**
     * 查询单例缓存状态。
     *
     * @return 当前缓存状态
     */
    StockCacheStatus getStatus();

    /**
     * 持久化缓存状态。
     *
     * @param status 新状态
     */
    void setStatus(StockCacheStatus status);
}
