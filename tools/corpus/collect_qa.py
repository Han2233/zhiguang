"""Collect attributed Q&A from Chinese Wikipedia and Stack Exchange as local JSONL."""
import argparse
import gzip
from datetime import datetime, timezone
from html import unescape
from html.parser import HTMLParser
from ipaddress import ip_address
import json
from pathlib import Path
import re
import time
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlencode
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_LOCAL = ROOT / ".local/corpus"
API = "https://api.stackexchange.com/2.3/questions"
# Standard fields plus question.answers, question.body, answer.body and licenses.
FILTER = "!20aKG._8Oscv*6djs8Pgm"
LICENSES = {"CC BY-SA 2.5", "CC BY-SA 3.0", "CC BY-SA 4.0"}
TOPICS = [
    ("饮食", {"food", "cooking", "drink"}),
    ("语言文化", {"culture", "history", "idioms", "names", "etymology"}),
    ("口语表达", {"colloquial", "slang", "conversation", "pronunciation", "dialect", "cantonese"}),
    ("语言学习", {"learning", "resources", "study"}),
]


class ReferenceUnavailable(Exception):
    """Stop archive requests after a limit or network error and use cached months."""


class PostText(HTMLParser):
    BREAKS = {"p", "div", "ul", "ol", "li", "pre", "blockquote", "h1", "h2", "h3", "h4", "tr"}

    def __init__(self):
        super().__init__()
        self.parts = []

    def handle_starttag(self, tag, attrs):
        if tag in self.BREAKS:
            self.parts.append("\n")
        if tag == "li":
            self.parts.append("- ")
        if tag == "br":
            self.parts.append("\n")

    def handle_endtag(self, tag):
        if tag in self.BREAKS:
            self.parts.append("\n")

    def handle_data(self, text):
        self.parts.append(text)


def clean(html):
    parser = PostText()
    parser.feed(html)
    text = "\n".join(line.rstrip() for line in "".join(parser.parts).splitlines())
    return re.sub(r"\n{3,}", "\n\n", text).strip()


def chinese_count(text):
    return len(re.findall(r"[\u3400-\u9fff]", text))


def license_for(post):
    license_name = post.get("content_license")
    if license_name not in LICENSES:
        raise ValueError("Missing or unrecognized post license")
    return license_name


def attribution(post, url):
    owner = post.get("owner", {})
    return {
        "author": unescape(owner.get("display_name", "社区贡献者")),
        "profile_url": owner.get("link", ""),
        "url": url,
        "license": license_for(post),
    }


def record(question, min_han, min_han_share):
    title = unescape(question["title"])
    question_body = redact_ip(clean(question["body"]))
    url = question["link"]
    answers = sorted(question.get("answers", []), key=lambda a: (
        not a["is_accepted"], -a["score"], a["answer_id"]
    ))
    useful_answers = []
    for answer in answers:
        body = redact_ip(clean(answer["body"]))
        if answer["score"] >= 0 and len(body) >= 45 and answer.get("content_license") in LICENSES:
            useful_answers.append((answer, body))
    if not useful_answers or len(question_body) < 25:
        return None
    if chinese_count("".join(body for _, body in useful_answers)) < min_han:
        return None
    if question.get("content_license") not in LICENSES:
        return None
    credits = [attribution(question, url)]
    sections = [f"## 提问\n\n{question_body}"]
    for answer, body in useful_answers:
        answer_url = f"https://chinese.stackexchange.com/a/{answer['answer_id']}"
        credit = attribution(answer, answer_url)
        credits.append(credit)
        sections.append(f"## {credit['author']}的回答\n\n{body}")
    text = "\n\n".join(sections)
    han = chinese_count(text)
    if han < min_han or han < len(re.sub(r"\s+", "", text)) * min_han_share:
        return None
    tags = set(question["tags"])
    category = next((category for category, match in TOPICS if tags & match), "中文问答")
    licenses = sorted({credit["license"] for credit in credits})
    return {
        "id": f"stackexchange-chinese:{question['question_id']}",
        "title": title,
        "body": text,
        "source": "stackexchange-chinese",
        "url": url,
        "author": credits[0]["author"],
        "license": credits[0]["license"],
        "component_licenses": licenses,
        "category": category,
        "kind": "问答",
        "date": datetime.fromtimestamp(question["creation_date"], timezone.utc).date().isoformat(),
        "credits": credits,
        "version": str(question["last_activity_date"]),
    }


