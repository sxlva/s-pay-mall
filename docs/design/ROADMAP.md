# 演进路线与未决事项 (Roadmap)

> **合并自**: `design_wait/FUTURE_FEATURES.md` + `design_wait/UPGRADE_POINTS.md` + `design_wait/TECH_DEBT_ROADMAP.md`
> **合并日期**: 2026-10-05
> **文档定位**: 本文档是"系统还能怎么演进"的唯一入口——未来功能规划、已设计暂不实现的升级点、未处理技术债、技术债关闭记录（答辩证据链）。历史过程性细节（迁移参考、批次记录）已压缩，需要时可从 git 历史回溯。

---

## 一、未来功能规划

### 1.1 功能概览

| 优先级 | 功能 | 模块 | 预估工时 | 依赖 | 状态 |
|-------|------|------|---------|------|------|
| ~~P0~~ | ~~统一异常处理~~ | 全栈 | 3d | — | ✅ 已关闭（2026-10-05，主体工作已完成，见 1.4） |
| ~~P0~~ | ~~枚举类规范重建~~ | 后端 Domain + Types | 2d | — | ✅ 已关闭（2026-10-05，主体工作已完成，见 1.4） |
| ~~P0~~ | ~~参数校验全覆盖~~ | 后端 Trigger + 前端 | 3d | — | ✅ 已关闭（2026-10-05，主体工作已完成，见 1.4） |
| P1 | 图片存储方案（OSS/MinIO 演进） | 后端 + 运维 | 5d | — | **本地存储方案已实现**：商品图片已落地为本地文件存储（见 [module-product-image](module-product-image.md)），OSS 迁移为演进项 |
| P1 | Nginx 反向代理图片请求 | 运维/部署 | 2d | 图片存储方案 | ⏸ 暂缓：本地存储下由 Spring 静态资源映射直接服务（`uploads/products/`），演示环境无 Nginx 依赖；上生产时按需补做 |
| P1 | 数据迁移风险点方案（SOP） | 后端 DBA | 3d | — | 📋 方案已备，按需执行（见 1.3） |
| P2 | 快递鸟 API 物流追踪 | 后端 + 前端 | 5d | — | 📋 方案已备，需快递鸟商户账号（见 1.5） |

### 1.2 P1 图片存储演进方案（OSS/MinIO）

当前商品图片采用本地文件存储（`uploads/products/`），满足毕设演示需求。生产化演进方向：

| 组件 | 选型 | 说明 |
|------|------|------|
| 对象存储 | 阿里云 OSS / MinIO(自建) | 公开 bucket 存放商品图，私有 bucket 存放用户隐私图 |
| 上传流程 | 后端签名直传 | 前端获取 STS Token → 直传 OSS，避免占用 JVM 带宽 |
| 隐私图片访问 | 后端签发临时签名 URL | 用户头像等隐私图返回带签名的临时 URL（有效期 30min） |
| 图片处理 | OSS 图片处理 (resize/水印) | URL 参数 `?x-oss-process=image/resize,m_fixed,w_200` |
| Nginx 代理 | `location /static/` → OSS | 图片资源不经过 Java 应用，强缓存 `expires 30d` |

**涉及文件**（落地时）：新建 `IOssGateway`（Domain）/ `OssGatewayImpl`（Infrastructure）/ `FileController`（Trigger）+ 前端上传组件。`LocalProductImageGatewayImpl` 到 OSS 实现是接口替换，业务层零改动。

### 1.3 P1 数据迁移 SOP

| 迁移场景 | 风险点 | 缓解措施 |
|---------|--------|---------|
| 订单状态枚举统一 | 存量订单状态码不一致 | ①幂等迁移脚本 ②新旧枚举映射表 ③分批迁移 + 校验 |
| 数据库表结构变更 | 服务中断、数据丢失 | ①蓝绿部署 ②先加可空字段 → 数据填充 → 设非空 ③回滚预案 |
| Redis Key 重命名 | 缓存失效、库存数据丢失 | ①RENAME 批量操作 ②双写过渡期 ③DB 库存同步兜底 |
| 本地/OSS 图片迁移 | 图片 URL 大面积失效 | ①旧 URL 301 重定向 ②数据库 URL 字段脚本批量替换 ③CDN 预热 |
| 消息队列 Topic 变更 | 消息丢失、重复消费 | ①新老 Topic 并行过渡 ②消费双写 ③幂等保证 |

