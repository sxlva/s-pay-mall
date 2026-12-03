package cn.fcr.infrastructure.mall.product.gateway;

import cn.fcr.infrastructure.support.RedisIntegrationTestSupport;
import cn.fcr.types.exception.AppException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;

import java.lang.reflect.Field;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 使用真实 Redis 验证库存缓存哨兵与必需库存键的 Lua 保护。
 *
 * @author 傅崇睿
 */
class StockGatewayRedisIT {

    private static final String STATUS_KEY = "mall:stock:cache:state";
    private static final String STOCK_KEY_PREFIX = "mall:product:stock:";

    private static RedissonClient redissonClient;
    private static StockGatewayImpl stockGateway;
    private String stockKey;
    private Long productId;

    @BeforeAll
    static void connectToRedis() throws ReflectiveOperationException {
        redissonClient = RedisIntegrationTestSupport.createClient();
        if (redissonClient.getBucket(STATUS_KEY, StringCodec.INSTANCE).isExists()) {
            redissonClient.shutdown();
            redissonClient = null;
            throw new IllegalStateException("Redis 集成测试数据库已存在库存状态哨兵；请改用专用数据库");
        }
        stockGateway = new StockGatewayImpl();
        Field clientField = StockGatewayImpl.class.getDeclaredField("redissonClient");
        clientField.setAccessible(true);
        clientField.set(stockGateway, redissonClient);
    }

    @BeforeEach
    void setUp() {
        productId = ThreadLocalRandom.current().nextLong(1_000_000_000_000L, Long.MAX_VALUE);
        stockKey = STOCK_KEY_PREFIX + productId;
        redissonClient.getBucket(stockKey, StringCodec.INSTANCE).delete();
        redissonClient.getBucket(STATUS_KEY, StringCodec.INSTANCE).set("READY");
    }

    @AfterEach
    void tearDown() {
        redissonClient.getBucket(stockKey, StringCodec.INSTANCE).delete();
        redissonClient.getBucket(STATUS_KEY, StringCodec.INSTANCE).delete();
    }

    @AfterAll
    static void disconnectFromRedis() {
        if (redissonClient != null) {
            redissonClient.shutdown();
        }
    }

    @Test
    void missingRequiredStockKeyDegradesCacheAndRejectsReadsAndWrites() {
        assertThrows(AppException.class, () -> stockGateway.getStock(productId));
        assertEquals("DEGRADED", redissonClient.getBucket(STATUS_KEY, StringCodec.INSTANCE).get());

        assertThrows(AppException.class, () -> stockGateway.deductStock(productId, 1));
        assertThrows(AppException.class, () -> stockGateway.restoreStock(productId, 1));
        assertThrows(AppException.class, () -> stockGateway.setStock(productId, 10));
        assertEquals("DEGRADED", redissonClient.getBucket(STATUS_KEY, StringCodec.INSTANCE).get());
    }

    @Test
    void degradedSentinelRejectsInventoryOperationsWithoutChangingStock() {
        redissonClient.getBucket(stockKey, StringCodec.INSTANCE).set("12");
        redissonClient.getBucket(STATUS_KEY, StringCodec.INSTANCE).set("DEGRADED");

        assertThrows(AppException.class, () -> stockGateway.getStock(productId));
        assertThrows(AppException.class, () -> stockGateway.deductStock(productId, 2));
        assertThrows(AppException.class, () -> stockGateway.restoreStock(productId, 2));
        assertThrows(AppException.class, () -> stockGateway.setStock(productId, 3));

        assertEquals("12", redissonClient.getBucket(stockKey, StringCodec.INSTANCE).get());
        assertEquals("DEGRADED", redissonClient.getBucket(STATUS_KEY, StringCodec.INSTANCE).get());
    }

    @Test
    void missingSentinelFailsClosedAndWritesDegradedState() {
        redissonClient.getBucket(STATUS_KEY, StringCodec.INSTANCE).delete();
        redissonClient.getBucket(stockKey, StringCodec.INSTANCE).set("7");

        assertThrows(AppException.class, () -> stockGateway.getStock(productId));

        assertEquals("DEGRADED", redissonClient.getBucket(STATUS_KEY, StringCodec.INSTANCE).get());
        assertEquals("7", redissonClient.getBucket(stockKey, StringCodec.INSTANCE).get());
    }
}
