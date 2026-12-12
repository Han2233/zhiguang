import test from "node:test";
import assert from "node:assert/strict";
import { appendPosts, filterPublic, popularFirst } from "../src/pages/discovery.ts";

test("guest results match Java next to Chinese text but exclude JavaScript", () => {
  const posts = [{ title: "学习Java入门" }, { tags: ["JavaScript"] }, { description: "写 Java 代码" }];
  assert.deepEqual(filterPublic(posts, " JAVA "), [posts[0], posts[2]]);
  assert.deepEqual(filterPublic(posts, "JavaScript"), [posts[1]]);
});

test("search checks tags, summaries and titles literally, including punctuation", () => {
  const posts = [{ tags: ["c++"] }, { description: "CSS 与网格布局" }, { title: "校园声音地图" }];
  assert.deepEqual(filterPublic(posts, "C++"), [posts[0]]);
  assert.deepEqual(filterPublic(posts, "布局"), [posts[1]]);
  assert.deepEqual(filterPublic(posts, "声音地图"), [posts[2]]);
  assert.deepEqual(filterPublic(posts, ".*"), []);
  assert.deepEqual(filterPublic(posts, " "), []);
});

test("non-public entries are ineligible even if returned by the public feed", () => {
  const posts = ["public", "private", "unlisted", "followers", "school"].map(visible => ({visible, title:"读书"}));
  assert.deepEqual(filterPublic(posts, "读书"), [posts[0]]);
});

test("an overlapping page preserves adjacent 18-digit IDs and the first copy", () => {
  const first = { id: "390159932374257664", liked: true };
  const next = { id: "390159932374257665" };
  const previous = [first];
  assert.deepEqual(appendPosts(previous, [{ ...first, liked: false }, next, next]), [first, next]);
  assert.deepEqual(previous, [first]);
});

test("rank by likes, then favorites, retaining publication order on ties", () => {
  const posts = [{ likeCount:3 },{ likeCount:3, favoriteCount:4 },{ likeCount:4 },{ likeCount:3 },{}];
  assert.deepEqual([...posts].sort(popularFirst), [posts[2],posts[1],posts[0],posts[3],posts[4]]);
});
