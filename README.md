# 知光

知识分享社区。Spring Boot 后端位于 backend，React 前端位于 frontend。该快照包含关注关系、粉丝表和缓存计数在消息重投时的恢复修复。

后端使用 Java 21 和 Maven。在 backend 运行 mvn test。部署配置见 src/main/resources/application.yml，以环境变量提供数据库、Redis、Kafka、Elasticsearch、模型与对象存储配置。首次使用时从 db/schema.sql 创建数据库表；JWT 需要自行生成 RSA 密钥，并通过 JWT_PRIVATE_KEY、JWT_PUBLIC_KEY 指定 Spring Resource 路径。完整业务启动需要相应依赖服务。

前端在 frontend 目录运行 npm ci 和 npm run build。原有业务说明与接口文档保存在各模块目录。

社区 AI 的下一阶段设计见[《知光社区助手方案》](docs/ai-community/README.md)，涵盖搜索总结、文章伴读、评论区 @知光 和按原文核对答案。

已有数据库升级此修复时，先执行 backend/db/schema.sql 中新增的 relation_projection_lock 建表语句。消费账号需要该表的 SELECT、INSERT、UPDATE 权限。投递重试会按关系查询校准粉丝缓存和两边计数；部署时请保持数据库与 Redis 可达。
