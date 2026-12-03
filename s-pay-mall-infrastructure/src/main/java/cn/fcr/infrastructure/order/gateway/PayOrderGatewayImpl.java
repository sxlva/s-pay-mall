package cn.fcr.infrastructure.order.gateway;

import cn.fcr.domain.order.gateway.IPayOrderGateway;
import cn.fcr.domain.order.model.vo.PayStatus;
import cn.fcr.infrastructure.dao.order.IOrderDao;
import cn.fcr.infrastructure.dao.order.po.PayOrder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.Date;
import java.util.List;

/**
 * 支付订单网关实现
 *
 * @author 傅崇睿
 */
@Slf4j
@Component
public class PayOrderGatewayImpl implements IPayOrderGateway {

    @Resource
    private IOrderDao orderDao;

    @Override
    public boolean updatePayStatusToPaid(String orderNo) {
        PayOrder payOrder = orderDao.queryByOrderNo(orderNo);
        if (payOrder == null) {
            log.warn("支付订单不存在，orderNo={}", orderNo);
            return false;
        }

        payOrder.setStatus(PayStatus.PAID.getCode());
        payOrder.setPayTime(new Date());
        payOrder.setUpdateTime(new Date());
        int affectedRows = orderDao.changeOrderPaySuccess(payOrder);
        if (affectedRows != 1) {
            log.warn("支付订单状态更新未命中记录，orderNo={}", orderNo);
            return false;
        }

        log.info("支付订单状态更新为已支付，orderNo={}", orderNo);
        return true;
    }

    @Override
    public boolean updatePayStatusToTradeDone(String orderNo) {
        PayOrder payOrder = orderDao.queryByOrderNo(orderNo);
        if (payOrder == null) {
            log.warn("支付订单不存在，orderNo={}", orderNo);
            return false;
        }

        payOrder.setStatus(PayStatus.TRADE_DONE.getCode());
        payOrder.setUpdateTime(new Date());
        orderDao.updateOrderPayInfo(payOrder);

        log.info("支付订单状态更新为交易完成，orderNo={}", orderNo);
        return true;
    }

    @Override
    public boolean closePayOrder(String orderNo) {
        orderDao.changeOrderClose(orderNo);
        log.info("支付订单已关闭，orderNo={}", orderNo);
        return true;
    }

    @Override
    public PayStatus getPayStatus(String orderNo) {
        String status = orderDao.queryOrderStatus(orderNo);
        return PayStatus.fromCode(status);
    }

    @Override
    public List<String> queryNoPayNotifyOrder() {
        return orderDao.queryNoPayNotifyOrder();
    }

    @Override
    public List<String> queryStaleWaitPayOrders() {
        return orderDao.queryStaleWaitPayOrders();
    }
}
