# 模块三：库存服务（Stock Service）

> **领域上下文**：Mall Context
> **核心场景**：高并发下库存预扣、支付成功时持久化扣减、防超卖
> **依赖外部**：Redis / Redisson RScript(Lua)、RocketMQ、MySQL
> **关键性质**：**系统重难点**——分布式原子性、最终一致性、幂等性

---

## 一、模块定位

库存是电商系统的**核心资源**，直接关联交易可用性与资金安全。本系统采用 **"Redis 下单预扣 + 支付成功事务内扣减 MySQL"** 的双层架构：

| 层级 | 角色 | 一致性要求 | 实现 |
|------|------|------------|------|
| Redis（Redisson RScript/Lua） | 下单时原子预扣、取消时补偿恢复 | 订单待支付期间维护可售余额，并检查全局缓存哨兵 | `StockGatewayImpl` |
| MySQL（product.stock） | 持久库存；支付成功时在事务内扣减 | 与订单及支付单状态原子提交 | `IProductRepository.decreaseStock()` 乐观锁 |
| RocketMQ | 库存变更事件通道 | 当前未接入库存生产消费链路 | `product-stock-change-topic` 为预留接入点，见 §三 |

**为什么不在 DB 直接扣减？**
- DB 单行更新在 1k QPS 量级已是极限，难以承载高并发场景
- Redis Lua 将库存状态校验、Key 存在检查和原子扣减放在同一次服务端执行中

---

## 二、库存预扣减：核心流程

### 2.1 时序图（含三层检查分布）

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant C as MallOrderController
    participant S as OrderApplicationService
    participant M as MallOrderServiceImpl
    participant Stock as StockGatewayImpl
    participant R as Redis (Lua)

    U->>C: 下单请求
    C->>S: createOrder(userId, address)
    S->>M: checkAndDeductStock(cart)

    loop 逐商品检查
        M->>M: hasEnoughStock(productId, qty)
        Note over M: L1 预检查：stockGateway.getStock() >= qty
        alt 库存不足
            M->>M: restoreDeductedStock() 回滚已扣项
            M-->>S: throw IllegalArgumentException
        else 预检通过
            M->>Stock: deductStock(productId, quantity)
            Stock->>R: Lua 检查 READY/Key 后 DECRBY
            Note over Stock: L2 原子递减
            alt remainingStock < 0
                Stock->>R: Lua INCRBY 竞态补偿
                Note over Stock: L3 竞态补偿回滚
                Stock-->>M: throw AppException("STOCK_INSUFFICIENT")
                M->>M: restoreDeductedStock() 回滚已扣项
            else 扣减成功
                Stock-->>M: remainingStock
            end
        end
    end

    M-->>S: deductedItems
    S->>S: buildAndSaveOrder() 创建订单
```

### 2.2 关键代码：双层检查 + 补偿回滚

**StockGatewayImpl.deductStock() — Lua 原子扣减（L2 + L3）**

```lua
local state = redis.call('GET', KEYS[1])
if state ~= 'READY' then
    if not state then redis.call('SET', KEYS[1], 'DEGRADED') end
    return -2
end
if redis.call('EXISTS', KEYS[2]) == 0 then
    redis.call('SET', KEYS[1], 'DEGRADED')
    return -3
end
local remaining = redis.call('DECRBY', KEYS[2], ARGV[1])
if remaining < 0 then
    redis.call('INCRBY', KEYS[2], ARGV[1])
    return -1
end
return remaining
```

`KEYS[1]` 为 `mall:stock:cache:state`，`KEYS[2]` 为 `mall:product:stock:{productId}`。`-1` 表示库存不足，`-2/-3` 表示缓存不可用或降级；缺失库存键会在同一 Lua 脚本中熔断。

**MallOrderServiceImpl.checkAndDeductStock() — 预检查 + 回滚编排（L1）**

```java
// 文件: s-pay-mall-domain/.../order/service/impl/MallOrderServiceImpl.java (第44-65行)

