import { useEffect, useState } from "react";
import AppLayout from "@/components/layout/AppLayout";
import MainHeader from "@/components/layout/MainHeader";
import CourseCard from "@/components/cards/CourseCard";
import LikeFavBar from "@/components/common/LikeFavBar";
import { knowpostService } from "@/services/knowpostService";
import type { FeedItem } from "@/types/knowpost";
import AuthStatus from "@/features/auth/AuthStatus";
import { useAuth } from "@/context/AuthContext";
import styles from "./HomePage.module.css";

const FEED_TIMEOUT_MS = 45_000;

const HomeFeed = () => {
  const [items, setItems] = useState<FeedItem[]>([]);
  const [request, setRequest] = useState({ page: 1 });
  const [hasMore, setHasMore] = useState(false);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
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
        setItems(previous => {
          if (request.page === 1) return resp.items;
          const seen = new Set(previous.map(item => item.id));
          return [...previous, ...resp.items.filter(item => !seen.has(item.id))];
        });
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
  }, [request]);

  return (
    <AppLayout
      header={
        <MainHeader
          headline="知光 · 让思想有温度，让知识会发光"
          rightSlot={<AuthStatus />}
        />
      }
    >
      {error ? <div role="alert">{error}</div> : null}
      <div className={styles.masonry}>
        {items.map(item => (
          <div key={item.id} className={styles.masonryItem}>
            <CourseCard
              id={item.id}
              title={item.title}
              summary={item.description ?? ""}
              tags={item.tags ?? []}
              authorTags={(() => {
                try {
                  return item.tagJson ? (JSON.parse(item.tagJson) as unknown[]).filter((t) => typeof t === "string") as string[] : [];
                } catch {
                  return [];
                }
              })()}
              teacher={{ name: item.authorNickname, avatarUrl: item.authorAvatar ?? item.authorAvator }}
              coverImage={item.coverImage}
              to={`/post/${item.id}`}
              footerExtra={<LikeFavBar entityId={item.id} compact initialCounts={{ like: item.likeCount ?? 0, fav: item.favoriteCount ?? 0 }} initialState={{ liked: item.liked, faved: item.faved }} />}
            />
          </div>
        ))}
        {loading ? <div className={styles.masonryItem}><div>加载中…</div></div> : null}
        {!error && !loading && items.length === 0 ? (
          <div className={styles.masonryItem}><div>暂无内容</div></div>
        ) : null}
      </div>
      {(hasMore || error) && (
        <button
          type="button"
          className="ghost-button"
          disabled={loading}
          onClick={() => setRequest({ page: error ? request.page : request.page + 1 })}
        >
          {error ? "重试" : "加载更多"}
        </button>
      )}
    </AppLayout>
  );
};

const HomePage = () => {
  const { user } = useAuth();
  return <HomeFeed key={user?.id ?? "guest"} />;
};

export default HomePage;
