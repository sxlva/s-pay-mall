package cn.fcr.domain.mall.product.gateway;

import cn.fcr.domain.mall.product.model.entity.StockRestoreTask;

import java.util.List;

/**
 * 库存恢复任务持久化网关。
 *
 * @author 傅崇睿
 */
public interface IStockRestoreTaskGateway {

    /**
     * 创建订单项对应的待恢复任务。
     *
     * @param task 库存恢复任务
     */
    void createTask(StockRestoreTask task);

    /**
     * 查询到期任务候选；最终领取仍由条件更新裁决。
     *
     * @param limit   最大条数
     * @param orderNo 可选订单号
     * @return 到期任务
     */
    List<StockRestoreTask> findDueTasks(int limit, String orderNo);

    /**
     * 条件领取任务，包含待处理任务和租约已过期的处理中任务。
     *
     * @param taskId      任务 ID
     * @param ownerToken  本次处理者令牌
     * @param leaseSeconds 租约秒数
     * @return 是否领取成功
     */
    boolean claim(String taskId, String ownerToken, int leaseSeconds);

    /**
     * 仅允许当前有效租约持有者完成任务。
     *
     * @param taskId     任务 ID
     * @param ownerToken 处理者令牌
     * @return 是否完成
     */
    boolean markDone(String taskId, String ownerToken);

    /**
     * 仅允许当前有效租约持有者登记失败并安排重试。
     *
     * @param taskId       任务 ID
     * @param ownerToken   处理者令牌
     * @param retryDelaySeconds 重试延迟秒数
     * @param error        最近错误
     * @return 是否更新成功
     */
    boolean scheduleRetry(String taskId, String ownerToken, long retryDelaySeconds, String error);

    /**
     * 查询仍可能需要 Redis 库存的商品 ID。
     *
     * @return 非 DONE 任务涉及的商品 ID
     */
    List<Long> findProductIdsNotDone();

    /**
     * 查询完成超过保留期的任务 ID，用于清理 Redis 完成标记。
     *
     * @param limit           最大条数
     * @return 可清理任务 ID
     */
    List<String> findDoneTaskIdsBefore(int limit);

    /**
     * 判断是否存在任何补偿任务。
     *
     * @return 存在时为 true
     */
    boolean hasAnyTasks();
}
