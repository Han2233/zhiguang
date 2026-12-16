# 知光测试社区

[12 月 16 日扩容与性能复测](SCALE.md) · 本页下方保留原始小样本及其备份说明。

## 初始样本

公开社区样本有 50 篇文章，来自 10 位虚构作者，每人 5 篇。另有 8 位读者、1 篇私密文章和 1 篇草稿。公开语料含 18 篇保留出处的网上节选、13 篇带开放参考资料的原创讲解和 19 篇独立创作。教程中的场景、数字和记录用于练习。原站另有两篇公开文章，备份只收录这批测试账号与内容。

12 月 12 日在原有 30 篇之上新增 20 篇。两批文章共 82 条有向关注（17 对互关）、215 个赞和 117 个收藏。本次只在新文章上增加 90 个赞和 50 个收藏；旧样本账号、文章 ID、正文、图片和互动关系保留。新文章穿插在旧文之间。

12 月 7 日的两篇旧文曾各少显示 2 个和 1 个赞。12 月 12 日另有一篇新增讲义的收藏显示为 6，真实位图为 3。两次核对均在相关消息消费完成后进行。新版私有目录中的 counter-reconciliation.json 记录了本次展示字段按完整位图校准的依据。

## 本机一键登录

在[登录页](http://127.0.0.1:5173/login)点「一键体验 · 林序」即可使用作者测试账号。对话、资料和文章的改动会保存在这个账号下。

在新的开发环境中，将 `frontend/.env.development.local` 中的 `ZG_DEMO_ACCOUNTS_FILE` 设为仓库外样本名册 `accounts.json` 的绝对路径，使用默认的本机后端和 Vite 代理。仅本机开发服务读取名册，调用现有密码登录接口。移除配置并重启 Vite 即可关闭入口。预览和发布构建不提供这个入口。

## 用哪些场景体验

| 想试什么 | 建议操作 |
| --- | --- |
| 同一主题的不同意见 | 搜「Java」，打开借书台、纸笔练习、入门诊断三篇文章，比较作者给出的前提。 |
| 转载出处 | 搜「HTTP」读 MDN，或搜「桃花源记」读古籍节选，到文末点击原文。 |
| 同一组数字，不同问题 | 搜「中位数」，对照五次排队和两扇窗口的手算示例。 |
| 声音与视觉 | 搜「声音地图」比较校园字幕和林缘步行的观察记录。搜「堤灯」「承天寺」可找到摄影与读书笔记。 |
| 数据导入 | 搜「CSV」找到报名表里书名含逗号的案例。 |
| 日常生活 | 搜「早八早餐」，比较自制卷饼与食堂方案。 |
| 冷启动与冷门长尾 | 用 `xin` 体验新读者。搜「环衬地图」，这篇文章初始没有点赞或收藏。 |
| 社交 | 用 `lin` 体验作者，或用 `bei` 体验读者。数据集有单向关注、互关、仅收藏和既赞又藏。 |

## 这套实例如何保存数据

云 MySQL 保存用户、文章和双向关系表。点赞与收藏经现有接口写入 Redis，备份时逐人核对再存为可读的关系行。样本的正文、封面和头像另外存入云 MySQL 的 `demo_community_asset` 表，行内有 SHA-256。公开媒体镜像放在当前知光前端的 `public/demo-community-v1/`。私密样本与草稿的原文、封面由详情响应携带，公开静态目录只包含公开素材。

新版界面额外使用仓库内的 [50 张配图](../../frontend/src/assets/covers/) 和 [示例头像](../../frontend/src/assets/avatars/)。这些图片由前端按样文路径加载。数据库中仍保存原始媒体，换回旧版前端也可显示。

本机备份库保存本次样本及其媒体，另附可单独恢复的 SQL 压缩包。数据库名、快照校验值和实际计数见备份目录中的 `*.verified.json`。登录名册、密码、运行状态与 SQL 快照保存在仓库外。真实手机号与用户个人资料不属于这组数据。

## 需要重新使用工具时

运行环境使用 Python 3.12、MySQL 8 客户端和下列 Python 包。复用同一个私有工作目录可以接续一次被打断的导入。账号阶段将合成账号写入指定测试库并验证密码登录；文章发布、关注、点赞和收藏调用现有业务接口。文章与账号时间是为实验安排的模拟时间。

```sh
uv venv --python 3.12 /tmp/zg-community-venv
uv pip install --python /tmp/zg-community-venv/bin/python requests pillow pyyaml pymysql bcrypt cryptography redis
```

从仓库根目录执行下面的命令。`ZG_CONFIG` 是正在使用的测试后端配置，`ZG_WORK` 是私有输出目录，`ZG_PUBLIC` 是当前前端的 public 目录。

```sh
ZG_PY=/tmp/zg-community-venv/bin/python
ZG_TOOLS=tools/demo-community
for phase in accounts posts interactions; do
  "$ZG_PY" "$ZG_TOOLS/seed.py" "$phase" --config "$ZG_CONFIG" --work "$ZG_WORK" \
    --base http://127.0.0.1:8080 --public-dir "$ZG_PUBLIC" || break
done
"$ZG_PY" "$ZG_TOOLS/verify.py" --config "$ZG_CONFIG" --work "$ZG_WORK" \
  --base http://127.0.0.1:8080 --frontend http://127.0.0.1:5173
"$ZG_PY" "$ZG_TOOLS/backup.py" --config "$ZG_CONFIG" --work "$ZG_WORK"
```

增量重跑时，从上期私有目录复制 `accounts.json`、`state.json` 和 `interactions.json` 到新的空私有目录，再运行 `posts`、`interactions`、验证和备份。复用状态可跳过已发布文章和已确认互动。使用不同私有目录保留历史快照。备份和还原库以执行日期命名，重名时使用新的序号。

本次新增语料在 `content/expansion.json`。正文中的链接指向原作或文档，表里的数字标明了适用条件。公开媒体包含 50 篇正文、50 张封面和 18 个头像。另有两个非公开样本各自的正文和封面随私有快照保存。

## 从本地备份取回数据

1. 完整性报告里的 `backup_schema` 是可直接查询的本机 MySQL 数据库。`demo_interactions` 保存点赞、收藏、关注的双方 ID；`demo_media` 和 `demo_community_asset` 可以找回原始正文与图片。
2. 持有 SQL 包时，运行 `python backup.py --restore "/路径/快照.sql.gz"`，工具默认通过本机 MySQL socket 导入一个新库并校验摘要。也可用标准 MySQL 客户端导入独立空库。
3. 运行 `python restore_assets.py --schema 已恢复库名 --public-dir 前端public目录`，可以从该库重新生成公开媒体镜像，无需访问云端。保留备份中的本机前端地址可继续使用原媒体链接。

这是**本次测试数据的备份**。要把它接成一套全新的可写应用，还需应用的基础表、Redis 和搜索服务。在空 Redis 实例中可按 `demo_interactions` 的用户及文章 ID 重放点赞、收藏，关注的两张明细表已随库还原；全文索引可根据还原的已发布公开文章与正文重新构建。平时保存快照只占磁盘，不需要启动第二套知光。
