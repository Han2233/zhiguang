"""Small synthetic boundary and failure tests. Does not read the private corpus."""
import random
import unittest

from build import bucket, choose, clean, deduplicate, reject, units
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
