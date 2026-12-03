# LEARN_ROCKETMQ.md — RocketMQ 专项教材

> **课程定位**：STUDY_GUIDE Day 5 配套教材（用户重点学习模块），建议约 2 小时，含动手实验。
> **学习前提**：完成 Day 1–4（总纲 + 微信登录 + 支付宝支付教材），尤其是支付宝支付教材中"事务边界竖线"一节——本教材的大量结论建立在"状态推进在回调事务内同步完成"这一事实上。
> **证据标记**：【代码推导】= 仅阅读源码得出，未在当前工作区运行验证；【文档实测】= 2026-10-07 首次通过、**2026-10-19 当前工作区全量复跑通过（17/17，C-1 销项）**；【待验证】= 附编号，见 §5.6 与 STUDY_GUIDE 附录 C。
> **一句话总纲**：本项目用 RocketMQ 解决"支付成功后异步通知微信用户"和"超时自动关单"两个问题；支付状态推进与库存持久化在 MySQL 事务内完成，支付成功事件通过事务 Outbox 至少一次投递。

---

## 1. 问题背景

### 1.1 为什么支付回调里不能把所有活同步干完

支付宝异步通知你的服务器时，它等待的是一行 `success` 文本。如果你在回调处理里同步做这些事：

- 调用微信 API 发模板消息（一次外部 HTTP 调用，正常几百毫秒，异常时可能数秒）；
- 做任何未来可能扩展的重活（发短信、积分、推荐计算……）。

问题在于：

1. **支付宝有通知超时限制**，你的处理越慢，支付宝越可能判定通知失败而重发，放大流量；
2. **外部依赖的故障会传导到支付回调主链路**——微信 API 挂了，如果同步调用，支付状态推进明明已经成功，HTTP 响应却可能失败；
3. **回调线程被占住**，吞吐下降。

**本项目怎么做**：回调事务完成 DB 状态推进（订单 PAID、支付单 PAID、库存持久化），并在同一事务写入 Outbox 事件；事务提交后立刻返回 `success` 给支付宝。独立 Job 领取 Outbox 记录并投递 RocketMQ，微信通知由消费者异步处理。

**局限**：Outbox 消除了事务提交后进程崩溃造成的永久漏发窗口，但发送成功、数据库 DONE 回写失败时允许重复投递；通知消费者失败仍受当前消费幂等方案边界约束，完整语义见 §5。

### 1.2 为什么不能简单地 `new Thread()` / 线程池

面试常考。自己开线程做异步，对比 MQ 缺了四样东西：

| 能力 | `new Thread` | RocketMQ |
|------|-------------|----------|
| 进程崩溃后任务存活 | 否，线程随 JVM 一起死 | 是，消息在 broker 持久化 |
| 失败后自动重试 | 否，要自己写重试逻辑 | 是，broker 级重试（maxReconsumeTimes） |
| 下游故障时的缓冲 | 否，线程池满了只能拒绝或堆积在内存 | 是，消息积压在 broker，下游恢复后继续消费 |
| 多实例部署时的负载均衡 | 否，任务在哪台机器上就在哪台执行 | 是，同组消费者均分消息 |

**本项目怎么做**：没有用任何线程池方案，全部走 RocketMQ。【代码推导】

### 1.3 为什么是 RocketMQ 而不是 Guava EventBus——真实的演进史

你的记忆"以前是 Guava 实现的"是对的，但演进不止一步。以 Git 历史为准（以下提交哈希可在仓库中核实）：

1. **Guava EventBus 阶段**（进程内事件总线）：提交 `07ea1b7`（"feat: 支付回掉"）引入了 `GuavaConfig.java`（+9 行），与支付回调功能同期落地。EventBus 是**单 JVM 内**的发布/订阅，本质仍是同步方法调用（只是解耦了调用关系），进程一重启事件就丢了。
2. **RabbitMQ 阶段**：提交 `03314db`（"feat: 添加Redis服务支持，优化微信登录状态管理与消息发送"）**删除了 GuavaConfig.java**（−37 行），新增 `RabbitMQConfig.java`（+66 行）。这一步解决了跨进程持久化问题。
3. **RocketMQ 阶段**：提交 `10b3129`（"fix(pay): 支付状态判定修复（B1/B2）"）起 pom.xml 中出现 rocketmq 依赖；当前 `RocketMqOrderEventPublisher` 至少自 `1797b27` 起存在。

**当前状态**：全仓库已无任何 `com.google.common` 的 Java import（grep 为空），但 `pom.xml` L117-118 与 `s-pay-mall-start/pom.xml` L76-77 仍声明 guava 依赖——**这是一个死依赖**，面试如果被问"你项目里用了 Guava 什么"，诚实答案是"历史上用 EventBus 做进程内事件，已移除，依赖声明残留未清理"。【代码推导】

**教学要点**：不要把这个演进讲成"Guava 不好所以换了"。正确叙事是：**业务可靠性要求升级驱动工具升级**——单机事件总线 → 需要跨进程持久化与重试 → 选择 MQ。选型跟着需求走，这是面试官想听到的思维方式。

### 1.4 MQ 在本项目实际承担什么（最重要的一节）

在往下读之前，先建立 Topic 全景。下表是本教材的"地图"，请先记住它，§3 会展开：

