package cn.fcr.trigger.job;

import cn.fcr.application.OrderPaidMessageApplicationService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 续期当前实例正在处理的支付事件租约。
 *
 * @author 傅崇睿
 */
@Component
public class OrderPaidMessageLeaseJob {

    @Resource
    private OrderPaidMessageApplicationService orderPaidMessageApplicationService;

    /**
     * 每 30 秒续期一次本实例仍持有的事件租约。
     */
    @Scheduled(fixedDelay = 30000)
    public void renewActiveLeases() {
        orderPaidMessageApplicationService.renewActiveLeases();
    }
}
