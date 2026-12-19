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

耗时单位为毫秒，费用单位为人民币元。百分位用最近秩法，跳过缺失耗时。查看 `knownPartialCostCny` 时同时核对 `callsMissingCost`。部分调用缺少价费时，请求的 `costCny` 留空。没有发出模型调用的请求费用为零。重复请求编号按输入中第一条有效记录计数，脚本在标准错误输出共收录、重复及跳过的记录数。

运行测试。

```sh
cd tools/ai-observability
python3 -B -m unittest -v
```
