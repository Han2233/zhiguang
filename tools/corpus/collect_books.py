"""Collect long Chinese-language culture and everyday-life encyclopedia articles."""

import argparse
import bz2
import re
from urllib.error import HTTPError
import xml.etree.ElementTree as ET
import hashlib
import json
import time
import shutil
from collections import Counter
from itertools import chain
from pathlib import Path
from urllib.parse import quote, urlencode
from urllib.request import Request, urlopen

from collect_travel import LOCAL, LICENSE_URL, render

API = "https://zh.wikipedia.org/w/api.php"
TOPICS = {
    "饮食文化": """茶 咖啡 巧克力 面包 乳酪 馬鈴薯 番茄 玉米 稻米 辣椒 豆腐 醬油
        日本料理 韩国料理 義大利飲食文化 法國菜 四川菜 粵菜 京菜 潮州菜 臺灣小吃 寿司 拉面
        披薩 冰淇淋 意大利面 發酵 水餃 泡菜 味噌 烏龍茶 普洱茶 紅茶""",
    "文学艺术": """電影 無聲電影 動畫 日本動畫 宮崎駿 吉卜力工作室 電影史
        蒙娜麗莎 文森特·梵高 克勞德·莫奈 印象派 水墨畫 中國畫 浮世繪 攝影
        紅樓夢 西遊記 水滸傳 鏡花緣 莎士比亞 哈姆雷特 傲慢與偏見 爱丽丝梦游仙境 小王子
        尼古拉·果戈理 查尔斯·狄更斯 童話 安徒生 格林童話 安房直子 俳句 日本文學 法國文學
        文學 現代藝術 巴洛克藝術 文藝復興藝術 版畫 粤剧 歌舞伎 京劇 昆曲 敦煌壁畫""",
    "音乐舞蹈": """鋼琴 小提琴 大提琴 古典音樂 交響曲 芭蕾舞 歌劇 爵士樂 搖滾樂 藍調
        電子音樂 環境音樂 音樂劇 音樂理論 音樂史 路德維希·范·貝多芬 沃爾夫岡·阿馬德烏斯·莫扎特
        蕭邦 安東尼奧·維瓦爾第 弗雷迪·默丘里 約翰·塞巴斯蒂安·巴赫 皮亞諾 舒伯特
        彼得·伊里奇·柴可夫斯基 賈科莫·普契尼 探戈 弗拉明戈 吉他 特雷門琴 鹿港采茶戲""",
    "居家和休闲": """圍棋 西洋棋 象棋 拼圖 魔術方塊 樂高 桌上遊戲 電子遊戲史
        桌上角色扮演遊戲 風箏 紙飛機 摺紙 剪紙 瓷器 陶器 茶具 鋼筆 毛筆
        插花 園藝 植物園 盆栽 兒童遊戲 運動 路跑 自行車 公路自行車 紙張
        榻榻米 紙傘 院落 四合院 客家土樓 閩南建築 城市規劃""",
    "自然地理": """貓 狗 大熊貓 小貓熊 虎 象 虎鯨 海豚 企鵝 候鳥 赤狐 北極熊
        臺灣黑熊 綠蠵龜 動物遷徙 鯨 豹 貘 熊蜂 蜜蜂 珊瑚 珊瑚礁
        維多利亞瀑布 張家界 九寨溝 黃石國家公園 大峽谷 喜馬拉雅山 玉山 達爾文雀
        亞馬遜雨林 大堡礁 南極洲 格陵蘭 安第斯山脈 長江 尼羅河 伏爾加河 萊茵河 湄公河
        銀杏 楓樹 蘭科 合歡 杜鵑花 果樹 極光 流星 島嶼 海洋 海潮 銀河系 獵戶星雲""",
    "体育竞技": """奧林匹克運動會 乒乓球 排球 足球 籃球 棒球 網球 羽球 游泳
        花樣滑冰 速度滑冰 山地自行车 馬拉松 田徑 體操 攀岩 跳水 帆船
        環法單車賽 歐洲冠軍聯賽 温布尔登网球锦标赛 全英羽毛球公開賽""",
}


