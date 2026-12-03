package cn.fcr.domain.mall.product.model.entity;

import lombok.Builder;
import lombok.Data;

/**
 * 订单取消后待执行的 Redis 库存恢复任务。
 *
 * @author 傅崇睿
 */
@Data
@Builder
public class StockRestoreTask {

    private String taskId;
    private String orderNo;
    private Long orderItemId;
    private Long productId;
    private Integer quantity;
    private Integer retryCount;
}
