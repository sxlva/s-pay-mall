package cn.fcr.domain.order.gateway;

import cn.fcr.domain.order.model.valobj.OrderEventClaimResult;

/**
 * 订单事件消费幂等网关，使用事件 ID、处理租约和处理者 Token 防止重复处理。
 *
 * @author 傅崇睿
 */
public interface IOrderEventIdempotencyGateway {

    /**
     * 原子领取订单事件。
     *
     * @param eventId 事件唯一标识
     * @param ownerToken 本次处理者标识
     * @param leaseSeconds PROCESSING 租约时长
     * @return 领取结果
     */
    OrderEventClaimResult claim(String eventId, String ownerToken, long leaseSeconds);

    /**
     * 仅当前处理者可以续期租约。
     *
     * @param eventId 事件唯一标识
     * @param ownerToken 本次处理者标识
     * @param leaseSeconds 续期时长
     * @return true=续期成功，false=处理权已失效
     */
    boolean renewLease(String eventId, String ownerToken, long leaseSeconds);

    /**
     * 仅当前处理者可以标记 DONE。
     *
     * @param eventId 事件唯一标识
     * @param ownerToken 本次处理者标识
     * @param doneTtlSeconds DONE 状态保留时长
     * @return true=标记成功，false=处理权已失效
     */
    boolean markDone(String eventId, String ownerToken, long doneTtlSeconds);

    /**
     * 仅当前处理者可以释放 PROCESSING 状态。
     *
     * @param eventId 事件唯一标识
     * @param ownerToken 本次处理者标识
     * @return true=释放成功，false=处理权已失效
     */
    boolean release(String eventId, String ownerToken);
}
