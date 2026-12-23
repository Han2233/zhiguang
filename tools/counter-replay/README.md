# Kafka 文章赞藏恢复

**面试时可以这样讲**　以前回放直接往原计数上加，写完 Redis 还没确认 Kafka 就崩溃，重启后 43 赞变成了 44 赞。我把灾备改成离线重建。按用户还原点赞和收藏状态，再从位图统计总数。失败的副本作废，换空目标从头重跑。3,958 条事件的演练中，64 个计数、4,096 个用户状态全部正确。

**适用范围**　已知业务历史完整、顺序可信、单分区的小型社区。只恢复文章的赞藏位图及汇总。对当前项目规模，全量重跑可以省掉一套断点和在线切换协议。恢复时间随历史事件数增长。保留日常聚合和读时修复流程，移除原 `counter.rebuild.enabled` 常驻回放开关。

## 复测结果

2026-12-23 · [旧版原始结果](sample-results.json) · [新版原始结果](recovery-results.json) · [复测代码](CounterReplayIT.java)

本机运行 Kafka 3.9.1 单节点单分区，两套隔离的 Redis 7.4 分别模拟原库和恢复库。64 个模拟用户、32 篇文章、两种互动，预期值从用户的最终选择独立计算。先验证常规聚合写出的 64 个字段，再制造故障。核对时直接读取二进制快照和个人状态，避开查询时自动修复。新版衡量的是恢复副本，没有执行线上切换。

| 场景 | 旧版 | 新版 |
|---|---|---|
| 初次恢复 | 64/64 | 64/64 |
| 同一消费组有历史进度，计数再次丢失 | 0/64 | 64/64，原组位点未改变 |
| 仅丢失 8 篇 | 其余 24 篇翻倍 | 副本 64/64，原库保留的 48 项未变 |
| 写入后强制结束子进程 | 43 赞变成 44 | 中断副本不可复用，重新构建后 43 赞，64/64 |
| 同一点赞连续发两次 | 2 赞 | 1 赞 |
| 让 Redis 拒绝写入 | 跳过一条赞 | 停在失败处，换空库重跑 64/64 |
| 在线聚合与回放处理相同的新赞 | 同一库记了两次 | 原库和副本各 1 赞 |
| 用户互动状态 | 2,186 个有效标记全部丢失 | 2,186 个有效标记恢复，含未选状态逐项核对 4,096/4,096，抽测取消成功 |
| 删除最早 988 条历史 | 只恢复 48/64 | 拒绝回放，需另找备份 |
| 回放中追加记录或遇到坏 JSON | 未测 | 拒绝就绪 |

复测使用本地 Docker、Java 21、Maven、Python 3，需已下载 `apache/kafka:3.9.1` 与 `redis:7.4-alpine` 镜像。仓库根目录执行 `bash tools/counter-replay/run.sh`。默认离线使用 Maven 缓存，首次下载依赖可加 `MAVEN_OFFLINE=0`。容器用随机本机端口，启动时校验归属，退出后删除。脚本打印 JSON 临时路径，检查不通过会返回非零退出码。

## 实现与边界

- **为什么不用旧消费组的进度？** 旧进度说明消息读到哪里，无法说明 Redis 里还剩什么。参考 [KafkaConsumer 的手动分区与位置控制](https://kafka.apache.org/39/javadoc/org/apache/kafka/clients/consumer/KafkaConsumer.html)，工具显式分配分区，从 0 读取到启动时记录的末尾，不提交组位点。拒绝空历史、多分区、起点非零、偏移跳跃及检测到的边界变化。
- **为什么重复点赞不会加两次？** [SETBIT](https://redis.io/docs/latest/commands/setbit/) 把同一用户的状态设为 1 或 0，连续写两次 1 仍然是 1。[BITCOUNT](https://redis.io/docs/latest/commands/bitcount/) 汇总每个分片。再核对状态变化总数和目标键数，[Lua](https://redis.io/docs/latest/develop/programmability/eval-intro/) 原子检查空库、写入构建标记，并在最终校验时标为就绪。
- **能承诺端到端恰好一次吗？** 不能。位图更新和异步发 Kafka 之间可能漏发，Kafka 位点连续也检测不到。现有消息没有业务版本，点赞、取消后迟到的旧点赞与合法的再次点赞无法区分。将来需要时再引入可靠事件投递、操作版本和历史快照。常规聚合链路的重试语义没有改变。

## 离线生成副本

先为演练准备专用、无其他写入且关闭内存淘汰的空 Redis，端口仅绑定本机。工具使用该端口的 DB 0。准备只读 Kafka 客户端配置文件，含 `bootstrap.servers` 及所需的连接配置。以下示例端口 16379 仅指专用恢复实例。命令不会启动 Web 服务。

```sh
mvn -f backend/pom.xml -DskipTests package
java -Dloader.main=com.tongji.counter.event.CounterRebuildConsumer \
  -cp backend/target/zhiguang-1.0-SNAPSHOT.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  /path/to/client.properties 16379
```

检查退出码与 `rebuild:counter:status`。仅接受成功退出且状态为 `READY end=… posts=… active=…` 的副本。无标记、`BUILDING` 或失败一律放弃，换新空库重新执行。工具不清空数据库，也不自动切流。

如需接管业务，先停止所有相关实例的读写、自动修复及聚合，确认无在途操作后重建。独立检查历史覆盖、末尾位点、个人状态和总数。备份原数据，仅替换已验证文章的赞藏位图和计数字段，保留其他业务字段及键，避免残留聚合桶重复刷写。确认常规组从同一末尾继续再恢复服务。上述接管步骤需另行演练，整库替换会影响账号等无关数据。
