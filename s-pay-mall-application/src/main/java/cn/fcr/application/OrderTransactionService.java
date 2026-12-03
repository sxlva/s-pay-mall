package cn.fcr.application;

import cn.fcr.domain.mall.cart.model.valobj.CartItemVO;
import cn.fcr.domain.mall.cart.service.IMallCartService;
import cn.fcr.domain.order.gateway.IOrderPaymentGateway;
import cn.fcr.domain.order.gateway.IMallOrderQueryGateway;
import cn.fcr.domain.order.gateway.IOrderOutboxGateway;
import cn.fcr.domain.order.adapter.event.PaySuccessMessageEvent;
import cn.fcr.domain.order.model.entity.OrderEntity;
import cn.fcr.domain.order.model.entity.OrderOutboxEventEntity;
import cn.fcr.domain.order.model.valobj.OrderCreateVO;
import cn.fcr.domain.order.service.IMallOrderService;
import cn.fcr.domain.order.service.IOrderStateMachineService;
import cn.fcr.domain.order.model.entity.PayOrderEntity;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 订单事务服务
 *
 * @author 傅崇睿
 */
@Slf4j
@Service
class OrderTransactionService {

    /** 商城购物车领域服务 */
    private final IMallCartService mallCartService;
    /** 商城订单领域服务 */
    private final IMallOrderService mallOrderService;
    /** 订单支付网关 */
    private final IOrderPaymentGateway orderPaymentGateway;
    /** 商城订单查询网关（用于区分新旧链订单） */
    private final IMallOrderQueryGateway mallOrderQueryGateway;
    /** 订单状态机服务 */
    private final IOrderStateMachineService orderStateMachineService;
    /** 库存恢复任务应用服务（任务写入参与当前取消事务） */
    private final StockRestoreApplicationService stockRestoreApplicationService;
    /** 支付成功 Outbox 网关（事件写入参与当前支付事务） */
    private final IOrderOutboxGateway orderOutboxGateway;

    public OrderTransactionService(IMallCartService mallCartService,
                                   IMallOrderService mallOrderService,
                                   IOrderPaymentGateway orderPaymentGateway,
                                   IMallOrderQueryGateway mallOrderQueryGateway,
                                   IOrderStateMachineService orderStateMachineService,
                                   StockRestoreApplicationService stockRestoreApplicationService,
                                   IOrderOutboxGateway orderOutboxGateway) {
        this.mallCartService = mallCartService;
        this.mallOrderService = mallOrderService;
        this.orderPaymentGateway = orderPaymentGateway;
        this.mallOrderQueryGateway = mallOrderQueryGateway;
        this.orderStateMachineService = orderStateMachineService;
        this.stockRestoreApplicationService = stockRestoreApplicationService;
        this.orderOutboxGateway = orderOutboxGateway;
    }

    /**
     * 在事务内完成订单创建的所有 DB 操作
     *
     * <p>包含库存预扣、订单落库、支付单生成、购物车清空。
     * 发生异常时自动回滚库存预扣。</p>
     *
     * @param userId  用户ID
     * @param address 收货地址
     * @return 订单创建结果，包含 orderNo 和 payUrl
     */
    @Transactional(rollbackFor = Exception.class)
    public OrderCreateVO createOrderInTransaction(Long userId, String address) {
        List<CartItemVO> cart = mallCartService.listCart(userId);
        List<CartItemVO> deductedItems = new ArrayList<>();
        try {
            deductedItems = mallOrderService.checkAndDeductStock(cart);
            OrderEntity orderEntity = mallOrderService.buildAndSaveOrder(userId, address, cart);

            PayOrderEntity payOrderEntity = orderEntity.toPayOrder();
            String payUrl = orderPaymentGateway.generatePayUrl(payOrderEntity);
            // pay_order 保持 WAIT_PAY 落库（PAYING 仅为内存实体状态）：唤起支付宝不改变落库状态，
            // 超时关单与补单查询均以 pay_order 的 WAIT_PAY 行为准，无需额外持久化支付信息

            mallCartService.clearCart(userId);

            return OrderCreateVO.builder()
                    .orderNo(orderEntity.getOrderNo())
                    .totalAmount(orderEntity.getTotalAmount())
                    .status(orderEntity.getState().getCode())
                    .payUrl(payUrl)
                    .build();
        } catch (Exception e) {
            try {
                mallOrderService.restoreDeductedStock(deductedItems);
            } catch (Exception restoreEx) {
                log.error("库存回滚失败，需人工处理: items={}, error={}", deductedItems, restoreEx.getMessage());
            }
            throw e; // 始终抛出原始异常
        }
    }

