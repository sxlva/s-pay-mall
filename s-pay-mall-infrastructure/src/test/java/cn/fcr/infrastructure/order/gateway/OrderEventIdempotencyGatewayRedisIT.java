package cn.fcr.infrastructure.order.gateway;

import cn.fcr.domain.order.model.valobj.OrderEventClaimResult;
import cn.fcr.infrastructure.support.RedisIntegrationTestSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 使用真实 Redis 验证订单支付事件幂等 Lua 脚本。
 *
 * @author 傅崇睿
 */
class OrderEventIdempotencyGatewayRedisIT {

    private static final String KEY_PREFIX = "order:event:paid:";

    private static RedissonClient redissonClient;
    private static OrderEventIdempotencyGatewayImpl gateway;
    private String eventId;
    private String redisKey;

    @BeforeAll
    static void connectToRedis() {
        redissonClient = RedisIntegrationTestSupport.createClient();
        gateway = new OrderEventIdempotencyGatewayImpl(redissonClient);
    }

    @BeforeEach
    void setUp() {
        eventId = "junit-" + UUID.randomUUID();
        redisKey = KEY_PREFIX + eventId;
    }

    @AfterEach
    void tearDown() {
        redissonClient.getBucket(redisKey, StringCodec.INSTANCE).delete();
    }

    @AfterAll
    static void disconnectFromRedis() {
        if (redissonClient != null) {
            redissonClient.shutdown();
        }
    }

    @Test
    void claimRenewDoneAndReleaseEnforceOwnerInRedis() throws InterruptedException {
        assertEquals(OrderEventClaimResult.ACQUIRED, gateway.claim(eventId, "owner-a", 5));
        assertEquals(OrderEventClaimResult.IN_PROGRESS, gateway.claim(eventId, "owner-b", 5));

        assertFalse(gateway.renewLease(eventId, "owner-b", 5));
        assertFalse(gateway.markDone(eventId, "owner-b", 5));
        assertFalse(gateway.release(eventId, "owner-b"));
        assertTrue(gateway.renewLease(eventId, "owner-a", 5));

        assertTrue(gateway.markDone(eventId, "owner-a", 1));
        assertEquals(OrderEventClaimResult.ALREADY_DONE, gateway.claim(eventId, "owner-b", 5));
        assertTrue(redissonClient.getBucket(redisKey, StringCodec.INSTANCE).remainTimeToLive() > 0);

        RedisIntegrationTestSupport.awaitKeyExpiration(redissonClient, redisKey);
        assertEquals(OrderEventClaimResult.ACQUIRED, gateway.claim(eventId, "owner-b", 5));
        assertTrue(gateway.release(eventId, "owner-b"));
        assertFalse(redissonClient.getBucket(redisKey, StringCodec.INSTANCE).isExists());
    }

    @Test
    void expiredOwnerCannotModifyLeaseClaimedByNewOwner() throws InterruptedException {
        assertEquals(OrderEventClaimResult.ACQUIRED, gateway.claim(eventId, "owner-a", 1));
        RedisIntegrationTestSupport.awaitKeyExpiration(redissonClient, redisKey);
        assertEquals(OrderEventClaimResult.ACQUIRED, gateway.claim(eventId, "owner-b", 5));

        assertFalse(gateway.renewLease(eventId, "owner-a", 5));
        assertFalse(gateway.markDone(eventId, "owner-a", 5));
        assertFalse(gateway.release(eventId, "owner-a"));
        assertEquals(OrderEventClaimResult.IN_PROGRESS, gateway.claim(eventId, "owner-c", 5));

        assertTrue(gateway.markDone(eventId, "owner-b", 5));
        assertEquals(OrderEventClaimResult.ALREADY_DONE, gateway.claim(eventId, "owner-c", 5));
    }

    @Test
    void concurrentClaimsHaveExactlyOneRedisOwner() throws Exception {
        int contenderCount = 8;
        ExecutorService executor = Executors.newFixedThreadPool(contenderCount);
        CountDownLatch ready = new CountDownLatch(contenderCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<OrderEventClaimResult>> results = new ArrayList<>();

        try {
            for (int i = 0; i < contenderCount; i++) {
                final String ownerToken = "owner-" + i;
                results.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("timed out waiting to start concurrent claims");
                    }
                    return gateway.claim(eventId, ownerToken, 5);
                }));
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            long acquiredCount = 0;
            long inProgressCount = 0;
            for (Future<OrderEventClaimResult> result : results) {
                OrderEventClaimResult claimResult = result.get(5, TimeUnit.SECONDS);
                if (claimResult == OrderEventClaimResult.ACQUIRED) {
                    acquiredCount++;
                } else if (claimResult == OrderEventClaimResult.IN_PROGRESS) {
                    inProgressCount++;
                }
            }

            assertEquals(1L, acquiredCount);
            assertEquals(contenderCount - 1L, inProgressCount);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }
}
