"""Small synthetic boundary and failure tests. Does not read the private corpus."""
import json
from pathlib import Path
import random
from tempfile import TemporaryDirectory
import unittest

from build import bucket, choose, clean, deduplicate, reject, units
from collect_social_topics import classify, convert, refilter
from passages import split, tokenize


class CorpusTest(unittest.TestCase):
    def test_offsets(self):
        for text in ["春" * 799 + "🌱" + "秋" * 800, "🍄" * 20_000, "# 概览\n## 限制\n" + "🚂甲" * 20_000,
                     "甲" * 32000 + "尾部", "## 标题\n\n" + "甲\n" * 400 + "\n### 结尾\n" + "🧁" * 350]:
            raw = text.encode("utf-16-le")
            last = 0
            for start, stop, _, body in split(text):
                self.assertTrue(0 <= start <= last < stop <= start + 800)
                self.assertEqual(body.encode("utf-16-le"), raw[start * 2:stop * 2])
                last = stop
            self.assertEqual(last * 2, len(raw))

    def test_short_headings(self):
        sections = list(split("## 前\n甲\n## 后\n乙"))
        self.assertEqual([part[2] for part in sections], ["前", "后"])

    def test_quota_failure(self):
        self.assertEqual([bucket(n) for n in (1000, 1001, 8000, 8001, 32000, 32001)], [0, 1, 1, 2, 2, 3])
        with self.assertRaisesRegex(ValueError, "Bucket"):
            choose([])

    def test_normalized_and_near_duplicates(self):
        rng = random.Random(2026)
        text = "".join(chr(rng.randrange(0x4e00, 0x8fff)) for _ in range(1300))
        inputs = [text, text + "！", "编者按" + text[15:], text[::-1]]
        candidates = [
            dict(id=str(i), url=f"https://example.org/{i}", body=b, units=units(b))
            for i, b in enumerate(inputs)
        ]
        kept, skipped = deduplicate(candidates)
        self.assertEqual(len(kept), 2)
        self.assertEqual(skipped, {"near duplicate": 1, "identity or body": 1})

    def test_new_copy_cannot_displace_reference_article(self):
        original = dict(id="old", url="https://example.org/old", body="甲乙" * 300, units=600)
        longer = dict(id="new", url="https://example.org/new", body=original["body"] + "。", units=601)
        kept, skipped = deduplicate([original], [longer])
        self.assertEqual(kept, [original])
        self.assertEqual(skipped["identity or body"], 1)

    def test_social_duplicates_do_not_replace_prior_expansion(self):
        old = dict(id="base", url="https://example.org/base", body="庚辛" * 80, units=160)
        copy = dict(id="social", url="https://example.org/social", body=old["body"] + "。", units=161)
        kept, skipped = deduplicate([], [old], [copy])
        self.assertEqual(kept, [old])
        self.assertEqual(skipped["identity or body"], 1)

    def test_interests_use_context(self):
        for title, lead in [("五卅运动", "一場政治运动。"), ("自由软件运动", "軟件開發。"),
                            ("陽光花園", "這是一個私人屋苑。"), ("铁道电动车组", "铁路车辆。"),
                            ("貓", "《貓》是一部音樂電影。"), ("小狗", "可以指以下事物。")]:
            self.assertIsNone(classify(title, lead), title)
        self.assertEqual(classify("拿鐵咖啡", "拿鐵咖啡是咖啡飲品。"), "咖啡与饮食文化")
        self.assertEqual(classify("戶外露營", "在戶外搭帳篷。"), "运动户外")
        self.assertEqual(classify("某某牌", "是服饰店創辦的服裝品牌。"), "穿搭配饰")

    def test_interest_credits_and_refilter(self):
        raw = dict(id=123, title="烘焙", text="測試烘焙的材料與過程。" * 50 + "\n參考資料\n略",
                   url="https://zh.wikipedia.org/wiki/123")
        item = convert(raw, 0)
        self.assertNotIn("參考資料", item["body"])
        self.assertIn("curid=123", item["credits"][0]["url"])
        with TemporaryDirectory() as folder:
            path = Path(folder) / "input.jsonl"
            path.write_text(json.dumps(item) + "\n", encoding="utf-8")
            self.assertEqual(list(refilter(path)), [item])

    def test_missing_provenance_and_contact(self):
        row = dict(title="示例", source="fixture", body="测试地址 abc@example.org")
        clean(row)
        self.assertEqual(row["redactions"], 1)
        self.assertNotIn("example.org", row["body"])
        self.assertEqual(reject(row), "missing provenance")

    def test_search(self):
        self.assertEqual(tokenize("ＡPP，机场"), "app 机 场")


if __name__ == "__main__":
    unittest.main()
