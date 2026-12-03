package cn.fcr.infrastructure.dao.mall.po;

import lombok.Data;

/**
 * 库存恢复任务表映射对象。
 *
 * @author 傅崇睿
 */
@Data
public class StockRestoreTaskPO {

    private String taskId;
    private String orderNo;
    private Long orderItemId;
    private Long productId;
    private Integer quantity;
    private Integer retryCount;
}
