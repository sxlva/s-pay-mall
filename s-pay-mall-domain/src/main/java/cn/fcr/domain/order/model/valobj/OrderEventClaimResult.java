package cn.fcr.domain.order.model.valobj;

/**
 * 订单事件幂等领取结果。
 *
 * @author 傅崇睿
 */
public enum OrderEventClaimResult {
    /** 当前处理者已成功领取 */
    ACQUIRED,
    /** 事件已处理完成 */
    ALREADY_DONE,
    /** 仍有未过期的处理租约 */
    IN_PROGRESS
}