**变更前** → 备份数据库/Redis dump、确认回滚方案、灰度验证；**变更中** → 执行幂等脚本、监控错误率/QPS、一致性校验（count/sum/checksum）；**变更后** → 30min 观察期、数据抽样验证、清理过渡代码。

### 1.4 P0 批次关闭记录（2026-10-05）

| 项 | 关闭结论 |
|----|---------|
| 统一异常处理 | `GlobalExceptionHandler` 已覆盖 `AppException`/领域删除保护/`DataIntegrityViolationException`/`MethodArgumentNotValidException → 0002` 与通用兜底，响应统一 `Response(code, info, null)`；前端 axios 拦截器统一错误提示。五段式 `ErrorCode` 体系（A0xxx~T0xxx）对当前规模属过度设计，不做 |
| 枚举类规范重建 | 两套订单状态枚举已合并为单个 `OrderState`（code + 中文描述 + DB 状态映射三元结构，双向转换），优于原方案；`PayStatus` 已是 code+desc 枚举；主代码全部使用枚举（最后一处字面量 2026-10-05 消除）。`IEnum` 接口、MyBatis 自动映射、`{code, desc}` JSON 化属过度设计，不做 |
| 参数校验全覆盖 | `@Valid` 全覆盖 + `spring-boot-starter-validation` 依赖 + `MethodArgumentNotValidException → 0002` 全局映射已于 2026-10-02 完成并逐端点实测；下单 requestId 幂等 + order_paid 消费幂等已固化（E2E）。自定义校验注解、分组校验为可选增强 |

### 1.5 P2 快递鸟 API 物流追踪

