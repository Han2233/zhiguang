"""Reconstruct WikiLingua Chinese how-to method text from a pinned Parquet export."""
from collections import Counter, defaultdict
from hashlib import sha256
import json
import re
from urllib.parse import unquote, urlsplit
from urllib.request import Request, urlopen

from build import HOME, clean, reject, units

CARD = "https://huggingface.co/datasets/esdurmus/wiki_lingua/blob/15cec6a5a843f89e770430cc83e82870969873b5/README.md"
PARQUET = "https://huggingface.co/datasets/esdurmus/wiki_lingua/resolve/refs%2Fconvert%2Fparquet/chinese/train/0000.parquet"
HASH = "1dc2e185c67537ae823ac8ccb19844ed56292c0d6f4abb8736001ab95332191b"
LICENSE = "CC BY-NC-SA 3.0"
LICENSE_URL = "https://creativecommons.org/licenses/by-nc-sa/3.0/"
TOPICS = {
    "美妆穿搭": (
        r"服装|首饰|领带|衬衫|礼服|裙子|长裙|外套|穿戴|搭配鞋|系领结|护发|卷发|直发|刘海|头发|发夹|指甲油|护肤|涂唇|粉底|眼妆|睫毛|眉毛|眉妆|眼影|眼线|腮红|口红|"
        r"卸妆|妆容|化妆|穿搭|穿衣|搭配衣服|围巾|发型|美甲|编辫子|帽子|鞋带|牛仔裤|西装|毛衣"
    ),
    "家居收纳": (
        r"牙刷|除味|玻璃|打扫|扫地|拖地|晾衣|洗涤|烘干|扫除|洗碗|擦窗|打理|保养|铺床|被套|床单|枕套|冰箱|餐具|污渍|标签|卧室|书桌|抽屉|厨房|盥洗|卫生间|浴室|"
        r"搬运|收纳|整理|清洁|洗衣|折叠|去污渍|打包|衣柜|窗帘|地毯|布置|墙纸|家具|书架|桌面|搬家|室内设计|房间"
    ),
    "宠物日常": (
        r"(猫咪|狗狗|小狗|猫|狗|宠物|仓鼠|兔子).{0,6}(梳毛|名字|玩具|散步|猫砂|睡觉|训练|坐下|牵引|爪子|照片|习惯)|猫砂|狗绳|猫抓板|宠物玩具|宠物狗|宠物猫|"
        r"养猫|养狗|狗窝|鸟笼|猫咪|小猫|小狗|宠物用品|宠物狗|观鸟|和猫玩耍|和狗玩耍"
    ),
    "园艺手作": (
        r"花束|花草|园艺|纸艺|手绘|彩绘|拼贴|颜料|毛线|针织|丝带|钩针|缝补|布料|风筝|模型|贺卡|制作纸|制作蜡笔|制作笔筒|素描本|种植|园艺|浇水|盆栽|花盆|扦插|播种|"
        r"编织|折纸|缝纫|刺绣|剪纸|丝带|手工|贺卡|相册"
    ),
    "亲子互动": (
        r"(宝宝|小孩|孩子|幼儿|儿童).{0,6}(画画|唱歌|故事|游戏|玩具|拼图|考试准备|学习方法|学校|课堂|学生|学英语|练习英语|普通话|学汉语|背单词|读书|阅读|兴趣|"
        r"做手工)|亲子游戏|亲子阅读|教孩子|家庭活动|儿童派对|儿童生日|家庭游戏|陪孩子|宝宝游戏|纸娃娃|玩偶|儿童手工|玩具"
    ),
    "运动户外": r"骑行|骑单车|踢球|足球|跳绳|网球拍|运动鞋|球鞋|登山|划船|健走|健身|锻炼|运动服|跑步|慢跑|步行|徒步|拉伸|热身|散步|羽毛球|乒乓球|排球|篮球|网球|体育|自行车|露营|瑜伽",
    "摄影数码": r"拍照|摄影|自拍|照片|相机|构图|调色|拍摄|取景|镜头|相册|修图",
    "读书与学习": r"读书|阅读|学习|课堂|图书馆|读书笔记|演讲|复习|书签|练字|外语|学习计划|写作|写文章|写信|作业|第一天上学|上课|记笔记|知识|记忆|记单词|文字|答辩",
    "职场与时间管理": (
        r"职场|简历|面试|实习|求职|工作时间|办公室|工作邮件|电子邮件|发邮件|退休|辞职|工作习惯|工作日|升职|翻译|任务清单|工作场所|职业|经理|同事|会议|演示文稿|"
        r"组织会议|计划|工作效率|管理时间|提高效率|完成任务|集中注意|保持专注|做好准备|远程办公|安排工作"
    ),
    "沟通社交": (
        r"沟通|上台|寒暄|打招呼|感谢|问候|赞美|倾听|道歉|交朋友|认识新朋友|聊天|相处|见面|拜访|结识|交往|讨论|面谈|约会|交谈|礼貌|约朋友|交流|谈话|友谊|自我介绍|"
        r"观众|社交|口才|表达|措辞|回复|团队合作|讲故事|说再见|回答问题"
    ),
    "咖啡与烘焙": (
        r"咖啡|拿铁|卡布奇诺|茶饮|柠檬水|冰茶|奶茶|奶昔|抹茶|卡布奇诺|果汁|气泡水|饮料|布丁|奶油|烘焙|烘烤|烤饼|烤制|烤面包|甜点|蛋糕|糖霜|曲奇|面团|马卡龙|面包|"
        r"蛋挞|甜甜圈|冰淇淋|烤箱|巧克力|蛋白霜|煎饼|饼干|冰沙|华夫|布朗尼"
    ),
    "日常做饭": (
        r"^(煮|清蒸|蒸[鱼肉蛋虾米]|煎[鸡蛋牛鱼虾]|煲|炒|拌|炖|烤[鸡鸭鱼牛肉土玉蔬红三]|烹饪|烹调|烹制)|做菜|菜谱|食谱|餐点|早餐|便当|凉拌|三明治|薯条|汉堡|"
        r"沙拉|沙律|意面|意大利面|意粉|面条|披萨|比萨|果酱|煮饭|寿司|拉面|爆米花|甜品|燕麦|土豆泥|芝士|奶酪|煮汤|素食|米饭|炒饭|饭团|调味料"
    ),
    "园艺花草": r"种[植菜花草葱蒜瓜豆树]|栽种|栽培|种出|盆景|修剪.{0,6}(树|花|草)|收获|插枝|养花|观叶|绿植|花园|多肉植物|绣球花|玫瑰|植物盆|花瓶|装饰花|插花",
    "手作与工艺": (
        r"^画|简笔画|水彩|油画|漫画|画图|画出|画人|剪贴|折叠纸|橡皮泥|纸板|陶土|橡皮章|装饰|彩虹|自制.{0,6}(贺卡|书签|贴纸|礼物|彩纸|钥匙扣)|串珠|做手链|"
        r"制作.{0,6}(手链|风铃|木盒|玩偶|卡片|花朵|蜡烛|娃娃|彩带|手镯|饰品|书签|吊坠|蝴蝶结|纸盒|蝴蝶)|包装礼物"
    ),
    "生活习惯": (
        r"自律|自信|准时|时间表|安排时间|早起|拖延|有条理|整理生活|整理思绪|提高效率|有效率|提高自|自我介绍|耐心|定目标|设定目标|制定目标|激励自己|生活方式|养成好习惯|"
        r"感恩|乐观|倾听|遇到困难|解决分歧|赞美|鼓励朋友|节约用水|减少浪费|节省时间|打发时间|环保|无聊|下雨天|度过周末|过生日|生日礼物|新年礼物|感谢信|亲密朋友|好朋友|"
        r"结交朋友|认识别人|志愿者|和朋友|和睦相处|认识自己|了解自己|正能量|礼节|幸福感"
    ),
    "出行攻略": r"长途旅行|行李|坐飞机|火车票|机场|旅馆|酒店|安排旅行|度假|租车|坐火车|地铁|公共交通|野餐|搭帐篷|方向感|收拾行装|地图|寄明信片|打包衣服|行李箱",
    "情绪与人际": (
        r"内向|外向|认清自我|认识自我|热爱生活|消极情绪|负面情绪|积极心态|保持积极|你的另一半|真正的朋友|友善|友好|大方|控制情绪|管理情绪|感到快乐|保持快乐|交新朋友|"
        r"结识新朋友|原谅|宽容|变得受欢迎|浪漫|说不|拒绝别人|感谢别人|人际关系|朋友相处|友情|谈恋爱|谈心|如何与|给朋友|处理冲突|鼓起勇气|感激|害羞|勇敢|尊重|幽默|风趣|"
        r"自然地微笑|做自己|同理心|乐于助人|自尊心|积极向上|待人|好人缘|自我提升|积极面对|关心他人|鼓励别人|好印象|创造力|有趣的人|适应新|停止抱怨|放松自己|改变自己|"
        r"克服紧张|更加自信|提高情商|克服恐惧|克服害羞|友谊|发自内心"
    ),
    "语言与文化": (
        r"英语|英文|日语|日文|德语|俄语|法语|意大利语|西班牙语|希腊语|泰语|韩语|阿拉伯语|单词|语法|名词|动词|字母|发音|普通话|葡萄牙语|粤语|汉字|句子|打字|拼写|"
        r"笔迹|语调|说话|绕口令|口音|口语|语速|辩论|散文|书评|写诗|诗歌|小说|写.{0,4}(故事|文章|台词|信件|书籍|稿子|论文|日记|开头|摘要|总结|报告|新闻稿|"
        r"剧本)"
    ),
    "数码工具": (
        r"演示文稿|幻灯片|壁纸|屏保|电子表格|流程图|时间轴|蓝牙音箱|电子书|配对蓝牙|平板电脑|PDF|Excel|PowerPoint|Word文档|PPT|谷歌文档|谷歌表格|"
        r"添加打印机|打印照片|打印文档|音量|播放列表|视频剪辑|剪辑视频|压缩图片|图片大小|录制视频|编辑视频|图像大小|压缩文件|解压缩|文件夹排序|日历|添加字幕|剪裁|表情符号|"
        r"添加字体|书签栏|制作海报|耳机|闹钟"
    ),
    "校园与职场": (
        r"演示|求学|大学|高中|成绩|选修|开学|校服|宿舍|记事本|学期|奖学金|文凭|学位|入学|校园|放学|提高.{0,4}(能力|水平|成绩)|领导力|创业|领袖|领导团队|员工|"
        r"团队|应聘|应对批评|赞助商|客户服务|顾客|服务员|开店|开网店|开餐厅|演说|工作表现|准备考试|备考|笔记本|求职信|保持冷静|职业生涯|数学|分数|解方程|因式分解|"
        r"排列组合|平方根|算术|算盘|几何|正方形|三角形|百分比|计算面积|长方形"
    ),
    "穿搭配饰": (
        r"马丁靴|衣服|鞋子|鞋臭|鞋垫|鞋码|靴子|裤子|针织衫|运动衫|T恤|上衣|棉衣|晚礼服|合身|穿出|短裙|服饰|穿着|运动装|短发|长发|双马尾|马尾辫|辫子|眼型|夹克|"
        r"头巾|发带|皮包|帆布鞋|皮鞋|包包|洗鞋|熨烫|披肩|挽发|项链|耳环|戒指|手表|手链|眼镜"
    ),
    "家居日常": (
        r"墨渍|油渍|水渍|水垢|除尘|清除.{0,8}(异味|污垢|灰尘|口香糖|油脂|霉味|鞋印)|洗干净|清洗.{0,8}(杯|锅|瓷|布|盆|衣|水壶|银饰|毛巾)|叠衣服|小户型|"
        r"玄关|鞋柜|客厅|沙发|地板|阳台|餐桌|洗碗机|床垫|地砖|台面|窗户|蚊帐|墙壁|墙面|除臭|熨衣|保温杯|用水|衣架|窗台|家庭用品|购物清单|购物袋"
    ),
    "周末兴趣": (
        r"钩织|乌克丽丽|弹奏|绘制|油画|纸花|纸飞机|纸船|扑克牌|大富翁游戏|捉迷藏|魔方|派对游戏|打保龄球|吹口哨|露天电影|手影|搭建树屋|漫画人物|魔术|芭蕾|花样滑冰|宾果|"
        r"卡牌游戏|扭魔方|架子鼓|鼓点|尤克里里|小提琴|作曲|歌词|曲谱|琴键|节拍|录音|合唱|声乐|演奏|吹笛|音符|陶艺|黏土|手工艺|拼装|积木|手帐|手账|插画|插花|跳舞|"
        r"钢琴|吉他|乐器|音乐|唱歌|舞蹈|绘画|画画|素描|书法|棋|纸牌|拼图|派对|聚会"
    ),
}
TITLE_SKIP = re.compile(
    r"变成饮用水|盐水变成|血迹|血渍|清理血|高压电|有害|霉菌|电路|溺水|裸泳|赛马场|木马|破解|摆脱跟踪|窃听|代写|偷窥|催情|火灾|青春期|性欲|出轨|接吻|报复|诱惑|"
    r"根除|家暴|挽回前|勾引|避开老师|逃避|作弊|撩妹|装作|欺负|伪造|作弊|撒谎|欺骗|骇入|暴力|焦虑症|药方|复仇|骗取|让某人爱|战争|减重|低血|病人|生病|药片|药丸|"
    r"双相|缺氧|催吐|愈合|照顾病|性别|挽救|除虫|出血|发情|发育|紧急|手雷|手枪|炸弹|弓箭|打火机|野外求生|电池|避孕|成人|性爱|亲吻|生殖|性器|胸部|私处|跟踪|癌|"
    r"农药|排毒|窃取|攻击|监视|大麻|癖|酿酒|血压|手铐|急救|伤害|血糖|高烧|腋毛|脱毛|暗疮|瘦|牙套|引诱|发霉|变质|致幻|催眠|感冒|抑郁|刀片|受伤|秘密|减脂|"
    r"腹泻|伤口|蠕虫|排便|发情|饲育|出生的小猫|解暑降温|私密部位|清洁耳朵|清洁舌头|清洁假牙|假睫毛|堵塞的毛孔|剃须刀刀片|清洁垃圾处理器|Smoke Buddy|"
    r"匿名电子邮件|增进头发生长|头发生长速度|减肥|化妆水自制|自制药|止痛|修复电器|修理燃|节食|不吃饭|操控|欺骗|偷看|跟踪别人|摆脱老师|冒充|纹身|纹眉|穿耳|按摩止痛|"
    r"戒毒|食用野生|永久脱毛|折叠小刀|食用菌|断开洗衣机|燃气|发霉|夜聚会时保持清醒|眉毛生长|光疗美甲|不学习的情况下通过考试|查看别人|通宵|眼部瑜伽|肚脐|"
    r"清理地毯上宠物的呕吐物"
)
TECH = re.compile(r"(?i)Excel|WhatsApp|PowerPoint|Word文档|Gmail|YouTube|MacBook|Instagram|安卓|iOS|iPhone|iPad|iPod|Windows|苹果电脑|网上|在线|Photoshop|Google相册|iTunes|iCloud|Facebook|Instagram|Android|Tumblr|Snapchat|Pinterest|MP3|微软|电脑|手机|桌面图标|显示器")
STRICT_BODY = re.compile(
    r"自杀|自残|氰化|农药|硫酸|枪支|炸药|吸毒|武器|爆炸物|麻醉药|处方药|服用.{0,8}药|用量.{0,8}(毫克|药)|"
    r"联接.{0,5}电线|烧伤|性行为|裸露|赌博|黑客|破解账号|跟踪他人|下毒|放火|窒息|高空坠落"
)
EXCLUDED = re.compile(
    r"治疗|症状|诊断|用药|药物|服药|疾病|患病|疼痛|皮肤病|手术|感染|急救|窒息|中毒|自杀|自残|减肥|增肥|注射|瘦身|怀孕|分娩|生育|发烧|疤痕|祛斑|去痣|消毒|"
    r"漂白|硫酸|农药|化学品|毒|跟踪|猎杀|陷阱|武器|刀具|烟花|爆炸|电线|接线|救生|驯服|喂食|吃药|酒精|吸烟|裸|赌博|黑客|盗|破解|入侵|逃课|作弊|监控|隐私|"
    r"破解|枪|砍|格斗|极限|火灾|点火|传染|性行为|违法|水肺|潜水"
)


