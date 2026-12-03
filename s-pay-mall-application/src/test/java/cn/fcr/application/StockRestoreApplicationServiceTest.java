package cn.fcr.application;

import cn.fcr.domain.mall.product.gateway.IStockCacheStateGateway;
import cn.fcr.domain.mall.product.gateway.IStockGateway;
import cn.fcr.domain.mall.product.gateway.IStockRestoreTaskGateway;
import cn.fcr.domain.mall.product.model.entity.StockRestoreTask;
import cn.fcr.domain.mall.product.model.valobj.StockCacheStatus;
import cn.fcr.domain.mall.product.model.valobj.StockRestoreResult;
import cn.fcr.domain.order.model.entity.OrderEntity;
import cn.fcr.domain.order.model.entity.OrderItemEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StockRestoreApplicationServiceTest {

    @Mock
    private IStockRestoreTaskGateway taskGateway;
    @Mock
    private IStockCacheStateGateway cacheStateGateway;
    @Mock
    private IStockGateway stockGateway;

    private StockRestoreApplicationService service;

    @BeforeEach
    void setUp() {
        service = new StockRestoreApplicationService(taskGateway, cacheStateGateway, stockGateway);
    }

    @Test
    void createTasksWritesOneTaskPerOrderItem() {
        OrderEntity order = OrderEntity.builder()
                .orderNo("ORD_TEST")
                .items(Collections.singletonList(OrderItemEntity.builder()
                        .id(11L).productId(22L).quantity(3).build()))
                .build();

        service.createTasks(order);

        verify(taskGateway).createTask(org.mockito.ArgumentMatchers.argThat(task ->
                "ORD_TEST".equals(task.getOrderNo())
                        && Long.valueOf(11L).equals(task.getOrderItemId())
                        && Long.valueOf(22L).equals(task.getProductId())
                        && Integer.valueOf(3).equals(task.getQuantity())));
    }

    @Test
    void successfulRestoreUsesRedisOwnerThenConditionalDatabaseClaimAndDone() {
        StockRestoreTask task = task();
        when(taskGateway.findDueTasks(100, null)).thenReturn(Collections.singletonList(task));
        when(cacheStateGateway.getStatus()).thenReturn(StockCacheStatus.READY);
        when(stockGateway.getCacheStatus()).thenReturn(StockCacheStatus.READY);
        when(stockGateway.acquireStockRestoreTask(anyString(), any(), anyString(), anyInt()))
                .thenReturn(StockRestoreResult.ACQUIRED);
        when(taskGateway.claim(anyString(), anyString(), anyInt())).thenReturn(true);
        when(stockGateway.restoreStockForTask(anyString(), any(), any(), anyString()))
                .thenReturn(StockRestoreResult.RESTORED);
        when(taskGateway.markDone(anyString(), anyString())).thenReturn(true);

        service.processPendingTasks();

        InOrder order = inOrder(stockGateway, taskGateway);
        order.verify(stockGateway).acquireStockRestoreTask(anyString(), any(), anyString(), anyInt());
        order.verify(taskGateway).claim(anyString(), anyString(), anyInt());
        order.verify(stockGateway).restoreStockForTask(anyString(), any(), any(), anyString());
        order.verify(taskGateway).markDone(anyString(), anyString());
    }

    @Test
    void redisFailureSchedulesRetryInsteadOfLosingTask() {
        StockRestoreTask task = task();
        when(taskGateway.findDueTasks(100, null)).thenReturn(Collections.singletonList(task));
        when(cacheStateGateway.getStatus()).thenReturn(StockCacheStatus.READY);
        when(stockGateway.getCacheStatus()).thenReturn(StockCacheStatus.READY);
        when(stockGateway.acquireStockRestoreTask(anyString(), any(), anyString(), anyInt()))
                .thenReturn(StockRestoreResult.ACQUIRED);
        when(taskGateway.claim(anyString(), anyString(), anyInt())).thenReturn(true);
        when(stockGateway.restoreStockForTask(anyString(), any(), any(), anyString()))
                .thenThrow(new IllegalStateException("Redis unavailable"));
        when(taskGateway.scheduleRetry(anyString(), anyString(), anyLong(), anyString())).thenReturn(true);

        service.processPendingTasks();

        verify(stockGateway).releaseStockRestoreTask(anyString(), anyString());
        verify(taskGateway).scheduleRetry(anyString(), anyString(), anyLong(), anyString());
        verify(taskGateway, never()).markDone(anyString(), anyString());
    }

    @Test
    void invalidOwnerCannotCompleteOrRetryTask() {
        StockRestoreTask task = task();
        when(taskGateway.findDueTasks(100, null)).thenReturn(Collections.singletonList(task));
        when(cacheStateGateway.getStatus()).thenReturn(StockCacheStatus.READY);
        when(stockGateway.getCacheStatus()).thenReturn(StockCacheStatus.READY);
        when(stockGateway.acquireStockRestoreTask(anyString(), any(), anyString(), anyInt()))
                .thenReturn(StockRestoreResult.INVALID_OWNER);

        service.processPendingTasks();

        verify(taskGateway, never()).claim(anyString(), anyString(), anyInt());
        verify(taskGateway, never()).markDone(anyString(), anyString());
        verify(taskGateway, never()).scheduleRetry(anyString(), anyString(), anyLong(), anyString());
    }

    @Test
    void existingRedisDoneMarkerCompletesDatabaseTaskWithoutAddingStockAgain() {
        StockRestoreTask task = task();
        when(taskGateway.findDueTasks(100, null)).thenReturn(Collections.singletonList(task));
        when(cacheStateGateway.getStatus()).thenReturn(StockCacheStatus.READY);
        when(stockGateway.getCacheStatus()).thenReturn(StockCacheStatus.READY);
        when(stockGateway.acquireStockRestoreTask(anyString(), any(), anyString(), anyInt()))
                .thenReturn(StockRestoreResult.ALREADY_DONE);
        when(taskGateway.claim(anyString(), anyString(), anyInt())).thenReturn(true);
        when(taskGateway.markDone(anyString(), anyString())).thenReturn(true);

        service.processPendingTasks();

        verify(taskGateway).markDone(anyString(), anyString());
        verify(stockGateway, never()).restoreStockForTask(anyString(), any(), any(), anyString());
    }

    private StockRestoreTask task() {
        return StockRestoreTask.builder()
                .taskId("task-1")
                .orderNo("order-1")
                .orderItemId(1L)
                .productId(2L)
                .quantity(3)
                .retryCount(0)
                .build();
    }
}
