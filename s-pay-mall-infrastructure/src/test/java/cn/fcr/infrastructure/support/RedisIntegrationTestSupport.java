package cn.fcr.infrastructure.support;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import org.redisson.config.SingleServerConfig;

/**
 * 创建仅供显式 Redis 集成测试使用的 Redisson 客户端。
 *
 * <p>默认使用本地 26379 端口和专用 DB 15；可通过系统属性覆盖地址/DB，密码从
 * {@code REDIS_TEST_PASSWORD} 或项目环境变量 {@code REDIS_PASSWORD} 读取。</p>
 *
 * @author 傅崇睿
 */
public final class RedisIntegrationTestSupport {

    private RedisIntegrationTestSupport() {
    }

    /**
     * 连接本地专用 Redis 数据库；地址、数据库号和密码可由测试环境覆盖。
     *
     * @return Redis 客户端
     */
    public static RedissonClient createClient() {
        Config config = new Config();
        SingleServerConfig server = config.useSingleServer()
                .setAddress(System.getProperty("redis.test.address", "redis://127.0.0.1:26379"))
                .setDatabase(Integer.getInteger("redis.test.database", 15));
        String password = System.getenv("REDIS_TEST_PASSWORD");
        if (password == null || password.trim().isEmpty()) {
            password = System.getenv("REDIS_PASSWORD");
        }
        if (password != null && !password.trim().isEmpty()) {
            server.setPassword(password);
        }
        return Redisson.create(config);
    }

    /**
     * 等待指定 Redis 键过期，超时则让集成测试失败。
     *
     * @param redissonClient Redis 客户端
     * @param key Redis 键
     * @throws InterruptedException 当前线程等待时被中断
     */
    public static void awaitKeyExpiration(RedissonClient redissonClient, String key) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + 5_000_000_000L;
        while (redissonClient.getBucket(key, StringCodec.INSTANCE).isExists()) {
            if (System.nanoTime() >= deadlineNanos) {
                throw new AssertionError("Redis 键未在等待时间内过期: " + key);
            }
            Thread.sleep(25L);
        }
    }
}
