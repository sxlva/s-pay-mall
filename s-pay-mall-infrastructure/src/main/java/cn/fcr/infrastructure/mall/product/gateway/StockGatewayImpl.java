package cn.fcr.infrastructure.mall.product.gateway;

import cn.fcr.domain.mall.product.adapter.repository.IProductRepository;
import cn.fcr.domain.mall.product.gateway.IStockGateway;
import cn.fcr.domain.mall.product.model.valobj.StockCacheStatus;
import cn.fcr.domain.mall.product.model.valobj.StockRestoreResult;
import cn.fcr.types.exception.AppException;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.List;

/**
 * 库存网关实现，使用 Redis Lua 原子校验缓存状态并读写库存。
 *
 * @author 傅崇睿
 */
@Slf4j
@Component
public class StockGatewayImpl implements IStockGateway {

    @Resource
    private RedissonClient redissonClient;

    @Resource
    private IProductRepository productRepository;

    private static final String STOCK_KEY_PREFIX = "mall:product:stock:";
    private static final String CACHE_STATUS_KEY = "mall:stock:cache:state";
    private static final String RESTORE_DONE_KEY_PREFIX = "mall:stock:restore:done:";
    private static final String RESTORE_OWNER_KEY_PREFIX = "mall:stock:restore:owner:";

    private static final String DEDUCT_SCRIPT =
            "local state = redis.call('GET', KEYS[1]) " +
            "if state ~= 'READY' then if not state then redis.call('SET', KEYS[1], 'DEGRADED') end return -2 end " +
            "if redis.call('EXISTS', KEYS[2]) == 0 then " +
            "redis.call('SET', KEYS[1], 'DEGRADED'); return -3 end " +
            "local remaining = redis.call('DECRBY', KEYS[2], ARGV[1]) " +
            "if remaining < 0 then redis.call('INCRBY', KEYS[2], ARGV[1]); return -1 end " +
            "return remaining";

    private static final String GET_STOCK_SCRIPT =
            "local state = redis.call('GET', KEYS[1]) " +
            "if state ~= 'READY' then if not state then redis.call('SET', KEYS[1], 'DEGRADED') end return -2 end " +
            "if redis.call('EXISTS', KEYS[2]) == 0 then " +
            "redis.call('SET', KEYS[1], 'DEGRADED'); return -3 end " +
            "return tonumber(redis.call('GET', KEYS[2])) or -3";

    private static final String RESTORE_SCRIPT =
            "local state = redis.call('GET', KEYS[1]) " +
            "if state ~= 'READY' then if not state then redis.call('SET', KEYS[1], 'DEGRADED') end return -2 end " +
            "if redis.call('EXISTS', KEYS[2]) == 0 then " +
            "redis.call('SET', KEYS[1], 'DEGRADED'); return -3 end " +
            "return redis.call('INCRBY', KEYS[2], ARGV[1])";

    private static final String SET_EXISTING_STOCK_SCRIPT =
            "local state = redis.call('GET', KEYS[1]) " +
            "if state ~= 'READY' then if not state then redis.call('SET', KEYS[1], 'DEGRADED') end return -2 end " +
            "if redis.call('EXISTS', KEYS[2]) == 0 then " +
            "redis.call('SET', KEYS[1], 'DEGRADED'); return -3 end " +
            "redis.call('SET', KEYS[2], ARGV[1]); return 1";

    private static final String INITIALIZE_STOCK_SCRIPT =
            "if redis.call('GET', KEYS[1]) == 'READY' then return -2 end " +
            "redis.call('SET', KEYS[2], ARGV[1]); return 1";

    private static final String ADD_NEW_PRODUCT_STOCK_SCRIPT =
            "local state = redis.call('GET', KEYS[1]) " +
            "if state ~= 'READY' then if not state then redis.call('SET', KEYS[1], 'DEGRADED') end return -2 end " +
            "if redis.call('EXISTS', KEYS[2]) == 1 then return 0 end " +
            "redis.call('SET', KEYS[2], ARGV[1]); return 1";

