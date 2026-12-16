import { useEffect, useState } from "react";
import { Link, useLocation, useSearchParams } from "react-router-dom";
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
import SearchAssistantPanel from "./SearchAssistantPanel";
import { loadOverview, OVERVIEW_LIMIT, overviewScope } from "./searchOverview";
import { assistantOwner, consumeLoginDraft, readLoginDraft, readOpenCitation, type SelectedPost } from "./searchAssistantSession";

const SearchPage = () => {
  const { tokens, user } = useAuth();
  const location = useLocation();
  const [params, setParams] = useSearchParams();
  const term = (params.get("q") ?? "").trim();
  const signedIn = !!tokens;
  const owner = assistantOwner(user, tokens?.accessToken);
  return (
    <SearchView
      key={JSON.stringify([signedIn, owner, term, location.key])}
      term={term}
      signedIn={signedIn}
      accessToken={tokens?.accessToken}
      owner={owner}
      draftTicket={params.get("ask")}
      onSubmit={q => setParams({ q })}
    />
  );
};

type SearchViewProps = {
  term: string;
  signedIn: boolean;
  accessToken?: string;
  owner: string | null;
  draftTicket: string | null;
  onSubmit: (q: string) => void;
};

const SearchView = ({ term, signedIn, accessToken, owner, draftTicket, onSubmit }: SearchViewProps) => {
  const { key } = useLocation();
  const [initial] = useState(() => {
    const snapshot = readOpenCitation(owner);
    if (snapshot?.entryKey === key) {
      return { selected: snapshot.selected, question: snapshot.question, searchInput: snapshot.searchInput };
    }
    const draft = owner ? readLoginDraft(draftTicket) : null;
    return { selected: draft?.selected ?? [], question: draft?.question ?? term.slice(0, 400), searchInput: term };
  });
  const [q, setQ] = useState(initial.searchInput);
  const [selected, setSelected] = useState<SelectedPost[]>(initial.selected);
  useEffect(() => {
    if (owner) consumeLoginDraft(draftTicket);
  }, [owner, draftTicket]);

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
  const overview = signedIn && !busy && !problem ? overviewScope(term, results) : null;
  const collectOverview = signedIn && !busy && !problem && !!term
    && (overview?.ids.length ?? 0) < OVERVIEW_LIMIT && nextAfter
    ? (signal: AbortSignal) => loadOverview(term, results, nextAfter,
      (after, pageSignal) => searchService.query({ q: term, after }, pageSignal), signal)
    : undefined;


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
          {["Java", "CSS", "摄影", "城市步行", "阅读", "早八早餐"].map(keyword => (
            <button key={keyword} onClick={() => submit(keyword)}>{keyword}</button>
          ))}
        </div>
        <SearchAssistantPanel
          accessToken={accessToken}
          owner={owner}
          selected={selected}
          onRestoreSelected={setSelected}
          onRemove={id => setSelected(previous => previous.filter(post => post.id !== id))}
          searchInput={q}
          initialQuestion={initial.question}
          overview={overview}
          collectOverview={collectOverview}
        />
        {term && <div className={styles.results}>
          <div className={styles.status} role="status">
            {results.length > 0 && <span>{more && "已显示 "}{results.length} 篇知文</span>}
            {busy ? <span>搜索中…</span> : !problem && !results.length && !more && "没找到相关知文，试试更短的词。"}
            {!signedIn && <Link className={styles.fullText} to="/login" state={{ from: returnAfterLogin }}>登录搜全文</Link>}
          </div>
          <div className={feedStyles.list}>
            {results.map(item => {
              const checked = selected.some(post => post.id === item.id);
              return <div key={item.id} className={styles.result}>
                <FeedCard item={item} layout="horizontal" />
                {(!item.visible || item.visible === "public") && <label className={styles.choose}>
                  <input type="checkbox" checked={checked} disabled={!checked && selected.length >= 5}
                    aria-label={"加入对比 " + item.title}
                    onChange={event => {
                      const next = event.target.checked;
                      setSelected(previous => {
                        if (!next) return previous.filter(post => post.id !== item.id);
                        if (previous.length >= 5 || previous.some(post => post.id === item.id)) return previous;
                        return [...previous, { id: item.id, title: item.title }];
                      });
                    }} />
                  加入对比
                </label>}
              </div>;
            })}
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