    /**
     * 在事务内完成订单支付成功的 DB 状态更新
     *
     * <p>【JV-003 M1】按 order_main 是否存在分流：
     * 新订单（mall 链）直接走状态机，一步完成 order_main + pay_order + MySQL 库存扣减；
     * order_main 不存在的订单记 warn 日志并忽略（legacy 旧链已整体下线，步骤 B）。</p>
     *
     * @param orderId 订单ID
     * @param tradeNo 第三方交易号，可为空
     * @return 本次是否实际完成状态流转（false = 订单不存在或重复回调，调用方不应再发事件）
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean changeOrderPaySuccessInTransaction(String orderId, String tradeNo) {
        OrderEntity mallOrder = mallOrderQueryGateway.findByOrderNo(orderId);
        if (mallOrder != null) {
            // 只有状态机真正完成流转时才写事件；任一写入失败会一并回滚支付事务。
            boolean transitioned = mallOrderService.paySuccess(orderId);
            if (transitioned) {
                String eventId = UUID.randomUUID().toString();
                PaySuccessMessageEvent.PaySuccessMessage message =
                        PaySuccessMessageEvent.PaySuccessMessage.builder()
                                .eventId(eventId)
                                .tradeNo(tradeNo)
                                .orderNo(orderId)
                                .build();
                orderOutboxGateway.createPaySuccessEvent(OrderOutboxEventEntity.builder()
                        .eventId(eventId)
                        .eventType("PAY_SUCCESS")
                        .topic(PaySuccessMessageEvent.TOPIC)
                        .aggregateId(orderId)
                        .message(message)
                        .build());
            }
            return transitioned;
        }
        // order_main 不存在：legacy 旧链已下线，记日志由人工巡检兜底，不回抛异常（支付宝回调仍返回 success）
        log.warn("支付成功回调：order_main 不存在，忽略状态更新: orderNo={}", orderId);
        return false;
    }

    /**
     * 在事务内完成订单取消及库存恢复任务写入
     *
     * @param orderId 订单ID
     * @return 取消成功返回订单号，否则返回 null
     */
    @Transactional(rollbackFor = Exception.class)
    public String cancelOrderInTransaction(Long orderId) {
        String orderNo = mallOrderService.cancelOrder(orderId);
        if (orderNo != null) {
            createStockRestoreTasks(orderNo);
        }
        return orderNo;
    }

    /**
     * 在事务内完成取消订单的 DB 状态流转（按订单号，供超时关单 MQ 消费使用）
     *
     * @param orderNo 订单号
     * @return 是否取消成功
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean cancelOrderInTransaction(String orderNo) {
        boolean canceled = orderStateMachineService.cancel(orderNo);
        if (canceled) {
            createStockRestoreTasks(orderNo);
        }
        return canceled;
    }

    private void createStockRestoreTasks(String orderNo) {
        OrderEntity canceledOrder = mallOrderQueryGateway.findByOrderNo(orderNo);
        if (canceledOrder == null) {
            throw new IllegalStateException("订单取消成功后无法读取订单项，回滚取消事务: orderNo=" + orderNo);
        }
        stockRestoreApplicationService.createTasks(canceledOrder);
    }
}
