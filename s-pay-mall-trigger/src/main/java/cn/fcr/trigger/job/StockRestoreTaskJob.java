package cn.fcr.trigger.job;

import cn.fcr.application.StockRestoreApplicationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 定期重试取消订单产生的库存恢复任务。
 *
 * @author 傅崇睿
 */
@Slf4j
@Component
public class StockRestoreTaskJob {

    @Resource
    private StockRestoreApplicationService stockRestoreApplicationService;

    /**
     * 扫描到期任务；任务通过 MySQL 条件领取和 Redis owner token 防止并发重复恢复。
     */
    @Scheduled(fixedDelay = 10000)
    public void processDueTasks() {
        try {
            stockRestoreApplicationService.processPendingTasks();
        } catch (Exception e) {
            log.error("库存恢复补偿任务扫描失败，后续周期将继续重试", e);
        }
    }

    /**
     * 仅清理已在 MySQL 保持 DONE 超过 30 天的 Redis 幂等标记。
     */
    @Scheduled(cron = "0 0 3 * * ?")
    public void cleanupCompletedMarkers() {
        try {
            stockRestoreApplicationService.cleanupDoneMarkers();
        } catch (Exception e) {
            log.error("库存恢复 DONE 标记清理失败，后续周期将继续重试", e);
        }
    }
}
