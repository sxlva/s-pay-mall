package cn.fcr.application;

import cn.fcr.domain.mall.product.adapter.repository.IProductRepository;
import cn.fcr.domain.mall.product.gateway.IStockCacheStateGateway;
import cn.fcr.domain.mall.product.gateway.IStockGateway;
import cn.fcr.domain.mall.product.gateway.IStockRestoreTaskGateway;
import cn.fcr.domain.mall.product.model.valobj.StockCacheStatus;
import cn.fcr.domain.order.gateway.IMallOrderQueryGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationAdapter;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 库存缓存启动初始化与完整性校验编排。
 *
 * @author 傅崇睿
 */
@Slf4j
@Service
public class StockCacheApplicationService {

    private final IProductRepository productRepository;
    private final IMallOrderQueryGateway orderQueryGateway;
    private final IStockRestoreTaskGateway stockRestoreTaskGateway;
    private final IStockCacheStateGateway stockCacheStateGateway;
    private final IStockGateway stockGateway;

    public StockCacheApplicationService(IProductRepository productRepository,
                                        IMallOrderQueryGateway orderQueryGateway,
                                        IStockRestoreTaskGateway stockRestoreTaskGateway,
                                        IStockCacheStateGateway stockCacheStateGateway,
                                        IStockGateway stockGateway) {
        this.productRepository = productRepository;
        this.orderQueryGateway = orderQueryGateway;
        this.stockRestoreTaskGateway = stockRestoreTaskGateway;
        this.stockCacheStateGateway = stockCacheStateGateway;
        this.stockGateway = stockGateway;
    }

    /**
     * 仅对全新且无订单的数据库执行首次初始化；其余状态只检查 Redis，不从 MySQL 回灌。
     */
    @Transactional(rollbackFor = Exception.class)
    public void initializeOrValidate() {
        try {
            StockCacheStatus databaseStatus = stockCacheStateGateway.getStatus();
            if (databaseStatus == null) {
                throw new IllegalStateException("缺少库存缓存状态记录，拒绝启动库存操作");
            }

            if (databaseStatus == StockCacheStatus.UNINITIALIZED) {
                initializeFreshDatabase();
                return;
            }
            if (databaseStatus == StockCacheStatus.DEGRADED) {
                stockGateway.setCacheStatus(StockCacheStatus.DEGRADED);
                log.error("库存缓存处于 DEGRADED，已禁止自动回灌；需要按人工恢复流程核对");
                return;
            }
            validateExistingCache();
        } catch (RuntimeException e) {
            degradeAfterFailure(e);
            log.error("商品库存缓存预热/完整性校验异常，已尝试将缓存状态置为 DEGRADED；"
                    + "请核对 Redis 库存键与状态哨兵，不得从 MySQL 全量回灌已有缓存", e);
        }
    }

    private void initializeFreshDatabase() {
        try {
            if (orderQueryGateway.hasAnyOrders() || stockRestoreTaskGateway.hasAnyTasks()) {
                degrade("UNINITIALIZED 状态下发现存量订单或补偿任务，拒绝全量库存初始化");
                return;
            }

            stockGateway.setCacheStatus(StockCacheStatus.DEGRADED);
            List<Long> activeProductIds = productRepository.queryAllActiveProductIds();
            for (Long productId : activeProductIds) {
                Integer stock = productRepository.queryStockByProductId(productId);
                if (stock == null) {
                    throw new IllegalStateException("首次库存初始化时商品库存不存在: productId=" + productId);
                }
                stockGateway.initializeStockCache(productId, stock);
            }

            stockCacheStateGateway.setStatus(StockCacheStatus.READY);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronizationAdapter() {
                @Override
                public void afterCommit() {
                    try {
                        stockGateway.setCacheStatus(StockCacheStatus.READY);
                    } catch (RuntimeException e) {
                        // Redis 保持 DEGRADED；即使 MySQL 已 READY，也不会开放库存操作。
                        log.error("首次初始化提交后写入 Redis READY 哨兵失败，库存操作仍保持熔断", e);
                    }
                }
            });
            log.info("全新数据库库存缓存初始化完成: activeProducts={}", activeProductIds.size());
        } catch (RuntimeException e) {
            degradeAfterFailure(e);
            log.error("全新数据库商品库存缓存首次初始化失败，已尝试熔断库存操作；请检查 Redis 与 MySQL 状态", e);
        }
    }

    private void validateExistingCache() {
        Set<Long> requiredProductIds = new LinkedHashSet<>();
        requiredProductIds.addAll(productRepository.queryAllActiveProductIds());
        requiredProductIds.addAll(orderQueryGateway.findProductIdsByOrderStatus("CREATED"));
        requiredProductIds.addAll(stockRestoreTaskGateway.findProductIdsNotDone());

        StockCacheStatus redisStatus = stockGateway.getCacheStatus();
        if (redisStatus == StockCacheStatus.DEGRADED) {
            degrade("Redis 库存状态哨兵为 DEGRADED，拒绝自动恢复");
            return;
        }

        for (Long productId : requiredProductIds) {
            if (!stockGateway.hasStockKey(productId)) {
                degrade("Redis 库存键缺失，拒绝从 MySQL 自动回灌: productId=" + productId);
                return;
            }
        }

        if (!stockGateway.hasCacheStatusKey()) {
            // 兼容旧版本 Redis：仅在全部必要库存键已验证存在后补写 READY 哨兵。
            stockGateway.setCacheStatus(StockCacheStatus.READY);
        } else if (redisStatus != StockCacheStatus.READY) {
            degrade("Redis 库存状态哨兵不是 READY，拒绝库存操作");
            return;
        }

        log.info("Redis 库存缓存完整性检查通过: requiredProducts={}", requiredProductIds.size());
    }

    private void degrade(String reason) {
        log.error("{}", reason);
        RuntimeException failure = null;
        try {
            stockGateway.setCacheStatus(StockCacheStatus.DEGRADED);
        } catch (RuntimeException e) {
            failure = e;
        }
        try {
            stockCacheStateGateway.setStatus(StockCacheStatus.DEGRADED);
        } catch (RuntimeException e) {
            if (failure == null) {
                failure = e;
            } else {
                failure.addSuppressed(e);
            }
        }
        if (failure != null) {
            log.error("库存缓存降级状态未能完整写入", failure);
        }
    }

    private void degradeAfterFailure(RuntimeException original) {
        try {
            stockGateway.setCacheStatus(StockCacheStatus.DEGRADED);
        } catch (RuntimeException redisFailure) {
            original.addSuppressed(redisFailure);
            log.error("写入 Redis DEGRADED 哨兵失败；Redis 不可用时库存操作仍会失败", redisFailure);
        }
        try {
            stockCacheStateGateway.setStatus(StockCacheStatus.DEGRADED);
        } catch (RuntimeException databaseFailure) {
            original.addSuppressed(databaseFailure);
            log.error("持久化库存 DEGRADED 状态失败", databaseFailure);
        }
    }
}
