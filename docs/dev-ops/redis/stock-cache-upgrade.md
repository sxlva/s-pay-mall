# 库存缓存升级与故障恢复

> **适用范围**：引入 `stock_restore_task` 与库存缓存保护哨兵的版本升级及 Redis 故障恢复。
> **升级方式**：必须停机升级；禁止新旧应用实例混跑。

---

## 一、已核实的 Redis 运行配置

目标环境为 Redis 6.2 Standalone 单实例，无 Sentinel、Cluster 或副本。现场运行时核实结果如下：

| 配置项 | 实际值 | 影响 |
|---|---|---|
| Redis 版本 | 6.2.24 | 单实例 Lua 在 Redis 内原子执行 |
| `role` / 副本 | `master` / 无副本 | 没有副本故障切换能力 |
| `appendonly` | `no` | 未启用 AOF；最近一次 RDB 快照后的写入可能在故障后丢失 |
| `save` | `3600 1`、`300 100`、`60 10000` | RDB 按 Redis 默认阈值触发，不能保证每次库存变更都已持久化 |
| `maxmemory` | `0` | 未配置 Redis 内存上限 |
| `maxmemory-policy` | `noeviction` | 不因内存淘汰策略主动删除 DONE/库存键；不代表数据绝不丢失 |
| 数据目录 | `/data` 中存在 `dump.rdb` | 当前目录位于 Docker 匿名卷；容器重建时需特别确认卷是否保留 |

仓库的 `docker-compose-environment.yml` 只绑定 `redis.conf`，没有为 Redis `/data` 配置具名卷。匿名卷并非可靠备份；移除容器或卷时可能丢失数据。正式部署应为 `/data` 配置持久化存储并建立独立备份。当前 AOF 关闭，若需启用 AOF 或调整 RDB 策略，应单独评估磁盘容量、写入性能和恢复时间后变更，不能把 Lua 原子性当作持久化保证。

---

## 二、停机升级步骤

### 2.1 升级前

1. 停止所有旧版应用实例、订单关单 Job、库存写入者及相关运维脚本，确认没有旧版实例继续恢复库存或执行启动预热。
2. 备份 MySQL；对 Redis 执行 RDB 快照并确认 `/data/dump.rdb` 可读取，同时记录实际 Docker 卷标识。不要在未确认卷生命周期前删除或重建 Redis 容器。
3. 检查上架商品、`order_main.status='CREATED'` 订单项涉及的商品及所有非 DONE 补偿任务涉及的商品，在 Redis 中均已有 `mall:product:stock:{productId}` 键。不得通过批量写入 MySQL 库存来满足检查。
4. 确认迁移目标是**既有数据库**还是**全新安装**，不可混用两种状态初始化方式。

### 2.2 数据库迁移与启动

既有数据库执行 `docs/dev-ops/mysql/sql/2026-12-02-stock-restore-migration.sql`。脚本将单例 `stock_cache_state` 初始化为 `READY`；**只有在已备份 Redis，并核验现有库存数据及所有必需库存键后，才允许执行该迁移**。SQL 执行成功只表示表结构和状态记录已写入，不能证明 Redis 库存缓存安全，也不能替代库存核验。若 Redis 发生过可能回退数据的故障，或发现库存键缺失，应停止升级并进入 §三恢复流程，不得因迁移脚本成功而开放库存读写。

全新数据库使用 `s-pay-mall.sql`，`stock_cache_state` 状态应从 `UNINITIALIZED` 开始。应用仅在数据库没有任何订单和补偿任务时，将上架商品的 MySQL 库存写入 Redis；写入完成后才依次持久化 MySQL `READY` 和 Redis `READY`。既有数据库则由迁移脚本 seed 为 `READY`，其前提是 Redis 现有库存数据已人工核验；不可把全新安装和存量升级的状态初始化方式混用。

启动检查会验证所有上架商品、待支付订单商品和非 DONE 补偿任务的库存键。旧版 Redis 若还没有 `mall:stock:cache:state` 哨兵，只有在所有必需库存键均存在后才会补写 `READY`。发现缺键、哨兵异常或 MySQL 状态为 `DEGRADED` 时，应用拒绝库存读写与补偿，不会自动从 MySQL 重建缓存。

---

## 三、Redis 数据丢失或缓存进入 DEGRADED

Redis 的 Lua DONE 标记解决的是**同一补偿任务重复执行**，不能解决 Redis 丢失已确认写入的问题。尤其当前 AOF 关闭且无副本时，恢复到旧 RDB 可能同时丢失库存变化和部分永久 DONE 标记。

启动检查只能发现缺失的 Redis Key，不能判断一个仍存在的 Key 是否因 RDB 回滚而包含旧库存值。因此，只要发生 Redis 故障切换、从旧快照恢复、容器/卷恢复或其他可能回退数据的操作，即使所有 Key 和哨兵都存在，也必须先保持库存写入关闭并执行人工对账，不能仅凭启动完整性检查通过恢复服务。

发现库存键缺失、Redis 哨兵变为 `DEGRADED` 或数据恢复点落后时：

1. 停止所有应用实例、库存写入、订单取消即时处理和补偿 Job；保留 MySQL 任务行及 Redis 当前数据快照。
2. 以 MySQL 订单和商品记录、已支付订单、所有 `PENDING/PROCESSING` 补偿任务及可用 Redis 备份逐笔核对。MySQL `product.stock` 不包含待支付订单在 Redis 中的预占状态，不能直接全量复制到 Redis。
3. 对每个商品计算经核对的最终可售库存；对每个补偿任务明确其数量是否已计入最终值。已经人工计入的任务，需要同时确认 Redis 中对应 `mall:stock:restore:done:{taskId}` 永久标记并将 MySQL 任务置为 `DONE`；没有计入的任务才可保留为待重试。不得将 MySQL 库存全量回灌后再重放所有待处理任务。
4. 完成人工库存对账、恢复 Redis 库存键及必要的任务 DONE 标记后，核验所有上架商品、待支付订单商品和非 DONE 任务商品的 Key。随后人工将 MySQL `stock_cache_state` 与 Redis `mall:stock:cache:state` 都恢复为 `READY`，再启动单个新版本实例并观察检查日志。
5. 若无法可靠确定某商品最终库存或某个任务是否已执行，保持 `DEGRADED` 并继续人工核对；不要通过重试或重建缓存猜测结果。

DONE 标记没有短 TTL。完成任务在 MySQL 中维持 DONE 超过 30 天后，清理 Job 才移除其 Redis DONE 标记；MySQL 任务记录保留。该清理只减少 Redis Key 数量，不是数据恢复或对账机制。

---

## 四、运行检查

升级后重点关注：

- 应用启动日志中的“库存缓存完整性检查通过”或 `DEGRADED` 错误。
- `stock_cache_state.status` 与 Redis `mall:stock:cache:state` 是否都为 `READY`。
- `stock_restore_task` 中长期处于 `PENDING/PROCESSING` 的任务、`retry_count` 和 `last_error`。
- Redis 持久化快照、Docker `/data` 卷标识与备份是否仍然有效。

任何手工状态切换都应记录核对依据与最终库存；不要只修改其中一个状态哨兵后就重新开放库存操作。
