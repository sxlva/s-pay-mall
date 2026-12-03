package cn.fcr.infrastructure.dao.order.po;

import lombok.Data;

/**
 * 订单事件 Outbox 表映射对象。
 *
 * @author 傅崇睿
 */
@Data
public class OrderEventOutbox {

    private String eventId;
    private String eventType;
    private String topic;
    private String aggregateId;
    private String payload;
    private Integer retryCount;
}
