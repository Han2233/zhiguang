# 本地 AI 缓存并发复测

启动本地后端和监控，在当前 shell 提供 `ZG_TEST_TOKENS`（不同测试账号的 access token 组成的 JSON 数组）和 `ZG_ADMIN_TOKEN`（有监控权限的 access token）。脚本固定请求 `127.0.0.1:8080`，不会输出账号、令牌、问题、正文或请求编号。

```sh
python3 tools/ai-dispatch/cache_burst.py ARTICLE_ID CONTENT_SHA256 --users 4
python3 tools/ai-dispatch/cache_burst.py LONG_ARTICLE_ID CONTENT_SHA256 --long --users 4
python3 tools/ai-dispatch/cache_burst.py DISCUSSION_ARTICLE_ID CONTENT_SHA256 --mode discussion --users 4
```

分别换入短文、长文的实际 ID 及当前 Markdown 的 SHA-256。每次同样的用户并发跑两批，以监控记录中的请求编号核对模型调用、估费和缓存。讨论模式使用该文评论总结接口，SHA 参数只作统一命令格式。首批可能已有缓存，以事件计数区分实际命中。对比开关时分别启动两个版本或更换确认未用过的测试文章，控制其它站点流量。最多使用 16 个账号，避免监控最近 50 条明细被本批覆盖。连续执行时注意账号与全局限流。

每行 JSON 是一批。监控记录缺失、服务未提供缓存字段和缺失费用均显式统计。已知费用合计只累加完整估费的请求。首条正文指标取实际收到的首个正式回答事件；评论总结与没有正式回答的请求用 `null`。总耗时统计包含繁忙和失败，结合完成数及逐条结果解读。