    private static final String ACQUIRE_RESTORE_TASK_SCRIPT =
            "if redis.call('EXISTS', KEYS[3]) == 1 then return 2 end " +
            "local state = redis.call('GET', KEYS[1]) " +
            "if state ~= 'READY' then if not state then redis.call('SET', KEYS[1], 'DEGRADED') end return -2 end " +
            "if redis.call('EXISTS', KEYS[2]) == 0 then " +
            "redis.call('SET', KEYS[1], 'DEGRADED'); return -3 end " +
            "local owner = redis.call('GET', KEYS[4]) " +
            "if owner and owner ~= ARGV[1] then return 0 end " +
            "redis.call('SET', KEYS[4], ARGV[1], 'PX', ARGV[2]); return 1";

    private static final String APPLY_RESTORE_TASK_SCRIPT =
            "if redis.call('EXISTS', KEYS[3]) == 1 then return 2 end " +
            "local state = redis.call('GET', KEYS[1]) " +
            "if state ~= 'READY' then if not state then redis.call('SET', KEYS[1], 'DEGRADED') end return -2 end " +
            "if redis.call('EXISTS', KEYS[2]) == 0 then " +
            "redis.call('SET', KEYS[1], 'DEGRADED'); return -3 end " +
            "if redis.call('GET', KEYS[4]) ~= ARGV[1] or redis.call('PTTL', KEYS[4]) <= 0 then return -4 end " +
            "redis.call('INCRBY', KEYS[2], ARGV[2]) " +
            "redis.call('SET', KEYS[3], '1') " +
            "redis.call('DEL', KEYS[4]) " +
            "return 1";

    private static final String RELEASE_RESTORE_TASK_SCRIPT =
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end " +
            "return 0";

    private static final String REMOVE_DONE_MARKER_SCRIPT =
            "if redis.call('EXISTS', KEYS[2]) == 1 then return 0 end " +
            "return redis.call('DEL', KEYS[1])";

    @Override
    public long deductStock(Long productId, Integer quantity) {
        Long result = eval(DEDUCT_SCRIPT, List.of(CACHE_STATUS_KEY, stockKey(productId)), quantity);
        if (result == -1L) {
            throw new AppException("STOCK_INSUFFICIENT", "商品库存不足，无法下单");
        }
        if (result < 0) {
            throw cacheUnavailable(productId);
        }
        log.info("【库存扣减成功】productId={}, 扣减后库存={}", productId, result);
        return result;
    }

    @Override
    public long restoreStock(Long productId, Integer quantity) {
        Long result = eval(RESTORE_SCRIPT, List.of(CACHE_STATUS_KEY, stockKey(productId)), quantity);
        if (result < 0) {
            throw cacheUnavailable(productId);
        }
        log.info("【库存恢复成功】productId={}, 恢复数量={}, 新库存={}", productId, quantity, result);
        return result;
    }

    @Override
    public long getStock(Long productId) {
        Long result = eval(GET_STOCK_SCRIPT, List.of(CACHE_STATUS_KEY, stockKey(productId)));
        if (result < 0) {
            throw cacheUnavailable(productId);
        }
        return result;
    }

    @Override
    public long syncAdminStockUpdate(Long productId) {
        Integer stockFromDB = productRepository.queryStockByProductId(productId);
        if (stockFromDB == null) {
            log.warn("【库存同步】productId={}, 商品不存在或已下架，跳过同步", productId);
            return 0;
        }
        long result = setStock(productId, stockFromDB);
        log.info("【库存同步成功】productId={}, DB库存={}, Redis库存已同步", productId, stockFromDB);
        return result;
    }

    @Override
    public long setStock(Long productId, Integer stock) {
        Long result = eval(SET_EXISTING_STOCK_SCRIPT,
                List.of(CACHE_STATUS_KEY, stockKey(productId)), stock);
        if (result < 0) {
            throw cacheUnavailable(productId);
        }
        log.info("【库存设置成功】productId={}, 新库存={}", productId, stock);
        return stock;
    }

    @Override
    public boolean syncDBStockDeduct(Long productId, Integer quantity) {
        int affectedRows = productRepository.decreaseStock(productId, quantity);
        if (affectedRows == 1) {
            log.info("【DB库存扣减成功】productId={}, quantity={}", productId, quantity);
            return true;
        }
        Integer currentStock = productRepository.queryStockByProductId(productId);
        log.warn("【DB库存扣减失败】productId={}, quantity={}, affectedRows={}, 当前库存={}或商品不存在",
                productId, quantity, affectedRows, currentStock);
        return false;
    }

