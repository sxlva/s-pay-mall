package cn.fcr.trigger.job;

import cn.fcr.application.StockCacheApplicationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 库存预热启动类
 *
 * @author 傅崇睿
 */
@Slf4j
@Component
@Order(2)
public class StockPreheatRunner implements ApplicationRunner {

    /** 库存缓存初始化与完整性校验应用服务 */
    @Resource
    private StockCacheApplicationService stockCacheApplicationService;

    /**
     * 应用启动后执行全量库存预热
     *
     * <p>新库仅在没有订单与补偿任务时执行首次初始化；已有库只校验必需 Redis Key，
     * 不以 MySQL 库存覆盖已有 Redis 数据。失败时库存哨兵进入 DEGRADED。
     * 执行顺序 Order=2（在默认管理员初始化之后）。</p>
     *
     * @param args 应用启动参数
     */
    @Override
    public void run(ApplicationArguments args) {
        log.info("【库存预热】开始执行全量库存预热...");

        try {
            stockCacheApplicationService.initializeOrValidate();

        } catch (Exception e) {
            // 失败不阻止应用启动；库存读写必须经 Redis 哨兵熔断，禁止用 MySQL 全量回灌已有缓存。
            log.error("【商品库存缓存预热/校验失败】请核对 Redis 库存键与状态哨兵，并按库存恢复流程人工处置", e);
        }
    }
}