| 事项 | 说明 |
|------|------|
| API 文档 | [快递鸟即时查询 API](https://www.kdniao.com/api-track) |
| 认证方式 | `EBusinessID` + `DataSign` (MD5 签名) + `RequestType` |
| 核心接口 | 即时查询 `?RequestType=1002` — 传物流单号 + 快递公司编码，返回轨迹 |

**技术设计**：`domain/mall/gateway/ILogisticsGateway.queryTrace(trackingNo, expressCode)` → `infrastructure/mall/gateway/KdniaoGatewayImpl`；`order_main` 增加 `tracking_no`、`express_code` 两个字段；前端订单详情页新增物流时间轴组件（Element Plus Timeline）。

---

## 二、系统升级点与实施状态

> 本节记录已实现与待实施的可靠性升级点；待实施项因毕设范围、部署规模（单实例演示）所限暂不实现。

**已实现的可靠性现状**：支付事务内状态推进并写入 Outbox → Outbox Job 至少一次投递 `order_paid` → 活跃支付消费者按稳定 `eventId` 使用 Redis PROCESSING 租约、owner fencing 和 DONE 状态 → RocketMQ 延时关单（delayLevel=9，30 分钟窗口）→ 关单前二次确认（查支付宝交易状态）→ 消费失败重试（`maxReconsumeTimes=5`）→ 死信队列（`%DLQ%` + consumerGroup，DLQ 告警监听器值守）→ 晚到支付显式异常路径（error 日志 + 人工核实标记）。

### U-1 对账补偿 Job（支付状态与关单兜底）

**问题**：支付履约目前在回调事务内完成，Outbox 负责支付成功事件的可靠重投；U-1 尚未实现的支付对账分支用于兜底异常数据，不能替代 Outbox。

**设计**：
- **支付补偿**：定时扫描 `pay_order = PAID` 但商城主单未推进、且超过 5~10 分钟的订单，直接调用 `paySuccess` 补偿（状态机重复推进仅 warn，补偿与 MQ 消费并发安全）；
- **超时关单兜底**：扫 2 倍延时（约 60 分钟）仍未关闭的待支付订单，调用 `handleTimeoutCloseOrder`；
- **多实例防重**：Job 加 Redisson `tryLock`，抢不到锁直接跳过本轮（~~现有 `NoPayNotifyOrderJob` 为裸 `@Scheduled`，多实例下会重复执行，落地时一并修复~~ **已于 2026-10-07 TD-8 落地**，key=`lock:job:no-pay-notify`）；
- **落点**：不新建组件，扩展 `NoPayNotifyOrderJob` 增加两个检查分支。

**部分落地（2026-10-07）**：多实例防重（Redisson tryLock）与超时关单兜底已在 TD-7/8 落地
（`NoPayNotifyOrderJob` 扩展，40 分钟阈值，走 `handleTimeoutCloseOrder` 既有路径）；
"pay_order=PAID 但主单未推进"的补偿分支未实现——现状支付履约在回调事务内同步完成，
主单未推进场景由晚到支付异常路径（error 日志 + 人工介入）覆盖，登记为二期。

**暂不实现（剩余部分）**：单实例演示下该残余窗口概率极低；约 1 天。

### U-2 发送端 Outbox（本地消息表，治"发出时丢"的根因）

**问题**："事务提交后发送"方案中，提交与发送之间仍有微小崩溃窗口。

**状态：已实现（2026-12-02）**：
- 支付状态机实际流转成功后，在同一数据库事务写入 `order_event_outbox`；订单状态、支付单状态、MySQL 库存扣减或 Outbox 插入任一失败，整个事务回滚。
- 表以 `event_id` 为主键，对 `(event_type, aggregate_id)` 建唯一约束；`payload` 中保存同一个 `event_id`，重试投递不重新生成 ID。
- `OrderOutboxDispatchJob` 每 5 秒扫描并使用 `owner_token + lease_expire_time` 条件领取；RocketMQ `syncSend` 必须返回 `SEND_OK` 才标记 `DONE`，失败以指数退避安排重试，最长间隔 15 分钟，不因达到重试次数而丢弃记录。
- Broker 已接收但 Outbox `DONE` 回写失败时允许重复投递，属于 at-least-once 语义；成功记录保留审计，不物理删除。消费者端目前仍使用既有 Redis 幂等策略，处理租约与事件 ID 去重属于 U-3 后续工作。
- 存量数据库迁移：`docs/dev-ops/mysql/sql/2026-12-02-order-outbox-migration.sql`；全新安装 DDL：`docs/dev-ops/mysql/sql/s-pay-mall.sql`；升级步骤见 `docs/dev-ops/mysql/order-outbox-upgrade.md`。

**备选取舍**：RocketMQ 事务消息（需实现回查接口）对本项目规模而言 outbox 更易理解与排查，故不选。

### U-3 消费幂等租约与事件 ID（订单支付事件已实现）

**问题**：旧版 `order_paid_notify:{orderNo}` SETNX 使用固定 24h PROCESSING 标记；消费者崩溃后只能等 TTL 自然过期，旧处理者也可能在新处理者接管后删除或覆盖状态。

**状态：订单支付事件消费租约已实现（2026-12-02）**：
- 消费端以 Outbox 稳定 `eventId` 为幂等标识；旧格式消息缺少 `eventId` 时，使用 `legacy-order-paid:{orderNo}` 兼容键并记录 WARN。
- Redis Lua 原子领取 `PROCESSING:{ownerToken}`，租约 120 秒；每 30 秒续期，续期、释放和写入 `DONE` 均要求当前 owner token 匹配。
- `DONE` 状态保留 24 小时；仍在租约中的重复消息抛异常触发 RocketMQ 重试，不会 ACK 后丢弃。处理异常仅允许当前 owner 释放租约，处理进程崩溃则租约过期后可重新领取。
- Trigger Listener 只做消息协议适配；幂等与业务编排位于 Application，Redis/Lua 实现在 Infrastructure，遵守 DDD 依赖方向。
- 外部微信通知仍不是事务性 exactly-once：通知 API 成功但 DONE 写入失败，或 Redis 数据丢失时仍可能重复通知；通知方法内部异常仍按现有规则记录日志，不触发消费重试。
- `product-stock-change-topic` 没有生产者，仍是预留功能；现有库存 Handler 的旧 SETNX 不属于当前已接入的业务链路，不能描述为已完成租约升级。

**取舍**：本阶段不新增消费记录表。支付通知本身无资金副作用，Redis 短租约、owner fencing 和稳定事件 ID 满足当前规模；若消费者未来承载资金/库存副作用，应重新评估数据库消费记录与业务事务原子化。

### U-4 Listener 异常分类处理

**问题**：不可恢复错误（反序列化失败、订单不存在）重试 16 次毫无意义，白白占用重试资源。

**设计**：可恢复异常（DB/Redis 抖动）继续抛出走重试；不可恢复异常记录 error 日志后直接 ACK（不落失败记录表，监控依赖日志告警）。现状部分实践已符合（paySuccess 对不存在订单 warn 后返回），本项将规则显式化并补入开发规范。

**暂不实现**：现状行为已接近目标，差异仅在代码结构，毕设层面收益不明显。

### U-5 DLQ 监控告警与重放流程

**问题**：消息耗尽重试进入 `%DLQ%{consumerGroup}` 后无人处理等于静默丢消息。

**设计**：
- 对 `%DLQ%` 主题配置告警：消息量 > 0 即报警，值班介入；
- 重放工具只投递给目标 consumer group，重放前确认幂等键不会误判（24h TTL 已过期的需人工核实）；
- RocketMQ 控制台自带消息查询与重新发送，手工重放先以操作手册形式固化，自动化重放工具列为二期；
- 重放仍失败的转人工工单（order_paid 类人工核实后手动触发 paySuccess）。

**已落地（2026-10-07，TD-2 最简实现）**：新增 `DlqAlertListeners`（trigger/listener），
为 `s-pay-mall-order-paid-consumer`、`s-pay-mall-timeout-group` 两个有生产者的消费组各注册一个
DLQ 告警监听器（独立 consumer group 订阅 `%DLQ%{group}`）：死信到达即以 ERROR 日志高调告警，
消息体完整落日志作为人工重放素材（控制台"消息查询→重新发送"即可重放），消费成功返回保证只告警一次。
stock-change 组无生产者（TD-9），不配告警。E2E 全量回归通过（Spring 上下文真实启动验证）。
外部通知渠道（邮件/钉钉）与自动化重放工具仍属生产化二期，维持上述设计。

### U-6 RBAC 权限点（预留设计，未启用）

**现状**：权限模型为"认证 + 单角色点"两级——JWT 登录态（`JwtAuthenticationFilter`）+ `SecurityConfig` L73 唯一角色规则（`/mall-api/v1/admin/**` 需 ADMIN），即"匿名 / 登录用户 / ADMIN"三档。
DB 存在 `role`、`role_permission`（12 行）、`user_role` 等 RBAC 表，但**运行时代码不读取权限点数据**，属预留死表，易误导维护者，特此登记口径。

**启用路径**（团队出现多类运营角色时再做）：登录时按 `user_role → role_permission → permission` 下发权限码集合入 JWT → 过滤器或 `@PreAuthorize`（`@EnableMethodSecurity` 已预留开启）按权限码校验 → 新增接口必须挂权限点的长期纪律。核心代码约 1~2 天，配套成本（权限点清单、角色分配界面、n 角色 × m 接口测试矩阵）远大于开发本身。

**暂不实现理由**：毕设规模下管理后台用户群即管理员本人，两级模型已覆盖需求；完整 RBAC 属企业级需求，违反"不为架构复杂度引入抽象"原则。

### 演进顺序建议

U-1 对账 Job（含 NoPayNotifyOrderJob 分布式锁）→ U-2 Outbox → U-3 消费租约与 eventId → U-4 异常分类 → U-5 DLQ 告警与重放。

U-1 兜底 → U-2 Outbox 治发送窗口 → U-3 消费租约与事件 ID 加固 → U-4/U-5 运维，整体呈"**兜底 → 治根因 → 加固 → 运维**"的递进结构；U-2、活跃支付消费者的 U-3 已落地，U-4/U-5 仍按后续范围评估。

### 答辩引用索引

| 追问场景 | 引用章节 |
|---------|---------|
| "消息发出时就丢了怎么办？" | U-1（兜底）+ U-2（根因） |
| "重复消费会不会重复扣库存/发货？" | U-3 + 已实现下单/消费幂等（见 三.2 A.15） |
| "死信队列谁处理？" | U-5（ERROR 日志告警已落地，TD-2）+ 已实现 maxReconsumeTimes 显式配置 |
| "定时任务多实例会不会重复执行？" | U-1 多实例防重段 |
| "为什么不用 RocketMQ 事务消息？" | U-2 备选方案取舍段 |

---

## 三、技术债关闭记录与未处理项

> **状态：后端 P0/P1 已清零（2026-10-04）；前端 FP 全项已关闭（2026-10-05）。** 以下为关闭记录（单行结论，完整过程见 git 提交历史）与仅剩的未处理项。

### 3.1 后端技术债（全部已关闭）

| ID | 问题 | 关闭结论（一句话） | 日期 |
|----|------|------------------|------|
| P0-1 | 新旧订单系统并存 | `order` legacy 包整体下线（超时关单分流状态机、回调统一走状态机、legacy 包删除、pay_order 无主行清零、守卫规则防回潮） | 2026-10-03 |
| P0-2 | Application 层模块归属 | 新建 `s-pay-mall-application` 模块，`OrderApplicationService`/`OrderTransactionService` 迁至 `cn.fcr.application`；`s-pay-mall-app` 更名 `s-pay-mall-start` | 2026-10-03 |
| P0-3 | Infrastructure 层 @Transactional 违规 | 事务上移至新建 `AuthApplicationService`，Infrastructure/Domain 层零事务注解 | 2026-10-04 |
| P0-4 | 幂等性设计缺失 | 下单 requestId 幂等（锁在事务外，PROCESSING/完成分态）+ order_paid 消费幂等（失败不抛异常避免无谓重投），三场景 E2E 锁定 | 2026-10-04 |
| P0-5 | Domain 层跨领域反向依赖 | M2-5：`IPayGateway` 随 mall 订单簇收编进 `domain/order/gateway`，反向依赖自然消除，无需三选一 | 2026-10-03 |
| P0-6 | Controller 中业务路由逻辑 | 注册策略/支付状态判断下沉 Domain（`PayTradeStatus` 枚举 + 领域服务单一入口），Trigger 层只做协议适配 | 2026-10-04 |
| P0-9 | 并发回调重复扣库存 | 状态 UPDATE 加 `expectStatus` 源状态条件（条件更新守卫），影响 0 行即重复回调直接返回，10 线程并发回归测试通过 | 2026-10-03 |
| P1-1 | Controller 大面积缺 @Valid | 8 个 `@RequestBody` 端点补齐 `@Valid` + 补 JSR-303 实现依赖（此前注解静默失效）+ 全局异常映射，逐端点实测 | 2026-10-02 |
| P1-2 | Redis+DB 跨资源事务一致性 | 取消订单库存恢复移到事务提交后（与下单同模式），恢复失败仅告警不回滚 | 2026-10-04 |
| P1-3 | OrderPaidRocketListener 含业务编排 | 编排下沉 `OrderApplicationService.sendPaySuccessNotification()`，Listener 仅保留幂等守门 | 2026-10-04 |
| P1-4 | MQ 消息发送缺超时参数 | `convertAndSend` 增加 3000ms 超时 | 2026-10-04 |
| P1-5 | Domain 层 POM 非必要技术依赖 | 移除 spring-context/spring-tx/alipay-sdk/jjwt/fastjson/guava 等，alipay-sdk 改由 infrastructure 显式声明 | 2026-10-04 |
| P2-1 | createPayOrder 缺事务保护 | 死端点随 legacy 下线删除，条目失效 | 2026-10-03 |
| P2-2 | 缺死信队列配置 | 三个 Listener 显式 `maxReconsumeTimes=5`（耗尽自动进 `%DLQ%`）；DLQ 告警监听器已落地（TD-2），外部通知与自动化重放见 U-5 | 2026-10-07 |
| P2-3 | WeixinGatewayImpl 缺超时配置 | Retrofit2Config 显式 connect 5s / read 10s | 2026-10-04 |
| P2-4 | pay-success-topic 无消费者 | 删除 `IOrderEventGateway`/`OrderEventGatewayImpl`，topic 废弃 | 2026-10-01 |
| P2-5 | 支付成功消息通道重复 | 保留 `order_paid`，删除 `pay-success-topic` 通道 | 2026-10-01 |
| P2-6 | WeixinBindService 死代码 | 随注册锁清理移除 | 2026-10-04 |
| P2-7 | 认证令牌双抽象命名冲突 | 收敛为单一 `IAuthTokenGateway` 移至 `domain.auth.gateway`，删除 `ITokenProvider`/`TokenProviderAdapter` | 2026-10-03 |

### 3.2 历史修复附录（7 月批次，单行记录）

| 项 | 结论 |
|----|------|
| A.1 基础设施层模块化 | config/dao 按领域拆分，死代码删除 |
| A.2 P0-7 NoPayNotifyOrderJob 解耦 Alipay SDK | 封装为 `IAlipayQueryGateway`/`AlipayQueryGatewayImpl` |
| A.3 P0-8 库存预检查下沉 Domain 层 | 预检查上移 `MallOrderServiceImpl`，Gateway 仅保留原子 decr + 竞态补偿 |
| A.4-A.8 应用层重建与事务/MQ 解耦 | 新建 `OrderApplicationService`/`OrderTransactionService` 编排，MQ 发送移出事务 try-catch 保护，事件发布从 Repository 上移至 Application |
| A.9 库存扣减泄漏 | 两轮遍历改单轮（逐项检查即扣减，失败回滚已扣列表） |
| A.10 JWT Token 日志泄露 | 日志移除 openidToken 参数 |
| A.11 P2-7 令牌收敛 | 见 3.1 表 |
| A.12 P0-2 Application 模块 | 见 3.1 表；**经验**：先全仓 grep 调用方再动手 |
| A.13 P0-3 事务上移 | 见 3.1 表；**经验**："判断规则留 Domain、用例编排+事务留 Application"是最小方案 |
| A.14 P0-6 业务下沉 | 见 3.1 表；**经验**：Trigger 的每个 `if` 都要问"这条规则有没有第二个入口" |
| A.15 P0-4 幂等保护 | 见 3.1 表；**经验**：幂等锁必须在事务外获取；"处理中"与"已完成"要用不同值区分 |

### 3.3 前端技术债（全部已关闭，2026-10-05 分支 261005-frontend-debt）

| ID | 问题 | 关闭结论（一句话） |
|----|------|------------------|
| FP0-1 | API 调用三层重叠 | `repositories/` + `services/` 全部并入统一 `api/` 层，两层目录删除，数据出口唯一 |
| FP0-2 | admin.ts 过于臃肿 | 294 行拆分为 `api/admin/{user,category,product,order,statistics}.ts` |
| FP0-3 | cartRepository 技术栈不一致 | 裸 fetch 全部迁统一 Axios 实例，token/解包/错误提示走拦截器 |
| FP0-4 | 前后端字段不一致 | `orderId→orderNo` 统一映射，修复支付轮询空 orderNo 永不命中问题 |
| FP1-1 | 类型与 API 函数混放 | 7 个管理端类型抽入 `types/domain/admin.ts` |
| FP1-2 | 统一 API 工具未使用 | 唯一调用方迁移后删除 `utils/api.ts` |
| FP1-3 | 前端多余字段 | `StockCheckResult.stockStatus` 删除 |
| FP1-4 | 调试代码未清除 | api/order.ts 与 OrderListPage 调试 log 清除 |
| FP1-5 | 命名不一致 | 管理端统一 `AdminVO` 后缀 |
| FP2-1 | 组件接口契约覆盖率低 | 以删除替代加类型（脚手架残留零引用组件直接删除） |
| FP2-2 | localStorage 残留 | `checkout_products` 无读取方，删除残留写入 |

### 3.4 技术债登记（处理记录）

> 2026-10-07 批次处理：TD-1/2/3/4/5/6/7/8/12 已代码修复并经全量 E2E 回归；TD-9（stock-change topic 无生产者）经考证为有意保留，结论沉淀登记在案。

| ID | 问题 | 现状与建议 |
|----|------|-----------|
| TD-1 | JSON 命名策略不一致 | ~~`api/dto/` 无 `@JsonProperty`（camelCase）与 `api/vo/` 全量 `@JsonProperty`（snake_case）并存，前端同时消费两种风格。~~ **已处理（2026-10-07）**：出线 8 个 Res 类摘除 `@JsonProperty` 统一 camelCase（`LoginRes`/`UserBindStatusRes`/`ProductRes`/`CategoryRes`/`AdminUserRes`/`AdminOrderRes`/`AdminSalesTrendRes`/`AdminCategoryRatioRes`）；前端 `types/domain` 与全部消费视图同步改 camelCase；`AuthBindMockE2EIT` 断言同步更新。**E2E 全量回归通过** |
| TD-2 | 死信队列告警与重放 | ~~`maxReconsumeTimes=5` 已配置，但 DLQ 无人值守（消息进入 `%DLQ%` 后需人工处理）~~ **已处理（2026-10-07，最简实现）**：新增 `DlqAlertListeners`，为两个有生产者的消费组（order-paid / timeout-close）注册 DLQ 告警监听器（订阅 `%DLQ%{group}`），死信到达即 ERROR 日志告警并完整落消息体作为人工重放素材；stock-change 组无生产者不配。外部通知渠道与自动化重放工具属生产化二期（设计见 U-5）。**E2E 全量回归通过** |
| TD-3 | 关单写 `pay_time=now()` 语义污染 | ~~`changeOrderClose` 关单时写支付时间，未支付订单有支付时间属字段语义污染~~ **已处理（2026-10-07）**：删除关单 SQL 中的 `pay_time = now()`，`pay_time` 仅在支付成功时由 `changeOrderPaySuccess` 写入；`AlipayNotifyE2EIT` 支付成功断言 pay_time 已写入、关单场景无读取方不受影响。**E2E 全量回归通过** |
| TD-4 | `OrderState.DONE` 存储口径不一致 | ~~`toDbStatus()` 输出 COMPLETED 而状态机写 DONE~~ **已处理（2026-10-07）**：枚举 `DONE.dbStatus` 改 `"DONE"`、`CANCELED.dbStatus` 改 `"CANCELED"`（历史写入均按 code，枚举 dbStatus 为错误登记值），状态机目标值统一改用 `toDbStatus()`（行为不变）；`fromDbStatus` 显式兼容存量 COMPLETED/CANCELLED 旧值。**E2E 全量回归通过** |
| TD-5 | 支付回调未校验金额一致 | ~~验签已保证参数真实性，属支付安全增强~~ **已处理（2026-10-07）**：`handleAlipayCallback` 验签通过后、履约前以 `BigDecimal.compareTo` 校验回调 `total_amount` 与本地订单金额一致，不一致或格式非法时拒绝履约并返回 false（支付宝重试）。**E2E 全量回归通过** |
| TD-6 | 重复回调重复发布 `order_paid` 事件 | ~~下游消费幂等（orderNo 幂等键）已兜底，仅产生冗余消息~~ **已处理（2026-10-07）**：`IMallOrderService.paySuccess` → `changeOrderPaySuccessInTransaction` 改返回 boolean（状态机条件更新结果为流转是否实际发生），`changeOrderPaySuccess` 仅在实际流转时发布事件；`AlipayNotifyE2EIT` 场景 2 断言强化为"重放后事件计数恰为 1"。**E2E 全量回归通过** |
| TD-7 | `sendDelayCloseMessage` 内层 catch 吞异常 | ~~失败靠 NoPayNotifyOrderJob 补偿兜底~~ **已处理（2026-10-07）**：兜底说法成真——Job 新增关单补偿：查询 WAIT_PAY 且创建超 40 分钟订单（30 分钟延时消息漏网之鱼，留 10 分钟余量避免竞争），走 `handleTimeoutCloseOrder` 既有路径（支付宝二次确认 → 关单/转履约 + 库存恢复）；`sendDelayCloseMessage` catch 保留不重抛（事务成功后调用，重抛会造成下单已成功的 500），语义以注释固化。**E2E 全量回归通过** |
| TD-8 | NoPayNotifyOrderJob 无分布式锁 | ~~多实例部署会重复执行~~ **已处理（2026-10-07）**：Job 全程包裹 Redisson `tryLock(0, 60s)`（`lock:job:no-pay-notify`，新建 key），拿不到锁直接跳过本轮。**E2E 全量回归通过** |
| TD-9 | `product-stock-change-topic` 仅有消费者、无生产者 | 2026-06-09 引入时起即无生产者（全分支历史零发送端，见 git 考证）；原设计用途（DB 库存变更反向同步 Redis）已被"Redis 预扣 + 状态机同步 DB"主链路取代。消费者保留作存量兼容与后续库存事件化接入点（`AdminUpdateHandler` 已就绪），无消息时零开销。**结论沉淀（2026-10-07）**：经 git 考证属"有意保留的结论"而非缺陷，维持保留不动 |
| TD-10 | 微信扫码绑定链路（`/auth/bind/qrcode` + `/auth/bind/status`）dormant | ~~**前端零调用**（无绑定页面，SCAN 分流"先绑定"分支实际永不触发，全部走登录分支）；且链路断尾——`/bind/status` 把 openId 返回给前端后，**没有任何端点把 openId 落库到当前登录用户**（`bindWeChatOpenId` 仅在注册流程中调用），即使前端接入也完不成绑定。~~ **已处理（2026-10-07）**：按原建议补"确认绑定"端点 `POST /auth/bind/confirm`（userId 取自 JWT，openId 服务端按 ticket 解析不落前端，绑定成功后销毁票据）+ 配套 `POST /auth/password`（微信用户补设密码，状态 WECHAT→ACTIVE）+ `UserProfileRes.wechatBound` 字段；前端"我的-账号设置"页（`AccountSettingsPage`）接入整条链路。**E2E 已验收**：新增 `AuthBindMockE2EIT`（3 场景 17 步断言，真实 MySQL/Redis + MockMvc 全过滤链，唯一 Mock 为微信外部 HTTP 网关）+ 真实应用 HTTP 冒烟（8092 端口实测注册/设密/登录/资料/无效票据拒绝；`/bind/qrcode` 真实调用 api.weixin.qq.com 成功返回 ticket）。附带观察：`/bind/status` 向持票者返回原始 openId（有 JWT 门槛，泄露面有限）——现状保留，前端已不消费该字段 |
| TD-11 | `permission` / `role_permission` 表零代码引用（2026-10-07 调查） | 全仓检索确认：无 DAO/Mapper/SQL 引用这两张表，仅存在于 `docs/dev-ops/mysql/sql/s-pay-mall.sql` 的 DDL 与种子数据。实际鉴权链：登录时 `IMallUserDao`/`IUserRoleDao` 读 `role`+`user_role` 定角色 → Spring Security URL 规则（`/mall-api/v1/admin/**` hasRole("ADMIN")）控管理端；`@EnableMethodSecurity` 启用但零 `@PreAuthorize`（S-05）。细粒度 RBAC 未落地。**决议（2026-10-07，dawnFu 确认不折腾该功能）**：两张表与 `@EnableMethodSecurity` 均保留不动——零引用零开销零风险，`role_permission` 有外键关联删表反破坏种子数据一致性；答辩口径：预留细粒度 RBAC 扩展点，当前按项目规模用 URL 规则做粗粒度控制（S-05 状态同步更新为"保留不动"） |
| TD-12 | `LoginRes.userId` 实际 JSON 输出为 `user_id` | ~~`LoginRes` 历史遗留 `@JsonProperty("user_id")`，与 API_CONTRACT §3.1 登记的 `userId` 不一致；前端读 `data.data.userId` 恒为 `undefined`~~ **已处理（2026-10-07，与 TD-1 合并修复）**：`LoginRes` 摘除 `@JsonProperty` 改 camelCase 输出，前端 `api/auth.ts` 改 `userId`，`AuthBindMockE2EIT` 断言同步。**E2E 全量回归通过** |

### 3.5 暂缓/有意跳过项（结论沉淀）

- **五段式 `ErrorCode` 体系**（A0xxx~T0xxx）：对当前项目规模属过度设计，沿用 `Constants.ResponseCode`（0000/0001/0002/0003/0403）。
- **`IEnum` + MyBatis 自动映射 + `{code, desc}` JSON 化**：`OrderState` 三元结构（code+desc+DB 映射）优于原方案；前端以 TypeScript 联合类型表达状态。
- **RocketMQ 事务消息**：outbox 本地消息表对本项目更易理解与排查（U-2 取舍段）。
- **消费失败记录表**：避免"表没人看"的新问题，监控依赖日志告警（U-4）。

---

## 相关文档

| 文档 | 说明 |
|------|------|
| [README](README.md) | 系统总览与模块导航 |
| [module-product-image](module-product-image.md) | 商品图片功能设计与实现（P1 图片存储的本地落地版） |
| [DEVELOPMENT_GUIDE.md](../../DEVELOPMENT_GUIDE.md) | 技术契约 — 命名规范、架构约束 |
| [REVIEW.md](../../REVIEW.md) | 代码审查规则 |