| Topic | 生产者 | 消费者（消费组） | 消息体 | 用途 |
|-------|--------|-----------------|--------|------|
| `order_paid` | `OrderOutboxDispatchJob` → `RocketMqOrderEventPublisher`（每 5 秒扫描；含超时关单"晚到支付"救援事件） | `OrderPaidRocketListener`（`s-pay-mall-order-paid-consumer`） | `PaySuccessMessage{eventId, tradeNo, orderNo}` | 支付成功事件，至少一次投递 |
| `order-timeout-topic` | `OrderPaymentGatewayImpl.sendDelayCloseMessage`（下单事务提交后） | `OrderTimeoutCloseRocketListener`（`s-pay-mall-timeout-group`） | `String orderNo`，delayLevel=9（代码注释称 30 分钟） | 超时关单 |
| `%DLQ%s-pay-mall-order-paid-consumer` | broker 自动转入 | `DlqAlertListeners.OrderPaidDlqAlertListener` | 原消息体字符串 | 死信告警 |
| `%DLQ%s-pay-mall-timeout-group` | broker 自动转入 | `DlqAlertListeners.TimeoutCloseDlqAlertListener` | 原消息体字符串 | 死信告警 |
| `product-stock-change-topic` | **无生产者**（TD-9 考证，有意保留） | —（消费组存在但收不到消息） | — | 预留 |

**关键口径（附录 A-4，面试高危）**：`order_paid` 的消费者执行 `paySuccess` 时，订单状态**早已被回调事务同步推进为 PAID**，`OrderEntity.canPay()`（`OrderEntity.java` L53，仅 `state == INIT` 为真）返回 false，`OrderStateMachineServiceImpl.paySuccess`（L45-48）直接返回 false——**消费侧的 paySuccess 是恒空转**。MQ 消费侧真正干活的只有 `sendPaySuccessNotification`（微信模板消息编排）。

所以：**本项目的 MQ 实际职责 = 支付成功后的微信通知编排 + 超时关单触发**。它不是履约驱动架构。谁在面试中把这条讲成"支付成功后发消息异步履约"，就违背了代码事实。

---

## 2. 前置知识（约 50 分钟）

> 按"先讲原理"的要求，这一节只讲概念，不绑定项目代码。每小节末尾给"本项目对应什么"。

### 2.1 Broker、Topic、消费组

- **Broker**：MQ 服务器，消息在这持久化。生产者和消费者都连它。
- **Topic**：消息的逻辑分类，生产者发到哪个 topic，消费者订阅哪个 topic。本项目有 `order_paid`、`order-timeout-topic` 两个业务 topic（见 §1.4 矩阵）。
- **消费组（consumer group）**：一组消费者的名字。**同组**消费者瓜分消息（集群模式，默认）：一条消息只被组内一个实例消费；**不同组**各自消费一份（广播）。本项目两个消费组 `s-pay-mall-order-paid-consumer`、`s-pay-mall-timeout-group`，注解见 `OrderPaidRocketListener.java` L21-22、`OrderTimeoutCloseRocketListener.java` L18-19。

### 2.2 at-least-once 语义

RocketMQ 默认提供的是**至少一次（at-least-once）**：消息不会丢（只要 broker 没崩且配置正常），但**可能重复投递**。典型重复来源：

1. broker 把消息投给消费者后，**没等到确认**（消费者宕机、网络中断、处理超时）→ broker 认为没消费成功，重投；
2. 消费者处理成功但**返回确认前宕机** → broker 同样重投。

**推论：消费端必须自己做幂等**。这是全教材第二重要的原理句。

### 2.3 确认（ACK）机制

`RocketMQListener` 的语义（rocketmq-spring）：`onMessage` 方法**正常返回即视为 ACK**；**抛出异常即视为消费失败**，触发重试。对应到代码：

- `OrderPaidRocketListener.onMessage` 成功 return → ACK（L52、L57-59 路径）；
- 捕获异常后 L65 `throw new RuntimeException(...)` → 不 ACK → broker 重投。

### 2.4 重试与死信（DLQ）

消费失败的重试节奏由 broker 控制（默认按延迟级别递增，具体间隔以 broker 配置为准，不必背）。**重试次数上限**由消费端注解 `maxReconsumeTimes` 指定，本项目两个业务消费组都是 **5**（`OrderPaidRocketListener` L22、`OrderTimeoutCloseRocketListener` L19）。

超过 5 次仍失败，broker 把消息转入 **`%DLQ%<消费组名>`** 死信主题。死信不会再被自动投递——**它是一道"人工介入"的闸门**。本项目对两个 DLQ 各挂了一个告警监听器（§4.7）：收到死信打 ERROR 日志并完整落消息体，作为人工重放素材。

### 2.5 延时消息

RocketMQ 支持发送时指定 `delayLevel`，消息到期后才对消费组可见。本项目用它实现"下单 30 分钟后检查未支付则关单"（`OrderPaymentGatewayImpl.java` L42，`delayLevel=9`）。

delayLevel 与真实延迟时长的映射是 **broker 配置项**，RocketMQ 官方默认级别表为：1=1s、2=5s、3=10s、4=30s、5=1m、6=2m、7=5m、8=10m、**9=30m**、10=1h……代码注释（L38-40）写明"level 9 对应 30 分钟"，且注释记录了 B2 修复前是 level 5（1 分钟，用户付款时订单可能已被关闭）。**注意**：这是官方默认表 + 代码注释的陈述，本地 broker 若改过配置则不一定；实际投递时延未在当前工作区实测【待验证 C-4】。

### 2.6 四个必须分清的可靠性边界

后面 §5 反复用到，先建立词汇表。一条消息从产生到生效要经过四道门：

1. **数据库事务提交**（本地可靠性）；
2. **消息发送到 broker**（投递可靠性）；
3. **消费者处理成功**（消费可靠性）；
4. **消费者返回 ACK**（确认可靠性）。

任何一道门出问题，现象和补救手段都不同。"发送成功 ≠ 消费成功"、"消费成功 ≠ 不会重投"，这两句话请记牢。

---

## 3. 完整业务流程

### 3.1 支付成功消息的一生（时序图）

