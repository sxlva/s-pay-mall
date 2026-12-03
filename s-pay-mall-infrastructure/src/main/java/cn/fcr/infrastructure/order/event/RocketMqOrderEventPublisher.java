package cn.fcr.infrastructure.order.event;

import cn.fcr.domain.order.adapter.event.IOrderEventPublisher;
import cn.fcr.domain.order.adapter.event.PaySuccessMessageEvent;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Component;

/**
 * RocketMQ订单事件发布器
 *
 * @author 傅崇睿
 */
@Component
@Slf4j
public class RocketMqOrderEventPublisher implements IOrderEventPublisher {

    private static final long SEND_TIMEOUT_MILLIS = 3000L;

    private final RocketMQTemplate rocketMQTemplate;

    public RocketMqOrderEventPublisher(RocketMQTemplate rocketMQTemplate) {
        this.rocketMQTemplate = rocketMQTemplate;
    }

    @Override
    public void publishPaySuccess(PaySuccessMessageEvent.PaySuccessMessage message) {
        SendResult result = rocketMQTemplate.syncSend(PaySuccessMessageEvent.TOPIC,
                MessageBuilder.withPayload(message).build(), SEND_TIMEOUT_MILLIS);
        if (result == null || result.getSendStatus() != SendStatus.SEND_OK) {
            throw new IllegalStateException("RocketMQ 未确认支付成功事件: eventId="
                    + message.getEventId() + ", orderNo=" + message.getOrderNo()
                    + ", sendStatus=" + (result == null ? null : result.getSendStatus()));
        }
        log.info("支付成功事件已获 RocketMQ SEND_OK 确认: eventId={}, orderNo={}",
                message.getEventId(), message.getOrderNo());
    }
}
