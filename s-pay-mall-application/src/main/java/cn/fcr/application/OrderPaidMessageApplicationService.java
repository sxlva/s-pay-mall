package cn.fcr.application;

import cn.fcr.domain.order.adapter.event.PaySuccessMessageEvent;
import cn.fcr.domain.order.gateway.IOrderEventIdempotencyGateway;
import cn.fcr.domain.order.model.valobj.OrderEventClaimResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 支付成功消息消费编排，管理事件幂等租约并委托订单应用服务处理业务。
 *
 * @author 傅崇睿
 */
@Slf4j
@Service
public class OrderPaidMessageApplicationService {

    private static final long PROCESSING_LEASE_SECONDS = 120L;
    private static final long DONE_TTL_SECONDS = 24L * 60L * 60L;

    private final IOrderEventIdempotencyGateway idempotencyGateway;
    private final OrderApplicationService orderApplicationService;
    private final ConcurrentMap<String, String> activeOwners = new ConcurrentHashMap<>();

    public OrderPaidMessageApplicationService(IOrderEventIdempotencyGateway idempotencyGateway,
                                              OrderApplicationService orderApplicationService) {
        this.idempotencyGateway = idempotencyGateway;
        this.orderApplicationService = orderApplicationService;
    }

    /**
     * 领取并处理支付成功事件；处理中消息抛出异常交由 RocketMQ 重试。
     *
     * @param message 支付成功消息
     */
    public void handle(PaySuccessMessageEvent.PaySuccessMessage message) {
        if (message == null || isBlank(message.getOrderNo())) {
            throw new IllegalArgumentException("支付成功消息缺少订单号");
        }

        String eventId = resolveEventId(message);
        String ownerToken = UUID.randomUUID().toString();
        OrderEventClaimResult claimResult =
                idempotencyGateway.claim(eventId, ownerToken, PROCESSING_LEASE_SECONDS);

        if (claimResult == null) {
            throw new IllegalStateException("订单事件幂等网关未返回领取结果: eventId=" + eventId);
        }
        if (claimResult == OrderEventClaimResult.ALREADY_DONE) {
            log.info("【消费幂等】支付成功事件已完成，跳过重复消息: eventId={}, orderNo={}",
                    eventId, message.getOrderNo());
            return;
        }
        if (claimResult == OrderEventClaimResult.IN_PROGRESS) {
            throw new IllegalStateException("支付成功事件仍由其他处理者持有租约，等待 RocketMQ 重试: eventId="
                    + eventId);
        }

        String existingOwner = activeOwners.putIfAbsent(eventId, ownerToken);
        if (existingOwner != null) {
            releaseIfOwned(eventId, ownerToken, null);
            throw new IllegalStateException("当前实例已有该支付事件正在处理: eventId=" + eventId);
        }

        try {
            renewOrThrow(eventId, ownerToken);
            orderApplicationService.paySuccess(message.getOrderNo());

            renewOrThrow(eventId, ownerToken);
            orderApplicationService.sendPaySuccessNotification(message.getOrderNo());

            if (!idempotencyGateway.markDone(eventId, ownerToken, DONE_TTL_SECONDS)) {
                activeOwners.remove(eventId, ownerToken);
                throw new IllegalStateException("支付成功事件处理权已失效，不能标记 DONE: eventId=" + eventId);
            }
            log.info("【消费幂等】支付成功事件处理完成: eventId={}, orderNo={}",
                    eventId, message.getOrderNo());
        } catch (RuntimeException e) {
            releaseIfOwned(eventId, ownerToken, e);
            throw e;
        } finally {
            activeOwners.remove(eventId, ownerToken);
        }
    }

    /**
     * 延长本实例正在处理的事件租约，避免慢处理超过初始租期后被其他实例接管。
     */
    public void renewActiveLeases() {
        for (Map.Entry<String, String> entry : activeOwners.entrySet()) {
            String eventId = entry.getKey();
            String ownerToken = entry.getValue();
            try {
                if (!idempotencyGateway.renewLease(eventId, ownerToken, PROCESSING_LEASE_SECONDS)) {
                    if (activeOwners.remove(eventId, ownerToken)) {
                        log.warn("【消费幂等】支付事件租约已失效，停止续租: eventId={}", eventId);
                    }
                }
            } catch (RuntimeException e) {
                log.error("【消费幂等】续期支付事件租约失败，处理结束后将校验所有权: eventId={}",
                        eventId, e);
            }
        }
    }

    private void renewOrThrow(String eventId, String ownerToken) {
        if (!ownerToken.equals(activeOwners.get(eventId))
                || !idempotencyGateway.renewLease(eventId, ownerToken, PROCESSING_LEASE_SECONDS)) {
            activeOwners.remove(eventId, ownerToken);
            throw new IllegalStateException("支付成功事件处理租约已失效: eventId=" + eventId);
        }
    }

    private void releaseIfOwned(String eventId, String ownerToken, RuntimeException originalFailure) {
        try {
            if (!idempotencyGateway.release(eventId, ownerToken)) {
                log.warn("【消费幂等】未释放支付事件租约，当前处理者已不再拥有该事件: eventId={}", eventId);
            }
        } catch (RuntimeException releaseFailure) {
            if (originalFailure != null) {
                originalFailure.addSuppressed(releaseFailure);
            }
            log.error("【消费幂等】释放支付事件租约失败，等待租约超时恢复: eventId={}",
                    eventId, releaseFailure);
        }
    }

    private String resolveEventId(PaySuccessMessageEvent.PaySuccessMessage message) {
        if (!isBlank(message.getEventId())) {
            return message.getEventId();
        }
        String legacyEventId = "legacy-order-paid:" + message.getOrderNo();
        log.warn("支付成功消息缺少 eventId，使用兼容幂等标识处理旧消息: orderNo={}",
                message.getOrderNo());
        return legacyEventId;
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