public List<CartItemVO> checkAndDeductStock(List<CartItemVO> cart) {
    List<CartItemVO> deductedItems = new ArrayList<>();

    for (CartItemVO item : cart) {
        // L1：预检查 — 在调用 Redis 原子操作之前，先检查库存是否充足
        if (!hasEnoughStock(item.getProductId(), item.getQuantity())) {
            restoreDeductedStock(deductedItems);            // 回滚已扣项
            throw new IllegalArgumentException("商品库存不足: productId=" + item.getProductId());
        }
        try {
            stockGateway.deductStock(item.getProductId(), item.getQuantity());
            deductedItems.add(item);
        } catch (Exception e) {
            restoreDeductedStock(deductedItems);            // Redis 异常也回滚
            throw e;
        }
    }
    return deductedItems;
}
```

### 2.3 三层检查总览

| 检查层 | 位置 | 机制 | 作用 |
|--------|------|------|------|
| **L1 预检查** | `MallOrderServiceImpl.hasEnoughStock()` | `stockGateway.getStock() >= qty`（读 Redis 当前值） | 快速失败，避免不必要的原子操作 |
| **L2 原子递减** | `StockGatewayImpl.deductStock()` | Lua `DECRBY`（原子操作） | 实际执行库存扣减 |
| **L3 竞态补偿** | `StockGatewayImpl.deductStock()` | `remainingStock < 0` → Lua `INCRBY` 回滚 | 兜底保护并发的"最后一单位"超卖 |

**为什么需要 L3？**

线程 A 与线程 B 同时通过 L1 预检查（都看到 stock=1）→ A 先执行 L2 扣减成功（stock=0）→ B 再执行 L2 扣减到 -1 → L3 在 Lua 内触发回滚，保证 Redis 内扣减原子执行。

---

## 三、库存变更消费：策略路由 + 幂等闭环

> **现状**：`product-stock-change-topic` 目前**仅有消费者、无生产者**（订单主链路的 DB 库存同步由状态机
> `syncDBStockForPaySuccess()` 在支付成功事务内直接完成）。消费者与 Handler 链路保留，
> 作为存量消息兼容与后续库存事件化的接入点。
>
> **重要边界**：以下时序和 Handler 描述的是保留的兼容代码，不代表当前库存异步落库链路已经启用。该预留链路仍使用 `businessNo` 的旧 SETNX 幂等方式，不属于 `order_paid` 消费端已实现的 `eventId` 租约幂等。

### 3.1 时序图

```mermaid
sequenceDiagram
    autonumber
    participant MQ as RocketMQ<br/>(product-stock-change-topic)
    participant Consumer as ProductStockChangeRocketListener
    participant Handler as StockChangeHandler 策略<br/>(DeductHandler/RestoreHandler/AdminUpdateHandler)
    participant Idem as IdempotentGatewayImpl
    participant Stock as StockGatewayImpl

    MQ->>Consumer: onMessage(StockChangeMsgDTO)
    Note over Consumer: maxReconsumeTimes=5<br/>按 changeType 策略路由（supports()）
    Consumer->>Handler: handle(productId, msg)
    Handler->>Idem: tryAcquire(changeType, businessNo)
    Note over Idem: SETNX stock:event:{changeType}:{businessNo}<br/>值=PROCESSING，TTL 24h
    alt 获取失败（重复消费/处理中）
        Idem-->>Handler: false
        Handler-->>Consumer: 返回当前库存，跳过执行
        Consumer-->>MQ: ACK
    else 获取成功（首次处理）
        Idem-->>Handler: true
        Handler->>Stock: deductStock() / restoreStock() / setStock()
        Stock-->>Handler: 新库存值
        Note over Handler: 成功不释放（24h 自动过期）；<br/>异常 release + 抛异常触发 MQ 重试
        Handler-->>Consumer: 处理完成
        Consumer-->>MQ: ACK
    end
```

### 3.2 变更类型与策略映射

| 变更类型 | Handler | 幂等 businessType | 操作 |
|----------|---------|-------------------|------|
| `PAY_DEDUCT` | `DeductHandler` | `deduct` | `deductStock()` Redis 原子扣减 |
| `ORDER_RESTORE` | `RestoreHandler` | `restore` | `restoreStock()` Redis 原子恢复 |
| `ADMIN_UPDATE` | `AdminUpdateHandler` | `admin_update` | `setStock()` Redis 覆盖 |

### 3.3 幂等 Key 规范

```java
// 文件: IdempotentGatewayImpl.java — buildKey()

