package cn.fcr.domain.mall.product.gateway;

import cn.fcr.domain.mall.product.model.valobj.StockCacheStatus;
import cn.fcr.domain.mall.product.model.valobj.StockRestoreResult;

/**
 * 库存网关接口，提供库存预扣减和恢复的原子操作能力。
 * Domain 层定义接口，Infrastructure 层实现具体技术细节。
 *
 * @author 傅崇睿
 */
public interface IStockGateway {

    /**
     * 预扣减库存
     * 使用原子操作保证库存扣减的正确性
     *
     * @param productId 商品ID
     * @param quantity  扣减数量
     * @return 扣减后剩余库存
     * @throws cn.fcr.types.exception.AppException 如果库存不足
     */
    long deductStock(Long productId, Integer quantity);

    /**
     * 恢复库存
     * 用于订单取消或超时关闭时恢复库存
     *
     * @param productId 商品ID
     * @param quantity  恢复数量
     * @return 恢复后库存
     */
    long restoreStock(Long productId, Integer quantity);

    /**
     * 获取当前库存
     *
     * @param productId 商品ID
     * @return 当前库存数量
     */
    long getStock(Long productId);

    /**
     * 将管理员明确设置的 MySQL 库存同步到 Redis 已存在的库存键。
     * 若键缺失会触发全局降级，禁止借此自动修复丢失缓存。
     *
     * @param productId 商品ID
     * @return 同步后的库存值
     */
    long syncAdminStockUpdate(Long productId);

    /**
     * 直接设置商品库存到 Redis 已存在的库存键
     * 用于明确的管理员库存调整
     *
     * @param productId 商品ID
     * @param stock     库存值
     * @return 设置后的库存值
     */
    long setStock(Long productId, Integer stock);

    /**
     * 同步扣减 MySQL 数据库库存
     * 支付成功后调用，确保 Redis 预扣结果持久化到 MySQL
     * 使用乐观锁保证幂等性：只有库存充足时才扣减
     *
     * @param productId 商品ID
     * @param quantity  扣减数量
     * @return true=扣减成功，false=库存不足或商品不存在
     * @throws RuntimeException 数据库操作异常；调用方应保证异常触发当前事务回滚
     */
    boolean syncDBStockDeduct(Long productId, Integer quantity);

    /**
     * 查询 Redis 中的全局库存缓存状态哨兵。
     *
     * @return 缓存状态；哨兵不存在时返回 null，非法值按 DEGRADED 处理
     */
    StockCacheStatus getCacheStatus();

    /**
     * 判断 Redis 全局缓存状态哨兵是否存在。
     *
     * @return 存在时为 true
     */
    boolean hasCacheStatusKey();

    /**
     * 设置 Redis 全局缓存状态哨兵。
     *
     * @param status 缓存状态
     */
    void setCacheStatus(StockCacheStatus status);

    /**
     * 检查商品库存键是否存在，不会从 MySQL 回填。
     *
     * @param productId 商品 ID
     * @return 存在时为 true
     */
    boolean hasStockKey(Long productId);

    /**
     * 仅供首次安装初始化阶段写入库存缓存。
     *
     * @param productId 商品 ID
     * @param stock     MySQL 库存
     */
    void initializeStockCache(Long productId, Integer stock);

    /**
     * 初始化新建商品的库存键；仅在缓存 READY 且该键不存在时创建。
     *
     * @param productId 商品 ID
     * @param stock     商品库存
     */
    void addNewProductStock(Long productId, Integer stock);

    /**
     * 获取库存恢复任务的 Redis 侧租约。
     *
     * @param taskId       任务 ID
     * @param productId    商品 ID
     * @param ownerToken   处理者令牌
     * @param leaseSeconds 租约秒数
     * @return 是否已完成、成功领取、被其他处理者持有或缓存异常
     */
    StockRestoreResult acquireStockRestoreTask(String taskId, Long productId, String ownerToken, int leaseSeconds);

    /**
     * 使用当前 Redis 侧租约原子恢复库存并写入永久完成标记。
     *
     * @param taskId     任务 ID
     * @param productId  商品 ID
     * @param quantity   恢复数量
     * @param ownerToken 处理者令牌
     * @return Lua 脚本结果
     */
    StockRestoreResult restoreStockForTask(String taskId, Long productId, Integer quantity, String ownerToken);

    /**
     * 释放指定处理者的 Redis 侧租约；不会删除库存完成标记。
     *
     * @param taskId     任务 ID
     * @param ownerToken 处理者令牌
     */
    void releaseStockRestoreTask(String taskId, String ownerToken);

    /**
     * 清理已在 MySQL 中长期确认为 DONE 的 Redis 幂等标记。
     *
     * @param taskId 已完成任务 ID
     */
    void removeStockRestoreDoneMarker(String taskId);
}