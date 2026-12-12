# 首页缓存与 Redis 读取基准

在仓库根目录运行。需要 JDK 21、Maven、Docker、Python 3.9+。先获取官方 Redis 镜像：

```sh
docker pull redis:7.4-alpine
bash tools/feed-benchmark/run.sh
```

脚本把正式后端 Java 源码复制到临时目录，只启动一个限 1 CPU、96 MiB 内存的 Redis 容器，随机端口仅绑定本机。测试结束会移除容器，并打印原始数据与汇总文件的位置。Maven 依赖已缓存时可用 `MAVEN_OFFLINE=1` 离线运行。重复执行后，可用 `python3 tools/feed-benchmark/summarize.py RUN1/result.json RUN2/result.json` 汇总。

## 测了什么

| 实验 | 设置与指标 |
| --- | --- |
| 同页冷读 | 单 JVM 内 100 个调用通过屏障同时读一页。每轮重建 Caffeine 并更换 Redis 版本前缀。内容 Mapper 测试替身固定等待 10 ms、提供 21 条数据。绕缓存与启用缓存各预热 2 轮，再交替测试 8 对，记录内容查询和版本查询调用次数。 |
| 整页赞藏 | 同一批 20 篇文章、8 个轮换账号，计数快照均存在。先用 Lettuce 监听器统计实际客户端命令，再移除监听器，预热 10 对，交替执行逐条与批量读取 30 对。每次校验 20 组计数和用户标记。 |
| 正确性 | 分别强制命中本地缓存、Redis 完整页和 Redis 成员及文章片段，检查缺片时回源。再用两个账号和一名游客验证同页展示状态。 |

## 保留结果

两次独立 JVM 和容器共测 16 对百并发冷页，每轮的内容 Mapper 调用从 **100 次降到 1 次**。启用缓存时，每轮另有 100 次版本 Mapper 读取。这里统计 Java 调用，数据库由测试替身代替。

20 篇赞藏的 Redis 客户端命令从 **60 条降到 2 条**。逐条路径发送 20 次 GET、40 次 GETBIT；批量路径发送一次 MGET、一次 EVAL。Lua 在服务端仍检查 40 个位。两次共 60 对，本机该读取步骤的中位耗时为 **30.893 → 1.398 ms**，两次独立中位分别为 23.029 → 1.148 ms、71.786 → 2.609 ms。线上整页 HTTP 延迟需要另测。全部逐轮耗时保存在 [sample-results.json](sample-results.json)。