def request_batch(titles, cache, cached_only):
    query = {
        "action": "query", "titles": "|".join(titles), "redirects": "1",
        "prop": "revisions", "rvprop": "ids|timestamp|content",
        "rvslots": "main", "format": "json", "formatversion": "2", "maxlag": "5",
    }
    url = API + "?" + urlencode(query)
    key = hashlib.sha256(url.encode()).hexdigest()[:16]
    file = cache / f"{key}.json"
    if file.exists():
        return json.loads(file.read_text())["query"]["pages"]
    if cached_only:
        return []
    request = Request(url, headers={"User-Agent": "ZhiguangLocalCorpus/1.0 (offline research fixture)"})
    for attempt in range(3):
        try:
            with urlopen(request, timeout=25) as response:
                payload = json.load(response)
            if "error" in payload:
                raise ValueError(payload["error"])
            pages = payload["query"]["pages"]
            temporary = file.with_suffix(".tmp")
            temporary.write_text(json.dumps(payload, ensure_ascii=False))
            temporary.replace(file)
            time.sleep(3)
            return pages
        except HTTPError as error:
            if error.code == 429:
                print("Wikipedia rate limit reached. Reusing cached batches.")
                return None
            print(f"Could not fetch {titles!r}: {error}")
            return []
        except (OSError, ValueError) as error:
            if attempt == 2:
                print(f"Could not fetch {titles!r}: {error}")
                return []
            time.sleep(3 * (attempt + 1))


def articles(cache, cached_only, minimum=8000):
    seen = set()
    for category, topics in TOPICS.items():
        titles = topics.split()
        for index in range(0, len(titles), 8):
            pages = request_batch(titles[index:index + 8], cache, cached_only)
            if pages is None:
                cached_only = True
                continue
            for page in pages:
                revisions = page.get("revisions", ())
                if not revisions or page["pageid"] in seen:
                    continue
                revision = revisions[0]
                text = revision["slots"]["main"].get("content", "")
                if len(text) < minimum or "{{disambig" in text.lower():
                    continue
                body = render(text)
                body = body.split("\n## 参考文献\n", 1)[0].split("\n## 參考文獻\n", 1)[0].strip()
                length = len(body.encode("utf-16-le")) // 2
                if length <= minimum:
                    continue
                page_id, revision_id = page["pageid"], revision["revid"]
                seen.add(page_id)
                title = page["title"]
                url = f"https://zh.wikipedia.org/wiki/{quote(title.replace(' ', '_'), safe='')}"
                yield {
                    "id": f"zhwiki:{page_id}",
                    "title": title,
                    "body": body,
                    "source": "zhwiki",
                    "url": url,
                    "author": "中文维基百科贡献者",
                    "license": "CC BY-SA 4.0",
                    "license_url": LICENSE_URL,
                    "category": category,
                    "kind": "百科条目",
                    "date": revision["timestamp"],
                    "version": str(revision_id),
                    "credits": [{
                        "author": "中文维基百科贡献者",
                        "url": f"https://zh.wikipedia.org/w/index.php?curid={page_id}&action=history",
                        "license": "CC BY-SA 4.0",
                        "license_url": LICENSE_URL,
                        "revision_url": f"https://zh.wikipedia.org/w/index.php?oldid={revision_id}",
                        "changes": "从维基文本提取正文并转换为 Markdown。移除图片、地图、表格、导航模板和脚注。",
                    }],
                }


