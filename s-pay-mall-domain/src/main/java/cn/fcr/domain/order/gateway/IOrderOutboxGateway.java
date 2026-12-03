package cn.fcr.domain.order.gateway;

import cn.fcr.domain.order.model.entity.OrderOutboxEventEntity;

import java.util.List;

/**
 * 订单事件 Outbox 持久化网关。
 *
 * @author 傅崇睿
 */
public interface IOrderOutboxGateway {

    /**
     * 在支付事务中持久化支付成功事件。
     *
     * @param event 领域事件
     */
    void createPaySuccessEvent(OrderOutboxEventEntity event);

    /**
     * 查询到期或处理租约已过期的事件。
     *
     * @param limit 批次上限
     * @return 待处理事件
     */
    List<OrderOutboxEventEntity> findDueEvents(int limit);

    /**
     * 以 owner token 条件领取事件。
     *
     * @param eventId 事件 ID
     * @param ownerToken 当前处理者令牌
     * @param leaseSeconds 租约秒数
     * @return 是否领取成功
     */
    boolean claim(String eventId, String ownerToken, int leaseSeconds);

    /**
     * 以当前处理者令牌标记事件投递完成。
     *
     * @param eventId 事件 ID
     * @param ownerToken 当前处理者令牌
     * @return 是否更新成功
     */
    boolean markDone(String eventId, String ownerToken);

    /**
     * 以当前处理者令牌安排下一次重试。
     *
     * @param eventId 事件 ID
     * @param ownerToken 当前处理者令牌
     * @param retryDelaySeconds 重试延迟秒数
     * @param error 最近一次错误
     * @return 是否更新成功
     */
    boolean scheduleRetry(String eventId, String ownerToken, long retryDelaySeconds, String error);
}
