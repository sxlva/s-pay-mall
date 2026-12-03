package cn.fcr.domain.order.service.impl;

import cn.fcr.domain.order.gateway.IMallOrderQueryGateway;
import cn.fcr.domain.order.gateway.IPayOrderGateway;
import cn.fcr.domain.mall.product.gateway.IStockGateway;
import cn.fcr.domain.order.model.entity.OrderEntity;
import cn.fcr.domain.order.model.entity.OrderItemEntity;
import cn.fcr.domain.order.model.entity.OrderState;
import cn.fcr.domain.order.service.IOrderStateMachineService;
import cn.fcr.domain.order.model.vo.PayStatus;
import cn.fcr.types.exception.AppException;

import lombok.extern.slf4j.Slf4j;

/**
 * 订单状态机服务实现，封装状态转换业务规则，确保支付事务内 order_main、pay_order 与 MySQL 库存一致更新。
 *
 * @author 傅崇睿
 */
@Slf4j
public class OrderStateMachineServiceImpl implements IOrderStateMachineService {

    private final IMallOrderQueryGateway mallOrderQueryGateway;
    private final IPayOrderGateway payOrderGateway;
    private final IStockGateway stockGateway;

    public OrderStateMachineServiceImpl(IMallOrderQueryGateway mallOrderQueryGateway,
                                        IPayOrderGateway payOrderGateway,
                                        IStockGateway stockGateway) {
        this.mallOrderQueryGateway = mallOrderQueryGateway;
        this.payOrderGateway = payOrderGateway;
        this.stockGateway = stockGateway;
    }

    @Override
    public boolean paySuccess(String orderNo) {
        log.info("【状态机】处理支付成功，orderNo=" + orderNo);

        OrderEntity order = mallOrderQueryGateway.findByOrderNo(orderNo);
        if (order == null) {
            log.warn("【状态机】订单不存在，orderNo=" + orderNo);
            return false;
        }

        if (!order.canPay()) {
            log.warn("【状态机】订单状态不允许支付，orderNo=" + orderNo + ", 当前状态=" + order.getState());
            return false;
        }

        // 更新 order_main 状态为 PAID（条件更新作并发守卫：影响行数 0 = 并发/重复回调，跳过后续副作用）
        int orderUpdated = mallOrderQueryGateway.updateOrderStatusByOrderNo(orderNo,
                OrderState.INIT.toDbStatus(), OrderState.PAID.toDbStatus());
        if (orderUpdated == 0) {
            log.warn("【状态机】订单状态已被并发事务流转，拒绝重复支付处理，orderNo=" + orderNo);
            return false;
        }
        if (orderUpdated != 1) {
            throw new IllegalStateException("订单状态条件更新影响行数异常，orderNo="
                    + orderNo + ", affectedRows=" + orderUpdated);
        }

        // 支付单必须和主单、库存在同一事务内完成更新。
        if (!payOrderGateway.updatePayStatusToPaid(orderNo)) {
            throw new IllegalStateException("支付单状态更新失败，订单支付事务回滚，orderNo=" + orderNo);
        }

        // 在支付事务内扣减 MySQL 库存；任一商品失败均抛异常回滚全部状态和库存变更。
        syncDBStockForPaySuccess(order);

        log.info("【状态机】支付成功状态更新完成，orderNo=" + orderNo);
        return true;
    }

    /**
     * 同步扣减 MySQL 数据库库存
     * 支付成功后调用，确保 Redis 预扣结果持久化到 MySQL
     * 遍历订单项，对每个商品执行乐观锁扣减
     *
     * @param order 订单实体
     */
    private void syncDBStockForPaySuccess(OrderEntity order) {
        if (order.getItems() == null || order.getItems().isEmpty()) {
            throw new IllegalStateException("订单无商品项，无法完成支付库存扣减，orderNo=" + order.getOrderNo());
        }

        for (OrderItemEntity item : order.getItems()) {
            Long productId = item.getProductId();
            Integer quantity = item.getQuantity();

            if (productId == null || quantity == null) {
                throw new IllegalStateException("订单项数据异常，无法完成支付库存扣减，orderNo="
                        + order.getOrderNo() + ", item=" + item);
            }

            boolean success = stockGateway.syncDBStockDeduct(productId, quantity);
            if (!success) {
                log.error("【库存同步】DB库存扣减失败，终止支付事务，productId={}, quantity={}, orderNo={}",
                        productId, quantity, order.getOrderNo());
                throw new AppException("STOCK_INSUFFICIENT", "商品库存扣减失败，支付处理未完成");
            }
        }
    }