public String buildKey(String businessType, String businessNo) {
    return "stock:event:" + businessType + ":" + businessNo;
    // 例：stock:event:deduct:{orderId}
}
```

| 维度 | 规范 |
|------|------|
| Key 格式 | `stock:event:{businessType}:{businessNo}`（前缀 `stock:event:` 为历史兼容保留） |
| 值 | `PROCESSING`（处理中标记）；完成后可被业务结果值覆盖（如下单幂等记录 orderNo） |
| TTL | 24h，覆盖 MQ 重试窗口 |
| 失败语义 | 异常时 `release()` 释放幂等键并抛异常，交给 MQ 重投；成功不释放，重投自然跳过 |

---

## 四、订单取消：持久化库存恢复补偿

```mermaid
sequenceDiagram
    participant U as 用户/系统
    participant S as OrderApplicationService
    participant TX as OrderTransactionService
    participant DB as MySQL
    participant Tasks as StockRestoreTaskGateway
    participant Job as StockRestoreTaskJob
    participant Stock as StockGatewayImpl
    participant R as Redis

    U->>S: cancelOrder(orderId) / handleTimeoutCloseOrder(orderNo)
    S->>TX: cancelOrderInTransaction()（@Transactional）
    TX->>SM: cancel(orderNo)
    SM->>SM: order.canCancel() 状态守卫
    alt 状态不允许取消
        SM-->>S: false
    else 允许取消
        SM->>DB: 条件更新 order_main INIT→CANCELED
        SM->>DB: 关闭 pay_order（仅 WAIT_PAY/PAYING）
        TX->>DB: 每个 order_item 写入唯一补偿任务
        Note over DB: 状态更新与任务插入同事务提交
        TX-->>S: true
    end
    S->>Job: 事务提交后立即尝试处理订单任务
    Job->>DB: 查询到期任务
    Job->>R: Lua 获取任务租约（DONE / READY / Key / Owner 检查）
    Job->>DB: 条件领取任务（状态 + owner_token + lease）
    Job->>R: Lua 校验租约、增加库存并写永久 DONE 标记
    Job->>DB: 条件更新任务 DONE
    Note over Job,DB: 失败则条件更新回 PENDING 并记录重试时间
    Note over Job,R: 即时处理失败不丢任务，由定时 Job 重试
    loop 每 10 秒扫描到期任务
        Job->>DB: 领取并处理 PENDING 或租约过期任务
    end
```

取消状态更新与每个订单项任务在同一个 MySQL 事务内提交；任一任务插入失败都会回滚取消。Redis 操作在提交后执行，Redis 失败不会丢失任务。

`stock_restore_task` 使用 `order_item_id` 唯一约束防止重复创建，处理状态为 `PENDING / PROCESSING / DONE`。MySQL 领取和完成都使用条件更新，完成更新还必须匹配 `owner_token` 且 `lease_expire_time > NOW(3)`。Redis 先获取 120 秒租约，再尝试 MySQL 条件领取；Lua 在 CLAIM 与 APPLY 阶段均按 DONE、缓存 READY、库存键存在、owner token 的顺序校验。APPLY 在一个脚本内增加库存、写入无 TTL 的 DONE 标记并删除租约。无效 owner 不能覆盖当前状态。单任务只执行同步的 Redis 脚本和数据库状态更新，租约设为 120 秒且不续期；处理超过租约时，过期 owner 无法通过 Redis 脚本及 MySQL 条件更新，后续扫描可重新领取。

若 Redis 已恢复但 MySQL DONE 回写失败，后续重试会读到 Redis DONE 标记而不会重复加库存。MySQL 已 DONE 超过 30 天后，清理 Job 才移除 Redis 完成标记；MySQL DONE 记录保留。Redis 数据丢失不属于 Lua 幂等可解决的范围，必须执行 §六人工恢复流程。

---

## 五、库存缓存初始化与完整性保护

```mermaid
flowchart LR
    A["应用启动<br/>StockPreheatRunner"] --> B{"MySQL 状态"}
    B -->|"UNINITIALIZED 且无订单/任务"| C["先写 Redis DEGRADED"]
    C --> D["仅首次安装：写入上架商品库存"]
    D --> E["MySQL READY"]
    E --> F["Redis READY"]
    B -->|"READY"| G["检查 Redis 哨兵和必需库存键"]
    G -->|"均存在"| H["保持 READY；不覆盖库存"]
    G -->|"缺失/异常"| I["MySQL + Redis DEGRADED"]
    B -->|"DEGRADED"| I
