package cn.fcr.trigger.listener;

import cn.fcr.domain.order.adapter.event.PaySuccessMessageEvent;
import cn.fcr.application.OrderPaidMessageApplicationService;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 订单支付成功 RocketMQ 消息监听器，仅负责接收协议并委托应用层处理。
 *
 * @author 傅崇睿
 */
@Slf4j
@Component
@RocketMQMessageListener(topic = PaySuccessMessageEvent.TOPIC, consumerGroup = "s-pay-mall-order-paid-consumer",
        maxReconsumeTimes = 5)
public class OrderPaidRocketListener implements RocketMQListener<PaySuccessMessageEvent.PaySuccessMessage> {

    /** 支付成功消息应用服务 */
    @Resource
    private OrderPaidMessageApplicationService orderPaidMessageApplicationService;

    /**
     * 接收支付成功消息并委托 Application 层执行租约幂等与业务编排。
     *
     * @param message 支付成功消息体
     */
    @Override
    public void onMessage(PaySuccessMessageEvent.PaySuccessMessage message) {
        if (message == null) {
            throw new IllegalArgumentException("支付成功消息体不能为空");
        }
        log.info("【RocketMQ 核心链路】收到支付成功消息，开始执行后续核心业务逻辑。订单号: {}, 交易号: {}",
                message.getOrderNo(), message.getTradeNo());
        orderPaidMessageApplicationService.handle(message);
    }
}