```
支付宝 ──异步通知──▶ 回调处理
                        │
                        ▼
              ┌─ 事务开始 ─┐
              │ 1. 晚到支付检查（已关闭则记 ERROR 返回）
              │ 2. 条件更新订单 INIT→PAID（影响行数=0 则跳过）
              │ 3. pay_order → PAID
              │ 4. MySQL 库存持久化（syncDBStockForPaySuccess）
              │ 5. 插入 order_event_outbox（稳定 eventId）
              └─ 事务提交 ─┘          ◀── 支付状态与待发事件都是 DB 事实
                        │
                        ▼
              返回 "success" 给支付宝（终止其重试）
                        │  OrderOutboxDispatchJob 每 5 秒领取记录
                        ▼
              RocketMqOrderEventPublisher.syncSend（3000ms）
                 SEND_OK 才标记 DONE；失败退避重试
                        │        broker 持久化消息
                        ▼
              OrderPaidRocketListener.onMessage
                 6. 委托 Application 以稳定 eventId 领取 Redis PROCESSING 租约
                    有效租约未完成 → 抛异常让 Broker 重试；DONE → 幂等确认
                 7. paySuccess(orderNo) → canPay=false → 空转返回
                 8. sendPaySuccessNotification → 查订单 → 查 openid → 微信模板消息
                 9. owner token 匹配后写 DONE（24h）；旧 owner 不能覆盖新 owner
```

**阅读要点**：

- 状态推进、库存落账和 Outbox 插入共用事务；消息网络发送在事务外，由 Job 重试；
- 步骤 7 的"空转"不是 bug，是当前架构的必然结果（状态推进已同步完成），见 §1.4 口径；
- 步骤 8 的失败**不会**让 ACK 失败——`sendPaySuccessNotification` 内部 catch-all（见 §5.3）。

**生产触发点**（三处，都汇到同一方法 `OrderApplicationService.changeOrderPaySuccess`，L369-392）：

1. 支付宝异步通知正常路径：`changeOrderPaySuccess` L357 调用点（ notify handler 内）；
2. **晚到支付救援**：`handleTimeoutCloseOrder`（L470-480）查支付宝发现"其实已支付"时，转 `changeOrderPaySuccess`（L480），同样会发消息；
3. **主动查单补偿**：`NoPayNotifyOrderJob`（`NoPayNotifyOrderJob.java` L93）对"支付宝说已付但没收到通知"的订单调 `changeOrderPaySuccess`；实际发生状态流转时也在事务内创建 Outbox 记录。

### 3.2 延时关单消息的一生

```
用户下单                    事务内：创建订单 + Redis 预扣库存
   │                                │
   │ 事务提交后（L154 注释明确：避免在事务内部发送导致事务 hold）
   ▼
OrderPaymentGatewayImpl.sendDelayCloseMessage(orderNo)
   syncSend("order-timeout-topic", orderNo, 3000ms, delayLevel=9)
   【失败仅记日志】
   │
   ▼  （约 30 分钟后到期，以 broker 配置为准【待验证 C-4】）
OrderTimeoutCloseRocketListener.onMessage(orderNo)
   → handleTimeoutCloseOrder(orderNo)
       ① 查订单，不存在/状态不符 → return false（记"未执行"）
       ② 向支付宝发起交易查询
          - 支付宝说"未支付/交易不存在" → 关单 + 库存恢复
          - 支付宝说"已支付"       → 转 changeOrderPaySuccess（晚到支付救援，见 §3.1 触发点2）
       异常 → throw，broker 重试，5 次耗尽进 DLQ
```

**为什么关单前必须查支付宝**（面试高频）：延时消息到期的瞬间用户可能正在付款。"到期"只说明"时间过了"，不说明"用户没付钱"。直接关单会造成"钱已收、订单死"。当前实现用支付宝二次确认兜底，这是设计取舍（§7.3 会对比"直接关单"方案）。

### 3.3 关单的三道防线（预告）

延时消息只是第一道。`NoPayNotifyOrderJob`（`s-pay-mall-trigger/.../job/NoPayNotifyOrderJob.java`）提供两道兜底：

- **40 分钟兜底关单**：查 `pay_order` 中 WAIT_PAY 且创建超过 40 分钟的订单（`IOrderDao.java` L73-74，SQL：`status='WAIT_PAY' and create_time < DATE_SUB(NOW(), INTERVAL 40 MINUTE)`），走 `handleTimeoutCloseOrder` 同一路径（L110）；
- **5 分钟主动查单**：WAIT_PAY 超过 5 分钟（`IOrderDao.java` L63-64）的订单向支付宝查交易状态，已付则补 `changeOrderPaySuccess`（L93）。

完整论证（含为什么 30/40 分钟窗口、防重入设计）是教材四（`LEARN_ORDER_STOCK_CONSISTENCY.md`，Day 6）的内容，本节只需知道：**延时消息丢失/消费失败不至于漏关单，因为还有 Job 轮询兜底**。这也是"不能把 MQ 可靠性单独评估"的原因——系统可靠性是组合拳。

---

## 4. 源码精读（按执行顺序）

> 建议对照源码阅读。每处给出"这段代码在做什么 → 为什么这样写 → 局限是什么"。

### 4.1 Outbox 投递：`OrderOutboxDispatchJob` 与 `RocketMqOrderEventPublisher`

`s-pay-mall-infrastructure/src/main/java/cn/fcr/infrastructure/order/event/RocketMqOrderEventPublisher.java`

```java
// 发送由 Outbox Job 调用；失败必须抛出，由应用服务记录重试时间
public void publishPaySuccess(PaySuccessMessageEvent.PaySuccessMessage message) {
    SendResult result = rocketMQTemplate.syncSend(
            PaySuccessMessageEvent.TOPIC,
            MessageBuilder.withPayload(message).build(),
            3000L);
    if (result == null || result.getSendStatus() != SendStatus.SEND_OK) {
        throw new IllegalStateException("RocketMQ 未确认消息发送成功");
    }
}
```

