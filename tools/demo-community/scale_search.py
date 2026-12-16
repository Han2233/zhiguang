"""Bulk add published test articles to the existing Zhiguang keyword index."""

import gzip
import json
from datetime import UTC, datetime

import requests

INDEX = "zhiguang_content_index"
STABLE_FIELDS = ("content_id", "author_id", "status", "title", "body", "publish_time")


def _array(value):
    return json.loads(value) if isinstance(value, str) else (value or [])


def _document(row, naive_timezone):
    if row.get("status") != "published" or row.get("visible") != "public":
        raise ValueError(f"Article {row['id']} is not public and published")
    when = row["publish_time"]
    if isinstance(when, datetime):
        if when.tzinfo is None:
            when = when.replace(tzinfo=naive_timezone)
        when = int(when.timestamp() * 1000)
    if not isinstance(when, int):
        raise TypeError("publish_time must be a datetime or epoch milliseconds")
    if not row["body"].strip() or not row["title"].strip():
        raise ValueError(f"Missing title or body for article {row['id']}")
    return {
        "content_id": int(row["id"]),
        "content_type": row.get("type") or "image_text",
        "title": row["title"],
        "title_suggest": row["title"],
        "description": row["description"],
        "author_id": int(row["user_id"]),
        "author_nickname": row["author_nickname"],
        "author_avatar": row.get("author_avatar"),
        "author_tag_json": row.get("author_tag_json"),
        "publish_time": when,
        "status": "published",
        "tags": _array(row.get("tags"))
        or ([row["category"]] if row.get("category") else []),
        "img_urls": _array(row.get("img_urls")),
        "is_top": row.get("is_top", False),
        "body": row["body"],
        "like_count": int(row.get("like_count", 0)),
        "favorite_count": int(row.get("favorite_count", 0)),
        "view_count": int(row.get("view_count", 0)),
    }


class SearchIndex:
    def __init__(self, es_config, naive_timezone=UTC):
        uris = es_config["uris"]
        uri = uris.split(",")[0] if isinstance(uris, str) else uris[0]
        self.url = uri.strip().rstrip("/") + "/" + INDEX
        self.naive_timezone = naive_timezone
        self.session = requests.Session()
        self.session.trust_env = (
            False  # Match the direct connection used by the Java service.
        )
        if es_config.get("username"):
            self.session.auth = (es_config["username"], es_config.get("password") or "")
        mapping = self._request("GET", "/_mapping")
        if len(mapping) != 1:
            raise RuntimeError("Expected a single existing Zhiguang search index")
        fields = next(iter(mapping.values()))["mappings"]["properties"]
        if (
            fields.get("title_suggest", {}).get("type") != "completion"
            or fields.get("body", {}).get("type") != "text"
        ):
            raise RuntimeError("Search index mapping does not match the application")

    def _request(self, method, path, **kwargs):
        try:
            response = self.session.request(
                method,
                self.url + path,
                timeout=(12, 180),
                allow_redirects=False,
                **kwargs,
            )
        except requests.RequestException:
            raise RuntimeError(f"Search index transport failed during {path}") from None
        if not response.ok or response.is_redirect:
            raise RuntimeError(
                f"Search index returned HTTP {response.status_code} during {path}"
            )
        return response.json()

    def upsert(self, rows, max_docs=100, max_bytes=3_000_000):
        """Create missing documents and verify every ID. Identical existing content is reusable."""
        if max_docs < 1 or max_bytes < 1:
            raise ValueError("Batch limits must be positive")
        documents = [_document(row, self.naive_timezone) for row in rows]
        if len({doc["content_id"] for doc in documents}) != len(documents):
            raise ValueError("Duplicate imported article IDs")
        batch = []
        size = 0
        counts = {"created": 0, "existing": 0, "verified": 0}
        for doc in documents:
            action = json.dumps({"create": {"_id": str(doc["content_id"])}})
            entry = (action + "\n" + json.dumps(doc, ensure_ascii=False) + "\n").encode(
                "utf-8"
            )
            if len(entry) > max_bytes:
                raise ValueError(
                    f"Search article {doc['content_id']} exceeds the bulk limit"
                )
            if batch and (len(batch) == max_docs or size + len(entry) > max_bytes):
                self._write(batch, counts)
                batch = []
                size = 0
            batch.append((doc, entry))
            size += len(entry)
        if batch:
            self._write(batch, counts)
        return counts

    def _write(self, batch, counts):
        payload = b"".join(entry for _, entry in batch)
        result = self._request(
            "POST",
            "/_bulk?refresh=wait_for",
            data=gzip.compress(payload, compresslevel=4),
            headers={
                "Content-Type": "application/x-ndjson",
                "Content-Encoding": "gzip",
            },
        )
        items = result["items"]
        if len(items) != len(batch):
            raise RuntimeError("Wrong number of search bulk results")
        for (document, _), item in zip(batch, items):
            operation = item["create"]
            status = operation["status"]
            if operation.get("_id") != str(document["content_id"]) or status not in (
                201,
                409,
            ):
                raise RuntimeError(
                    f"Search write failed for article {document['content_id']} (status {status})"
                )
            counts["created" if status == 201 else "existing"] += 1

        counts["verified"] += self._verify_documents([doc for doc, _ in batch])

    def verify(self, rows, max_docs=100):
        """Read back indexed metadata and full text by ID, raising on any mismatch."""
        if max_docs < 1:
            raise ValueError("Batch limit must be positive")
        docs = [_document(row, self.naive_timezone) for row in rows]
        return sum(
            self._verify_documents(docs[i : i + max_docs])
            for i in range(0, len(docs), max_docs)
        )

    def _verify_documents(self, expected_documents):
        ids = [str(doc["content_id"]) for doc in expected_documents]
        documents = self._request(
            "POST",
            "/_mget",
            params={"_source_includes": ",".join(STABLE_FIELDS)},
            json={"ids": ids},
        )["docs"]
        existing = {
            entry["_id"]: entry.get("_source", {})
            for entry in documents
            if entry.get("found")
        }
        for expected in expected_documents:
            current = existing.get(str(expected["content_id"]), {})
            if any(current.get(field) != expected[field] for field in STABLE_FIELDS):
                raise RuntimeError(
                    f"Search verification failed for article {expected['content_id']}"
                )
        return len(expected_documents)