    @Override
    public boolean deliver(String orderNo) {
        log.info("【状态机】处理发货，orderNo=" + orderNo);

        OrderEntity order = mallOrderQueryGateway.findByOrderNo(orderNo);
        if (order == null) {
            log.warn("【状态机】订单不存在，orderNo=" + orderNo);
            return false;
        }

        if (!order.canDeliver()) {
            log.warn("【状态机】订单状态不允许发货，orderNo=" + orderNo + ", 当前状态=" + order.getState());
            return false;
        }

        // 更新 order_main 状态为 SHIPPED（条件更新作并发守卫）
        int orderUpdated = mallOrderQueryGateway.updateOrderStatusByOrderNo(orderNo,
                OrderState.PAID.toDbStatus(), OrderState.SHIPPED.toDbStatus());
        if (orderUpdated == 0) {
            log.warn("【状态机】订单状态已被并发事务流转，拒绝重复发货处理，orderNo=" + orderNo);
            return false;
        }

        // 更新 pay_order 状态为 TRADE_DONE
        payOrderGateway.updatePayStatusToTradeDone(orderNo);

        log.info("【状态机】发货状态更新完成，orderNo=" + orderNo);
        return true;
    }

    @Override
    public boolean complete(String orderNo) {
        log.info("【状态机】处理订单完成，orderNo=" + orderNo);

        OrderEntity order = mallOrderQueryGateway.findByOrderNo(orderNo);
        if (order == null) {
            log.warn("【状态机】订单不存在，orderNo=" + orderNo);
            return false;
        }

        if (!order.canComplete()) {
            log.warn("【状态机】订单状态不允许完成，orderNo=" + orderNo + ", 当前状态=" + order.getState());
            return false;
        }

        int updated = mallOrderQueryGateway.updateOrderStatusByOrderNo(orderNo,
                OrderState.SHIPPED.toDbStatus(), OrderState.DONE.toDbStatus());
        log.info("【状态机】订单完成状态更新完成，orderNo=" + orderNo);
        return updated > 0;
    }

    @Override
    public boolean cancel(String orderNo) {
        log.info("【状态机】处理取消订单，orderNo=" + orderNo);

        OrderEntity order = mallOrderQueryGateway.findByOrderNo(orderNo);
        if (order == null) {
            log.warn("【状态机】订单不存在，orderNo=" + orderNo);
            return false;
        }

        if (!order.canCancel()) {
            log.warn("【状态机】订单状态不允许取消，orderNo=" + orderNo + ", 当前状态=" + order.getState());
            return false;
        }

        // 更新 order_main 状态为 CANCELED（条件更新作并发守卫：影响行数 0 = 状态已被并发流转，跳过关闭支付单与库存恢复）
        int orderUpdated = mallOrderQueryGateway.updateOrderStatusByOrderNo(orderNo,
                OrderState.INIT.toDbStatus(), OrderState.CANCELED.toDbStatus());
        if (orderUpdated == 0) {
            log.warn("【状态机】订单状态已被并发事务流转，拒绝重复取消处理，orderNo=" + orderNo);
            return false;
        }

        // 更新 pay_order 状态为 CLOSED（仅当未支付时）
        PayStatus currentPayStatus = payOrderGateway.getPayStatus(orderNo);
        if (currentPayStatus == PayStatus.WAIT_PAY || currentPayStatus == PayStatus.PAYING) {
            payOrderGateway.closePayOrder(orderNo);
        }

        log.info("【状态机】取消订单状态更新完成，orderNo=" + orderNo);
        return true;
    }
}