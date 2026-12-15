# Redis 设计

## 登录

`UserServiceImpl` 保存两分钟验证码。Lua 在验证码匹配时原子删除，避免重放。同一 Lua 操作写入 Token Hash 并设置 30 分钟 TTL。注销删除当前 Token。请求顺序由 `MvcConfig` 设置，`RefreshTokenInterceptor` 在验证后续期，在请求完成和开始 MVC 异步时清空 `UserHolder`。Agent 从控制器获取用户 ID 后显式传入工作线程。

## 缓存

`ShopServiceImpl.queryById` 复用 `CacheClient`。冷键查数据库并写回，空结果保存短期空字符串。已过逻辑时限但物理键还在时，先返回旧值，再由有界后台线程刷新。锁使用带过期时间的随机持有者标识，仅锁持有者能解锁。刷新使用 Redis 比较交换，避免覆盖已被删除或更新过的缓存。物理过期带随机抖动，商铺更新在同一 MySQL 事务写 Outbox，RabbitMQ 消费者在提交后异步删除缓存。冷读并发可能重复回源，数据库读取与 Redis 写入间也存在竞争窗口。

旧的逻辑过期对象与早期普通对象都可读取。物理 TTL 让离线缓存最终回收。上游类别列表缓存、GEO 索引和关注流仍走原路径。

## 秒杀与异步订单

`VoucherOrderServiceImpl.seckillVoucher` 先按业务时区核对活动窗口。Lua 同时扣 Redis 库存、写购买者集合和预扣所有权、生成待投递事件并写入 ZSET。RabbitMQ 负责后续的可靠投递与消费。Redis 失败回补以 MySQL 的 FAILED 裁决为前提，只能由匹配订单 ID 的预扣完成一次。详情见 [RabbitMQ 设计](RABBITMQ_DESIGN.md)。


## 会话

`localmind:conversation:{userId}:{sessionId}` 保存最近四轮用户输入与简短回答，读取或成功追加续期 30 分钟。JSON 带随机版本标识，Lua 对比原快照后才写回，避免同一会话的并发请求覆盖。模型上下文另外计算，每次从有限历史与本轮事实重建。过期会话自然回收，不保存令牌或数据库原始查询内容。
