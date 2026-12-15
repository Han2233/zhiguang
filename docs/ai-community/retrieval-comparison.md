# 2,662 篇文章下的检索对照

2026-12-16 · [文章分布与来源](../../tools/corpus/README.md) · [首轮方案](scale-and-rag.md)

| 离线检查 | 最初 5cf489f | 上轮 a2ea1c4 | 本轮 |
| --- | ---: | ---: | ---: |
| 383 道未参与调试的跨文问题，指定文章入选 | 294 | 357 | **367** |
| 343 篇长文，按小标题找首段 | 695/936 | 726/936 | **936/936** |
| 20 篇长文，口语提问找原句 | 15/36 | 34/36 | **34/36** |

**为什么有效**　问《芬園》的「夜生活」，以前标题与介绍夜市的段落会被空行切开。现在将标题与紧跟的内容一起选入，保留原文的行号。另一处改动是把全库和候选内的排名一起考虑。例如，问去哪欣赏 12 到 18 世纪的油画收藏，标准来源《都灵》初筛第 4，上轮重排掉了，本轮排第 2。

**仍有遗漏**　对照最初版，原 300 篇以内从 294 降为 290，范围外从 0 升为 77。上轮到本轮则新命中 10 题，原先已命中的题均保留。口语题还有 2 道没有选到目标句，其中一题用「當面交流」询问，原文用「面對面聊天互動」。本轮没有靠这两题追加专用规则。

<details>
<summary>测量范围与复测命令</summary>

1. **跨文章找来源**　[台达 DRCD](https://github.com/DRCKnowledgeTeam/DRCD) 的开发集按原始条目连接摘段，383 个条目放在最前，混入 2,662 篇文章，共 3,045 个候选。顺序模拟新旧。各条目的第 1 题已在旧实验用过，第 2 题用于诊断（296 → 360 → 372），第 3 题复测。新题与诊断题来自相同条目。全库初筛用本地中文双字词 BM25 近似 ES，取 24 个候选，未运行线上 IK。各版本 Java 排序代码实际执行，最多 3 个主来源和 1 个标题关联来源。新版本对仍有匹配的文章做 RRF，两路名次从 1 起算，各加 1/(10+名次)。正常权限、指纹和弱匹配校验继续保留。只计指定来源是否入选，其他来源也可能能回答。
2. **按标题定位**　程序在超过 8,000 个 UTF-16 单元的文章中选取有明确标题和正文的章节。每篇在前、中、后段各抽至多 1 处。问题带有小标题，检查首段起始的 24 个字符是否被选取。该项针对结构切分，不能推及自由提问。
3. **长文口语问题**　由独立助手先看原文拟题，固定唯一的原文短语和位置。原 12 题来自出行和学习等文章，新增的 24 题来自 8 篇较长的心理学章节。各版本均以「问知光」选中 1 篇文章进入选段，检查原句和原文行号。两项选段测试均限制在 24 个片段、8,000 个 UTF-16 单元。检索结果不代表模型回答的正确率。

在仓库根目录运行。要求 Java 21、已有 Git 历史与本地输入。复测口语题需从私有备份恢复 reader-questions.jsonl 和 extra-questions.jsonl。DRCD 首次运行可下载，后续核对缓存摘要。工作树版本随当前代码变化。

~~~sh
mvn -f backend/pom.xml -q test-compile
python3 tools/corpus/check.py
python3 tools/corpus/section_cases.py
python3 tools/corpus/evidence_probe.py --questions sections.jsonl --output sections-final.json
python3 tools/corpus/evidence_probe.py
python3 tools/corpus/mixed_recall.py --download
python3 tools/corpus/mixed_recall.py --ordinal 3 --output mixed-recall-ordinal3.json
python3 tools/corpus/compare.py
~~~

</details>
