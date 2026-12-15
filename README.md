# 知光

知识分享社区。Spring Boot 后端位于 backend，React 前端位于 frontend。该快照包含关注关系、粉丝表和缓存计数在消息重投时的恢复修复。

后端使用 Java 21 和 Maven。在 backend 运行 mvn test。部署配置见 src/main/resources/application.yml，以环境变量提供数据库、Redis、Kafka、Elasticsearch、模型与对象存储配置。首次使用时从 db/schema.sql 创建数据库表；JWT 需要自行生成 RSA 密钥，并通过 JWT_PRIVATE_KEY、JWT_PUBLIC_KEY 指定 Spring Resource 路径。完整业务启动需要相应依赖服务。

前端在 frontend 目录运行 npm ci 和 npm run build。原有业务说明与接口文档保存在各模块目录。

公开文章详情页支持「读这篇」和单篇提问。登录后在搜索页使用「问知光」，可直接问公开文章或勾选最多 5 篇比较，点击引文回原段，再回到原问题追问。后端使用 `DEEPSEEK_API_KEY`，单篇与跨文问答默认使用 `deepseek-flash`。可设置 `ZHIGUANG_QA_MODEL` 切换模型，或用 `ZHIGUANG_QA_ENABLED=false` 关闭问答生成并保留跨文原文卡。设置 `ZHIGUANG_ASSISTANT_ENABLED=false` 可单独关闭跨文问答。密钥只配置在后端。详见[伴读实现和后续计划](docs/ai-community/README.md)。

登录后在「学习」点「按我的情况安排」，可按每天 30 分钟安排一到两天的学习路线。支持 Java、CSS 和早八早餐，附原文、自测和 AI 提示。勾选进度按账号保存在当前浏览器。[学习路线与样本依赖](docs/ai-community/implementation-plan.md#个性化学习路线)

公开知文支持真人评论、回复和 @知光。选中正文点「问知光」，或在真人评论下点「私下问」，可在文章伴读里单独提问。点「大家怎么说」可查看带原评论出处的讨论总结。已有数据库请按[真人评论](docs/ai-community/implementation-plan.md#已实现的真人评论)和[公开问答](docs/ai-community/implementation-plan.md#已实现的公开问答)的顺序升级。

已有数据库升级此修复时，先执行 backend/db/schema.sql 中新增的 relation_projection_lock 建表语句。消费账号需要该表的 SELECT、INSERT、UPDATE 权限。投递重试会按关系查询校准粉丝缓存和两边计数；部署时请保持数据库与 Redis 可达。

公共首页和作者列表通过 MySQL 版本号识别过期内容。已有数据库升级时执行 [Feed 缓存版本表迁移](backend/db/migrations/20261119_feed_versions.sql)。列表内容或作者资料与版本号在同一事务更新。直接用 SQL 调整展示数据时，也应在该事务内递增 `public` 和对应的 `mine:<作者 ID>` 版本。直接改文章时同事务还需递增 `source:<文章 ID>`。缺少版本表时，列表和详情直接从数据库读取，无法识别内容完全一致的一次撤回再发布。