- **为什么 3000ms 超时**：限制 Outbox 投递线程等待 Broker 的时间；发送超时后由应用服务保留记录并退避重试，不阻塞支付回调事务。
- **成功判据**：只有 `SEND_OK` 才标记 Outbox 为 DONE；发送异常或非成功状态都会进入退避重试。
- **重复投递窗口**：Broker 已接收但 Outbox DONE 回写失败时会在租约过期后重发；消息沿用同一 `eventId`，消费者以该 ID 做 Redis 租约幂等。
- **局限**：消息体包含稳定 `eventId`、`tradeNo` 和 `orderNo`；消费侧其他信息仍需反查。

### 4.2 延时消息生产：`OrderPaymentGatewayImpl.sendDelayCloseMessage`

`s-pay-mall-infrastructure/src/main/java/cn/fcr/infrastructure/order/gateway/OrderPaymentGatewayImpl.java` L35-47

- L42：`syncSend("order-timeout-topic", message, 3000, 9)`——第 4 个参数 9 就是 delayLevel；
- L38-40 注释是**宝贵的设计记录**：修复前是 level 5（1 分钟），与业务支付超时窗口不一致，导致"用户付款时订单可能已被关闭，形成钱已收、订单死的死角"。面试可以直接引用这个 B2 案例，证明你理解"延时级别必须匹配业务窗口"；
- 调用点在 `OrderApplicationService` L202，且 L154 注释明确**发送在事务提交后**（避免事务 hold）——"事务内不落 MQ"是本项目两条消息生产的统一纪律。

### 4.3 支付成功消费者：`OrderPaidRocketListener`

`s-pay-mall-trigger/src/main/java/cn/fcr/trigger/listener/OrderPaidRocketListener.java`

- Listener 只做 RocketMQ 消息适配并委托 `OrderPaidMessageApplicationService`；消费幂等和应用编排在 Application，符合 Trigger→Application→Domain←Infrastructure。
- Application 用 Outbox 稳定 `eventId` 领取 `PROCESSING` 租约（120 秒，每 30 秒续期），Redis Lua 对续期、释放及 `DONE` 写入校验 owner token；完成态保留 24 小时。
- `ALREADY_DONE` 正常 ACK；仍在有效租约中的重复消息抛异常触发 Broker 重试，不能 ACK 后丢弃；处理失败只由当前 owner 释放租约，处理进程崩溃则等待租约过期后重领。
- 旧格式缺少 `eventId` 时使用 `legacy-order-paid:{orderNo}` 兼容键并记录 WARN。兼容窗口结束前，不应移除旧消息回退逻辑。
- **局限**：Redis 丢失或 DONE 保留期过后重投仍可能重复执行；微信 API 是外部副作用，无法与 Redis/DONE 原子提交。通知方法内部异常仍会被记录并吞掉，不会触发 Broker 重试。

### 4.4 消费侧业务：`OrderApplicationService` 三个方法

`s-pay-mall-application/src/main/java/cn/fcr/application/OrderApplicationService.java`

- **L258-261 `paySuccess`**：`@Transactional` 包一层 `mallOrderService.paySuccess`。链路：`OrderStateMachineServiceImpl` L45 `canPay()` 守卫 → L51-52 条件更新（`INIT→PAID`，影响行数 0 即并发/重复，拒绝）→ L59 pay_order → L62 `syncDBStockForPaySuccess`。在当前架构下 L45 就 return false——但**注意**：这段状态机代码同时被"晚到支付救援/Job 补单"路径使用，那些路径里订单可能仍是 INIT，paySuccess 是**真的会跑完整状态推进**的。所以说"消费侧恒空转"要精确：恒空转的前提是"回调事务已先行推进状态"；消费侧代码本身是完整的状态机，不是摆设。【代码推导】
- **L369-392 `changeOrderPaySuccess`**：§3.1 的 1-5 步全在这里。重点再看 L379-384：只有 `changeOrderPaySuccessInTransaction` 返回 true（**本次实际发生状态流转**）才发消息——TD-6 防重复发事件。晚到支付分支（L370-377）记 ERROR 后 return，**不发事件**。
- **L402-428 `sendPaySuccessNotification`**：查订单 → 查 openid（未绑定则跳过）→ 微信模板消息。L425-427 **catch-all 吞异常**：通知失败仅记日志，不影响 ACK。这个设计的后果是 §5.3 的边界：通知失败不触发任何重试。

### 4.5 超时关单消费者：`OrderTimeoutCloseRocketListener`

`s-pay-mall-trigger/src/main/java/cn/fcr/trigger/listener/OrderTimeoutCloseRocketListener.java` L34-50

- **没有消费侧幂等键**。防重复靠 `handleTimeoutCloseOrder` 内部的状态检查（订单已关闭/已支付时返回 false，L42-44 记"未执行"）。为什么可以没有键：关单本身是幂等操作（关一次和关十次结果相同），且内部走条件更新兜底；
- 异常直接重抛（L48），走 broker 重试 → 5 次耗尽 → `%DLQ%s-pay-mall-timeout-group` → 告警监听器。

### 4.6 幂等原语：`IdempotentGatewayImpl`

`s-pay-mall-infrastructure/src/main/java/cn/fcr/infrastructure/mall/product/gateway/IdempotentGatewayImpl.java`

- `IdempotentGatewayImpl` 是库存变更预留 Handler 使用的旧 SETNX 实现；`product-stock-change-topic` 当前无生产者，不是活跃支付通知消费者的幂等实现。
- 活跃 `order_paid` 消费使用 `OrderEventIdempotencyGatewayImpl`：key=`order:event:paid:{eventId}`，Lua 原子领取/续租/完成/释放，owner token 防止旧处理者覆盖新租约；PROCESSING 120 秒租约、每 30 秒续租、DONE 24 小时。
- **作用边界**：Redis 租约与 DONE 标记不构成数据库或外部通知的 exactly-once。Redis 数据丢失、DONE 过期后的迟到消息以及微信通知成功但 DONE 写入失败，仍有重复通知窗口。