def wikibooks_articles(dump, extra_category=None, minimum=8000):
    """Use curated full chapters from the official zh Wikibooks XML dump."""
    learner_chapters = {
        "學習", "記憶", "語言與思考", "語言與思考/思考", "語言與思考/語言",
        "感覺與知覺", "感覺與知覺/感覺系統", "心理學研究法", "意象",
        "記憶/長期記憶", "智力/智力理論",
    }
    allowed_language = re.compile(
        r"^(捷克語/菜鳥課程/[89]\.|捷克語/菜鳥課程/1[01]\.|"
        r"满语/第11节课|英語/构词法与词源故事|英语/构词法与词源故事|"
        r"英语/常用英语词语辨析105组|日语/文法/|福州語/(?:名詞|數字))"
    )
    with bz2.open(dump, "rb") as stream:
        root = None
        for event, page in ET.iterparse(stream, events=("start", "end")):
            if root is None:
                root = page
            if event != "end" or page.tag.rsplit("}", 1)[-1] != "page":
                continue
            title = page.findtext("{*}title", "")
            is_cognitive = title.startswith("超普通心理学/") and title.split("/", 1)[1] in learner_chapters
            category = (extra_category(title) if extra_category else
                        "认知与学习" if is_cognitive else "语言文化" if allowed_language.match(title) else None)
            if page.findtext("{*}ns") == "0" and category and page.find("{*}redirect") is None:
                raw = page.findtext("{*}revision/{*}text", "")
                if len(raw) > minimum:
                    body = render(raw)
                    if len(body.encode("utf-16-le")) // 2 > minimum:
                        page_id, revision_id = page.findtext("{*}id"), page.findtext("{*}revision/{*}id")
                        url = f"https://zh.wikibooks.org/wiki/{quote(title.replace(' ', '_'), safe='/')}"
                        yield {
                            "id": f"zhwikibooks:{page_id}",
                            "title": title,
                            "body": body,
                            "source": "zhwikibooks",
                            "url": url,
                            "author": "中文维基教科书贡献者",
                            "license": "CC BY-SA 4.0",
                            "license_url": LICENSE_URL,
                            "category": category,
                            "kind": "开放教材章节",
                            "date": page.findtext("{*}revision/{*}timestamp", ""),
                            "version": revision_id,
                            "credits": [{
                                "author": "中文维基教科书贡献者",
                                "url": f"https://zh.wikibooks.org/w/index.php?curid={page_id}&action=history",
                                "license": "CC BY-SA 4.0",
                                "license_url": LICENSE_URL,
                                "revision_url": f"https://zh.wikibooks.org/w/index.php?oldid={revision_id}",
                                "changes": "从维基文本提取并转换为 Markdown。移除图片、表格、导航模板和脚注。",
                            }],
                        }
            root.clear()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cached-only", action="store_true")
    parser.add_argument("--cache", type=Path, default=LOCAL / "raw/books/wikipedia")
    parser.add_argument("--wikibooks-dump", type=Path, default=LOCAL / "raw/books/dump.xml.bz2",
                        help="Optional offline dump from https://dumps.wikimedia.org/zhwikibooks/latest/")
    parser.add_argument("--output", type=Path, default=LOCAL / "input/books.jsonl")
    args = parser.parse_args()
    args.cache.mkdir(parents=True, exist_ok=True)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    if not args.cached_only and not args.wikibooks_dump.exists():
        args.wikibooks_dump.parent.mkdir(parents=True, exist_ok=True)
        dump = args.wikibooks_dump.with_suffix(".part")
        url = "https://dumps.wikimedia.org/zhwikibooks/latest/zhwikibooks-latest-pages-articles.xml.bz2"
        request = Request(url, headers={"User-Agent": "ZhiguangLocalCorpus/1.0 (offline research fixture)"})
        with urlopen(request, timeout=60) as response, dump.open("wb") as handle:
            shutil.copyfileobj(response, handle)
        dump.replace(args.wikibooks_dump)
    temporary = args.output.with_suffix(".tmp")
    counts = Counter()
    with temporary.open("w", encoding="utf-8") as output:
        chapters = wikibooks_articles(args.wikibooks_dump) if args.wikibooks_dump.exists() else ()
        for row in chain(articles(args.cache, args.cached_only), chapters):
            count = len(row["body"].encode("utf-16-le")) // 2
            counts[(row["category"], ">32000" if count > 32000 else "8001–32000")] += 1
            output.write(json.dumps(row, ensure_ascii=False) + "\n")
    if not counts:
        temporary.unlink()
        parser.error("No articles matched the selection criteria")
    temporary.replace(args.output)
    print(dict(sorted(counts.items())))


if __name__ == "__main__":
    main()
