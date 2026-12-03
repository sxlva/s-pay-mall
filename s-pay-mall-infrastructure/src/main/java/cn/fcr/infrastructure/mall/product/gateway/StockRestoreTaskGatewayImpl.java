package cn.fcr.infrastructure.mall.product.gateway;

import cn.fcr.domain.mall.product.gateway.IStockRestoreTaskGateway;
import cn.fcr.domain.mall.product.model.entity.StockRestoreTask;
import cn.fcr.infrastructure.dao.mall.IStockRestoreTaskDao;
import cn.fcr.infrastructure.dao.mall.po.StockRestoreTaskPO;
import org.springframework.stereotype.Repository;

import javax.annotation.Resource;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 库存恢复任务网关实现。
 *
 * @author 傅崇睿
 */
@Repository
public class StockRestoreTaskGatewayImpl implements IStockRestoreTaskGateway {

    @Resource
    private IStockRestoreTaskDao stockRestoreTaskDao;

    @Override
    public void createTask(StockRestoreTask task) {
        StockRestoreTaskPO po = new StockRestoreTaskPO();
        po.setTaskId(task.getTaskId());
        po.setOrderNo(task.getOrderNo());
        po.setOrderItemId(task.getOrderItemId());
        po.setProductId(task.getProductId());
        po.setQuantity(task.getQuantity());
        if (stockRestoreTaskDao.insert(po) != 1) {
            throw new IllegalStateException("创建库存恢复任务失败: orderItemId=" + task.getOrderItemId());
        }
    }

    @Override
    public List<StockRestoreTask> findDueTasks(int limit, String orderNo) {
        return stockRestoreTaskDao.findDueTasks(limit, orderNo).stream()
                .map(task -> StockRestoreTask.builder()
                        .taskId(task.getTaskId())
                        .orderNo(task.getOrderNo())
                        .orderItemId(task.getOrderItemId())
                        .productId(task.getProductId())
                        .quantity(task.getQuantity())
                        .retryCount(task.getRetryCount())
                        .build())
                .collect(Collectors.toList());
    }

    @Override
    public boolean claim(String taskId, String ownerToken, int leaseSeconds) {
        return stockRestoreTaskDao.claim(taskId, ownerToken, leaseSeconds) == 1;
    }

    @Override
    public boolean markDone(String taskId, String ownerToken) {
        return stockRestoreTaskDao.markDone(taskId, ownerToken) == 1;
    }

    @Override
    public boolean scheduleRetry(String taskId, String ownerToken, long retryDelaySeconds, String error) {
        String safeError = error == null ? "unknown error" : error;
        if (safeError.length() > 1000) {
            safeError = safeError.substring(0, 1000);
        }
        return stockRestoreTaskDao.scheduleRetry(taskId, ownerToken, retryDelaySeconds, safeError) == 1;
    }

    @Override
    public List<Long> findProductIdsNotDone() {
        return stockRestoreTaskDao.findProductIdsNotDone();
    }

    @Override
    public List<String> findDoneTaskIdsBefore(int limit) {
        return stockRestoreTaskDao.findDoneTaskIdsBefore(limit);
    }

    @Override
    public boolean hasAnyTasks() {
        return stockRestoreTaskDao.hasAnyTasks();
    }
}