def fetch_page(cache_path, url):
    if cache_path.exists():
        return json.loads(cache_path.read_text(encoding="utf-8"))
    request = Request(url, headers={
        "User-Agent": "ZhiguangCorpus/1.0 (local research corpus)",
        "Accept-Encoding": "gzip",
    })
    for attempt in range(3):
        try:
            with urlopen(request, timeout=25) as response:
                data = response.read()
                if response.headers.get("Content-Encoding") == "gzip":
                    data = gzip.decompress(data)
            payload = json.loads(data)
            break
        except HTTPError as error:
            if error.code not in {429, 500, 502, 503, 504} or attempt == 2:
                raise
            delay = error.headers.get("Retry-After", str(3 * (attempt + 1)))
            time.sleep(int(delay) if delay.isdigit() else 10)
    if "items" not in payload:
        raise ValueError(f"Stack Exchange API response: {payload.get('error_message')}")
    temp = cache_path.with_suffix(".tmp")
    temp.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
    temp.replace(cache_path)
    time.sleep(max(1, payload.get("backoff", 0)))
    return payload


def get_questions(cache, page):
    args = urlencode({
        "site": "chinese", "pagesize": 100, "page": page,
        "sort": "votes", "order": "desc", "min": 0, "filter": FILTER,
    })
    payload = fetch_page(cache / f"votes-{page}.json", f"{API}?{args}")
    questions = payload["items"]
    if not questions:
        return payload
    # The questions endpoint can omit the post's license even with an explicit filter.
    ids = ";".join(str(question["question_id"]) for question in questions)
    meta = fetch_page(
        cache / f"licenses-{page}.json",
        f"https://api.stackexchange.com/2.3/posts/{ids}?site=chinese&pagesize=100",
    )
    payload["quota_remaining"] = min(payload.get("quota_remaining", 300), meta.get("quota_remaining", 300))
    licenses = {post["post_id"]: post.get("content_license") for post in meta["items"]}
    for question in questions:
        question["content_license"] = licenses.get(question["question_id"])
    return payload