### 4.7 死信告警：`DlqAlertListeners`

`s-pay-mall-trigger/src/main/java/cn/fcr/trigger/listener/DlqAlertListeners.java`

- 两个静态内部类分别监听两个 DLQ topic（L28-29、L42-43），收到死信打 ERROR 日志、完整消息体落日志（L33、L47）；
- L13-14 注释说明人工重放路径：**RocketMQ 控制台"消息查询 → 重新发送"**；
- L16-17 注释说明 `product-stock-change-topic` 无生产者（TD-9 考证），其 DLQ 永不写入，**故不配置告警监听器**——这个"为什么没有第三个监听器"的解释本身就是面试细节题。

---

## 5. 异常与边界（本教材核心）

### 5.1 四种故障场景速查表（与 STUDY_GUIDE §八同口径）

| 场景 | 发生位置 | 当前实现的结果 | 证据 |
|------|---------|---------------|------|
| **S1 数据库事务提交失败** | `changeOrderPaySuccessInTransaction` 回滚 | 订单仍是 INIT/WAIT_PAY，消息**不会发送**（L380 在事务方法之后）。支付宝重试通知/Job 补单/延时关单会再次触发。系统自洽 | 【代码推导】 |
| **S2 DB 提交成功但消息暂时发送失败** | Outbox Job 投递失败或进程在发送前退出 | Outbox 记录保持待重试状态，按指数退避重新领取；不因此丢失事件。若 MySQL 数据本身丢失或 Outbox Job 长期未运行，仍需运维恢复 | 【代码推导】 |
| **S2b Broker 接收成功但 DONE 回写失败** | Broker 已确认，应用更新 Outbox 状态失败 | 租约过期后可能重复投递；稳定 `eventId` 不变，消费者以 eventId 租约幂等处理；Redis 标记丢失仍可能重复副作用 | 【代码推导】 |
| **S3 消息发送成功但消费失败** | 消费者处理抛异常 | 当前 owner 释放租约并重抛 → Broker 重试，最多 5 次；5 次耗尽进 DLQ 并告警。进程崩溃未能释放时，120 秒租约到期后可重新领取 | 【代码推导】 |
| **S4 消费成功但确认失败** | `onMessage` 已执行完、ACK 前宕机 | Broker 重投；eventId 对应状态为 DONE 时跳过副作用并 ACK。DONE 保留 24 小时，之后或 Redis 数据丢失仍可能再次执行，通知可能重复 | 【代码推导】 |

**S2 的"不构成资损"成立前提**（缺一不可，答题必须带）：

- **P1**：支付状态推进以回调事务为准且在事务内同步完成——消息不是状态推进的载体；
- **P2**：消费侧 paySuccess 不承载库存扣减等资金/库存副作用（库存持久化已在回调事务内由 `syncDBStockForPaySuccess` 完成）；
- **P3**：当前 MQ 职责仅限通知编排。若未来把库存扣减、履约等关键业务移到消费者执行，仍需升级消费者幂等与副作用边界；Outbox 解决的是支付事务与待发事件一致，不等于端到端 exactly-once。

### 5.2 主要故障窗口

进程在任意时刻崩溃，落在哪个窗口决定后果：

```
事务提交 ●━━━━━ Outbox待发 ━━━━━● Broker SEND_OK ━━━ 消费处理 ━━━● DONE 写入 ━━━● ACK
         │                       │                      │                │
     进程故障仍可重试          DONE回写失败可重投     崩溃后租约到期重领  重投由eventId识别
```

- Outbox 提交后、发送前崩溃：数据库记录仍待处理，由 Job 重试。
- Broker 已接收但 Outbox DONE 回写失败：可能重复投递，但重发沿用原 `eventId`。
- 消费者处理期间崩溃：PROCESSING 租约到期后可重领；若外部通知已成功而 DONE 未写入，重试仍可能重复通知。
- ACK 前崩溃：DONE 状态可在保留期内拦截重投；超过 24 小时或 Redis 数据丢失后不保证去重。

### 5.3 通知异常被吞的边界

`sendPaySuccessNotification` 的 catch-all（L425-427）意味着：微信 API 故障、openid 查询失败等**任何**通知环节异常，都只是一行 ERROR 日志：

- 不触发 broker 重试（没抛出去）；
- 无独立补偿任务；
- 恢复手段：人工核实后补发【待验证：是否存在任何补发入口，当前未发现】。

这与教材二场景 G 的口径一致。答题模板："当前把微信通知定位为 best-effort 渠道，失败留痕、人工兜底；若要求必达，需要引入通知记录表 + 重试任务（可列入升级点）。"

### 5.4 Redis 租约幂等的作用边界（再强调）

- `PROCESSING` 是带 owner token 的限时租约，过期后可重领；续期、完成和释放都在 Lua 内校验 owner，阻止过期处理者覆盖当前 owner。
- `DONE` 标记保留 24 小时；不能把租约/去重标记描述成跨 Redis 故障的数据持久化保证。
- `product-stock-change-topic` 的兼容 Handler 仍使用 `stock:event:{businessType}:{businessNo}` SETNX，不代表该 Topic 已接入库存异步业务，也不使用支付通知的租约机制。

### 5.5 延时消息的两道边界

