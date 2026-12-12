import { appendPosts } from "./discovery";
import { useEffect, useState } from "react";
import { knowpostService } from "@/services/knowpostService";
import type { FeedItem } from "@/types/knowpost";

const FEED_TIMEOUT_MS = 45_000;

// 首页和访客搜索共用公开列表。筛选时最多自动读取三页，之后仍由用户手动翻页。
export function useFeed(enabled = true, filterActive = false) {
  const [items, setItems] = useState<FeedItem[]>([]);
  const [request, setRequest] = useState({ page: 1 });
  const [hasMore, setHasMore] = useState(false);
  const [loading, setLoading] = useState(enabled);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!enabled) return;
    const controller = new AbortController();
    const { signal } = controller;
    setLoading(true);
    setError(null);
    const timeout = window.setTimeout(() => {
      controller.abort();
      setError("等待文章列表超时，请重试。");
      setLoading(false);
    }, FEED_TIMEOUT_MS);

    const run = async () => {
      if (signal.aborted) return;
      try {
        const resp = await knowpostService.feed(request.page, 20, signal);
        if (signal.aborted) return;
        setItems(previous => appendPosts(request.page === 1 ? [] : previous, resp.items));
        setHasMore(resp.hasMore);
      } catch (err) {
        if (!signal.aborted) setError(err instanceof Error ? err.message : "加载文章列表失败，请重试。");
      } finally {
        window.clearTimeout(timeout);
        if (!signal.aborted) setLoading(false);
      }
    };
    // StrictMode 会立即清理第一次挂载，让它在向服务器发请求前退出。
    queueMicrotask(run);
    return () => {
      window.clearTimeout(timeout);
      controller.abort();
    };
  }, [request, enabled]);

  const extending = enabled && filterActive && hasMore && !error && request.page < 3;
  useEffect(() => {
    if (!loading && extending) {
      setLoading(true);
      setRequest({ page: request.page + 1 });
    }
  }, [loading, extending, request.page]);

  return {
    items, hasMore, error, loading: loading || extending,
    loadMore: () => setRequest({ page: error ? request.page : request.page + 1 })
  };
}
