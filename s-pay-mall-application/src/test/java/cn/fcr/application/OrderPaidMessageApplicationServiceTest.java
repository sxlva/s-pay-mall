package cn.fcr.application;

import cn.fcr.domain.order.adapter.event.PaySuccessMessageEvent;
import cn.fcr.domain.order.gateway.IOrderEventIdempotencyGateway;
import cn.fcr.domain.order.model.valobj.OrderEventClaimResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderPaidMessageApplicationServiceTest {

    @Mock
    private IOrderEventIdempotencyGateway idempotencyGateway;
    @Mock
    private OrderApplicationService orderApplicationService;

    @Test
    void completedEventIsHandledAndMarkedDone() {
        OrderPaidMessageApplicationService service = service();
        PaySuccessMessageEvent.PaySuccessMessage message = message("event-1");
        when(idempotencyGateway.claim(eq("event-1"), anyString(), eq(120L)))
                .thenReturn(OrderEventClaimResult.ACQUIRED);
        when(idempotencyGateway.renewLease(eq("event-1"), anyString(), eq(120L))).thenReturn(true);
        when(idempotencyGateway.markDone(eq("event-1"), anyString(), eq(86400L))).thenReturn(true);

        service.handle(message);

        verify(orderApplicationService).paySuccess("ORD-1");
        verify(orderApplicationService).sendPaySuccessNotification("ORD-1");
        ArgumentCaptor<String> ownerToken = ArgumentCaptor.forClass(String.class);
        verify(idempotencyGateway).claim(eq("event-1"), ownerToken.capture(), eq(120L));
        verify(idempotencyGateway, times(2)).renewLease(eq("event-1"), eq(ownerToken.getValue()), eq(120L));
        verify(idempotencyGateway).markDone(eq("event-1"), eq(ownerToken.getValue()), eq(86400L));
    }

    @Test
    void inProgressEventIsRetriedInsteadOfAcknowledged() {
        OrderPaidMessageApplicationService service = service();
        when(idempotencyGateway.claim(eq("event-1"), anyString(), eq(120L)))
                .thenReturn(OrderEventClaimResult.IN_PROGRESS);

        assertThrows(IllegalStateException.class, () -> service.handle(message("event-1")));

        verify(orderApplicationService, never()).paySuccess(anyString());
        verify(orderApplicationService, never()).sendPaySuccessNotification(anyString());
    }

    @Test
    void completedDuplicateIsAcknowledgedWithoutRepeatingBusinessWork() {
        OrderPaidMessageApplicationService service = service();
        when(idempotencyGateway.claim(eq("event-1"), anyString(), eq(120L)))
                .thenReturn(OrderEventClaimResult.ALREADY_DONE);

        service.handle(message("event-1"));

        verify(orderApplicationService, never()).paySuccess(anyString());
        verify(orderApplicationService, never()).sendPaySuccessNotification(anyString());
    }

    @Test
    void leaseLossPreventsFollowingBusinessSideEffects() {
        OrderPaidMessageApplicationService service = service();
        when(idempotencyGateway.claim(eq("event-1"), anyString(), eq(120L)))
                .thenReturn(OrderEventClaimResult.ACQUIRED);
        when(idempotencyGateway.renewLease(eq("event-1"), anyString(), eq(120L)))
                .thenReturn(true, false);
        when(idempotencyGateway.release(eq("event-1"), anyString())).thenReturn(false);

        assertThrows(IllegalStateException.class, () -> service.handle(message("event-1")));

        verify(orderApplicationService).paySuccess("ORD-1");
        verify(orderApplicationService, never()).sendPaySuccessNotification(anyString());
        verify(idempotencyGateway, never()).markDone(anyString(), anyString(), eq(86400L));
    }

    @Test
    void legacyMessageUsesStableCompatibilityKey() {
        OrderPaidMessageApplicationService service = service();
        PaySuccessMessageEvent.PaySuccessMessage message = message(null);
        when(idempotencyGateway.claim(eq("legacy-order-paid:ORD-1"), anyString(), eq(120L)))
                .thenReturn(OrderEventClaimResult.IN_PROGRESS);

        assertThrows(IllegalStateException.class, () -> service.handle(message));

        verify(orderApplicationService, never()).paySuccess(anyString());
    }

    @Test
    void businessFailureReleasesTheClaimedLeaseAndRethrowsOriginalFailure() {
        OrderPaidMessageApplicationService service = service();
        RuntimeException processingFailure = new RuntimeException("processing failed");
        when(idempotencyGateway.claim(eq("event-1"), anyString(), eq(120L)))
                .thenReturn(OrderEventClaimResult.ACQUIRED);
        when(idempotencyGateway.renewLease(eq("event-1"), anyString(), eq(120L))).thenReturn(true);
        when(idempotencyGateway.release(eq("event-1"), anyString())).thenReturn(true);
        doThrow(processingFailure).when(orderApplicationService).paySuccess("ORD-1");

        RuntimeException actual = assertThrows(RuntimeException.class,
                () -> service.handle(message("event-1")));

        assertSame(processingFailure, actual);
        verify(idempotencyGateway).release(eq("event-1"), anyString());
        verify(idempotencyGateway, never()).markDone(anyString(), anyString(), eq(86400L));
        verify(orderApplicationService, never()).sendPaySuccessNotification(anyString());
    }

    @Test
    void releaseFailureIsSuppressedOnTheOriginalProcessingFailure() {
        OrderPaidMessageApplicationService service = service();
        RuntimeException processingFailure = new RuntimeException("processing failed");
        RuntimeException releaseFailure = new RuntimeException("redis release failed");
        when(idempotencyGateway.claim(eq("event-1"), anyString(), eq(120L)))
                .thenReturn(OrderEventClaimResult.ACQUIRED);
        when(idempotencyGateway.renewLease(eq("event-1"), anyString(), eq(120L))).thenReturn(true);
        when(idempotencyGateway.release(eq("event-1"), anyString())).thenThrow(releaseFailure);
        doThrow(processingFailure).when(orderApplicationService).paySuccess("ORD-1");

        RuntimeException actual = assertThrows(RuntimeException.class,
                () -> service.handle(message("event-1")));

        assertSame(processingFailure, actual);
        assertEquals(1, actual.getSuppressed().length);
        assertSame(releaseFailure, actual.getSuppressed()[0]);
    }

    @Test
    void failedDoneTransitionReleasesLeaseAndRequestsRetry() {
        OrderPaidMessageApplicationService service = service();
        when(idempotencyGateway.claim(eq("event-1"), anyString(), eq(120L)))
                .thenReturn(OrderEventClaimResult.ACQUIRED);
        when(idempotencyGateway.renewLease(eq("event-1"), anyString(), eq(120L))).thenReturn(true);
        when(idempotencyGateway.markDone(eq("event-1"), anyString(), eq(86400L))).thenReturn(false);
        when(idempotencyGateway.release(eq("event-1"), anyString())).thenReturn(true);

        assertThrows(IllegalStateException.class, () -> service.handle(message("event-1")));

        verify(orderApplicationService).sendPaySuccessNotification("ORD-1");
        verify(idempotencyGateway).release(eq("event-1"), anyString());
    }

    @Test
    void nullClaimResultFailsBeforeBusinessProcessing() {
        OrderPaidMessageApplicationService service = service();
        when(idempotencyGateway.claim(eq("event-1"), anyString(), eq(120L))).thenReturn(null);

        assertThrows(IllegalStateException.class, () -> service.handle(message("event-1")));

        verify(orderApplicationService, never()).paySuccess(anyString());
        verify(orderApplicationService, never()).sendPaySuccessNotification(anyString());
    }

    @Test
    void blankOrderNumberIsRejectedBeforeClaimingLease() {
        OrderPaidMessageApplicationService service = service();

        assertThrows(IllegalArgumentException.class, () -> service.handle(messageWithOrderNo(" ")));

        verify(idempotencyGateway, never()).claim(anyString(), anyString(), eq(120L));
        verify(orderApplicationService, never()).paySuccess(anyString());
    }

    @Test
    void activeLeaseCanBeRenewedWhileBusinessProcessingIsInProgress() throws Exception {
        OrderPaidMessageApplicationService service = service();
        CountDownLatch processingStarted = new CountDownLatch(1);
        CountDownLatch continueProcessing = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        when(idempotencyGateway.claim(eq("event-1"), anyString(), eq(120L)))
                .thenReturn(OrderEventClaimResult.ACQUIRED);
        when(idempotencyGateway.renewLease(eq("event-1"), anyString(), eq(120L)))
                .thenReturn(true, true, true);
        when(idempotencyGateway.markDone(eq("event-1"), anyString(), eq(86400L))).thenReturn(true);
        doAnswer(invocation -> {
            processingStarted.countDown();
            if (!continueProcessing.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("timed out waiting for the test to resume processing");
            }
            return null;
        }).when(orderApplicationService).paySuccess("ORD-1");

        try {
            Future<?> handling = executor.submit(() -> service.handle(message("event-1")));
            assertTrue(processingStarted.await(5, TimeUnit.SECONDS));

            service.renewActiveLeases();
            verify(idempotencyGateway, times(2))
                    .renewLease(eq("event-1"), anyString(), eq(120L));

            continueProcessing.countDown();
            handling.get(5, TimeUnit.SECONDS);
            verify(idempotencyGateway).markDone(eq("event-1"), anyString(), eq(86400L));
        } finally {
            continueProcessing.countDown();
            executor.shutdownNow();
        }
    }

    private OrderPaidMessageApplicationService service() {
        return new OrderPaidMessageApplicationService(idempotencyGateway, orderApplicationService);
    }

    private PaySuccessMessageEvent.PaySuccessMessage message(String eventId) {
        return PaySuccessMessageEvent.PaySuccessMessage.builder()
                .eventId(eventId)
                .orderNo("ORD-1")
                .tradeNo("TRADE-1")
                .build();
    }

    private PaySuccessMessageEvent.PaySuccessMessage messageWithOrderNo(String orderNo) {
        return PaySuccessMessageEvent.PaySuccessMessage.builder()
                .eventId("event-1")
                .orderNo(orderNo)
                .tradeNo("TRADE-1")
                .build();
    }
}
