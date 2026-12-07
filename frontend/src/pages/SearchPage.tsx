import { useEffect, useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import AppLayout from "@/components/layout/AppLayout";
import MainHeader from "@/components/layout/MainHeader";
import SectionHeader from "@/components/common/SectionHeader";
import SearchBar from "@/components/common/SearchBar";
import AuthStatus from "@/features/auth/AuthStatus";
import styles from "./SearchPage.module.css";
import { searchService } from "@/services/searchService";
import type { FeedItem } from "@/types/knowpost";
import CourseCard from "@/components/cards/CourseCard";
import LikeFavBar from "@/components/common/LikeFavBar";
import feedStyles from "./HomePage.module.css";
import { useAuth } from "@/context/AuthContext";

const SearchPage = () => {
  const { tokens, user } = useAuth();
  const [params, setParams] = useSearchParams();
  const term = (params.get("q") ?? "").trim();
  const signedIn = !!tokens;
  return (
    <SearchView
      key={JSON.stringify([signedIn, user?.id, term])}
      term={term}
      signedIn={signedIn}
      onSubmit={q => setParams({ q })}
    />
  );
};

type SearchViewProps = {
  term: string;
  signedIn: boolean;
  onSubmit: (q: string) => void;
};

const SearchView = ({ term, signedIn, onSubmit }: SearchViewProps) => {
  const [q, setQ] = useState(term);
  const [items, setItems] = useState<FeedItem[]>([]);
  const [nextAfter, setNextAfter] = useState<string | null>(null);
  const [request, setRequest] = useState<{ after?: string }>({});
  const [loading, setLoading] = useState(signedIn && !!term);
  const [error, setError] = useState("");
  const [suggestions, setSuggestions] = useState<string[]>([]);
  const [suggestLoading, setSuggestLoading] = useState(false);

  useEffect(() => {
    if (!signedIn || !term) return;
    const controller = new AbortController();
    const { signal } = controller;
    setLoading(true);
    setError("");
    searchService.query({ q: term, after: request.after }, signal)
      .then(result => {
        if (signal.aborted) return;
        setItems(previous => request.after ? [...previous, ...result.items] : result.items);
        setNextAfter(result.hasMore ? result.nextAfter : null);
      })
      .catch(() => {
        if (!signal.aborted) setError("搜索失败，请重试");
      })
      .finally(() => {
        if (!signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, [signedIn, term, request]);

  useEffect(() => {
    const prefix = q.trim();
    setSuggestions([]);
    if (!signedIn || !prefix || prefix === term) {
      setSuggestLoading(false);
      return;
    }
    const controller = new AbortController();
    const { signal } = controller;
    setSuggestLoading(true);
    const timer = window.setTimeout(() => {
      searchService.suggest(prefix, 10, signal)
        .then(result => {
          if (!signal.aborted) setSuggestions(result.items);
        })
        .catch(() => {})
        .finally(() => {
          if (!signal.aborted) setSuggestLoading(false);
        });
    }, 300);
    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [q, term, signedIn]);

  const submit = (value: string) => {
    const keyword = value.trim();
    if (!keyword) return;
    if (keyword === term) {
      setQ(keyword);
      setRequest({});
    } else {
      onSubmit(keyword);
    }
  };

  const returnAfterLogin = q.trim() ? `/search?${new URLSearchParams({ q: q.trim() })}` : "/search";
  let subtitle: string | undefined = "请输入关键词后搜索";
  if (!signedIn) subtitle = undefined;
  else if (loading) subtitle = "加载中…";
  else if (error) subtitle = error;
  else if (items.length > 0) subtitle = `已显示 ${items.length} 条`;
  else if (term) subtitle = "未找到匹配的知文";

  return (
    <AppLayout
      header={
        <MainHeader
          headline="搜索你想学习的知识"
          subtitle="输入关键词，查找相关知文"
          rightSlot={<AuthStatus />}
        >
          <SearchBar
            placeholder="搜索你想学习的知识..."
            value={q}
            suggestions={signedIn && q.trim() !== term ? suggestions : undefined}
            suggestLoading={suggestLoading}
            onSuggestionClick={submit}
            onChange={setQ}
            onSubmit={() => submit(q)}
          />
        </MainHeader>
      }
    >
      <>
        {!signedIn && (
          <div className={styles.loginHint}>
            搜索知文需要登录。
            <Link to="/login" state={{ from: returnAfterLogin }}>前往登录</Link>
          </div>
        )}
        <SectionHeader title="搜索结果" subtitle={subtitle} />
        <div className={feedStyles.masonry}>
          {items.map(item => (
            <div key={item.id} className={feedStyles.masonryItem}>
              <CourseCard
                id={item.id}
                title={item.title}
                summary={item.description ?? ""}
                tags={item.tags ?? []}
                isTop={item.isTop}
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
        </div>
        {(nextAfter || error) && (
          <button
            className={styles.loadMoreBtn}
            type="button"
            disabled={loading}
            onClick={() => setRequest(error ? { ...request } : { after: nextAfter ?? undefined })}
          >
            {error ? "重试" : "加载更多"}
          </button>
        )}
      </>
    </AppLayout>
  );
};

export default SearchPage;
