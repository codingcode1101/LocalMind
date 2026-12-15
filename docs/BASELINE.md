# 黑马点评上游基线

LocalMind 从 [HavEWinTao/Redis-Learning](https://github.com/HavEWinTao/Redis-Learning/tree/b2e5809b1680e6f5e29c711254150d7cd13b59ab) 的 `b2e5809b1680e6f5e29c711254150d7cd13b59ab` 开始。上游仓库包含 MIT 许可证。本页记录的是该提交的源码行为，集成验证见 [评测记录](EVALUATION.md)。

| 范围 | 已有实现 | 缺口和风险 |
| --- | --- | --- |
| 构建 | `hm-dianping/pom.xml` 为单 Maven 应用，Spring Boot 2.3.12.RELEASE、Java 8、MyBatis-Plus 3.4.3、Redisson 3.17.3，单独固定 Redis 客户端依赖 | 与 Spring AI 1.1.x 的 Boot 3.5.x 兼容线有代差，需切换 Jakarta 接口并核对 Mapper、Lettuce、连接配置 |
| 登录 | `UserServiceImpl` 在 Redis 存验证码和 Token Hash，`MvcConfig` 从刷新拦截器获取用户、续期，再验证登录。`UserHolder` 保存请求用户 | 验证码写了 debug 日志；刷新拦截器清理语句被注释；注销未实现；验证码校验后未原子消费；无实际短信服务 |
| 商铺 | `ShopController` 支持按名、按类别和 GEO 查找。`ShopServiceImpl.queryById` 走 `CacheClient.queryWithLogicalExpire`；更新后删除 Redis 键 | 活跃逻辑过期分支冷键返回空，缓存删除后也可出现；空值及互斥分支存在但未接入；固定 TTL 和类别无 TTL，未见雪崩保护 |
| 点评与社交 | `BlogServiceImpl` 支持发帖、点赞和关注流。`tb_blog.shop_id` 可关联商户；`tb_blog_comments.blog_id` 可关联帖子 | 评论 Controller 为空，种子脚本缺评论样本；需用探店内容并将评论正常状态过滤后再交给模型。无消费偏好数据 |
| 优惠券 | `VoucherMapper.xml` 查询上架券，左连接秒杀信息。`VoucherServiceImpl` 创建秒杀券时写 Redis 库存 | 上游列表含未开始、已结束或无库存的秒杀券；需要单独区分 Agent 可用券 |
| 秒杀 | `seckill.lua` 原子校验 Redis 库存和同人同券集合，成功后预扣减并写 Stream。Java 消费者调用 Redisson、事务内查询及扣减数据库库存 | Lua 未校验活动时间、空库存键未保护；消费代理通过请求线程赋值，存在竞态；抢锁失败也会 ACK。无用户和券的联合唯一约束、跨消费者回收、死信 |
| 数据库 | `src/main/resources/db/hmdp.sql` 含商铺、类型、探店、评论、关注、用户、券和订单表。商铺均价为元、评分是十分整数；券面额为分 | 根目录另有带 DROP TABLE 和更多用户资料的 SQL；本项目只用资源目录的脚本初始化专用环境 |
| 前端 | `nginx/html/hmdp` 是 gitlink，提交为 `1fef97fa919e738648652a0965e961139e794b0b` | 上游没有 `.gitmodules`，该目录缺可检出的 URL，当前无法回归原 H5 页面 |

LocalMind 的业务模块继续复用现有 Controller、Service 和 Mapper。默认库地址切换为本地专用实例配置，新增 Agent 入口时继续经过登录拦截器。上游商铺和优惠券控制器含开放的管理写接口，演示应用默认绑定回环地址。上游目录中随源代码提交的编译产物、IDE 配置和空前端 gitlink 未进入源码交付目录。