def snapshot():
    cached = HOME / "raw/social_guides/chinese.parquet"
    cached.parent.mkdir(parents=True, exist_ok=True)
    if not cached.exists():
        request = Request(PARQUET, headers={"User-Agent": "ZhiguangCorpus/1.0"})
        with urlopen(request, timeout=35) as response:
            raw = response.read(26_000_001)
        if len(raw) > 26_000_000 or sha256(raw).hexdigest() != HASH:
            raise ValueError("WikiLingua snapshot differs from pinned source")
        cached.write_bytes(raw)
    if sha256(cached.read_bytes()).hexdigest() != HASH:
        raise ValueError("WikiLingua cache checksum differs")
    return cached


def candidates(parquet):
    from pyarrow.parquet import ParquetFile

    seen = set()
    for batch in ParquetFile(parquet).iter_batches(batch_size=128):
        for data in batch.to_pylist():
            url = data["url"]
            parsed = urlsplit(url)
            if parsed.netloc != "zh.wikihow.com" or parsed.scheme != "https" or url in seen:
                continue
            title = unquote(parsed.path.lstrip("/")).replace("-", " ").strip()
            if not title or EXCLUDED.search(title) or TITLE_SKIP.search(title):
                continue
            category = next((name for name, pattern in TOPICS.items() if re.search(pattern, title)), None)
            if not category:
                continue
            if TECH.search(title):
                category = "摄影数码" if re.search(r"拍照|照片|相机|摄影|相册|拍摄", title) else "数码工具"
            methods = data["article"]
            titles, sections = methods["section_name"], methods["document"]
            if not titles or not sections or len(titles) != len(sections):
                continue
            if any(not text or len(text) < 60 for text in sections):
                continue
            body = "\n\n".join(
                f"## {name.strip()}\n\n{text.strip()}" if name and name.strip() else text.strip()
                for name, text in zip(titles, sections)
            )
            if STRICT_BODY.search(body):
                continue
            if len(body) > 14000:
                continue
            changes = "按 WikiLingua 数据中收录的中文方法标题与步骤正文拼接，不使用摘要。原网页的导语、提示、媒体可能未收录。"
            row = {
                "id": "wikilingua:" + sha256(url.encode()).hexdigest()[:20],
                "title": title, "body": body, "category": category, "kind": "生活指南",
                "url": url, "author": "wikiHow 中文贡献者", "source": "wikilingua-wikihow-zh",
                "version": HASH, "license": LICENSE, "license_url": LICENSE_URL,
                "license_evidence": CARD, "changes": changes,
                "credits": [{"author": "wikiHow 中文贡献者", "url": url,
                             "license": LICENSE, "license_url": LICENSE_URL, "changes": changes}],
            }
            checked = dict(row, group="guides")
            clean(checked)
            if reject(checked):
                continue
            yield row
            seen.add(url)


