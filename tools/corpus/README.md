# 知光 · 本地文章测试库

**先打开本机 `.local/corpus/preview.html`，选「问答」或「生活分享」。** 输入「跑步」「五一厦门行」或「早餐」试试。网页自带数据，可断网使用。关闭之后无需常驻服务。正文、索引和下载缓存都在 Git 忽略的目录里，线上社区原来的 50 篇保留。

## 2026-12-16 生活与兴趣扩展

**12,928 篇 · 85 个分类标签 · 71,058 段**。范围选「生活分享、问答和实用指南」可看 2,426 篇，包括 397 篇个人分享、310 条问答、1,345 篇生活指南和 374 篇菜谱。选「本次新增」可看 10,266 篇，列表每次加载 80 条。搜「洗衣机」「卧室」「面试」即可试用。

本次按[小红书的产品介绍](https://apps.apple.com/cn/app/id741292507)和[行业分类](https://e.xiaohongshu.com/numerous)选题，加入美妆穿搭、宠物、家居、亲子、校园职场、数码、汽车、音乐、园艺、运动等。下表按去重后实际入库数统计。未抓取小红书、知乎帖子。类别按主题词或来源标签自动划分，简繁体并存，可能错分。百科占全库约 63%，适合测试同名干扰，不能代表真实社区比例。问答以存档为主，个人分享仍集中在少数博客。

| 本次增收来源 | 篇数 | 内容及使用范围 |
| --- | ---: | --- |
| [Taxodium](https://taxodium.ink/)、[羽城](https://flyburg.cc/)、[三峡星河](https://kangaroogao.com/) | 84 | 随笔、旅行、音乐、读书与数码体验，CC BY-NC-SA 4.0 |
| [中文维基知识问答存档](https://zh.wikipedia.org/wiki/Wikipedia:知识问答/存档) | 13 | 原始讨论，保留提问及回答署名，CC BY-SA 4.0 |
| [WikiLingua 中文 wikiHow](https://huggingface.co/datasets/esdurmus/wiki_lingua/blob/15cec6a5a843f89e770430cc83e82870969873b5/README.md) | 1,330 | 按方法还原步骤，通常不含导语和媒体，CC BY-NC-SA 3.0 |
| [全球之聲](https://zht.globalvoices.org/) | 826 | 文化故事，移除外部引文和媒体，部分只有作者 ID，原文链接可查完整署名，CC BY 3.0 |
| [中文维基百科 20231101.zh](https://huggingface.co/datasets/wikimedia/wikipedia/tree/main/20231101.zh) | 8,013 | 兴趣相关条目，按标题与导语过滤，保留历史链接，CC BY-SA 4.0 |

本地实验保留许可和原文链接，旧 2,662 篇逐条比对未变，核心 500 篇指纹不变。全量共 29,888,458 个 UTF-16 单元，四档分别为 5,592、6,769、526、41 篇。文章文件 SHA-256 为 `93781490a18e173bdbc0bba015ca1d10553a122e35041c14640c6b00296fab92`。

### 扩库复测

复用[检索对照](../../docs/ai-community/retrieval-comparison.md)的 383 道 DRCD 第三题，使用相同 Java 排序器与本地 BM25 初筛。加入 12,928 篇干扰文章后，共有 13,311 个候选来源。原版只看最近 300 篇，命中 294 道。当前全库版从扩库前的 367 道变为 **365 道**，361 道保持命中，6 道转为漏检，4 道新命中。排除 19 道与当前语料有规范化同名标题的题，两轮分别为 349/364 和 347/364。只统计指定来源入选，未测线上 ES、生成准确率或用户满意度。历史对比页仍对应 2,662 篇。

在已编译的原 Git 仓库中用 JDK 21 执行 `python3 tools/corpus/mixed_recall.py --ordinal 3 --output mixed-recall-social-ordinal3.json`。保留旧结果，便于逐题对照。

### 复建与容量

完整快照以本地 ZIP 为准，含正文、核心集、输入、元数据、题集、脚本及恢复说明。预览和索引可离线重建。容量按本地文章库目录和三份文章库备份的实际磁盘占用合计，约 0.99 GB。默认 `run.py` 会暂存一份新导出，重建时另需可用空间。仅估算索引可运行 `python3 tools/corpus/passages.py --measure`，使用内存中的临时数据库。

在已有上一版输入的独立环境中，按需运行以下联网步骤。Python 依赖另装 `lxml`、`pyarrow`。百科六个分片逐个在内存中读取并校验，完整一轮网络下载约 1.72 GB，不保存分片。站点内容会更新，复现实验优先使用备份中的 `input/`。

~~~sh
python3 tools/corpus/collect_social_blogs.py
python3 tools/corpus/collect_social_diary.py
python3 tools/corpus/collect_social_qa.py --collect
python3 tools/corpus/collect_social_guides.py
python3 tools/corpus/collect_social_voices.py
python3 tools/corpus/collect_social_topics.py 0 1 2 3 4 5
python3 tools/corpus/run.py
~~~

## 2026-12-16 上一版


**2,662 篇，39 类，39,679 段。** [三版检索对照与复测步骤](../../docs/ai-community/retrieval-comparison.md)。本机比较页在 `.local/corpus/comparison.html`，和 `preview.html` 放在同一目录，可以定位示例原句。

原有 1,274 篇全部保留，新增 1,388 篇。原始核心 500 篇的 SHA-256 保持 `79402667a4097d53c074b1fa0f4b1a16638778be9be5690f334e47eb7612f2c0`。新增资料与原库近重复时优先保留旧样本，追加样本不参与核心重选。

| 增收来源 | 新增 | 扩展后 |
| --- | ---: | ---: |
| [pseudoyu 随笔和周报](https://www.pseudoyu.com/zh/)，CC BY-NC-SA 4.0 | 93 | 313 篇生活分享 |
| 中文维基知识问答与 Stack Exchange 中文语言社区 | 115 | 297 条讨论 |
| 中文维基导游的其他完整页面 | 679 | 1,071 篇旅行指南 |
| 中文维基教科书和维基百科其他章节或页面 | 501 | 434 篇教材、122 篇百科 |

加上原有 374 篇菜谱、15 篇生活指南和 36 篇技术文档，共 12,546,327 个 UTF-16 单元。四档分别为 672、1,616、334、40。维基扩展部分使用之前下载的公开转储及缓存，博客和问答另补采。个人分享仍集中在四位作者，问答中含 178 条中英混合的语言社区讨论，不能代表完整社区分布。数据指纹为 `5cca0c83a1b10218de9aa161916ed8ac92536e72f142f49a938ec1ac58ec89ed`。

从已有 `input` 离线复建使用 `python3 tools/corpus/run.py`，扩展输入按 `extra_*.jsonl` 自动加入。联网从各来源下载时使用下方环境命令并加 `--collect --expand --mdn`。输入按版本缓存，仅保留可核验的正文，问答存档筛选了部分有实质讨论的话题。题库与第三方全文不提交。

## 2026-12-15 初始快照

| 类型 | 核心 500 | 全量 |
| --- | ---: | ---: |
| 生活分享 | 128 | 220 |
| 一问多答或单答讨论 | 114 | 182 |
| 菜谱 | 90 | 374 |
| 旅行指南 | 88 | 392 |
| 文化、自然等百科条目 | 25 | 39 |
| 开放教材独立章节 | 16 | 16 |
| 生活指南独立章节 | 10 | 15 |
| 技术文档 | 29 | 36 |
| 合计 | 500 | 1,274 |

全库 33 类，约 791 万 UTF-16 单元，最长 178,542。以清洗后的正文计，分界为 1,000、8,000、32,000，边界值归较短一组。核心四档为 160、220、90、30，全库为 424、550、268、32。核心集是全库子集。每篇或每个讨论串只算一条，156 个讨论串至少保留两条回复。102 条为中文维基社区问答，80 条来自中文语言学习社区，部分中英混合。核心优先中文讨论，保留 95 条前者和 19 条后者。

**适用范围。** 这批材料可测长文定位、同主题多篇、口语和意见分歧。三位博客作者和以旅行、烹饪为主的扩展集有明显偏好。没有直接采集小红书或知乎。各来源的观点、时间表和生活建议未逐项核实。文章、章节和问答串也没有人工标注标准答案。后续按[评测计划](../../docs/ai-community/scale-and-rag.md)单独留出主题、作者和系列，防止相似材料跨组。

## 如何复用

从仓库根目录运行。默认使用已有输入，完全离线。Python 3.9+，SQLite 需启用 FTS5。

```sh
python3 tools/corpus/check.py
python3 tools/corpus/passages.py --find '半透明或浅灰色' --limit 1
python3 tools/corpus/run.py
python3 -m unittest discover -s tools/corpus -v
```

| `.local/corpus/` 下的文件 | 用法 |
| --- | --- |
| `preview.html` | 本地全文搜索，按类型、分类、长度过滤。点击标题查看正文、来源与署名。 |
| `articles.jsonl`、`core500.jsonl` | 每行一条，带正文、来源 ID、原文链接、版本、署名、许可、分类、长度和清洗后 SHA-256。 |
| `corpus.sqlite3` | `article` 表保存原文，`passage` 表保存标题路径中的最近标题及片段，`evidence` 是实验用全文索引。 |
| `cohorts.json` | 同一查询的前 100 篇，分别截取前 5、20、50、100 篇。带文章指纹和首选证据的位置。 |
| `stats.json` | 统计、过滤计数及本次导出的文件指纹。 |
| `raw/`、`input/` | 下载缓存和来源适配器输出。只供本地使用，恢复快照无需原始网页缓存。 |

### 在新环境自动采集

```sh
python3 -m venv .local/corpus/venv
.local/corpus/venv/bin/python -m pip install -r tools/corpus/requirements.txt
.local/corpus/venv/bin/python tools/corpus/run.py --collect
```

首次联网会下载公开仓库、维基转储和问答数据，后续优先读取同版本缓存。可加 `--mdn` 取[历史试验的 36 篇](../../docs/ai-community/scale-pilot/mdn-pilot.csv)，需要 GitHub 公开 API 额度。缓存中已有的 MDN 输入会继续参与。可加 `--cached-wiki` 限定维基百科接口及讨论存档只读缓存。新环境源站的版本、限流和许可变化会影响篇数，遇到限流不要循环重试。缺少足够长文、问答或百篇搜索结果时，整套构建会在替换已验证的输出前终止。保留 `input` 可以固定输入重跑。

### 采集规则

- [个人游记、校园及书影音](https://github.com/guanqr/blog)、[胡拉图](https://github.com/hulatu/hulatu_blog)和[纸鹿](https://github.com/L33Z22L11/blog-v3)采用 CC BY-NC-SA 4.0。固定仓库版本，选生活类原创栏目，排除明确的例外声明和非公开草稿。
- [中文维基知识问答](https://zh.wikipedia.org/wiki/Wikipedia:知识问答)保留带签名的提问和讨论，剔除站务、明显依赖图片及不完整的问题。[Stack Exchange](https://chinese.stackexchange.com/help/licensing)保留有实质中文内容的问答，按每条帖子的许可和作者记录。未保证收齐每个楼层。
- [中文维基导游](https://zh.wikivoyage.org/wiki/Wikivoyage:Copyleft)、[维基教科书](https://zh.wikibooks.org/wiki/超普通心理学/學習)及[维基百科](https://foundation.wikimedia.org/wiki/Policy:Terms_of_Use/zh)按版本提取文字，去除脚注、图像、表格及页面模板。保留可解析的章节和修订出处。个别公式及依赖图文的语义可能缺失。
- [HowToCook](https://github.com/Anduin2017/HowToCook/blob/master/LICENSE)保留食材和步骤。[生活指南](https://github.com/eternity4719/HowToLiveBetter)只选书稿章节。[MDN](https://developer.mozilla.org/zh-CN/docs/MDN/Writing_guidelines/Attrib_copyright_license)核对 Git 和正文指纹后清理页面宏，代码示例另有许可。
- 统一清洗会过滤无法解析的模板并遮盖部分联系方式，无法保证完全匿名。按 ID、来源 URL、规范化正文和 13 字符滑窗指纹去重。本次剔除 6 条模板残留、1 条损坏文本、2 条疑似近重复。所有材料均按不可信文本处理，仅限本地非商业测试。对外展示、模型调用或再分发前须逐源复核适用范围及各组件署名。

### 分段和验证

每段最多 800 个 UTF-16 单元，同节长段最多重叠 100，记录左闭右开的原文位置。`check.py` 用原文逐段反查，检查从开头到最后一个字符的覆盖，校验预览、核心集、去重、版本和检索快照。该版共 22,581 段。

离线检索按中文单字和英文词分词，匹配连续词序列并按 SQLite FTS5 的 BM25 排名，每篇留一个最高分片段。限定旅行类搜「机场」「巴士」分别命中 169、181 篇，菜谱搜「食用油」「生抽」命中 143、145 篇，个人分享搜「生活」命中 124 篇。命中只表示词序列出现。网页按正文和标题子串过滤，结果数可能不同。这里没有调用模型或接管线上 Elasticsearch。

初始全量 `articles.jsonl` SHA-256 为 `500a7ba0825a983634d89dd776c51b0a7e8fb2bbf1d9b4bae6787ef5f688276e`。
