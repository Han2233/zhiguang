"""Offline regression tests for the Zhiguang bulk community import."""

import gzip
import json
from datetime import UTC
from hashlib import sha256
from io import BytesIO
from unittest import TestCase
from unittest.mock import Mock, patch

import scale_site
from bench_site import summarize
from scale_activity import activity_plan, follow_pairs
from scale_search import SearchIndex


def source(article_id, kind):
    body = "原文第一段。\n\n这里保留原文的换行。"
    return {
        "id": article_id,
        "body": body,
        "sha256": sha256(body.encode()).hexdigest(),
        "kind": kind,
        "category": "居家",
        "title": article_id,
        "author": "作者\n[原笔名]",
        "url": "https://example.org/中文",
        "license": "CC BY-SA",
        "license_url": "https://example.org/license",
        "credits": [{"author": "[编辑]", "url": "https://example.org/editor"}] * 2,
    }


class TimelineTest(TestCase):
    def test_sort_and_preserve_source_and_clean_credit(self):
        entries = [
            source("百科", "百科条目"),
            source("文化", "文化故事"),
            source("教程", "生活指南"),
        ]
        snapshot = "".join(
            json.dumps(row, ensure_ascii=False) + "\n" for row in entries
        ).encode()
        corpus = Mock()
        corpus.open.return_value = BytesIO(snapshot)
        with patch.multiple(scale_site, TOTAL=3, SNAPSHOT=sha256(snapshot).hexdigest()):
            rows = list(scale_site.timeline(corpus))
        self.assertEqual([r["title"] for r in rows], ["教程", "文化", "百科"])
        self.assertEqual(
            sorted((r["publish_time"] for r in rows), reverse=True),
            [r["publish_time"] for r in rows],
        )
        self.assertTrue(rows[0]["body"].startswith(entries[-1]["body"] + "\n\n---\n\n"))
        self.assertIn("作者  原笔名", rows[0]["body"])
        self.assertNotIn("[原笔名]", rows[0]["footer"])
        self.assertEqual(
            rows[0]["footer"].count("[编辑](https://example.org/editor)"), 1
        )
        self.assertIn(
            "[原文](https://example.org/%E4%B8%AD%E6%96%87)", rows[0]["footer"]
        )
        self.assertIn("[CC BY-SA](https://example.org/license)", rows[0]["footer"])
        self.assertEqual(rows[0]["sha"], sha256(rows[0]["body"].encode()).hexdigest())
        recovered = snapshot[rows[0]["offset"] : rows[0]["offset"] + rows[0]["size"]]
        self.assertEqual(json.loads(recovered), entries[-1])

    def test_reject_unsafe_attribution_link(self):
        entry = dict(source("教程", "生活指南"), url="javascript:alert(0)")
        with self.assertRaisesRegex(RuntimeError, "attribution URL"):
            scale_site.attribution(entry)


class ActivityTest(TestCase):
    def test_deterministic_per_post_across_batches_and_reruns(self):
        users = list(range(1, 101))
        docs = [
            {
                "id": p,
                "user_id": p % 100 + 1,
                "kind": "百科条目" if p % 3 else "生活指南",
            }
            for p in range(300)
        ]
        seed = "test-community"
        full = list(activity_plan(docs, users, seed))
        chunks = [
            out
            for batch in (docs[:10], docs[10:200], docs[200:])
            for out in activity_plan(batch, users, seed)
        ]
        self.assertEqual(full, chunks)
        self.assertEqual(full, list(activity_plan(docs, users, seed)))
        edges = follow_pairs(users, seed)
        self.assertEqual(edges, follow_pairs(users, seed))
        self.assertGreater(len(edges), 100)
        self.assertTrue(any((b, a) in set(edges) for a, b in edges))
        self.assertTrue(all(a != b and a in users and b in users for a, b in edges))
        self.assertTrue(any(likes and comment for _, likes, _, comment, _ in full))
        self.assertTrue(
            all(
                set(likes + favs) <= set(users) - {post["user_id"]}
                for post, likes, favs, _, _ in full
            )
        )


