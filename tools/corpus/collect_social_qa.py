"""Expand licensed everyday discussions from cached Chinese Wikipedia reference desk archives."""
import argparse
from collections import Counter
from itertools import chain
from datetime import date
from html import unescape
import json
import re

from build import CONTACT, HOME, clean, reject, units
from urllib.parse import quote
from collect_qa import (
    EXCLUDED_TITLE, IMAGE_REQUIRED, REFERENCE_ORIGIN, SIGNED_TEXT,
    ReferenceUnavailable, chinese_count, clean as plain_text, redact_ip, reference_month,
)

FILENAME = re.compile(r"reference-(\d{4})-(\d{2})\.html")
EXCLUDE = re.compile(
    r"维基|維基|百科条目|百科條目|編輯|编辑|版權|版权|政治|政黨|政党|軍事|军事|戰爭|战争|"
    r"自杀|自殺|色情|赌博|賭博|炸弹|炸彈|火药|火藥|毒品|爆炸|武器|入侵|破解|"
    r"个人资料|個人資料|身份证|身分證|处方|處方|急救|治疗|治療|诊断|診斷|藥物|药物|"
    r"投资|投資|税务|稅務|法律|官司|警察|電擊|电击|售假|手槍|手枪|成人電影|成人电影|性起|\bctf\b|失業率|失业率"
)
TOPICS = tuple((label, re.compile(pattern, re.I)) for label, pattern in (
    ("美妆个护", r"美[妝妆]|護膚|护肤|化妝|化妆|防曬|防晒|口紅|口红|髮型|发型|香水|口腔清潔|牙刷|洗髮|洗发|剃須|刮鬍"),
    ("穿搭配饰", r"穿搭|衣服|服裝|服装|球鞋|襪子|袜子|皮鞋|外套|裙子|襯衫|衬衫|首飾|首饰|帽子|眼鏡|眼镜|圍巾|围巾"),
    ("宠物", r"寵物|宠物|流浪犬|流浪貓|家貓|家猫|狗狗|小狗|野貓|野猫|小猫|小貓|貓咪|猫咪|水族箱|金魚|金鱼|倉鼠|仓鼠|鸚鵡|鹦鹉|犬種|養狗|养狗|密格魯|密格鲁|龍貓|龙猫"),
    ("家居日常", r"家居|傢俱|家具|桌椅|地板|窗[簾帘]|冰箱|微波爐|微波炉|洗衣|晾衣|房間|房间|廚房|厨房|馬桶|马桶|浴室|蒸氣|蒸汽|拖把|地毯|除濕|除湿|燒水|烧水|垃圾分類|垃圾分类|燈具|灯具|電風扇|电风扇|空調|空调|冷氣"),
    ("园艺手作", r"盆栽|園藝|园艺|多肉|種植|种植|種子|种子|果樹|果树|花卉|花盆|剪枝|發芽|发芽|手作|編織|编织|折紙|折纸|刺繡|刺绣|剪紙|剪纸|陶瓷|黏土|木工|針線|针线|蘭花|兰花|插花|手工"),
    ("亲子教育", r"育兒|育儿|親子|亲子|玩具|幼兒園|幼儿园|保姆|幼教|繪本|绘本|奶瓶|哺乳|嬰兒車|婴儿车"),
    ("运动户外", r"棒球|足球|羽毛球|乒乓球|網球|网球|游泳|運動|运动|奥运|奧運|體育|体育|健身|馬拉松|马拉松|自行[車车]|腳踏車|健走|登山|瑜伽|跑步|露營|露营|橄欖球|摔跤|跆拳道|滑雪|溜冰|籃球|篮球|舉重|举重"),
    ("摄影数码", r"攝影|摄影|照相|鏡頭|镜头|相機|相机|手機|手机|自拍|側錄|侧录|樹莓派|树莓派|耳機|耳机|筆記本電腦|笔记本电脑|鍵盤|键盘|遙控器|遥控器|藍牙|蓝牙|行動電源|移动电源|動畫片|iPhone|Android"),
    ("校园职场", r"大學|大学|選課|选课|選科|选科|校園|校园|求職|求职|實習|实习|上班|升學|升学|學生|学生|中小學|小學|小学|教師|教师|留學|留学|畢業|毕业"),
    ("饮食体验", r"美食|飲食|饮食|飯店|饭店|茶葉|茶叶|咖啡|餐廳|餐厅|西餐|啤酒|料理|生鮮|生鲜|外賣|外卖|外送|甜點|甜点|蛋糕|菜單|菜单|做菜|餅乾|饼干|飲品|饮品|茶杯|檸檬茶|柠檬茶|豆漿|豆浆|便當|便当|可樂|可乐|月餅|月饼|水果|小吃"),
    ("影视书影音", r"電影|电影|電視劇|电视剧|動畫|动画|配音|戲劇|戏剧|舞台劇|舞台剧|唱歌|動漫|动漫|電玩|电玩|桌遊|桌游|演唱會|演唱会|漫畫|漫画|小說|小说|書籍|书籍|音樂|音乐|唱片|寫歌|写歌|曲子|旋律|歌手|影片|冰与火之歌|图书馆|圖書館|歌詞|歌词|歌曲|兒歌|童謠|童谣|樂器|乐器|卡通|劇集|剧集|節目|节目"),
    ("出行交通", r"地鐵|地铁|火車|火车|高鐵|高铁|巴士|公交|輪渡|轮渡|電車|电车|車票|车票|機場|机场|自由行|旅行|去花蓮|去花莲|旅館|旅馆|公路|旅遊|旅游|鐵路|铁路"),
))


