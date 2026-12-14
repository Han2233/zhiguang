import { useEffect, useRef, useState } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { useAuth } from "@/context/AuthContext";
import { SparkIcon } from "@/components/icons/Icon";
import { askSearchAssistant, checkSearchAnswer } from "@/services/searchAssistant";
import { SearchAnswerError, type SearchSource } from "@/services/searchAnswerEvents";
import { newLoginDraft, discardOpenCitation, saveOpenCitation, readOpenCitation, type SearchTurn, type SelectedPost } from "./searchAssistantSession";
import styles from "./SearchPage.module.css";

type Props = {
  accessToken?: string;
  owner: string | null;
  selected: SelectedPost[];
  onRemove: (id: string) => void;
  searchInput: string;
  initialQuestion: string;
};

export default function SearchAssistantPanel({ accessToken, owner, selected, onRemove, searchInput, initialQuestion }: Props) {
  const location = useLocation();
  const { logout, isLoading } = useAuth();
  const navigate = useNavigate();
  const [restored] = useState(() => {
    const snapshot = readOpenCitation(owner);
    return snapshot?.entryKey === location.key ? snapshot : null;
  });
  const [draft, setDraft] = useState(restored?.question ?? initialQuestion);
  const [turns, setTurns] = useState<SearchTurn[]>([]);
  const [active, setActive] = useState<SearchTurn | null>(null);
  const [checking, setChecking] = useState(!!restored);
  const [opening, setOpening] = useState(false);
  const [status, setStatus] = useState("");
  const [notice, setNotice] = useState("");
  const [needsLogin, setNeedsLogin] = useState(false);
  const inputRef = useRef<HTMLTextAreaElement>(null);
  const request = useRef<AbortController | null>(null);
  const citationRequest = useRef<AbortController | null>(null);
  const restoreRequest = useRef<AbortController | null>(null);
  const scopeKey = selected.map(post => post.id).join(",");
  const priorScope = useRef(scopeKey);
  const contextId = turns.at(-1)?.contextId;
  const busy = active !== null || checking || opening || (!!accessToken && isLoading);

  useEffect(() => () => {
    request.current?.abort();
    citationRequest.current?.abort();
  }, []);

  useEffect(() => {
    if (!restored || !accessToken) return;
    const controller = new AbortController();
    restoreRequest.current = controller;
    const { signal } = controller;
    const verify = async () => {
      try {
        const valid = await checkSearchAnswer(restored.contextId, accessToken, signal);
        if (signal.aborted) return;
        if (valid) setTurns(restored.turns);
        else setNotice("参考文章已经更新或回答已过期，请重新提问。");
      } catch {
        if (!signal.aborted) setNotice("暂时无法核对原回答，请重新提问。");
      } finally {
        if (!signal.aborted) {
          discardOpenCitation();
          setChecking(false);
          restoreRequest.current = null;
          window.requestAnimationFrame(() => {
            if (!signal.aborted) window.scrollTo(0, restored.scrollY);
          });
        }
      }
    };
    void verify();
    return () => controller.abort();
  }, [restored]); // This effect validates the initial snapshot once, using the current account's token.

  useEffect(() => {
    if (priorScope.current === scopeKey) return;
    priorScope.current = scopeKey;
    newQuestion();
  }, [scopeKey]);

  useEffect(() => {
    if (!contextId || !accessToken || active || opening || checking) return;
    const controller = new AbortController();
    const { signal } = controller;
    let pending = false;
    const recheck = async () => {
      if (pending || signal.aborted || request.current || citationRequest.current || document.hidden) return;
      pending = true;
      try {
        const valid = await checkSearchAnswer(contextId, accessToken, signal);
        if (valid || signal.aborted || request.current || citationRequest.current) return;
        invalidate("参考文章已经更新或回答已过期，请重新提问。");
      } catch {
        if (!signal.aborted && !request.current && !citationRequest.current) invalidate("暂时无法核对原回答，请重新提问。");
      } finally {
        pending = false;
      }
    };
    document.addEventListener("visibilitychange", recheck);
    window.addEventListener("focus", recheck);
    const timer = window.setInterval(recheck, 20_000);
    return () => {
      controller.abort();
      document.removeEventListener("visibilitychange", recheck);
      window.removeEventListener("focus", recheck);
      window.clearInterval(timer);
    };
  }, [contextId, accessToken, active, opening, checking]);

  function invalidate(message: string) {
    discardOpenCitation();
    setTurns([]);
    setNotice(message);
  }

  function stop() {
    request.current?.abort();
    request.current = null;
    if (active) setDraft(active.question);
    setActive(null);
    setStatus("");
  }

  function newQuestion() {
    stop();
    restoreRequest.current?.abort();
    restoreRequest.current = null;
    setChecking(false);
    citationRequest.current?.abort();
    citationRequest.current = null;
    setOpening(false);
    invalidate("");
  }

  async function login(question: string) {
    const from = newLoginDraft({ question, selected }, location.pathname + location.search);
    if (needsLogin) await logout();
    navigate("/login", { state: { from } });
  }

  async function submit() {
    const question = draft.trim();
    if (busy || !question || question.length > 400 || request.current) return;
    if (!accessToken || !owner || needsLogin) {
      await login(question);
      return;
    }
    const controller = new AbortController();
    request.current = controller;
    const { signal } = controller;
    let turn: SearchTurn = { question, sources: [], claims: [] };
    setActive(turn);
    setStatus("正在查找相关原文…");
    setNotice("");
    setDraft("");
    try {
      await askSearchAssistant(contextId ? { question, contextId } : {
        question, ...(selected.length ? { postIds: selected.map(post => post.id) } : {})
      }, accessToken, signal, event => {
        if (signal.aborted) return;
        switch (event.type) {
          case "progress":
            setStatus(event.text);
            return;
          case "sources":
            turn = { ...turn, sources: event.sources };
            setStatus("正在根据原文整理回答…");
            break;
          case "claim":
            turn = { ...turn, claims: [...turn.claims, { text: event.text, citations: event.citations }] };
            break;
          case "insufficient":
            turn = { ...turn, insufficient: event.text };
            break;
          case "done":
            turn = { ...turn, contextId: event.contextId };
            break;
        }
        setActive(turn);
      });
      if (!signal.aborted) {
        setTurns(previous => [...previous.slice(-7), turn]);
        setStatus("");
      }
    } catch (error) {
      if (signal.aborted) return;
      const failure = error instanceof SearchAnswerError ? error : new SearchAnswerError("连接中断，请重新提问。");
      if (failure.invalidatesContext) invalidate(failure.message);
      else setNotice(failure.message);
      setNeedsLogin(failure.needsLogin);
      setDraft(question);
      setStatus("");
    } finally {
      if (request.current === controller) {
        request.current = null;
        setActive(null);
      }
    }
  }

  async function openSource(source: SearchSource, turnContext: string) {
    if (!accessToken || !owner || busy || citationRequest.current || !contextId) return;
    const controller = new AbortController();
    citationRequest.current = controller;
    setOpening(true);
    setNotice("");
    try {
      // A previous turn can expire sooner than the most recent follow-up.
      const valid = await checkSearchAnswer(turnContext, accessToken, controller.signal);
      if (controller.signal.aborted) return;
      if (!valid) {
        invalidate("参考文章已经更新或回答已过期，请重新提问。");
        return;
      }
      const ticket = saveOpenCitation({
        owner, entryKey: location.key,
        searchInput, question: draft, selected, turns, contextId, source, scrollY: window.scrollY
      });
      navigate("/post/" + source.postId, { state: { assistantCitation: ticket } });
    } catch {
      if (!controller.signal.aborted) invalidate("暂时无法核对原回答，请重新提问。");
    } finally {
      if (citationRequest.current === controller) {
        citationRequest.current = null;
        setOpening(false);
      }
    }
  }

  const shown = active ? [...turns, active] : turns;

  return (
    <section id="search-assistant" className={styles.assistant} aria-labelledby="search-assistant-title">
      <header className={styles.assistantHeader}>
        <h2 id="search-assistant-title"><SparkIcon width={19} height={19} />问知光</h2>
        {turns.length > 0 && !checking && <button type="button" onClick={() => {
          newQuestion();
          inputRef.current?.focus();
        }}>开始新问题</button>}
      </header>
      <p className={styles.scope}>{selected.length ? "只比较已选的 " + selected.length + " 篇知文" : "从公开知文中找依据"}</p>
      {selected.length > 0 && <ul className={styles.selection}>
        {selected.map(post => <li key={post.id}>
          <button type="button" disabled={checking || opening} onClick={() => onRemove(post.id)} aria-label={"取消选择 " + post.title}>
            {post.title} ×
          </button>
        </li>)}
      </ul>}
      <div className={styles.turns} aria-busy={checking || !!active}>
        {shown.map((turn, index) => <section className={styles.turn} key={index} aria-label={"回答 " + (index + 1)}>
          <h3>{turn.question}</h3>
          {!!turn.sources.length && <details className={styles.sources} open={index === shown.length - 1 || undefined}>
            <summary>原文依据 · {new Set(turn.sources.map(source => source.postId)).size} 篇</summary>
            <ul>{turn.sources.map((source, i) => <li key={i}>
              <SourceButton source={source} disabled={busy || !turn.contextId}
                open={() => turn.contextId && void openSource(source, turn.contextId)} />
            </li>)}</ul>
          </details>}
          {turn.claims.map((claim, i) => <div key={i} className={styles.searchClaim}>
            <p>{claim.text}</p>
            {claim.citations.map((source, j) => <SourceButton key={j} source={source} disabled={busy || !turn.contextId}
              open={() => turn.contextId && void openSource(source, turn.contextId)} compact />)}
          </div>)}
          {turn.insufficient && <p className={styles.scope}>{turn.insufficient}</p>}
        </section>)}
      </div>
      {(checking || opening || status) && <p className={styles.scope} role="status">
        {checking || opening ? "正在核对引用的版本…" : status}
      </p>}
      {notice && <p className={styles.searchNotice} role="alert">{notice}</p>}
      <form className={styles.askForm} onSubmit={event => { event.preventDefault(); void submit(); }}>
        <label htmlFor="search-question">{contextId ? "继续问这几篇" : "你想了解什么？"}</label>
        <textarea id="search-question" ref={inputRef} rows={2} maxLength={400} value={draft}
          onChange={event => setDraft(event.target.value)} disabled={busy}
          placeholder="用一句话说说你想了解的内容" />
        <div>
          {!contextId && searchInput.trim() && draft !== searchInput.trim() && <button type="button" disabled={busy}
            onClick={() => { setDraft(searchInput.trim().slice(0, 400)); inputRef.current?.focus(); }}>用搜索词提问</button>}
          {active ? <button className={styles.askButton} type="button" onClick={() => { stop(); setNotice("已停止回答。"); }}>停止回答</button> :
            <button className={styles.askButton} type="submit" disabled={busy || !draft.trim()}>
              {!accessToken || !owner || needsLogin ? "登录后提问" : contextId ? "继续问" : "提问"}
            </button>}
        </div>
      </form>
    </section>
  );
}

function SourceButton({ source, disabled, open, compact }: { source: SearchSource; disabled: boolean; open: () => void; compact?: boolean }) {
  return (
    <button type="button" className={compact ? styles.reference : styles.sourceCard} onClick={open} disabled={disabled}>
      <span>{source.title}{source.author ? " · " + source.author : ""}</span>
      <q>{source.quote}</q>
      <span>查看原文 →</span>
    </button>
  );
}