REFERENCE_ORIGIN = "https://zh.wikipedia.org"
REFERENCE_ARCHIVE = "Wikipedia:知识问答/存档/"
SIGNED_TEXT = re.compile(
    r'<span data-mw-comment-start="" id="(c-[^"]+)"></span>(.*?)'
    r'<span data-mw-comment-sig="\1"></span>',
    re.S,
)
TOPIC_TERMS = [
    ("出行交通", r"旅行|旅遊|旅游|景點|景点|民宿|酒店|火車|火车|鐵路|铁路|飛機|飞机|高鐵|高铁|航班|地鐵|地铁|車站|车站|自行車|自行车|單車|单车|公交|巴士|公路|高速"),
    ("饮食", r"料理|食材|食譜|食谱|食物|烹|味道|餐廳|餐厅|餐飲|餐饮|飲料|饮料|好吃|做[菜饭飯]|茶葉|茶叶|咖啡|火锅|火鍋|蛋糕|麵包|面包|白酒|啤酒"),
    ("生活消费", r"購買|购买|怎麼買|怎么买|電視|电视|家用|租房|家居|電器|电器|冰箱|家電|家电|挑選|挑选|款式|衣服|鞋子|服裝|服装|穿搭|價格|价格|洗衣|電池|电池|手機|手机|收費|收费"),
    ("语言文化", r"節氣|节气|習俗|习俗|語言|语言|譯|译|字典|漫畫|漫画|電影|电影|書籍|书籍|文化|節日|节日|藝術|艺术|歌詞|歌词|歌曲|樂器|乐器|成語|成语|小說|小说|電視劇|电视剧|書法|书法"),
    ("自然科学", r"生物|天文|化學|化学|物理|化石|動物|动物|植物|地球|天氣|天气|氣候|气候|昆蟲|昆虫|鳥類|鸟类|海洋|科學|科学|溫度|温度|地理|地震|日出|日落|太陽|太阳|星球|星空"),
    ("学习教育", r"教育|學校|学校|大學|大学|留學|留学|讀書|读书|學習|学习|考試|考试|課程|课程|專業|专业|外語|外语|詞彙|词汇|方言"),
    ("居家日常", r"洗衣|清潔|清洁|家務|家务|打掃|打扫|睡覺|睡觉|幾點睡|几点睡|鞋櫃|鞋柜|門鎖|门锁|洗澡|剪髮|剪发|理髮|理发|新年|假期|端午|中秋|春節|春节|毛巾|除濕|除湿|冰箱|家具|蟑螂|蚊子|貓咪|猫咪|養狗|养狗|寵物|宠物"),
    ("兴趣运动", r"運動|运动|體育|体育|徒步|登山|攀岩|瑜伽|游泳|籃球|篮球|足球|網球|网球|遊戲|游戏|象棋|攝影|摄影|桌遊|桌游|樂高|乐高|收藏|釣魚|钓鱼"),
]
EXCLUDED_TITLE = re.compile(
    r"維基|维基|方針|方针|存廢|存废|詞條|词条|條目|条目|編輯|编辑|帳號|账号|"
    r"維護|维护|模板|沙盒|管理員|管理员|分類|分类|出處|出处|圖中|图中|這張圖|这张图|"
    r"這幅圖|这幅图|辨認|辨认|圖像識別|图像识别|圖片|图片|照片|識圖|识图|政治|"
    r"政府|政黨|政党|共產|共产|軍事|军事|戰爭|战争|侵略|武器|槍械|枪械|導彈|导弹|"
    r"戰場|战场|核武|彈藥|弹药|國民黨|国民党|選舉|选举|主席|總統|总统|中共|台獨|台独|"
    r"統一|统一|反日|革命|宗教|性別|性别|自殺|自杀|病症|處方|处方|"
    r"上面這|上面这|這段影片|这段影片|求鑑定|求鉴定|算命|八卦|人肉|社會主義|社会主义|東突|东突|民族性格|大國博弈|大国博弈|殺人|杀人|诈骗|詐騙|精神病|貧困|贫困|黑人|白人|國辦|国办|近親|近亲|性交|未成年|互聯網檔案館|互联网档案馆|油管|18禁|宣傳|宣传|我有一個苦惱|我有一个苦恼"
)
REVIEWED_EXCLUSIONS = re.compile(
    r"^(?:重启讨论：为什么日本的小朋友|大富豪跟皇室|台湾烟草|如果七月五日|"
    r"为什么电车上坐在我旁边|法律术语|如何看待Night|全球華人數量|"
    r"中国内地的假期安排|\[2\]出現的文字|电视家APP下线|在中国怎么匿名举报|"
    r"2024春节假期|如圖所示|中国内地民众|DoQ 请求|北京四中春季舞会|"
    r"這次香港宏福苑大火|中美一幾年來|对于日本皇室|萌娘百科|監視頁面|"
    r"有哪些國家是以違憲|「趁你還沒有付諸行動|關於「臺灣人不敢承認|中国的央企|"
    r"一個機構兩塊牌子|台湾媒体|1950年後，臺灣|从美国向中国发射|中國歷史上總共有|"
    r"ghostcp|如何看待法律|为什么阿森松岛|关于“废除死刑”|中国（指大陆地区）目前最近一次修订|"
    r"倘若合約使用民國紀年|無罪推定|尋找楊蔭寰|MediaWiki|有哪些位于中国大陆境外)"
)
GENERIC_TITLE = re.compile(
    r"^(?:幾個日文問題|几个日文问题|幾個非中文的問題|几个非中文的问题|想問|想问|提問|提问|求助|求解|想請教|想请教|問題|问题|"
    r"不知道|幾個問題|几个问题|請問一下|请问一下|問一下|问一下|請教一下|请教一下)[？?！!。\s]*$"
)
IMAGE_REQUIRED = re.compile(r"如[下圖图]|請看[圖图]|请看[圖图]|[圖图]中[的何]|由[圖图]可|這[張幅個][圖图]|这[张幅个][圖图]|請看附件|请看附件")
IP_CANDIDATE = re.compile(r"(?<![\w.])(?:\d{1,3}\.){3}\d{1,3}(?![\w.])|(?<![\w:])(?=[a-fA-F0-9:]*:[a-fA-F0-9:]*:)[a-fA-F0-9:]+(?![\w:])")


