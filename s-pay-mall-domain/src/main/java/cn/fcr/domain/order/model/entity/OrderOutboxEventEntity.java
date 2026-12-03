package cn.fcr.domain.order.model.entity;

import cn.fcr.domain.order.adapter.event.PaySuccessMessageEvent;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 待投递的订单领域事件。
 *
 * @author 傅崇睿
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OrderOutboxEventEntity {

    private String eventId;
    private String eventType;
    private String topic;
    private String aggregateId;
    private PaySuccessMessageEvent.PaySuccessMessage message;
    private Integer retryCount;
}