1. **发送失败**（`sendDelayCloseMessage` catch-all）：消息丢失 → 该订单失去 30 分钟准点关单触发。但 40 分钟 Job 兜底（§3.3）会捞回，最多晚 10 分钟关单【代码推导】；
2. **到期瞬间用户正在付款**：靠 `handleTimeoutCloseOrder` 内支付宝二次确认解决（§3.2）。【文档实测】`TimeoutCloseOrderE2EIT`（`s-pay-mall-start/src/test/...`）覆盖了"关单前查询支付宝，已支付则转履约"的救援路径——2026-10-19 已随全量 E2E 在当前工作区复跑通过（C-1 销项）。

### 5.6 本教材待验证事项

| 编号 | 事项 | 验证方法 |
|------|------|---------|
| C-4 | delayLevel=9 实际投递时延是否 30 分钟 | 发送延时消息记录时间差（实验 E4） |
| C-5 | ~~消费失败后重试 5 次进 DLQ、告警日志出现~~ **已于 2026-10-12 实测通过（见 §6-E3 实测记录）** | 实验 E3 |
| C-6 | 支付宝通知重试时长/次数的协议参数 | 查官方文档，不背数字、不写死 |
| C-1 | ~~10-07 测试报告的全量结论在当前工作区复跑~~ **已于 2026-10-19 复跑通过（17/17，BUILD SUCCESS）** | 跑通 E2E 测试套件 |

---

## 6. 动手实验

> 环境依赖：MySQL（映射端口 23306）、Redis（26379）、RocketMQ（9876），均为 `docker-compose` 映射。以下实验不影响业务代码。

### E1 环境确认（10 分钟）

```bash
docker compose ps   # 确认 mysql/redis/rocketmq 存活
redis-cli -p 26379 ping   # 期望 PONG
```

完成标准：三端都通，能在 RocketMQ 控制台（容器映射端口，以 compose 文件为准）看到 Topic 列表。

### E2 正常消费观察（20 分钟）

1. 启动后端；
2. RocketMQ 控制台 → 消息查询/发送测试消息 → 向 `order_paid` 投递一条包含稳定 `eventId` 的 `{"eventId":"TEST001","tradeNo":"TEST001","orderNo":"TESTORDER001"}`；
3. 观察后端日志：Listener 委托 Application 服务，Redis Lua 领取 eventId 租约；测试订单不存在时，按当前业务结果完成消费并记录 DONE；
4. 在 Redis 检查 `order:event:paid:TEST001`，验证状态为 DONE 且约 24h 后过期；重复投递同一 eventId 不应重复调用通知流程。

完成标准：能指出 Trigger、Application、Infrastructure 的职责边界，并能解释租约续期、owner token fencing、DONE 保留期及其故障边界。

> **历史实测记录（2026-10-12，旧 SETNX 实现）**：当时使用订单号 SETNX 键观察到的 `PROCESSING` 与日志顺序仅证明旧版实现行为，不是当前租约实现的验证结果；重新验证当前 Lua 租约前，不应将该旧记录作为现状证据。

### E3 重试与死信（核心实验，30 分钟）【待验证 C-5 的验证过程】

1. 停掉 MySQL：`docker compose stop mysql`（让 DB 操作必然失败）；
2. 向 `order_paid` 投递测试消息；
3. 观察日志：处理异常 → 当前 owner 释放租约 → 重抛 → broker 重投（重试间隔递增，以 broker 配置为准），循环至 5 次；
4. 第 5 次失败后：控制台出现 `%DLQ%s-pay-mall-order-paid-consumer` 主题，消息在其中；
5. 后端日志出现 `【DLQ告警】order_paid 消息进入死信队列（重试5次耗尽）…`，消息体完整落日志；
6. 恢复 MySQL，控制台对该死信"重新发送"→ 观察正常消费。

完成标准：能口述 S3 完整链条（异常→owner 释放租约→重试→DLQ→告警→人工重放），并解释处理崩溃时租约到期如何允许重新领取。

> **历史实测记录（2026-10-12，旧 SETNX 实现）**：当时观察到的释放幂等键、Broker 重试及 DLQ 链路只证明旧实现行为；租约 fencing 属于后续改动，应另行验证。旧记录摘要：停 MySQL 后投递 `TESTORDER003`：
>
> | 时间 | 事件 |
> |------|------|
> | 22:37:01 | 首次消费：SETNX 成功 → `paySuccess` 查库抛 `CJCommunicationsException: Connection refused`（Hikari 取连接约 30s 超时） |
> | 22:37:31 | catch 路径：`【幂等性释放】释放锁成功` → 重抛；Redis 键确认已删除（异常路径释放幂等键的实证） |
> | 22:37:41 | broker 第 1 次重投（+10s） |
> | 22:38:41 / 22:39:41 / 22:41:41 / 22:46:41 | 第 2~5 次重投，间隔 +30s/+1m/+2m/+5m（broker 默认 messageDelayLevel 级别 1~5，**实测值**；这是 broker 配置不是项目配置） |
> | 22:46:42 | 第 6 次投递（=1+5 次重试）失败，`DefaultRocketMQListenerContainer` 打 `reconsumeTimes:5` WARN，消息转入 `%DLQ%s-pay-mall-order-paid-consumer`（mqadmin topicStatus 确认 Max Offset=1） |
> | 22:46:42 | DLQ 告警监听器消费偏移推进（消费成功） |
> | 22:49:56 | 向 DLQ 主题直接补投一条验证告警输出：`【DLQ告警】order_paid 消息进入死信队列（重试5次耗尽），需人工核实并重放: body=...`（ERROR 级、消息体完整、同时落 log_error.log） |
> | 22:51:22 | 恢复 MySQL 后向 `order_paid` 重放 `TESTORDER003`：SETNX 重新获取成功（证明失败期间键确实被释放）→ 完整消费 → ACK；Redis 键重新建立，TTL≈24h |
>
> **已知观察（诚实记录）**：上述 22:46:42 首次死信的告警日志行未落盘（broker 偏移确认消费成功，但应用日志缺失）；另 22:31:16 一条首投消息同样"已消费无日志"。直接补投复测证明监听器日志路径本身正常，判断为日志框架瞬时丢失（logback 配置了 `neverBlock` 异步文件输出器，理论上有丢弃窗口），不影响业务行为结论—— broker 偏移是消费事实的最终依据。如果你在复跑时也遇到"消费了但没日志"，先查 broker 偏移再怀疑业务代码。

