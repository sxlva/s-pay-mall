package cn.fcr.application;

import cn.fcr.domain.mall.product.gateway.IStockCacheStateGateway;
import cn.fcr.domain.mall.product.gateway.IStockGateway;
import cn.fcr.domain.mall.product.gateway.IStockRestoreTaskGateway;
import cn.fcr.domain.mall.product.model.entity.StockRestoreTask;
import cn.fcr.domain.mall.product.model.valobj.StockCacheStatus;
import cn.fcr.domain.mall.product.model.valobj.StockRestoreResult;
import cn.fcr.domain.order.model.entity.OrderEntity;
import cn.fcr.domain.order.model.entity.OrderItemEntity;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * 订单取消库存补偿任务的创建与处理编排。
 *
 * @author 傅崇睿
 */
@Slf4j
@Service
public class StockRestoreApplicationService {

    private static final int BATCH_SIZE = 100;
    private static final int LEASE_SECONDS = 120;
    private static final long INITIAL_RETRY_SECONDS = 5;
    private static final long MAX_RETRY_SECONDS = 900;

    private final IStockRestoreTaskGateway taskGateway;
    private final IStockCacheStateGateway cacheStateGateway;
    private final IStockGateway stockGateway;

    public StockRestoreApplicationService(IStockRestoreTaskGateway taskGateway,
                                          IStockCacheStateGateway cacheStateGateway,
                                          IStockGateway stockGateway) {
        this.taskGateway = taskGateway;
        this.cacheStateGateway = cacheStateGateway;
        this.stockGateway = stockGateway;
    }

    /**
     * 在订单取消事务中为每个订单项写入一条持久化补偿任务。
     *
     * @param order 已取消订单
     */
    @Transactional(rollbackFor = Exception.class)
    public void createTasks(OrderEntity order) {
        if (order == null || order.getItems().isEmpty()) {
            throw new IllegalStateException("取消订单缺少订单项，无法创建库存恢复任务");
        }
        for (OrderItemEntity item : order.getItems()) {
            if (item.getId() == null || item.getProductId() == null
                    || item.getQuantity() == null || item.getQuantity() <= 0) {
                throw new IllegalStateException("订单项库存恢复数据不完整: orderNo=" + order.getOrderNo());
            }
            taskGateway.createTask(StockRestoreTask.builder()
                    .taskId(UUID.randomUUID().toString())
                    .orderNo(order.getOrderNo())
                    .orderItemId(item.getId())
                    .productId(item.getProductId())
                    .quantity(item.getQuantity())
                    .build());
        }
    }

    /**
     * 立即尝试处理指定订单的任务；失败任务仍由定时扫描重试。
     *
     * @param orderNo 订单号
     */
    public void processOrder(String orderNo) {
        process(taskGateway.findDueTasks(BATCH_SIZE, orderNo));
    }

    /**
     * 处理到期任务批次。
     */
    public void processPendingTasks() {
        process(taskGateway.findDueTasks(BATCH_SIZE, null));
    }

    /**
     * 清理长期已完成任务的 Redis 幂等标记；MySQL DONE 状态保留为最终事实。
     */
    public void cleanupDoneMarkers() {
        List<String> taskIds = taskGateway.findDoneTaskIdsBefore(BATCH_SIZE);
        for (String taskId : taskIds) {
            stockGateway.removeStockRestoreDoneMarker(taskId);
        }
    }

    private void process(List<StockRestoreTask> tasks) {
        if (tasks.isEmpty()) {
            return;
        }
        if (cacheStateGateway.getStatus() != StockCacheStatus.READY
                || stockGateway.getCacheStatus() != StockCacheStatus.READY) {
            markCacheDegraded("库存缓存非 READY 状态，暂停库存恢复任务: count=" + tasks.size());
            return;
        }

        for (StockRestoreTask task : tasks) {
            processTask(task);
        }
    }