def redact_ip(value):
    def replace(match):
        try:
            ip_address(match.group())
        except ValueError:
            return match.group()
        return "[已隐去 IP 地址]"
    return IP_CANDIDATE.sub(replace, value)


def reference_category(title, question, answer):
    # Prefer clear subjects in headings, then use the actual conversation.
    for text in (title, question, answer):
        for name, pattern in TOPIC_TERMS:
            if re.search(pattern, text):
                return name
    return None


def reference_month(cache, year, month, allow_network):
    path = cache / f"reference-{year}-{month:02}.html"
    url = f"{REFERENCE_ORIGIN}/wiki/{quote(f'{REFERENCE_ARCHIVE}{year}年{month}月')}"
    if not path.exists():
        if not allow_network:
            return []
        request = Request(url, headers={"User-Agent": "ZhiguangCorpus/1.0 (local research corpus)"})
        try:
            with urlopen(request, timeout=25) as response:
                page = response.read(5 * 1024 * 1024)
        except HTTPError as error:
            if error.code == 404:
                return []
            if error.code == 429:
                raise ReferenceUnavailable(f"Archive rate limit: {error}") from error
            raise
        except (URLError, TimeoutError) as error:
            raise ReferenceUnavailable(f"Archive request failed: {error}") from error
        temp = path.with_suffix(".tmp")
        temp.write_bytes(page)
        temp.replace(path)
        time.sleep(1)
    html = path.read_text(encoding="utf-8")
    revision = re.search(r'"wgRevisionId":(\d+)', html)
    if not revision or "creativecommons.org/licenses/by-sa/4.0/" not in html:
        return []
    version = revision.group(1)
    permanent = f"{REFERENCE_ORIGIN}/w/index.php?oldid={version}"
    records = []
    for heading, content in re.findall(r"<h2\b[^>]*>(.*?)</h2>(.*?)(?=<h2\b|\Z)", html, re.S):
        topic = re.search(r'data-mw-comment-start="" id="(h-[^"]+)"', heading)
        if topic is None:
            continue
        title = clean(heading)
        if redact_ip(title) != title or chinese_count(title) < 5 or EXCLUDED_TITLE.search(title) or GENERIC_TITLE.match(title) or REVIEWED_EXCLUSIONS.search(title):
            continue
        if re.match(r"(?:移动|移動|重发|重發|重複|重复)", title):
            continue
        comments = []
        for anchor, original in SIGNED_TEXT.findall(content):
            signed = re.match(r"c-(.+?)-(\d{14})(?:-|$)", unescape(anchor))
            if signed is None:
                continue
            author, stamp = signed.groups()
            anonymous = False
            try:
                ip_address(author)
            except ValueError:
                pass
            else:
                author = "匿名贡献者"
                anonymous = True
            body = redact_ip(clean(original).rstrip("-—– ").strip())
            body = re.sub(r"\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b", "[已隐去电子邮箱]", body)
            if body:
                comments.append((author.replace("_", " "), stamp, "" if anonymous else unescape(anchor), body))
        if len({author for author, _, _, _ in comments}) < 2 or chinese_count(comments[0][3]) < 22:
            continue
        question_body = comments[0][3]
        if IMAGE_REQUIRED.search(question_body) or EXCLUDED_TITLE.search(question_body[:120]):
            continue
        answer_text = " ".join(body for _, _, _, body in comments[1:])
        category = reference_category(title, question_body, answer_text[:600])
        if chinese_count(answer_text) < 80:
            continue
        topic_anchor = unescape(topic.group(1))
        source_url = f"{permanent}#{quote(topic_anchor)}" if redact_ip(topic_anchor) == topic_anchor else permanent
        credits = []
        sections = []
        for position, (author, stamp, anchor, body) in enumerate(comments):
            # Revision and comment links retain author history even for unsigned-looking displays.
            section = "提问" if position == 0 else f"回复 {position}"
            sections.append(f"## {section}\n\n{body}")
            comment_url = f"{permanent}#{quote(anchor)}" if anchor and redact_ip(anchor) == anchor else source_url
            credits.append({"author": author, "url": comment_url, "license": "CC BY-SA 4.0"})
        text = "\n\n".join(sections)
        if chinese_count(text) < 0.4 * len(re.sub(r"\s+", "", text)):
            continue
        stamp = comments[0][1]
        records.append({
            "id": f"wikipedia-reference-zh:{stamp}:{title}",
            "title": title,
            "body": text,
            "source": "wikipedia-reference-zh",
            "url": source_url,
            "author": comments[0][0],
            "license": "CC BY-SA 4.0",
            "category": category or "综合知识",
            "kind": "问答",
            "date": datetime.strptime(stamp, "%Y%m%d%H%M%S").date().isoformat(),
            "credits": credits,
            "version": version,
        })
    return records