### E4 延时消息时延（可选，需等待约 30 分钟）【待验证 C-4】

向 `order-timeout-topic` 发送一条带 delayLevel=9 的测试消息（控制台或代码），记录发送与投递时间差。若实测不是 30 分钟，说明本地 broker 级别表被改过，修正 §2.5 的表述。

### E5 延时关单链路（20 分钟，依赖 E1）【文档实测路径，当前未复跑】

走 `TimeoutCloseOrderE2EIT` 的思路：造一个 INIT 状态订单 → 直接调 `handleTimeoutCloseOrder` → 验证"支付宝说未付则关单+恢复库存；说已付则转 changeOrderPaySuccess"。完整步骤留给教材四。

---

## 7. 设计取舍

### 7.1 Outbox（当前方案） vs 事务后直接发送 / RocketMQ 事务消息

**当前方案**：支付事务内写 Outbox；Job 以租约领取后同步发送，收到 `SEND_OK` 才标记 DONE，失败退避重试。跨数据库与 Broker 仍不是分布式事务，允许重复投递而非静默丢弃。

**备选 A：事务后直接发送**。实现简单，但提交后进程崩溃会永久漏发；本项目已用 Outbox 替代。

**备选 B：RocketMQ 事务消息**。半消息 + 本地事务回调 + 回查。优点：broker 侧保证发送与本地事务一致；缺点：概念复杂、回查接口要实现、排查链路变长——对毕设/中小项目过度设计。

**本项目的选择与理由**：Outbox 以一张表和一个扫描 Job 换取事务提交与待发事件的原子性；接受至少一次投递及其重复窗口。活跃 `order_paid` 消费者以稳定 eventId 使用 Redis 租约幂等；它仍不能消除 Redis 数据丢失或外部通知重复窗口。

### 7.2 Redis 租约 vs 消费记录表

| 维度 | Redis eventId 租约（当前） | 消费记录表（未采用） |
|------|--------------------------|----------------------|
| 实现成本 | Lua + Redis 状态键 + 续租 Job | 建表 + 领取/租约/清理与迁移 |
| 崩溃恢复 | PROCESSING 租约到期可重领；owner token 防旧 owner 更新新状态 | 可与同一数据库事务中的业务写入原子提交 |
| 状态保留 | DONE 保留 24h；Redis 丢失时去重标记也会丢失 | 持久记录，但仍需设计租约恢复与记录保留 |
| 本项目选型理由 | 当前消费者仅编排微信通知，按项目规模采用较轻方案；接受外部通知重复窗口 | 若未来消费端承担资金/库存副作用，重新评估与业务事务原子化 |

### 7.3 延时消息 vs 纯定时轮询

- **纯 Job 轮询**：只保留 5/40 分钟 SQL 扫描。优点：去掉 MQ 依赖；缺点：扫描间隔决定关单精度（1 分钟扫一次就最多晚 1 分钟，但 DB 压力 ×N），且"到期"语义不清晰；
- **纯延时消息**：去掉 Job。优点：准点；缺点：消息丢了/消费失败 5 次耗尽 = 订单永不关闭（DLQ 只告警不自动处理）；
- **当前组合（30min 延时 + 40min Job 兜底）**：准点性与可靠性兼得，成本是两套机制并存、要维护窗口关系（30 < 40，兜底才有意义）。这是教科书式的"消息 + 轮询互补"设计，值得在面试中主动讲。

### 7.4 演进复盘：Guava → RabbitMQ → RocketMQ

回到 §1.3 的历史。三步各自的驱动力：

1. Guava EventBus → RabbitMQ：需要**跨进程持久化 + 重试**（单机事件总线重启即丢）；
2. RabbitMQ → RocketMQ：与 B1/B2 支付修复同期（`10b3129`），社区 Java 生态中 RocketMQ 的延迟消息、重试/DLQ 模型对"超时关单"场景更顺手，且阿里系 SDK 与支付宝场景亲和。⚠️ 诚实声明：第二步换型的**确切动机在仓库内没有文档记录**，以上是合理推断【待验证】。面试建议表述："历史选型随可靠性需求和场景匹配演进，当前以 RocketMQ 为准"，不要编造确定理由。

---

## 8. 面试与答辩

### Q1（基础）你这个项目为什么用 MQ？

> 两处真实用途：一是支付成功后异步发微信模板通知，把外部 HTTP 调用移出支付宝回调主链路；二是下单发 30 分钟延时消息做超时关单。没有用 MQ 驱动履约——状态推进在回调事务内同步完成。源码：生产者 `RocketMqOrderEventPublisher` L34，消费者 `OrderPaidRocketListener` L21。

### Q2 消息发送成功是不是就代表消费成功？

> 不是，这是投递和消费两个可靠性边界。发送成功只到 broker；消费可能失败，ACK 也可能丢失。活跃支付消费者以 Outbox 稳定 `eventId` 使用 Redis PROCESSING 租约和 DONE 标记；Redis/Lua 实现在 Infrastructure，编排在 Application。库存变更 Topic 目前无生产者，其 Handler 的旧 SETNX 只是兼容代码。

### Q3 重复消费怎么防止？

