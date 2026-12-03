package cn.fcr.application;

import cn.fcr.domain.order.adapter.event.IOrderEventPublisher;
import cn.fcr.domain.order.adapter.event.PaySuccessMessageEvent;
import cn.fcr.domain.order.gateway.IOrderOutboxGateway;
import cn.fcr.domain.order.model.entity.OrderOutboxEventEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collections;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

@ExtendWith(MockitoExtension.class)
class OrderOutboxApplicationServiceTest {

    @Mock
    private IOrderOutboxGateway outboxGateway;
    @Mock
    private IOrderEventPublisher eventPublisher;

    @Test
    void successfullyPublishedEventIsMarkedDone() {
        OrderOutboxEventEntity event = event(0);
        OrderOutboxApplicationService service = new OrderOutboxApplicationService(outboxGateway, eventPublisher);
        when(outboxGateway.findDueEvents(100)).thenReturn(Collections.singletonList(event));
        when(outboxGateway.claim(eq("event-1"), anyString(), eq(120))).thenReturn(true);
        when(outboxGateway.markDone(eq("event-1"), anyString())).thenReturn(true);

        service.dispatchDueEvents();

        verify(eventPublisher).publishPaySuccess(event.getMessage());
        verify(outboxGateway).markDone(eq("event-1"), anyString());
        verify(outboxGateway, never()).scheduleRetry(anyString(), anyString(), eq(5L), anyString());
    }

    @Test
    void failedPublishSchedulesRetryAndKeepsEventPending() {
        OrderOutboxEventEntity event = event(0);
        OrderOutboxApplicationService service = new OrderOutboxApplicationService(outboxGateway, eventPublisher);
        when(outboxGateway.findDueEvents(100)).thenReturn(Collections.singletonList(event));
        when(outboxGateway.claim(eq("event-1"), anyString(), eq(120))).thenReturn(true);
        org.mockito.Mockito.doThrow(new IllegalStateException("broker unavailable"))
                .when(eventPublisher).publishPaySuccess(event.getMessage());
        when(outboxGateway.scheduleRetry(eq("event-1"), anyString(), eq(5L), eq("broker unavailable")))
                .thenReturn(true);

        service.dispatchDueEvents();

        verify(outboxGateway).scheduleRetry(eq("event-1"), anyString(), eq(5L), eq("broker unavailable"));
        verify(outboxGateway, never()).markDone(anyString(), anyString());
    }

    @Test
    void failedClaimDoesNotPublishEvent() {
        OrderOutboxEventEntity event = event(0);
        OrderOutboxApplicationService service = new OrderOutboxApplicationService(outboxGateway, eventPublisher);
        when(outboxGateway.findDueEvents(100)).thenReturn(Collections.singletonList(event));
        when(outboxGateway.claim(eq("event-1"), anyString(), eq(120))).thenReturn(false);

        assertDoesNotThrow(service::dispatchDueEvents);

        verify(eventPublisher, never()).publishPaySuccess(any(PaySuccessMessageEvent.PaySuccessMessage.class));
    }

    @Test
    void brokerAcceptedEventWithFailedDoneUpdateIsLeftForLeaseBasedRedelivery() {
        OrderOutboxEventEntity event = event(0);
        OrderOutboxApplicationService service = new OrderOutboxApplicationService(outboxGateway, eventPublisher);
        when(outboxGateway.findDueEvents(100)).thenReturn(Collections.singletonList(event));
        when(outboxGateway.claim(eq("event-1"), anyString(), eq(120))).thenReturn(true);
        when(outboxGateway.markDone(eq("event-1"), anyString())).thenReturn(false);

        service.dispatchDueEvents();

        verify(eventPublisher).publishPaySuccess(event.getMessage());
        verify(outboxGateway).markDone(eq("event-1"), anyString());
        verify(outboxGateway, never()).scheduleRetry(anyString(), anyString(), eq(5L), anyString());
    }

    private OrderOutboxEventEntity event(int retryCount) {
        PaySuccessMessageEvent.PaySuccessMessage message =
                PaySuccessMessageEvent.PaySuccessMessage.builder()
                        .eventId("event-1")
                        .orderNo("ORD-1")
                        .tradeNo("TRADE-1")
                        .build();
        return OrderOutboxEventEntity.builder()
                .eventId("event-1")
                .eventType("PAY_SUCCESS")
                .topic(PaySuccessMessageEvent.TOPIC)
                .aggregateId("ORD-1")
                .message(message)
                .retryCount(retryCount)
                .build();
    }
}