class SearchIndexTest(TestCase):
    def setup_index(self, **overrides):
        index = SearchIndex.__new__(SearchIndex)
        index.naive_timezone = UTC
        row = {
            "id": 481,
            "user_id": 900,
            "status": "published",
            "visible": "public",
            "title": "收纳",
            "body": "完整原文",
            "description": "摘要",
            "author_nickname": "测试读者",
            "publish_time": 1760000000000,
        }
        return index, dict(row, **overrides)

    def test_bulk_conflict_reuses_only_identical_document(self):
        for conflicting_field in (None, "body", "status", "author_id"):
            with self.subTest(conflicting_field=conflicting_field):
                index, row = self.setup_index()
                stored = {}

                def respond(
                    method,
                    path,
                    *,
                    stored=stored,
                    conflicting_field=conflicting_field,
                    **kwargs,
                ):
                    self.assertEqual(method, "POST")
                    if path.startswith("/_bulk"):
                        action, doc = map(
                            json.loads, gzip.decompress(kwargs["data"]).splitlines()
                        )
                        self.assertEqual(action, {"create": {"_id": "481"}})
                        stored.update(doc)
                        if conflicting_field:
                            stored[conflicting_field] = "changed"
                        return {"items": [{"create": {"_id": "481", "status": 409}}]}
                    self.assertEqual(path, "/_mget")
                    self.assertEqual(kwargs["json"], {"ids": ["481"]})
                    return {"docs": [{"_id": "481", "found": True, "_source": stored}]}

                index._request = Mock(side_effect=respond)
                if conflicting_field:
                    with self.assertRaisesRegex(RuntimeError, "verification failed"):
                        index.upsert([row])
                else:
                    self.assertEqual(
                        index.upsert([row]),
                        {"created": 0, "existing": 1, "verified": 1},
                    )
                self.assertEqual(index._request.call_count, 2)

    def test_nonpublic_or_draft_never_reaches_bulk(self):
        for override in ({"visible": "private"}, {"status": "draft"}):
            index, row = self.setup_index(**override)
            index._request = Mock()
            with self.assertRaisesRegex(ValueError, "not public and published"):
                index.upsert([row])
            index._request.assert_not_called()


class BenchmarkTest(TestCase):
    def test_failed_first_or_repeat_samples_remain_in_output(self):
        samples = [
            {"error": "cold timeout", "ms": 5000},
            {"ms": 100},
            {"error": "bad payload", "ms": 200},
            {"ms": 20},
        ]
        result = summarize(samples)
        self.assertEqual(result["repeat_success"], 2)
        self.assertEqual(result["repeat_total"], 3)
        self.assertEqual(result["repeat_p50_ms"], 60)
        self.assertEqual(result["repeat_p95_ms"], 100)
        self.assertEqual(result["first_sample"], samples[0])
        self.assertEqual(result["samples"], samples)
        invalid = summarize(samples[:1] + samples[2:3])
        self.assertEqual(invalid["repeat_success"], 0)
        self.assertIsNone(invalid["repeat_p95_ms"])


class ResumeTest(TestCase):
    def test_keeps_unconfirmed_boundaries_when_extending_target(self):
        state = {
            "complete": 25,
            "batches": [{"start": 0, "end": 25}, {"start": 100, "end": 175}],
            "ranges": [[25, 100], [175, 200]],
        }
        expected = [[25, 100], [175, 200], [200, 250], [250, 265]]
        self.assertEqual(scale_site.plan_ranges(state, 265, 50), expected)
        self.assertEqual(scale_site.plan_ranges(state, 265, 15), expected)

    def test_rejects_gaps_and_overlaps(self):
        for start in (24, 26):
            with self.subTest(start=start), self.assertRaises(RuntimeError):
                scale_site.plan_ranges(
                    {
                        "complete": 25,
                        "batches": [{"start": 0, "end": 25}],
                        "ranges": [[start, 100]],
                    },
                    100,
                    50,
                )

    def test_repeating_finished_target_does_no_work(self):
        state = {"complete": 25, "batches": [{"start": 0, "end": 25}]}
        self.assertEqual(scale_site.plan_ranges(state, 25, 10), [])
