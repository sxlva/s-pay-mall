package cn.fcr.infrastructure.mall.product.gateway;

import cn.fcr.domain.mall.product.gateway.IStockCacheStateGateway;
import cn.fcr.domain.mall.product.model.valobj.StockCacheStatus;
import cn.fcr.infrastructure.dao.mall.IStockCacheStateDao;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Repository;

import javax.annotation.Resource;

/**
 * 库存缓存状态网关实现。
 *
 * @author 傅崇睿
 */
@Slf4j
@Repository
public class StockCacheStateGatewayImpl implements IStockCacheStateGateway {

    @Resource
    private IStockCacheStateDao stockCacheStateDao;

    @Override
    public StockCacheStatus getStatus() {
        String status = stockCacheStateDao.selectStatus();
        if (status == null) {
            return null;
        }
        try {
            return StockCacheStatus.valueOf(status);
        } catch (IllegalArgumentException e) {
            log.error("库存缓存状态表包含非法状态，按 DEGRADED 处理: status={}", status);
            return StockCacheStatus.DEGRADED;
        }
    }

    @Override
    public void setStatus(StockCacheStatus status) {
        if (status == null) {
            throw new IllegalStateException("更新库存缓存状态失败: status=" + status);
        }
        int affectedRows = stockCacheStateDao.updateStatus(status.name());
        if (affectedRows != 1 && !status.name().equals(stockCacheStateDao.selectStatus())) {
            throw new IllegalStateException("更新库存缓存状态失败: status=" + status);
        }
    }
}