def classify(title, body):
    if EXCLUDE.search(title) or IMAGE_REQUIRED.search(title) or re.search(r"翻[譯译]成|[譯译]成英文|日[语語]怎麼說|靜止是否|填寫高中志願|傷害|伤害|版權|侵權|版权|侵权", title):
        return None
    question = body.split("## 回复", 1)[0]
    if EXCLUDE.search(question) or IMAGE_REQUIRED.search(question):
        return None
    for label, pattern in TOPICS:
        if pattern.search(title):
            return label
    return None


def older_records(path):
    if not path.exists():
        return
    html = path.read_text(encoding="utf-8")
    version = re.search(r'"wgRevisionId":(\d+)', html)
    if not version or "creativecommons.org/licenses/by-sa/4.0/" not in html:
        return
    permanent = f"{REFERENCE_ORIGIN}/w/index.php?oldid={version[1]}"
    for heading, content in re.findall(r"<h2\b[^>]*>(.*?)</h2>(.*?)(?=<h2\b|\Z)", html, re.S):
        anchor = re.search(r'data-mw-comment-start="" id="(h-[^"]+)"', heading)
        if not anchor:
            continue
        title = plain_text(heading)
        if chinese_count(title) < 5 or EXCLUDED_TITLE.search(title) or not classify(title, ""):
            continue
        contributions = []
        for raw_anchor, raw_body in SIGNED_TEXT.findall(content):
            signed = re.match(r"c-(.+?)-(\d{4}-\d{2}-\d{2})T\d{2}:\d{2}:\d{2}\.\d{3}Z", unescape(raw_anchor))
            if not signed:
                continue
            author, stamp = signed.groups()
            author = author.replace("_", " ")
            body = redact_ip(plain_text(raw_body).rstrip("-—– ").strip())
            if not body:
                continue
            if CONTACT.search(author) or redact_ip(author) != author:
                author, link = "匿名贡献者", permanent
            else:
                link = permanent + "#" + quote(unescape(raw_anchor))
            contributions.append((author, stamp, link, body))
        if len({r[0] for r in contributions}) < 2 or chinese_count(contributions[0][3]) < 15:
            continue
        if chinese_count(" ".join(r[3] for r in contributions[1:])) < 50:
            continue
        author, stamp, _, _ = contributions[0]
        body = "\n\n".join("## " + ("提问" if i == 0 else f"回复 {i}") + "\n\n" + row[3]
                            for i, row in enumerate(contributions))
        if IMAGE_REQUIRED.search(body.split("## 回复", 1)[0]):
            continue
        topic_anchor = unescape(anchor[1])
        source = permanent if redact_ip(topic_anchor) != topic_anchor else permanent + "#" + quote(topic_anchor)
        yield dict(id=f"wikipedia-reference-zh:{stamp}:{title}", title=title, body=body,
                   source="wikipedia-reference-zh", url=source, author=author, license="CC BY-SA 4.0",
                   kind="问答", date=date.fromisoformat(stamp).isoformat(), version=version[1],
                   credits=[dict(author=name, url=link, license="CC BY-SA 4.0")
                            for name, _, link, _ in contributions])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--collect", action="store_true", help="Fetch uncached archive months within the budget")
    args = parser.parse_args()
    existing = set()
    for path in (HOME / "input").glob("*.jsonl"):
        if path.name != "social_qa.jsonl":
            with path.open(encoding="utf-8") as handle:
                existing.update(item["id"] for item in map(json.loads, handle))
    raw = HOME / "raw"
    cache = raw / "social_qa"
    cache.mkdir(exist_ok=True)
    months = {}
    for folder in ("qa", "extra_qa", "social_qa"):
        for path in sorted((raw / folder).glob("reference-*.html")):
            match = FILENAME.fullmatch(path.name)
            if match:
                months.setdefault(tuple(map(int, match.groups())), path.parent)
    online = args.collect
    requests_left = 24
    if online:
        for year in (2016, 2015, 2014):
            for month in range(12, 0, -1):
                months.setdefault((year, month), cache)
    selected, counts = [], Counter()
    total = 0
    for (year, month), folder in months.items():
        cache_room = sum(p.stat().st_size for p in cache.glob("*.html")) < 10_000_000
        try:
            cached = folder / f"reference-{year}-{month:02}.html"
            can_fetch = online and cache_room and requests_left > 0 and not cached.exists()
            requests_left -= int(can_fetch)
            records = reference_month(folder, year, month, can_fetch)
        except (ReferenceUnavailable, OSError) as error:
            print(error, flush=True)
            online = False
            continue
        for record in chain(records, older_records(cached)):
            if record["id"] in existing:
                continue
            category = classify(record["title"], record["body"])
            if not category or counts[category] >= 72:
                continue
            if any(CONTACT.search(credit["author"]) or redact_ip(credit["author"]) != credit["author"]
                   for credit in record["credits"]):
                continue
            record = dict(record, group="qa", category=category)
            clean(record)
            if reject(record) or record["units"] > 15_000 or total + record["units"] > 1_700_000:
                continue
            record.pop("group")
            record["license_url"] = "https://creativecommons.org/licenses/by-sa/4.0/"
            existing.add(record["id"])
            counts[category] += 1
            total += units(record["body"])
            selected.append(record)
    if not selected:
        raise SystemExit("No qualifying new discussions")
    output = HOME / "input/social_qa.jsonl"
    temporary = output.with_suffix(".tmp")
    with temporary.open("w", encoding="utf-8") as handle:
        for record in selected:
            handle.write(json.dumps(record, ensure_ascii=False) + "\n")
    temporary.replace(output)
    print(len(selected), total, counts, flush=True)


if __name__ == "__main__":
    main()
