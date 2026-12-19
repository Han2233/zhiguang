# 知光 AI 调用报表

使用 Python 3.10 或以上版本。传入后端日志文件，可同时读取多份轮转日志，也可以通过标准输入传入日志。

```sh
python3 tools/ai-observability/report.py --out /tmp/zhiguang-ai-report backend.stdout.log
```

| 文件 | 内容 |
| --- | --- |
| `requests.csv` | 每个请求的结果、分段耗时、已知费用和用量缺失数 |
| `calls.csv` | 每次模型调用的阶段、推理档位、结果、Token 和费用 |
| `summary.csv` | 按入口汇总请求结果，计算总耗时、首段正文及首条正式回答的 P50 和 P95 |

耗时单位为毫秒，费用单位为人民币元。百分位用最近秩法，跳过缺失耗时。查看 `knownPartialCostCny` 时同时核对 `callsMissingCost`。部分调用缺少估费时，请求的 `costCny` 留空。没有发出模型调用的请求费用为零。重复请求编号按输入中第一条有效记录计数，脚本在标准错误输出共收录、重复及跳过的记录数。

运行测试。

```sh
cd tools/ai-observability
python3 -B -m unittest -v
```

同一目录下的 `index.html` 是离线报表，直接打开即可。点击请求可看分段耗时和每次调用。图表统计全部有效记录，明细只展示日志中最后 100 条，完整数据在 CSV 中。报表只包含经过筛选的字段，请勿上传后端原始日志。

## 如何对照一条请求

1. 在浏览器网络面板找生成请求的响应头 `X-AI-Request-Id`。通过该编号在 `requests.csv` 定位请求，在 `calls.csv` 还原每次尝试。后台公开回复单独按租约计时，`operation` 关联同一个任务的多次领取，`attempt` 表示代次，不能把多次领取当成多个提问者。
2. 在浏览器的性能面板查看以 `zhiguang.ai.` 开头的 User Timing 记录。页面内最多保存最近 100 条。首段计时取第一次非空正文，首条正式答案指已校验的 claim 或 explanation。前端记录界面回调，含逐字呈现的等待，不等于屏幕绘制完成。响应头前失败没有关联编号。浏览器记录不自动上报，服务端报表只统计后端耗时。
3. 看 `outcome` 和 `reason`。HTTP 200 的事件流也可能返回业务错误。模型正常结束也可能未通过答案校验。调用的 `finish` 记录模型停止原因，`length` 表示到达上限。无论是否回答成功，实际发生的调用都参与估费。
4. 报表按模型调用开始时间、请求模型和[DeepSeek 费率](https://api-docs.deepseek.com/zh-cn/quick_start/pricing/)估计生成费用。费率表日期为 2026-12-19。工作日高峰按北京时间 09–12 时和 14–18 时处理，节假日通过 `zhiguang.ai.observation.holidays` 配置逗号分隔的 ISO 日期，默认空。没有配置的工作日节假日可能高估。模型或缓存用量不明时不给出完整估费。未含向量、存储、网络等费用，实际以供应商账单为准。

## 运行说明

- `zhiguang.ai.observation.enabled=false` 并重启可停用观测。无需单独部署服务。记录由 `zhiguang.ai` 的 INFO 日志输出，按 `AI_OBS ` 前缀提取。原始业务日志可能含有独立于本功能的敏感信息。报表按请求编号去重，断电、强制退出或日志缺失时无法据此完整对账。
- Micrometer 注册 `zhiguang.ai.requests`、`stages`、`calls`、`reasons`、`tokens`、`usage.unknown`、`cost.cny`、`cost.unknown` 等同前缀指标。未扩大 Actuator 网络暴露范围。输入量包含缓存命中量，不能相加。服务端检索包含候选召回和初排，读原文统计最终入选文章，核验为多次累计，可和模型时间重叠。
- 流式调用按当前 Spring AI 1.0.3 的每次模型订阅计数。同步调用通过 Spring Boot 的 RestClient 定制器，使用项目已有的 Apache HttpClient 5 系统默认设置，在内部重试之后计数。只在当前线程执行被观测的模型时记录。升级 SDK 或切换传输实现后，重新运行 `AiTraceTest` 核对 HTTP 次数。底层连接重建和服务商内部尝试不单独计费统计。

## 站内实时监控

使用有监控权限的账号登录，进入「我的 → AI 监控中心」（`/profile?tab=monitor`）。仅页面可见时每 3 秒刷新，支持近 15 分钟、1 小时和 24 小时。点开请求查看分段耗时和每次模型调用。异常筛选包含失败与繁忙。

监控权限默认关闭。在后端工作目录中单独创建 `ai-monitor.properties`，将 `zhiguang.ai.monitor.admin-ids` 设为逗号分隔的数字用户 ID 列表，重启后生效。名单仅授予查看监控的权限。请勿提交本地名单或在正式环境授权共享体验账号。关闭 `zhiguang.ai.observation.enabled` 会同时关掉监控访问。

`GET /api/v1/ai-monitor/access` 返回当前账号的权限。`GET /api/v1/ai-monitor?minutes=60` 独立校验访问令牌及名单，不返回用户信息、提问或答案。数据来自当前后端进程的内存，最多统计最近 24 小时的 2,000 次请求，展示最近 50 次明细。重启后从头统计，历史记录仍可用上面的离线报表查看。费用是估算值，缺失用量单独标记。