> 活跃支付消费者通过稳定 eventId 领取 120 秒 PROCESSING 租约、每 30 秒续期，并以 owner token fencing 保护续租、DONE 和释放；有效租约上的重复消息抛异常重试，DONE 消息才正常 ACK。DONE 保留 24 小时，但 Redis 故障、标记丢失或外部微信通知与 DONE 写入之间仍有重复窗口，因此不是 exactly-once。`product-stock-change-topic` 无生产者，不能把其旧 Handler 描述成活跃链路。

### Q4 消息丢了怎么办？

> 支付状态和 Outbox 记录在同一 MySQL 事务里，发送失败或 Job 在发送前退出时，待发记录会按退避重试。Broker 已接收但 DONE 回写失败可能重复投递，稳定 `eventId` 不变，消费者按该 ID 领取租约；消费者失败由 RocketMQ 重试 5 次、进入 DLQ 告警并人工控制台重放。这套语义是至少一次，不是 exactly-once。

### Q5 延时关单为什么要查支付宝？直接关不行吗？

> 延时消息到期只说明时间到了，不说明用户没付款——到期瞬间用户可能正在支付。直接关单会造成"钱已收、订单死"。当前实现在 `handleTimeoutCloseOrder` 里向支付宝二次确认：未付才关单+恢复库存，已付则转支付成功处理（晚到支付救援）。另外延时消息失败还有 40 分钟 Job 兜底（`IOrderDao` L73-74），消息丢了也不至于漏关单。

### Q6（陷阱）支付成功之后是不是发消息异步履约？

> 不是。这是最容易被文档误导的一点：回调事务内同步完成订单 PAID、支付单 PAID、库存持久化，并写 Outbox（`changeOrderPaySuccess` → `OrderStateMachineServiceImpl`）；Outbox Job 在事务提交后投递消息。消费侧 paySuccess 因 canPay 守卫恒为空转（订单已是 PAID），实际只编排微信通知。MQ 是通知渠道，不是履约引擎。

### Q7 死信队列你们怎么用？

> 消费组 `maxReconsumeTimes=5`，耗尽后 broker 转入 `%DLQ%<消费组>`。项目为两个业务 DLQ 各配了告警监听器（`DlqAlertListeners`）：ERROR 日志 + 完整消息体落痕，人工在 RocketMQ 控制台"重新发送"重放。已知局限：只告警不自动处理；`product-stock-change-topic` 无生产者故不配告警（TD-9）。

### Q8 为什么用 RocketMQ？以前用过别的吗？

> 项目历史上有过 Guava EventBus（进程内事件总线）和 RabbitMQ，Git 历史可查（EventBus 在"支付回掉"提交引入，后随 Redis 服务提交移除换 RabbitMQ；现行为 RocketMQ）。驱动力是可靠性需求升级：进程内事件重启即丢 → 需要 broker 持久化与重试。当前 pom 里还残留 guava 死依赖，是清理遗漏。

### 答辩 1 分钟陈述模板

> "支付状态推进、库存落账和 Outbox 写入在同一事务内；独立 Job 检查 RocketMQ SEND_OK 后标记完成，失败以退避方式重试。消息可能重复投递，因此采用至少一次语义，消费者还需要幂等。超时关单用 30 分钟延时消息、关单前查询支付宝，并有 40 分钟定时任务兜底。"

---

## 9. 闭卷验收

> 全部不看文档完成。任一环节卡住超过 2 分钟，回到指定小节回读后重试。

**A. 画图（15 分钟）**
1. 默画 §1.4 Topic 矩阵（5 个 topic、生产者、消费组、maxReconsumeTimes）；
2. 默画 §3.1 支付成功消息的时序图，标注事务边界竖线与"事务外发送"。

通过标准：Topic 名、消费组名、重试次数与矩阵一致；时序图含全部 9 个步骤。

**B. 口述（15 分钟）**
3. 讲清 S1-S4 四场景，每场景说出"后果 + 兜底手段 + 源码位置"；
4. 讲清 PROCESSING 租约过期重领、DONE 保留期和 Redis 数据丢失的故障边界；
5. 回答："为什么重复消息是 return 而不是抛异常？"（答不出回读 §4.3）

通过标准：不使用"恰好一次"这类不准确表述；能主动说出 S2 的前提 P1-P3。

**C. 源码定位（10 分钟，说出文件+方法+大致行号）**
6. 发送超时 3000ms 在哪里设置；7. delayLevel=9 在哪里、注释记录了什么修复；8. 活跃消费的 Lua owner fencing 在哪里；9. 失败时如何释放租约并重抛；10. DLQ 告警的两个类名。

**D. 场景分析（20 分钟）**
11. "用户在延时消息到期前 1 秒完成支付，系统会发生什么？"——要求按 §3.2 时序推演到最终状态（订单 PAID、不会误关单、救援路径可能再发一次消息、SETNX 兜底）；
12. "消费侧 Redis 挂了，消息会怎样？"——tryAcquire 抛异常 → 走异常路径…？（注意：`tryAcquire` 在 try 块**外**，Redis 故障时异常向上抛 → broker 重试 → 5 次耗尽 → DLQ 告警。这是真实行为，想清楚再答）【代码推导】。

**E. 快问快答（3 分钟，脱口而出）**
发送成功=消费成功吗？/ at-least-once 下消费端必须做什么？/ maxReconsumeTimes 本项目几？/ 死信之后谁处理？/ 延时消息丢了谁兜底？/ 为什么关单前查支付宝？/ MQ 在你项目驱动履约吗？/ Guava 现在还在用吗？

**全部通过 = Day 5 完成。** 未通过项当天顺延，进入 Day 6（教材四：库存与订单一致性，关单三道防线的完整论证）前必须补齐。

---

*本教材所有【代码推导】结论以 2026-10-12 工作区源码为准；实验类结论复跑后请自行将标记升级为实测，并在 STUDY_GUIDE 附录 C 中销项。*