    private void processTask(StockRestoreTask task) {
        String ownerToken = UUID.randomUUID().toString();
        StockRestoreResult acquisition;
        try {
            acquisition = stockGateway.acquireStockRestoreTask(
                    task.getTaskId(), task.getProductId(), ownerToken, LEASE_SECONDS);
        } catch (RuntimeException e) {
            releaseLeaseBestEffort(task, ownerToken, e);
            log.error("库存恢复 Redis 租约获取失败，任务保持待处理或等待当前租约过期: taskId={}",
                    task.getTaskId(), e);
            return;
        }

        if (acquisition == StockRestoreResult.CACHE_DEGRADED) {
            markCacheDegraded("库存恢复发现 Redis 状态异常或库存键缺失");
            log.error("库存恢复发现 Redis 状态异常或库存键缺失，已熔断: taskId={}, productId={}",
                    task.getTaskId(), task.getProductId());
            return;
        }
        if (acquisition == StockRestoreResult.INVALID_OWNER) {
            return;
        }

        // 先获得 Redis 租约，再以 MySQL 条件更新确立持久化处理者，避免过期旧执行者抢先写入。
        boolean claimed;
        try {
            claimed = taskGateway.claim(task.getTaskId(), ownerToken, LEASE_SECONDS);
        } catch (RuntimeException e) {
            if (acquisition == StockRestoreResult.ACQUIRED) {
                releaseLeaseBestEffort(task, ownerToken, e);
            }
            log.error("库存恢复 MySQL 条件领取失败，任务将等待后续扫描: taskId={}", task.getTaskId(), e);
            return;
        }
        if (!claimed) {
            if (acquisition == StockRestoreResult.ACQUIRED) {
                releaseLeaseBestEffort(task, ownerToken, null);
            }
            return;
        }

        if (acquisition == StockRestoreResult.ALREADY_DONE) {
            try {
                completeTask(task, ownerToken);
            } catch (RuntimeException e) {
                log.error("Redis DONE 标记已存在，但 MySQL 任务完成状态更新失败: taskId={}",
                        task.getTaskId(), e);
            }
            return;
        }

        try {
            StockRestoreResult result = stockGateway.restoreStockForTask(
                    task.getTaskId(), task.getProductId(), task.getQuantity(), ownerToken);
            if (result == StockRestoreResult.RESTORED || result == StockRestoreResult.ALREADY_DONE) {
                completeTask(task, ownerToken);
            } else if (result == StockRestoreResult.CACHE_DEGRADED) {
                markCacheDegraded("库存恢复 Lua 检测到缓存异常");
                releaseLeaseBestEffort(task, ownerToken, null);
                log.error("库存恢复 Lua 检测到缓存异常，已熔断: taskId={}", task.getTaskId());
            } else {
                log.warn("库存恢复执行者已失去 Redis 租约，等待任务租约过期后重试: taskId={}",
                        task.getTaskId());
            }
        } catch (RuntimeException e) {
            scheduleRetry(task, ownerToken, e);
        }
    }

    private void completeTask(StockRestoreTask task, String ownerToken) {
        if (!taskGateway.markDone(task.getTaskId(), ownerToken)) {
            log.warn("Redis 库存恢复已完成，但 MySQL 任务租约已失效；后续领取将读取 Redis DONE 标记: taskId={}",
                    task.getTaskId());
        }
    }

    private void scheduleRetry(StockRestoreTask task, String ownerToken, RuntimeException error) {
        try {
            releaseLeaseBestEffort(task, ownerToken, error);
            int retryCount = task.getRetryCount() == null ? 0 : task.getRetryCount();
            long delaySeconds = Math.min(INITIAL_RETRY_SECONDS << Math.min(retryCount, 8), MAX_RETRY_SECONDS);
            boolean scheduled = taskGateway.scheduleRetry(task.getTaskId(), ownerToken,
                    delaySeconds, error.getMessage());
            if (!scheduled) {
                log.warn("库存恢复失败后任务租约已失效，保留当前任务状态等待过期重领: taskId={}",
                        task.getTaskId());
            } else {
                log.error("库存恢复失败，任务已安排重试: taskId={}, retryInSeconds={}",
                        task.getTaskId(), delaySeconds, error);
            }
        } catch (RuntimeException retryError) {
            error.addSuppressed(retryError);
            log.error("库存恢复及重试状态写入均失败，等待任务租约超时后重领: taskId={}",
                    task.getTaskId(), error);
        }
    }

    private void releaseLeaseBestEffort(StockRestoreTask task, String ownerToken, RuntimeException original) {
        try {
            stockGateway.releaseStockRestoreTask(task.getTaskId(), ownerToken);
        } catch (RuntimeException releaseError) {
            if (original != null) {
                original.addSuppressed(releaseError);
            } else {
                log.warn("释放 Redis 库存恢复租约失败，等待 TTL 自动过期: taskId={}",
                        task.getTaskId(), releaseError);
            }
        }
    }

    private void markCacheDegraded(String reason) {
        RuntimeException failure = null;
        try {
            stockGateway.setCacheStatus(StockCacheStatus.DEGRADED);
        } catch (RuntimeException e) {
            failure = e;
        }
        try {
            cacheStateGateway.setStatus(StockCacheStatus.DEGRADED);
        } catch (RuntimeException e) {
            if (failure == null) {
                failure = e;
            } else {
                failure.addSuppressed(e);
            }
        }
        if (failure == null) {
            log.error("{}; 缓存全局保护已触发", reason);
        } else {
            log.error("{}; 缓存全局保护状态写入异常", reason, failure);
        }
    }
}
