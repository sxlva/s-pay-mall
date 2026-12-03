package cn.fcr.application;

import cn.fcr.domain.order.adapter.event.IOrderEventPublisher;
import cn.fcr.domain.order.gateway.IOrderOutboxGateway;
import cn.fcr.domain.order.model.entity.OrderOutboxEventEntity;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/**
 * 订单事件 Outbox 的领取、投递与重试编排。
 *
 * @author 傅崇睿
 */
@Slf4j
@Service
public class OrderOutboxApplicationService {

    private static final int BATCH_SIZE = 100;
    private static final int LEASE_SECONDS = 120;
    private static final long INITIAL_RETRY_SECONDS = 5;
    private static final long MAX_RETRY_SECONDS = 900;

    private final IOrderOutboxGateway outboxGateway;
    private final IOrderEventPublisher eventPublisher;

    public OrderOutboxApplicationService(IOrderOutboxGateway outboxGateway,
                                         IOrderEventPublisher eventPublisher) {
        this.outboxGateway = outboxGateway;
        this.eventPublisher = eventPublisher;
    }

    /**
     * 领取并投递到期事件；投递成功但状态回写失败时允许租约过期后重复投递。
     */
    public void dispatchDueEvents() {
        List<OrderOutboxEventEntity> events = outboxGateway.findDueEvents(BATCH_SIZE);
        for (OrderOutboxEventEntity event : events) {
            dispatch(event);
        }
    }

    private void dispatch(OrderOutboxEventEntity event) {
        String ownerToken = UUID.randomUUID().toString();
        boolean claimed;
        try {
            claimed = outboxGateway.claim(event.getEventId(), ownerToken, LEASE_SECONDS);
        } catch (RuntimeException e) {
            log.error("领取支付事件 Outbox 记录失败，等待后续扫描: eventId={}", event.getEventId(), e);
            return;
        }
        if (!claimed) {
            return;
        }

        try {
            eventPublisher.publishPaySuccess(event.getMessage());
        } catch (RuntimeException e) {
            scheduleRetry(event, ownerToken, e);
            return;
        }

        try {
            if (!outboxGateway.markDone(event.getEventId(), ownerToken)) {
                log.error("支付事件已发送，但 Outbox 完成状态未更新；租约过期后可能重复投递: eventId={}",
                        event.getEventId());
            }
        } catch (RuntimeException e) {
            log.error("支付事件已发送，但 Outbox 完成状态写入异常；租约过期后可能重复投递: eventId={}",
                    event.getEventId(), e);
        }
    }

    private void scheduleRetry(OrderOutboxEventEntity event, String ownerToken, RuntimeException error) {
        int retryCount = event.getRetryCount() == null ? 0 : event.getRetryCount();
        long retryDelaySeconds = Math.min(INITIAL_RETRY_SECONDS << Math.min(retryCount, 8),
                MAX_RETRY_SECONDS);
        String errorMessage = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        if (errorMessage.length() > 1000) {
            errorMessage = errorMessage.substring(0, 1000);
        }

        try {
            if (outboxGateway.scheduleRetry(event.getEventId(), ownerToken, retryDelaySeconds, errorMessage)) {
                log.error("支付事件发送失败，已安排重试: eventId={}, retryInSeconds={}",
                        event.getEventId(), retryDelaySeconds, error);
            } else {
                log.warn("支付事件发送失败，但当前 Outbox 租约已失效，等待后续领取: eventId={}",
                        event.getEventId(), error);
            }
        } catch (RuntimeException retryError) {
            error.addSuppressed(retryError);
            log.error("支付事件发送及重试状态写入均失败，等待 Outbox 租约超时后重领: eventId={}",
                    event.getEventId(), error);
        }
    }
}
