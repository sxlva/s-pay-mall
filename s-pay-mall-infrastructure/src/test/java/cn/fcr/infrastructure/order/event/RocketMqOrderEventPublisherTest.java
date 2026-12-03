package cn.fcr.infrastructure.order.event;

import cn.fcr.domain.order.adapter.event.PaySuccessMessageEvent;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RocketMqOrderEventPublisherTest {

    @Test
    void nonSendOkBrokerResultIsTreatedAsFailure() {
        RocketMQTemplate template = mock(RocketMQTemplate.class);
        SendResult result = mock(SendResult.class);
        when(result.getSendStatus()).thenReturn(SendStatus.FLUSH_DISK_TIMEOUT);
        when(template.syncSend(eq(PaySuccessMessageEvent.TOPIC), any(Message.class), eq(3000L)))
                .thenReturn(result);
        RocketMqOrderEventPublisher publisher = new RocketMqOrderEventPublisher(template);
        PaySuccessMessageEvent.PaySuccessMessage message =
                PaySuccessMessageEvent.PaySuccessMessage.builder()
                        .eventId("event-1")
                        .orderNo("ORD-1")
                        .build();

        assertThrows(IllegalStateException.class, () -> publisher.publishPaySuccess(message));
    }
}
