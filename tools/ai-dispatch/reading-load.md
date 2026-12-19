# 多账号文章伴读隔离测试

夹具沿用 12 月 19 日的 ReadingLoad.java，模拟已发布文章查询耗时 15 毫秒，模型分块流式输出，每块约 65–70 毫秒。所有用户使用不同账号和文章，其中每个成功答案都核对引用归属。会测 1、12、60 请求同时入场，以及 60 请求每隔 250 毫秒入场。另测流输出、长连接占用、同账号并发、排队中取消、运行中取消、重试及撤稿。

需要 JDK 21、Maven、Python 3。从仓库根目录运行。原版检出后运行 baseline，调度版检出后运行 candidate。两次使用同一份脚本与夹具。两个检出目录可以通过 `ZHI_BACKEND_DIR` 分别指定，默认检测脚本所在仓库的 `backend`。需要已有依赖缓存时，给 Maven 传入 `-o`。脚本先跑 `RagPipelineTest` 重建 surefire 的 classpath，再使用同样的依赖编译并运行模拟。

```bash
bash tools/ai-dispatch/reading-load.sh baseline > reading-baseline.log
bash tools/ai-dispatch/reading-load.sh candidate > reading-candidate.log
```

新旧版均走真实文章伴读服务。候选版夹具反射注入统一调度实例，连接失败直接报错。此夹具使用模拟 ChatClient，侧重业务入场队列。模拟流速、引用归属与等待时间可用于比较调度行为。真实生成和混用入口均由站点回放另行验证。延迟百分位只用完成的请求计算，须同时查看完成量。
