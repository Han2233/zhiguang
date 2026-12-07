# 知光测试社区

这是一组供搜索、互动、权限和后续 AI 实验使用的合成数据。10 位虚构作者各发 3 篇公开文章，另有 8 位读者、1 篇私密文章和 1 篇草稿。账号昵称代表模拟社区里的整理者，转载正文保留原作者。工程与校园主题各占一半。

本批包含 82 条有向关注（其中 17 对互关）、125 个赞和 67 个收藏。上线后核验发现两篇文章的展示赞数少了 2 和 1，而逐用户的点赞位图正确。待计数消息消费完毕后，按位图校准了这两个展示值；该现象保留为后续计数回归用例。

## 用哪些场景体验

| 想试什么 | 建议操作 |
| --- | --- |
| 同一主题的不同意见 | 搜「Java」，打开借书台、纸笔练习、入门诊断三篇文章，比较作者给出的前提。 |
| 转载出处 | 搜「HTTP」读 MDN，或搜「桃花源记」读古籍节选，到文末点击原文。18 篇网上节选和 12 篇原创共同组成公开语料。 |
| 日常生活 | 搜「早八早餐」，比较自制卷饼与食堂方案。 |
| 冷启动与冷门长尾 | 用 `xin` 体验新读者。搜「环衬地图」，这篇文章初始没有点赞或收藏。 |
| 社交 | 用 `lin` 体验作者，或用 `bei` 体验读者。数据集有单向关注、互关、仅收藏和既赞又藏。 |

## 这套实例如何保存数据

云 MySQL 保存用户、文章和双向关系表。点赞与收藏经现有接口写入 Redis，备份时逐人核对再存为可读的关系行。样本的正文、封面和头像另外存入云 MySQL 的 `demo_community_asset` 表，行内有 SHA-256。公开媒体镜像放在当前知光前端的 `public/demo-community-v1/`。私密样本与草稿的原文、封面由详情响应携带，公开静态目录只包含公开素材。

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

## 从本地备份取回数据

1. 完整性报告里的 `backup_schema` 是可直接查询的本机 MySQL 数据库。`demo_interactions` 保存点赞、收藏、关注的双方 ID；`demo_media` 和 `demo_community_asset` 可以找回原始正文与图片。
2. 持有 SQL 包时，运行 `python backup.py --restore "/路径/快照.sql.gz"`，工具默认通过本机 MySQL socket 导入一个新库并校验摘要。也可用标准 MySQL 客户端导入独立空库。
3. 运行 `python restore_assets.py --schema 已恢复库名 --public-dir 前端public目录`，可以从该库重新生成公开媒体镜像，无需访问云端。保留备份中的本机前端地址可继续使用原媒体链接。

这是**本次测试数据的备份**。要把它接成一套全新的可写应用，还需应用的基础表、Redis 和搜索服务。在空 Redis 实例中可按 `demo_interactions` 的用户及文章 ID 重放点赞、收藏，关注的两张明细表已随库还原；全文索引可根据还原的已发布公开文章与正文重新构建。平时保存快照只占磁盘，不需要启动第二套知光。