```

**必需库存键范围：**所有上架商品、所有 `order_main.status='CREATED'` 订单项商品，以及所有未完成库存恢复任务涉及的商品。库存键缺失时进入 `DEGRADED`，拒绝扣减、读取、普通恢复和库存覆盖；禁止从 MySQL 自动回灌，也禁止先全量回灌再重放待处理任务。

全新安装由 schema 初始化为 `UNINITIALIZED`，仅在没有任何订单和补偿任务时从 MySQL 初始化上架商品库存。现有部署必须使用增量迁移脚本，其状态记录初始化为 `READY`；启动时只验证现存 Redis 键。旧版 Redis 没有状态哨兵时，只有当所有必需库存键验证存在后才写入 `READY`。

预热或完整性校验失败时，日志应明确指出 Redis 库存键/哨兵需要核验，并要求按人工恢复流程处理；库存读取不会在缺键时静默返回 0，也不会自动从 MySQL 全量回灌缓存。

### 5.1 持久化状态表职责与初始化并发

| 表 | 粒度与职责 |
|---|---|
| `stock_restore_task` | 订单项级别，一条订单项对应一条补偿任务（`order_item_id` 唯一）；记录任务领取、owner 租约、重试、最近错误及恢复结果。 |
| `stock_cache_state` | 全局单例状态，只保存库存缓存状态及状态更新时间；与 Redis 全局哨兵协同控制库存操作是否允许读写。它不保存初始化租约或错误记录。 |

全新安装首次初始化由 `StockCacheApplicationService` 的数据库事务包围；读取单例状态时，DAO 使用 `SELECT ... FOR UPDATE` 锁住状态行，串行化多个实例对 `UNINITIALIZED` 状态的初始化。初始化异常记录在应用日志中，不写入 `stock_cache_state`。该表当前仅包含 `id`、`status`、`updated_at`，没有独立初始化时间、租约或错误字段。

商品资料编辑不会触发全量库存同步；新建上架商品时创建新 Key，管理员明确修改库存时只更新已存在的 Key。已有商品重新上架但 Key 缺失时不会自动回灌，后续库存操作会触发 `DEGRADED` 并要求人工核对。运行中任何常规库存操作发现必需键丢失，Lua 会将 Redis 哨兵切换为 `DEGRADED`。

---

## 六、容错与降级

| 场景 | 现象 | 降级策略 |
|------|------|----------|
| Redis 不可用 | Lua/Redis 请求失败 | 拒绝库存操作；补偿任务保留并重试 |
| Redis 必需库存键缺失 | Lua 检查到键缺失 | 原子写入 `DEGRADED` 哨兵并停止库存操作，不自动从 MySQL 回填 |
| Redis 哨兵或 MySQL 状态为 DEGRADED | 启动完整性检查或补偿任务发现异常 | 停止库存恢复任务；按部署手册人工核对两种存储后再恢复 |
| 取消后 Redis 恢复失败 | MySQL 中任务保持待重试/租约超时可重领 | Job 每 10 秒扫描；指数退避，最长 15 分钟 |
| Redis 恢复成功但 MySQL DONE 更新失败 | MySQL 任务仍待处理，Redis 有永久 DONE 标记 | 重试读取 DONE，不重复增加库存；当前 owner 才能完成 DB 状态 |
| DONE 标记长期增长 | 每个已完成任务保留独立 Redis 标记 | MySQL DONE 超过 30 天才清理 Redis 标记；清理不删除 MySQL 任务行 |
| 预留库存 Topic | 当前无库存生产者，库存变更消费者未形成实际链路 | 不承担现有支付库存落库；支付成功时由本地数据库事务同步扣减 MySQL |
| 支付事务内 DB 扣减失败 | `affectedRows = 0` 或 DAO 抛出异常 | 状态机抛出异常，回滚订单状态、支付单状态及本事务内已完成的所有商品库存更新；支付宝回调返回非 `success`，补单 Job 后续经支付宝查询确认后复用同一状态机重试 |

### Redis 数据丢失后的人工恢复边界

Redis Lua 的原子性只覆盖 Redis 内部，不构成 MySQL 与 Redis 的分布式事务。若 RDB 恢复点之后的库存变更丢失，必须停止应用库存写入与补偿 Job，逐订单核对仍处于 `CREATED` 的预占、所有未完成补偿任务及已完成业务，再逐商品确定最终库存。启动检查能发现缺失 Key，但无法识别仍存在的 Key 是否回滚到了旧值；已知 Redis 回滚时，即使启动校验通过也必须人工对账。严禁将 MySQL 全量库存直接写回 Redis 后重放全部补偿任务。对于已人工计入库存的补偿任务，必须同时核对/补齐其 Redis DONE 标记并将 MySQL 任务记为 DONE；未计入的任务才可保留待重试。部署及 Redis 实际参数见 `docs/dev-ops/redis/stock-cache-upgrade.md`。

---

## 七、技术亮点与面试高频考点

| 维度 | 考点 | 标准答案 |
|------|------|----------|
| **超卖防御** | 如何确保不超卖？ | 三层检查：Domain 层预检查 (L1) + Redis Lua 原子递减 (L2) + 脚本内负库存回滚 (L3) |
| **Redis vs DB** | 为什么用 Redis 扣库存？ | 下单预扣在 Redis 内通过 Lua 原子校验并递减；支付时再由 MySQL 条件更新落库 |
| **预检查上移** | 为什么 L1 在 Domain 层？ | DDD 原则：业务规则归 Domain；Infrastructure 层仅负责原子操作，不包含业务判断 |
| **幂等性** | MQ 重复消息如何处理？ | 活跃 `order_paid` 消费以稳定 `eventId` 领取 Redis PROCESSING 租约，120s 到期可重领、每 30s 续租，owner token 校验续租/DONE/释放，DONE 保留 24h；`product-stock-change-topic` 无生产者，保留 Handler 仍是旧 SETNX 兼容代码 |
| **冷启动** | Redis 重启后库存丢失？ | 启动检查所有活跃商品、待支付订单和补偿任务的库存键；缺失时熔断，不使用 MySQL 全量回灌 |
| **库存持久化** | 支付时如何保证 DB 库存与订单状态一致？ | 订单、支付单和全部商品的 MySQL 条件扣减处于同一个数据库事务；任一项失败全部回滚，Redis 预扣余额不在支付回调中再次扣减 |
| **DB 兜底** | 支付时 DB 扣减失败怎么办？ | MySQL 乐观锁 (`UPDATE WHERE stock >= ?`)；失败中止支付事务并回滚订单、支付单和本事务内其他商品扣减，支付宝回调返回非 `success` |
| **边扣边回滚** | 多商品下单中途失败？ | checkAndDeductStock 逐项扣减，失败时 restoreDeductedStock 回滚已扣项 |

---

> **关键源码索引**（仓库内相对路径）：
> - 原子扣减/恢复/补偿 Lua：`s-pay-mall-infrastructure/.../infrastructure/mall/product/gateway/StockGatewayImpl.java`
> - 预检查编排：`s-pay-mall-domain/.../domain/order/service/impl/MallOrderServiceImpl.java`（`checkAndDeductStock()` L44）
> - 状态机库存同步：`s-pay-mall-domain/.../domain/order/service/impl/OrderStateMachineServiceImpl.java`（`syncDBStockForPaySuccess()` L75 / `restoreStockForCancel()` L186）
> - 幂等网关：`s-pay-mall-infrastructure/.../infrastructure/mall/product/gateway/IdempotentGatewayImpl.java`（SETNX + PROCESSING 分态）
> - 库存初始化/校验：`s-pay-mall-application/.../application/StockCacheApplicationService.java`；入口 `StockPreheatRunner`
> - 取消补偿编排：`s-pay-mall-application/.../application/StockRestoreApplicationService.java`；触发 `StockRestoreTaskJob`
> - MQ 消费：`s-pay-mall-trigger/.../trigger/listener/ProductStockChangeRocketListener.java`（策略路由）
> - Handler 策略：`s-pay-mall-domain/.../domain/mall/product/service/handler/DeductHandler.java` / `RestoreHandler.java` / `AdminUpdateHandler.java`
> - Domain 接口：`s-pay-mall-domain/.../domain/mall/product/gateway/IStockGateway.java`
