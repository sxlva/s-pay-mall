package cn.fcr.infrastructure.order.gateway;

import cn.fcr.domain.order.adapter.event.PaySuccessMessageEvent;
import cn.fcr.domain.order.gateway.IOrderOutboxGateway;
import cn.fcr.domain.order.model.entity.OrderOutboxEventEntity;
import cn.fcr.infrastructure.dao.order.IOrderEventOutboxDao;
import cn.fcr.infrastructure.dao.order.po.OrderEventOutbox;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Repository;

import javax.annotation.Resource;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 订单事件 Outbox 网关实现。
 *
 * @author 傅崇睿
 */
@Repository
public class OrderEventOutboxGatewayImpl implements IOrderOutboxGateway {

    @Resource
    private IOrderEventOutboxDao orderEventOutboxDao;

    @Resource
    private ObjectMapper objectMapper;

    @Override
    public void createPaySuccessEvent(OrderOutboxEventEntity event) {
        validateEvent(event);
        OrderEventOutbox record = new OrderEventOutbox();
        record.setEventId(event.getEventId());
        record.setEventType(event.getEventType());
        record.setTopic(event.getTopic());
        record.setAggregateId(event.getAggregateId());
        record.setPayload(serialize(event.getMessage()));
        if (orderEventOutboxDao.insert(record) != 1) {
            throw new IllegalStateException("创建支付成功 Outbox 记录失败: eventId=" + event.getEventId());
        }
    }

    @Override
    public List<OrderOutboxEventEntity> findDueEvents(int limit) {
        return orderEventOutboxDao.findDueEvents(limit).stream()
                .map(this::toEntity)
                .collect(Collectors.toList());
    }

    @Override
    public boolean claim(String eventId, String ownerToken, int leaseSeconds) {
        return orderEventOutboxDao.claim(eventId, ownerToken, leaseSeconds) == 1;
    }

    @Override
    public boolean markDone(String eventId, String ownerToken) {
        return orderEventOutboxDao.markDone(eventId, ownerToken) == 1;
    }

    @Override
    public boolean scheduleRetry(String eventId, String ownerToken, long retryDelaySeconds, String error) {
        return orderEventOutboxDao.scheduleRetry(eventId, ownerToken, retryDelaySeconds, error) == 1;
    }

    private OrderOutboxEventEntity toEntity(OrderEventOutbox record) {
        try {
            PaySuccessMessageEvent.PaySuccessMessage message =
                    objectMapper.readValue(record.getPayload(), PaySuccessMessageEvent.PaySuccessMessage.class);
            if (!record.getEventId().equals(message.getEventId())
                    || !record.getAggregateId().equals(message.getOrderNo())
                    || !"PAY_SUCCESS".equals(record.getEventType())
                    || !PaySuccessMessageEvent.TOPIC.equals(record.getTopic())) {
                throw new IllegalStateException("支付成功 Outbox 行与 payload 内容不一致: " + record.getEventId());
            }
            return OrderOutboxEventEntity.builder()
                    .eventId(record.getEventId())
                    .eventType(record.getEventType())
                    .topic(record.getTopic())
                    .aggregateId(record.getAggregateId())
                    .message(message)
                    .retryCount(record.getRetryCount())
                    .build();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("解析支付成功 Outbox payload 失败: eventId=" + record.getEventId(), e);
        }
    }

    private String serialize(PaySuccessMessageEvent.PaySuccessMessage message) {
        try {
            return objectMapper.writeValueAsString(message);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化支付成功 Outbox payload 失败: eventId=" + message.getEventId(), e);
        }
    }

    private void validateEvent(OrderOutboxEventEntity event) {
        if (event == null || event.getEventId() == null || event.getMessage() == null
                || !event.getEventId().equals(event.getMessage().getEventId())
                || !"PAY_SUCCESS".equals(event.getEventType())
                || !PaySuccessMessageEvent.TOPIC.equals(event.getTopic())
                || event.getAggregateId() == null
                || !event.getAggregateId().equals(event.getMessage().getOrderNo())) {
            throw new IllegalArgumentException("支付成功 Outbox 事件数据不完整或 event_id 不匹配");
        }
    }
}