def collect_reference(cache, limit, allow_network):
    records = {}
    for serial in range(2025 * 12 + 11, 2020 * 12 - 1, -1):
        year, month_idx = divmod(serial, 12)
        month = month_idx + 1
        try:
            items = reference_month(cache, year, month, allow_network)
        except ReferenceUnavailable as error:
            print(f"{error}. Using remaining cached months.", flush=True)
            allow_network = False
            continue
        for item in items:
            records.setdefault(item["id"], item)
        print(f"reference={year}-{month:02} records={len(records)}", flush=True)
        if len(records) >= limit * 2:
            break
    preferred = sorted(records.values(), key=lambda record: record["category"] == "综合知识")
    return {record["id"]: record for record in preferred[:limit]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--limit", type=int, default=180)
    parser.add_argument("--reference", type=int, default=190, help="number of Chinese Wikipedia threads")
    parser.add_argument("--no-stackexchange", action="store_true")
    parser.add_argument("--cached-reference", action="store_true")
    parser.add_argument("--pages", type=int, default=15)
    parser.add_argument("--min-han", type=int, default=81)
    parser.add_argument("--min-han-share", type=float, default=0.16)
    parser.add_argument("--cache", type=Path, default=DEFAULT_LOCAL / "raw/qa")
    parser.add_argument("--out", type=Path, default=DEFAULT_LOCAL / "input/qa.jsonl")
    args = parser.parse_args()
    if min(args.limit, args.pages, args.min_han) < 1:
        parser.error("limit, pages and min-han must be positive")
    if not 0 <= args.min_han_share <= 1:
        parser.error("min-han-share must be between zero and one")
    args.cache.mkdir(parents=True, exist_ok=True)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    records = {}
    pages = 0 if args.no_stackexchange else args.pages
    for page in range(1, pages + 1):
        payload = get_questions(args.cache, page)
        for question in payload["items"]:
            item = record(question, args.min_han, args.min_han_share)
            if item:
                records[item["id"]] = item
            if len(records) >= args.limit:
                break
        print(f"page={page} records={len(records)} quota={payload.get('quota_remaining')}", flush=True)
        if len(records) >= args.limit or not payload.get("has_more"):
            break
        if payload.get("quota_remaining", 1) < 1:
            break
    if args.reference > 0:
        records.update(collect_reference(args.cache, args.reference, not args.cached_reference))
    if not records:
        raise SystemExit("No questions met the selection criteria")
    temp = args.out.with_suffix(".tmp")
    with temp.open("w", encoding="utf-8") as file:
        for item in records.values():
            file.write(json.dumps(item, ensure_ascii=False) + "\n")
    temp.replace(args.out)


if __name__ == "__main__":
    main()
