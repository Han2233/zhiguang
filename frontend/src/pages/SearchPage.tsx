import { useEffect, useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import AppLayout from "@/components/layout/AppLayout";
import MainHeader from "@/components/layout/MainHeader";
import { appendPosts, filterPublic } from "./discovery";
import { useFeed } from "./useFeed";
import SearchBar from "@/components/common/SearchBar";
import styles from "./SearchPage.module.css";
import { searchService } from "@/services/searchService";
import type { FeedItem } from "@/types/knowpost";
import FeedCard from "@/components/cards/FeedCard";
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
        setItems(previous => appendPosts(request.after ? previous : [], result.items));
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
  const guestFeed = useFeed(!signedIn && !!term, true);
  const results = signedIn ? items : filterPublic(guestFeed.items, term);
  const busy = signedIn ? loading : guestFeed.loading;
  const problem = signedIn ? error : guestFeed.error;
  const more = signedIn ? nextAfter : guestFeed.hasMore;

  return (
    <AppLayout>
      <section className={styles.shell}>
        <MainHeader headline="搜索知文" />
        <SearchBar
          placeholder="搜索知文、话题…"
          value={q}
          suggestions={signedIn && q.trim() !== term ? suggestions : undefined}
          suggestLoading={suggestLoading}
          onSuggestionClick={submit}
          onChange={setQ}
          onSubmit={() => submit(q)}
        />
        <div className={styles.suggestions}>
          <span>试试搜索</span>
          {["Java", "CSS", "摄影", "城市步行", "阅读", "早八早餐"].map(keyword => (
            <button key={keyword} onClick={() => submit(keyword)}>{keyword}</button>
          ))}
        </div>
        {!signedIn && <p className={styles.hint}>
          可搜索公开知文的标题、摘要和标签。<Link to="/login" state={{ from: returnAfterLogin }}>登录</Link>后可搜索全文。
        </p>}
        {term && <div className={styles.results}>
          <div className={styles.status} role="status">
            {results.length > 0 && <span>已显示 {results.length} 篇知文</span>}
            {busy ? <span>搜索中…</span> : !problem && !results.length && !more && "没找到相关知文，试试更短的词。"}
          </div>
          <div className={feedStyles.list}>
            {results.map(item => <FeedCard key={item.id} item={item} layout="horizontal" />)}
          </div>
          {problem && <p role="alert">{problem}</p>}
          {!busy && (more || problem) && (
            <button className="ghost-button" type="button" onClick={signedIn ?
              () => setRequest(error ? { ...request } : { after: nextAfter ?? undefined }) : guestFeed.loadMore}>
              {problem ? "重试" : "加载更多"}
            </button>
          )}
        </div>}
      </section>
    </AppLayout>
  );
};

export default SearchPage;
