package cn.fcr.application;

import cn.fcr.domain.mall.cart.service.IMallCartService;
import cn.fcr.domain.order.gateway.IOrderPaymentGateway;
import cn.fcr.domain.order.gateway.IMallOrderQueryGateway;
import cn.fcr.domain.order.gateway.IOrderOutboxGateway;
import cn.fcr.domain.order.model.entity.OrderOutboxEventEntity;
import cn.fcr.domain.order.model.entity.OrderEntity;
import cn.fcr.domain.order.service.IMallOrderService;
import cn.fcr.domain.order.service.IOrderStateMachineService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;

@ExtendWith(MockitoExtension.class)
class OrderTransactionServiceTest {

    @Mock
    private IMallCartService mallCartService;
    @Mock
    private IMallOrderService mallOrderService;
    @Mock
    private IOrderPaymentGateway orderPaymentGateway;
    @Mock
    private IMallOrderQueryGateway mallOrderQueryGateway;
    @Mock
    private IOrderStateMachineService orderStateMachineService;
    @Mock
    private StockRestoreApplicationService stockRestoreApplicationService;
    @Mock
    private IOrderOutboxGateway orderOutboxGateway;

    @InjectMocks
    private OrderTransactionService service;

    @Test
    void successfulCancellationCreatesTasksFromPersistedOrderItems() {
        OrderEntity canceledOrder = OrderEntity.builder().orderNo("ORD_CANCEL").build();
        when(mallOrderService.cancelOrder(10L)).thenReturn("ORD_CANCEL");
        when(mallOrderQueryGateway.findByOrderNo("ORD_CANCEL")).thenReturn(canceledOrder);

        service.cancelOrderInTransaction(10L);

        verify(stockRestoreApplicationService).createTasks(canceledOrder);
    }

    @Test
    void rejectedTimeoutCancellationDoesNotCreateTasks() {
        when(orderStateMachineService.cancel("ORD_PAID")).thenReturn(false);

        assertFalse(service.cancelOrderInTransaction("ORD_PAID"));

        verify(mallOrderQueryGateway, never()).findByOrderNo("ORD_PAID");
        verify(stockRestoreApplicationService, never()).createTasks(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void successfulPaymentTransitionCreatesStableOutboxEventInsideTransaction() {
        String orderNo = "ORD_PAID";
        String tradeNo = "TRADE_001";
        when(mallOrderQueryGateway.findByOrderNo(orderNo))
                .thenReturn(OrderEntity.builder().orderNo(orderNo).build());
        when(mallOrderService.paySuccess(orderNo)).thenReturn(true);

        assertTrue(service.changeOrderPaySuccessInTransaction(orderNo, tradeNo));

        verify(orderOutboxGateway).createPaySuccessEvent(argThat(event ->
                "PAY_SUCCESS".equals(event.getEventType())
                        && "order_paid".equals(event.getTopic())
                        && orderNo.equals(event.getAggregateId())
                        && event.getEventId().equals(event.getMessage().getEventId())
                        && tradeNo.equals(event.getMessage().getTradeNo())
                        && orderNo.equals(event.getMessage().getOrderNo())));
    }

    @Test
    void repeatedPaymentTransitionDoesNotCreateOutboxEvent() {
        String orderNo = "ORD_ALREADY_PAID";
        when(mallOrderQueryGateway.findByOrderNo(orderNo))
                .thenReturn(OrderEntity.builder().orderNo(orderNo).build());
        when(mallOrderService.paySuccess(orderNo)).thenReturn(false);

        assertFalse(service.changeOrderPaySuccessInTransaction(orderNo, "TRADE_DUPLICATE"));

        verify(orderOutboxGateway, never()).createPaySuccessEvent(any(OrderOutboxEventEntity.class));
    }
}
