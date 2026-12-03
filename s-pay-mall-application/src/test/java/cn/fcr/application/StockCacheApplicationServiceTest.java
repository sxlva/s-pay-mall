package cn.fcr.application;

import cn.fcr.domain.mall.product.adapter.repository.IProductRepository;
import cn.fcr.domain.mall.product.gateway.IStockCacheStateGateway;
import cn.fcr.domain.mall.product.gateway.IStockGateway;
import cn.fcr.domain.mall.product.gateway.IStockRestoreTaskGateway;
import cn.fcr.domain.mall.product.model.valobj.StockCacheStatus;
import cn.fcr.domain.order.gateway.IMallOrderQueryGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Arrays;
import java.util.Collections;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StockCacheApplicationServiceTest {

    @Mock
    private IProductRepository productRepository;
    @Mock
    private IMallOrderQueryGateway orderQueryGateway;
    @Mock
    private IStockRestoreTaskGateway taskGateway;
    @Mock
    private IStockCacheStateGateway cacheStateGateway;
    @Mock
    private IStockGateway stockGateway;

    private StockCacheApplicationService service;

    @BeforeEach
    void setUp() {
        service = new StockCacheApplicationService(productRepository, orderQueryGateway,
                taskGateway, cacheStateGateway, stockGateway);
    }

    @Test
    void readyCacheWithMissingSentinelValidatesKeysWithoutOverwritingStock() {
        when(cacheStateGateway.getStatus()).thenReturn(StockCacheStatus.READY);
        when(productRepository.queryAllActiveProductIds()).thenReturn(Collections.singletonList(1L));
        when(orderQueryGateway.findProductIdsByOrderStatus("CREATED")).thenReturn(Collections.singletonList(2L));
        when(taskGateway.findProductIdsNotDone()).thenReturn(Collections.singletonList(3L));
        when(stockGateway.getCacheStatus()).thenReturn(null);
        when(stockGateway.hasStockKey(1L)).thenReturn(true);
        when(stockGateway.hasStockKey(2L)).thenReturn(true);
        when(stockGateway.hasStockKey(3L)).thenReturn(true);
        when(stockGateway.hasCacheStatusKey()).thenReturn(false);

        service.initializeOrValidate();

        verify(stockGateway).setCacheStatus(StockCacheStatus.READY);
        verify(stockGateway, never()).initializeStockCache(1L, 0);
        verify(cacheStateGateway, never()).setStatus(StockCacheStatus.DEGRADED);
    }

    @Test
    void readyCacheWithMissingRequiredKeyDegradesWithoutDatabaseBackfill() {
        when(cacheStateGateway.getStatus()).thenReturn(StockCacheStatus.READY);
        when(productRepository.queryAllActiveProductIds()).thenReturn(Collections.singletonList(1L));
        when(orderQueryGateway.findProductIdsByOrderStatus("CREATED")).thenReturn(Collections.emptyList());
        when(taskGateway.findProductIdsNotDone()).thenReturn(Collections.emptyList());
        when(stockGateway.getCacheStatus()).thenReturn(StockCacheStatus.READY);
        when(stockGateway.hasStockKey(1L)).thenReturn(false);

        service.initializeOrValidate();

        verify(stockGateway).setCacheStatus(StockCacheStatus.DEGRADED);
        verify(cacheStateGateway).setStatus(StockCacheStatus.DEGRADED);
        verify(stockGateway, never()).initializeStockCache(1L, 0);
    }

    @Test
    void uninitializedDatabaseInitializesOnlyWhenNoOrdersOrTasksExist() {
        when(cacheStateGateway.getStatus()).thenReturn(StockCacheStatus.UNINITIALIZED);
        when(orderQueryGateway.hasAnyOrders()).thenReturn(false);
        when(taskGateway.hasAnyTasks()).thenReturn(false);
        when(productRepository.queryAllActiveProductIds()).thenReturn(Arrays.asList(1L, 2L));
        when(productRepository.queryStockByProductId(1L)).thenReturn(4);
        when(productRepository.queryStockByProductId(2L)).thenReturn(8);

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.initializeOrValidate();
            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(synchronization -> synchronization.afterCommit());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        InOrder order = inOrder(stockGateway, productRepository, cacheStateGateway);
        order.verify(stockGateway).setCacheStatus(StockCacheStatus.DEGRADED);
        order.verify(stockGateway).initializeStockCache(1L, 4);
        order.verify(stockGateway).initializeStockCache(2L, 8);
        order.verify(cacheStateGateway).setStatus(StockCacheStatus.READY);
        order.verify(stockGateway).setCacheStatus(StockCacheStatus.READY);
    }

    @Test
    void uninitializedDatabaseWithExistingOrdersIsDegraded() {
        when(cacheStateGateway.getStatus()).thenReturn(StockCacheStatus.UNINITIALIZED);
        when(orderQueryGateway.hasAnyOrders()).thenReturn(true);

        service.initializeOrValidate();

        verify(stockGateway).setCacheStatus(StockCacheStatus.DEGRADED);
        verify(cacheStateGateway).setStatus(StockCacheStatus.DEGRADED);
        verify(productRepository, never()).queryAllActiveProductIds();
    }

    @Test
    void degradedDatabaseStateKeepsRedisDegradedWithoutReadingInventory() {
        when(cacheStateGateway.getStatus()).thenReturn(StockCacheStatus.DEGRADED);

        service.initializeOrValidate();

        verify(stockGateway).setCacheStatus(StockCacheStatus.DEGRADED);
        verify(productRepository, never()).queryAllActiveProductIds();
        verify(orderQueryGateway, never()).findProductIdsByOrderStatus("CREATED");
        verify(taskGateway, never()).findProductIdsNotDone();
    }

    @Test
    void degradedRedisSentinelDegradesDatabaseWithoutCheckingOrBackfillingKeys() {
        when(cacheStateGateway.getStatus()).thenReturn(StockCacheStatus.READY);
        when(productRepository.queryAllActiveProductIds()).thenReturn(Collections.emptyList());
        when(orderQueryGateway.findProductIdsByOrderStatus("CREATED")).thenReturn(Collections.emptyList());
        when(taskGateway.findProductIdsNotDone()).thenReturn(Collections.emptyList());
        when(stockGateway.getCacheStatus()).thenReturn(StockCacheStatus.DEGRADED);

        service.initializeOrValidate();

        verify(stockGateway).setCacheStatus(StockCacheStatus.DEGRADED);
        verify(cacheStateGateway).setStatus(StockCacheStatus.DEGRADED);
        verify(stockGateway, never()).hasStockKey(anyLong());
        verify(stockGateway, never()).initializeStockCache(anyLong(), anyInt());
    }

    @Test
    void uninitializedDatabaseWithOnlyRestoreTasksIsDegraded() {
        when(cacheStateGateway.getStatus()).thenReturn(StockCacheStatus.UNINITIALIZED);
        when(orderQueryGateway.hasAnyOrders()).thenReturn(false);
        when(taskGateway.hasAnyTasks()).thenReturn(true);

        service.initializeOrValidate();

        verify(stockGateway).setCacheStatus(StockCacheStatus.DEGRADED);
        verify(cacheStateGateway).setStatus(StockCacheStatus.DEGRADED);
        verify(productRepository, never()).queryAllActiveProductIds();
    }

    @Test
    void missingStockKeyReferencedByRestoreTaskDegradesWithoutBackfill() {
        when(cacheStateGateway.getStatus()).thenReturn(StockCacheStatus.READY);
        when(productRepository.queryAllActiveProductIds()).thenReturn(Collections.emptyList());
        when(orderQueryGateway.findProductIdsByOrderStatus("CREATED")).thenReturn(Collections.emptyList());
        when(taskGateway.findProductIdsNotDone()).thenReturn(Collections.singletonList(7L));
        when(stockGateway.getCacheStatus()).thenReturn(StockCacheStatus.READY);
        when(stockGateway.hasStockKey(7L)).thenReturn(false);

        service.initializeOrValidate();

        verify(stockGateway).setCacheStatus(StockCacheStatus.DEGRADED);
        verify(cacheStateGateway).setStatus(StockCacheStatus.DEGRADED);
        verify(stockGateway, never()).initializeStockCache(anyLong(), anyInt());
    }

    @Test
    void cacheValidationFailureAttemptsToDegradeBothStores() {
        when(cacheStateGateway.getStatus()).thenReturn(StockCacheStatus.READY);
        when(productRepository.queryAllActiveProductIds())
                .thenThrow(new IllegalStateException("database unavailable"));

        service.initializeOrValidate();

        verify(stockGateway).setCacheStatus(StockCacheStatus.DEGRADED);
        verify(cacheStateGateway).setStatus(StockCacheStatus.DEGRADED);
        verify(stockGateway, never()).initializeStockCache(anyLong(), anyInt());
    }
}
