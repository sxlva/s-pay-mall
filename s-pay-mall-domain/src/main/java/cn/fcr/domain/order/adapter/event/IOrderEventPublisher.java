package cn.fcr.domain.order.adapter.event;

/**
 * 订单事件发布接口（DDD 解耦），由 Infrastructure 层实现 RocketMQ 等技术细节，
 * 领域层仅依赖此抽象。
 *
 * @author 傅崇睿
 */
public interface IOrderEventPublisher {

    /**
     * 发布 Outbox 中持久化的支付成功事件。
     *
     * @param message 支付成功消息，包含稳定的事件 ID
     */
    void publishPaySuccess(PaySuccessMessageEvent.PaySuccessMessage message);
}
