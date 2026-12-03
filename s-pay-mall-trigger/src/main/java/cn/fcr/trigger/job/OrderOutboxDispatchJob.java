package cn.fcr.trigger.job;

import cn.fcr.application.OrderOutboxApplicationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 定期投递支付事务中持久化的 Outbox 事件。
 *
 * @author 傅崇睿
 */
@Slf4j
@Component
public class OrderOutboxDispatchJob {

    @Resource
    private OrderOutboxApplicationService orderOutboxApplicationService;

    /**
     * 扫描并投递待发送事件；失败记录由 Outbox 保留并按退避策略重试。
     */
    @Scheduled(fixedDelay = 5000)
    public void dispatchDueEvents() {
        try {
            orderOutboxApplicationService.dispatchDueEvents();
        } catch (Exception e) {
            log.error("支付事件 Outbox 扫描失败，后续周期将继续重试", e);
        }
    }
}