def main():
    groups = defaultdict(list)
    for row in candidates(snapshot()):
        groups[row["category"]].append(row)
    output = HOME / "input/social_guides.jsonl"
    output.parent.mkdir(parents=True, exist_ok=True)
    counts = Counter()
    kept_units = 0
    kept_bytes = 0
    ordered = {name: sorted(rows, key=lambda row: row["id"]) for name, rows in groups.items()}
    path = output.with_suffix(".tmp")
    try:
        with path.open("w", encoding="utf-8") as file:
            for rank in range(max(map(len, ordered.values()), default=0)):
                for name, rows in sorted(ordered.items()):
                    if rank >= len(rows):
                        continue
                    row = rows[rank]
                    size = units(row["body"])
                    line = json.dumps(row, ensure_ascii=False) + "\n"
                    line_size = len(line.encode())
                    if kept_units + size > 3_600_000 or kept_bytes + line_size > 13_000_000:
                        continue
                    file.write(line)
                    kept_units += size
                    kept_bytes += line_size
                    counts[name] += 1
        if not counts:
            raise ValueError("No matching WikiLingua pages")
        path.replace(output)
    finally:
        path.unlink(missing_ok=True)
    print(sum(counts.values()), kept_units, kept_bytes, dict(counts))


if __name__ == "__main__":
    main()