    @Override
    public StockCacheStatus getCacheStatus() {
        String status = redissonClient.<String>getBucket(CACHE_STATUS_KEY, StringCodec.INSTANCE).get();
        if (status == null) {
            return null;
        }
        try {
            return StockCacheStatus.valueOf(status);
        } catch (IllegalArgumentException e) {
            log.error("Redis 库存缓存状态哨兵非法，按 DEGRADED 处理: status={}", status);
            return StockCacheStatus.DEGRADED;
        }
    }

    @Override
    public boolean hasCacheStatusKey() {
        return redissonClient.getBucket(CACHE_STATUS_KEY, StringCodec.INSTANCE).isExists();
    }

    @Override
    public void setCacheStatus(StockCacheStatus status) {
        redissonClient.getBucket(CACHE_STATUS_KEY, StringCodec.INSTANCE).set(status.name());
    }

    @Override
    public boolean hasStockKey(Long productId) {
        return redissonClient.getBucket(stockKey(productId), StringCodec.INSTANCE).isExists();
    }

    @Override
    public void initializeStockCache(Long productId, Integer stock) {
        Long result = eval(INITIALIZE_STOCK_SCRIPT,
                List.of(CACHE_STATUS_KEY, stockKey(productId)), stock);
        if (result != 1L) {
            throw cacheUnavailable(productId);
        }
    }

    @Override
    public void addNewProductStock(Long productId, Integer stock) {
        Long result = eval(ADD_NEW_PRODUCT_STOCK_SCRIPT,
                List.of(CACHE_STATUS_KEY, stockKey(productId)), stock);
        if (result < 0) {
            throw cacheUnavailable(productId);
        }
    }

    @Override
    public StockRestoreResult acquireStockRestoreTask(String taskId, Long productId,
                                                       String ownerToken, int leaseSeconds) {
        Long result = eval(ACQUIRE_RESTORE_TASK_SCRIPT,
                List.of(CACHE_STATUS_KEY, stockKey(productId), restoreDoneKey(taskId), restoreOwnerKey(taskId)),
                ownerToken, leaseSeconds * 1000L);
        if (result == 2L) {
            return StockRestoreResult.ALREADY_DONE;
        }
        if (result == 1L) {
            return StockRestoreResult.ACQUIRED;
        }
        if (result == 0L) {
            return StockRestoreResult.INVALID_OWNER;
        }
        return StockRestoreResult.CACHE_DEGRADED;
    }

    @Override
    public StockRestoreResult restoreStockForTask(String taskId, Long productId,
                                                   Integer quantity, String ownerToken) {
        Long result = eval(APPLY_RESTORE_TASK_SCRIPT,
                List.of(CACHE_STATUS_KEY, stockKey(productId), restoreDoneKey(taskId), restoreOwnerKey(taskId)),
                ownerToken, quantity);
        if (result == 2L || result == 1L) {
            return result == 2L ? StockRestoreResult.ALREADY_DONE : StockRestoreResult.RESTORED;
        }
        if (result == -4L) {
            return StockRestoreResult.INVALID_OWNER;
        }
        return StockRestoreResult.CACHE_DEGRADED;
    }

    @Override
    public void releaseStockRestoreTask(String taskId, String ownerToken) {
        eval(RELEASE_RESTORE_TASK_SCRIPT, List.of(restoreOwnerKey(taskId)), ownerToken);
    }

    @Override
    public void removeStockRestoreDoneMarker(String taskId) {
        eval(REMOVE_DONE_MARKER_SCRIPT,
                List.of(restoreDoneKey(taskId), restoreOwnerKey(taskId)));
    }

    private Long eval(String script, List<Object> keys, Object... args) {
        return redissonClient.getScript(StringCodec.INSTANCE)
                .eval(RScript.Mode.READ_WRITE, script, RScript.ReturnType.INTEGER, keys, args);
    }

    private String stockKey(Long productId) {
        return STOCK_KEY_PREFIX + productId;
    }

    private String restoreDoneKey(String taskId) {
        return RESTORE_DONE_KEY_PREFIX + taskId;
    }

    private String restoreOwnerKey(String taskId) {
        return RESTORE_OWNER_KEY_PREFIX + taskId;
    }

    private AppException cacheUnavailable(Long productId) {
        return new AppException("STOCK_CACHE_UNAVAILABLE",
                "Redis 库存缓存不可用或已降级，拒绝继续执行库存操作: productId=" + productId);
    }
}
