package cn.fcr.infrastructure.order.gateway;

import cn.fcr.domain.order.gateway.IOrderEventIdempotencyGateway;
import cn.fcr.domain.order.model.valobj.OrderEventClaimResult;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 基于 Redis Lua 实现订单事件租约与处理者所有权校验。
 *
 * @author 傅崇睿
 */
@Component
public class OrderEventIdempotencyGatewayImpl implements IOrderEventIdempotencyGateway {

    private static final String KEY_PREFIX = "order:event:paid:";

    private static final String CLAIM_SCRIPT = ""
            + "local current = redis.call('GET', KEYS[1]) "
            + "if not current then "
            + "  redis.call('SET', KEYS[1], 'PROCESSING:' .. ARGV[1], 'EX', ARGV[2]) "
            + "  return 1 "
            + "end "
            + "if current == 'DONE' then return 2 end "
            + "if string.sub(current, 1, 11) == 'PROCESSING:' then return 3 end "
            + "return -1";

    private static final String RENEW_SCRIPT = ""
            + "if redis.call('GET', KEYS[1]) ~= 'PROCESSING:' .. ARGV[1] then return 0 end "
            + "return redis.call('EXPIRE', KEYS[1], ARGV[2])";

    private static final String DONE_SCRIPT = ""
            + "if redis.call('GET', KEYS[1]) ~= 'PROCESSING:' .. ARGV[1] then return 0 end "
            + "redis.call('SET', KEYS[1], 'DONE', 'EX', ARGV[2]) "
            + "return 1";

    private static final String RELEASE_SCRIPT = ""
            + "if redis.call('GET', KEYS[1]) ~= 'PROCESSING:' .. ARGV[1] then return 0 end "
            + "return redis.call('DEL', KEYS[1])";

    private final RedissonClient redissonClient;

    public OrderEventIdempotencyGatewayImpl(RedissonClient redissonClient) {
        this.redissonClient = redissonClient;
    }

    @Override
    public OrderEventClaimResult claim(String eventId, String ownerToken, long leaseSeconds) {
        requireValue(eventId, "eventId");
        requireValue(ownerToken, "ownerToken");
        requirePositiveTtl(leaseSeconds, "leaseSeconds");

        Long result = eval(CLAIM_SCRIPT, eventId, ownerToken, leaseSeconds);
        if (result == null) {
            throw new IllegalStateException("Redis 未返回订单事件领取结果: eventId=" + eventId);
        }
        if (result == 1L) {
            return OrderEventClaimResult.ACQUIRED;
        }
        if (result == 2L) {
            return OrderEventClaimResult.ALREADY_DONE;
        }
        if (result == 3L) {
            return OrderEventClaimResult.IN_PROGRESS;
        }
        throw new IllegalStateException("订单事件幂等状态无效: eventId=" + eventId);
    }

    @Override
    public boolean renewLease(String eventId, String ownerToken, long leaseSeconds) {
        requireValue(eventId, "eventId");
        requireValue(ownerToken, "ownerToken");
        requirePositiveTtl(leaseSeconds, "leaseSeconds");
        return eval(RENEW_SCRIPT, eventId, ownerToken, leaseSeconds) == 1L;
    }

    @Override
    public boolean markDone(String eventId, String ownerToken, long doneTtlSeconds) {
        requireValue(eventId, "eventId");
        requireValue(ownerToken, "ownerToken");
        requirePositiveTtl(doneTtlSeconds, "doneTtlSeconds");
        return eval(DONE_SCRIPT, eventId, ownerToken, doneTtlSeconds) == 1L;
    }

    @Override
    public boolean release(String eventId, String ownerToken) {
        requireValue(eventId, "eventId");
        requireValue(ownerToken, "ownerToken");
        return eval(RELEASE_SCRIPT, eventId, ownerToken) == 1L;
    }

    private Long eval(String script, String eventId, Object... args) {
        return redissonClient.getScript(StringCodec.INSTANCE)
                .eval(RScript.Mode.READ_WRITE, script, RScript.ReturnType.INTEGER,
                        List.of(KEY_PREFIX + eventId), args);
    }

    private void requireValue(String value, String fieldName) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(fieldName + " 不能为空");
        }
    }

    private void requirePositiveTtl(long ttlSeconds, String fieldName) {
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException(fieldName + " 必须大于 0");
        }
    }
}
