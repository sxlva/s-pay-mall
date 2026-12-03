package cn.fcr.test;

import cn.fcr.domain.mall.cart.model.valobj.CartItemVO;
import cn.fcr.domain.mall.product.gateway.IStockGateway;
import cn.fcr.domain.order.service.IMallOrderService;
import cn.fcr.infrastructure.dao.mall.IProductDao;
import cn.fcr.infrastructure.dao.mall.po.Product;
import cn.fcr.types.exception.AppException;
import lombok.extern.slf4j.Slf4j;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.junit4.SpringRunner;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 使用真实 MySQL 与 Redis 验证库存并发扣减不会超卖。
 *
 * <p>覆盖下单阶段 Redis 原子预扣、支付阶段 MySQL 条件扣减，以及 Redis 超量扣减回滚。
 * 该测试与 Redis Lua 网关测试不同，会通过完整 Spring Bean 调用并发业务链路。</p>
 *
 * @author 傅崇睿
 */
@Slf4j
@RunWith(SpringRunner.class)
@SpringBootTest
public class StockConcurrencyE2EIT {

    private static final String STOCK_KEY_PREFIX = "mall:product:stock:";
    private static final String CACHE_STATUS_KEY = "mall:stock:cache:state";
    private static final int THREAD_COUNT = 50;

    @Autowired
    private IMallOrderService mallOrderService;

    @Autowired
    private IStockGateway stockGateway;

    @Autowired
    private RedissonClient redissonClient;

    @Autowired
    private IProductDao productDao;

    private final List<Long> testProductIds = new ArrayList<>();

    @Before
    public void verifyRedisCacheReady() {
        assertEquals("并发扣减 E2E 测试要求专用 Redis 中库存缓存状态已是 READY",
                "READY", redissonClient.getBucket(CACHE_STATUS_KEY, StringCodec.INSTANCE).get());
    }

    /**
     * 删除本测试创建的 Redis 库存键和商品记录。
     */
    @After
    public void cleanup() {
        for (Long productId : testProductIds) {
            redissonClient.getAtomicLong(STOCK_KEY_PREFIX + productId).delete();
            productDao.deleteById(productId);
        }
        testProductIds.clear();
    }

    /**
     * 50 个线程同时预扣 10 件库存，成功数不得超过初始库存。
     *
     * @throws Exception 并发任务执行失败
     */
    @Test
    public void testCheckAndDeductStock_concurrent_noOversell() throws Exception {
        int initialStock = 10;
        Long productId = createTestProduct(initialStock);
        redissonClient.getAtomicLong(STOCK_KEY_PREFIX + productId).set(initialStock);

        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger rejectedCount = new AtomicInteger();
        List<Future<?>> futures = fireConcurrently(THREAD_COUNT, () -> {
            CartItemVO cartItem = CartItemVO.builder()
                    .productId(productId)
                    .productName("库存并发 E2E 测试商品")
                    .productPrice(new BigDecimal("9.95"))
                    .quantity(1)
                    .build();
            try {
                mallOrderService.checkAndDeductStock(Collections.singletonList(cartItem));
                successCount.incrementAndGet();
            } catch (IllegalArgumentException | AppException expected) {
                rejectedCount.incrementAndGet();
            }
        });

        awaitAll(futures);

        long redisStock = redissonClient.getAtomicLong(STOCK_KEY_PREFIX + productId).get();
        log.info("【Redis库存并发】初始库存={}, 成功={}, 被拒={}, Redis终态={}",
                initialStock, successCount.get(), rejectedCount.get(), redisStock);

        assertEquals("成功预扣数必须恰好等于初始库存", initialStock, successCount.get());
        assertEquals("剩余请求必须因库存不足被拒", THREAD_COUNT - initialStock, rejectedCount.get());
        assertEquals("Redis 终态库存应为 0", 0L, redisStock);
        assertTrue("Redis 库存不得为负", redisStock >= 0);
        assertEquals("下单阶段不应扣减 MySQL 库存", Integer.valueOf(initialStock),
                productDao.selectById(productId).getStock());
    }

    /**
     * 50 个线程同时执行 MySQL 条件扣减，成功数不得超过初始库存。
     *
     * @throws Exception 并发任务执行失败
     */
    @Test
    public void testSyncDBStockDeduct_concurrent_noNegativeStock() throws Exception {
        int initialStock = 10;
        Long productId = createTestProduct(initialStock);
        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger rejectedCount = new AtomicInteger();

        List<Future<?>> futures = fireConcurrently(THREAD_COUNT, () -> {
            if (stockGateway.syncDBStockDeduct(productId, 1)) {
                successCount.incrementAndGet();
            } else {
                rejectedCount.incrementAndGet();
            }
        });

        awaitAll(futures);

        Integer dbStock = productDao.selectById(productId).getStock();
        log.info("【MySQL库存并发】初始库存={}, 成功={}, 失败={}, DB终态={}",
                initialStock, successCount.get(), rejectedCount.get(), dbStock);

        assertEquals("MySQL 条件扣减成功数必须恰好等于初始库存", initialStock, successCount.get());
        assertEquals("剩余请求必须扣减失败", THREAD_COUNT - initialStock, rejectedCount.get());
        assertEquals("MySQL 终态库存应为 0", Integer.valueOf(0), dbStock);
        assertTrue("MySQL 库存不得为负", dbStock >= 0);
    }

    /**
     * 单次扣减量超过库存时，Redis Lua 应回滚原子递减结果。
     */
    @Test
    public void testDeductStock_quantityExceedsStock_rollsBack() {
        int initialStock = 3;
        Long productId = createTestProduct(initialStock);
        redissonClient.getAtomicLong(STOCK_KEY_PREFIX + productId).set(initialStock);

        try {
            stockGateway.deductStock(productId, 5);
            fail("库存不足时应抛出 AppException");
        } catch (AppException expected) {
            log.info("【Redis超量扣减】按预期拒绝: {}", expected.getMessage());
        }

        long redisStock = redissonClient.getAtomicLong(STOCK_KEY_PREFIX + productId).get();
        assertEquals("扣减失败后 Redis 库存必须恢复至初始值", (long) initialStock, redisStock);
        assertTrue("回滚后库存不得为负", redisStock >= 0);
    }

    private Long createTestProduct(int stock) {
        Product product = new Product();
        product.setCategoryId(1L);
        product.setName("库存并发测试商品-" + UUID.randomUUID().toString().substring(0, 8));
        product.setDescription("真实 Redis/MySQL 库存并发 E2E 测试专用");
        product.setPrice(new BigDecimal("9.95"));
        product.setStock(stock);
        product.setCategory("测试");
        product.setStatus(1);
        product.setCreateTime(LocalDateTime.now());
        product.setUpdateTime(LocalDateTime.now());
        productDao.insert(product);
        testProductIds.add(product.getId());
        return product.getId();
    }

    private List<Future<?>> fireConcurrently(int threadCount, Runnable task) throws InterruptedException {
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch fire = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threadCount; i++) {
            futures.add(executor.submit(() -> {
                ready.countDown();
                try {
                    fire.await();
                    task.run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("并发库存测试线程被中断", e);
                }
            }));
        }

        try {
            assertTrue("并发线程未在超时时间内就绪", ready.await(10, TimeUnit.SECONDS));
        } finally {
            fire.countDown();
            executor.shutdown();
        }
        return futures;
    }

    private void awaitAll(List<Future<?>> futures) throws Exception {
        for (Future<?> future : futures) {
            future.get(60, TimeUnit.SECONDS);
        }
    }
}
