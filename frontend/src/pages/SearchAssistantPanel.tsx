import { useEffect, useLayoutEffect, useRef, useState } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { useAuth } from "@/context/AuthContext";
import { ChevronIcon, CreateIcon } from "@/components/icons/Icon";
import { askSearchAssistant, checkSearchAnswer } from "@/services/searchAssistant";
import { SearchAnswerError, type SearchSource } from "@/services/searchAnswerEvents";
import {
  discardOpenCitation, newLoginDraft, numberCitations, readOpenCitation, saveOpenCitation,
  type SearchTurn, type SelectedPost
} from "./searchAssistantSession";
import styles from "./SearchAssistantPanel.module.css";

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
  const panel = useRef<HTMLElement>(null);
  const thread = useRef<HTMLDivElement>(null);
  const followLatest = useRef(true);
  const returning = useRef(!!restored);
  const request = useRef<AbortController | null>(null);
  const citationRequest = useRef<AbortController | null>(null);
  const restoreRequest = useRef<AbortController | null>(null);
  const scopeKey = selected.map(post => post.id).join(",");
  const priorScope = useRef(scopeKey);
  const contextId = turns.at(-1)?.contextId;
  const busy = active !== null || checking || opening || (!!accessToken && isLoading);

  useLayoutEffect(() => {
    const field = inputRef.current;
    if (!field) return;
    field.style.height = "auto";
    field.style.height = field.scrollHeight + "px";
  }, [draft]);

  // Make room for the answer above the composer, including on phones with a fixed bottom bar.
  const activeId = active?.id;
  useLayoutEffect(() => {
    if (activeId === undefined) return;
    panel.current?.scrollIntoView({
      block: "start",
      behavior: window.matchMedia?.("(prefers-reduced-motion: reduce)").matches ? "auto" : "smooth"
    });
  }, [activeId]);

  // Keep the reader in place when they scroll back or return from an original article.
  useLayoutEffect(() => {
    const log = thread.current;
    if (!log || checking) return;
    if (returning.current && restored) {
      returning.current = false;
      const details = log.querySelectorAll("details");
      for (const index of restored.expandedTurns) {
        if (details[index]) details[index].open = true;
      }
      log.scrollTop = restored.chatScroll;
    } else if (followLatest.current) {
      log.scrollTop = log.scrollHeight;
    }
  }, [turns, active, checking, restored]);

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
    let turn: SearchTurn = { id: (turns.at(-1)?.id ?? 0) + 1, question, sources: [], claims: [] };
    followLatest.current = true;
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
        searchInput, question: draft, selected, turns, contextId, source, scrollY: window.scrollY,
        chatScroll: thread.current?.scrollTop ?? 0,
        expandedTurns: Array.from(thread.current?.querySelectorAll("details") ?? [])
          .flatMap((element, i) => element.open ? [i] : [])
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
  const sendLabel = !accessToken || !owner || needsLogin ? "登录后发送" : "发送";
  const waiting = checking || opening;

  return (
    <section id="search-assistant" ref={panel} className={styles.chat} aria-labelledby="search-assistant-title">
      <header className={styles.heading}>
        <h2 id="search-assistant-title"><LightMark />问知光</h2>
        {shown.length > 0 && <button type="button" onClick={() => {
          newQuestion();
          setDraft("");
          inputRef.current?.focus();
        }}><CreateIcon width={17} height={17} aria-hidden />新对话</button>}
      </header>

      <div className={styles.thread} role="log" aria-label="对话" ref={thread}
        onScroll={({currentTarget: el}) => {
          followLatest.current = el.scrollHeight - el.clientHeight - el.scrollTop < 28;
        }}>
        {shown.map(turn => (
          <Exchange key={turn.id} turn={turn} busy={busy}
            streaming={turn === active} status={status}
            open={source => turn.contextId && void openSource(source, turn.contextId)} />
        ))}
      </div>
      {waiting && <p className={styles.notice} role="status">正在核对原文…</p>}
      {notice && <p className={styles.notice} role="alert">{notice}</p>}

      <form className={styles.composer} onSubmit={event => { event.preventDefault(); void submit(); }}>
        {selected.length > 0 && <ul className={styles.selection} aria-label="已选知文">
          {selected.map(post => <li key={post.id}>
            <button type="button" disabled={waiting} onClick={() => onRemove(post.id)}
              aria-label={"取消选择 " + post.title} title={post.title}>
              <PageIcon /><span>{post.title}</span>
              <svg width="14" height="14" viewBox="0 0 16 16" aria-hidden="true">
                <path d="m4 4 8 8m0-8-8 8" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" />
              </svg>
            </button>
          </li>)}
        </ul>}
        <div className={styles.inputRow}>
          <textarea id="search-question" ref={inputRef} rows={1} maxLength={400} value={draft}
            aria-label="给知光发消息" placeholder={contextId ? "继续追问…" : "给知光发消息…"}
            enterKeyHint="send" readOnly={busy} onChange={event => setDraft(event.target.value)}
            onKeyDown={event => {
              if (event.key !== "Enter" || event.shiftKey || event.altKey || event.metaKey || event.ctrlKey ||
                  event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229) return;
              event.preventDefault();
              void submit();
            }} />
          {!contextId && !draft && !busy && searchInput.trim() && <button className={styles.insert}
            type="button" title={"填入搜索词 · " + searchInput.trim()} aria-label="填入搜索词"
            onClick={() => { setDraft(searchInput.trim().slice(0, 400)); inputRef.current?.focus(); }}>
            <svg width="18" height="18" viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="1.6"
              strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
              <path d="M16 4 5 15M5 6v9h9" />
            </svg>
          </button>}
          {active ? <button key="stop" className={styles.send} type="button" aria-label="停止回答" title="停止回答"
            onClick={() => { stop(); setNotice("已停止回答。"); inputRef.current?.focus(); }}>
            <svg width="18" height="18" viewBox="0 0 18 18" aria-hidden="true">
              <rect x="3" y="3" width="12" height="12" rx="2.5" fill="currentColor" />
            </svg>
          </button> :
          <button key="send" className={styles.send} type="submit" disabled={busy || !draft.trim()}
            aria-label={sendLabel} title={sendLabel}>
            <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.3"
              strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
              <path d="M12 20V4m-7 7 7-7 7 7" />
            </svg>
          </button>}
        </div>
      </form>
    </section>
  );
}

type ExchangeProps = {
  turn: SearchTurn;
  streaming: boolean;
  busy: boolean;
  status: string;
  open: (source: SearchSource) => void;
};

function Exchange({ turn, streaming, busy, status, open }: ExchangeProps) {
  const { references, passages } = numberCitations(turn);
  const disabled = busy || !turn.contextId;
  return (
    <section className={styles.exchange}>
      <p className={styles.question} data-message="user" aria-label="我">{turn.question}</p>
      <div className={styles.reply} data-message="assistant" aria-label="知光">
        <span className={styles.avatar}><LightMark /></span>
        <div className={styles.bubble}>
          {passages.map(({ text, numbers }, i) => <p key={i}>{text}
            {numbers.map(n => {
              const source = references[n - 1];
              return <button key={n} type="button" className={styles.citation} data-citation={n} disabled={disabled}
                aria-label={"查看原文 " + n + "，" + source.title} title={source.title + "\n" + source.quote}
                onClick={() => open(source)}>{n}</button>;
            })}
          </p>)}
          {turn.insufficient && <p>{turn.insufficient}</p>}
          {streaming && !turn.insufficient && <span className={styles.typing} role="status" aria-label={status || "正在回答"}>
            <i /><i /><i />
          </span>}
          {!!references.length && <details className={styles.sources} open={turn.insufficient ? true : undefined}>
            <summary onClick={event => {
              // Only reveal a list opened by the reader. Restored lists keep their saved position.
              const details = event.currentTarget.closest("details");
              window.requestAnimationFrame(() => {
                if (details?.open) details.scrollIntoView({ block: "nearest" });
              });
            }}>
              <PageIcon />{references.length} 处原文<ChevronIcon width={14} height={14} aria-hidden />
            </summary>
            <ol>{references.map((source, i) => (
              <li key={i}>
                <button type="button" disabled={disabled} onClick={() => open(source)}
                  aria-label={"查看原文 " + (i + 1) + "，" + source.title + "，" + source.quote}>
                  <span className={styles.ordinal}>{i + 1}</span>
                  <span className={styles.excerpt}>
                    <strong>{source.title}{source.author && <span> · {source.author}</span>}</strong>
                    <q>{source.quote}</q>
                  </span>
                  <ChevronIcon width={16} height={16} aria-hidden />
                </button>
              </li>
            ))}</ol>
          </details>}
        </div>
      </div>
    </section>
  );
}

function LightMark() {
  return (
    <svg width="24" height="24" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
      <path d="M10.3 3.1c.23-.83 1.4-.83 1.62 0l1.06 3.94c.62 2.27 2.39 4.05 4.66 4.66l3.07.83c.81.22.81 1.38 0 1.6l-3.07.83a6.65 6.65 0 0 0-4.66 4.66l-.69 2.55a1.22 1.22 0 0 1-2.36 0l-.69-2.55a6.65 6.65 0 0 0-4.66-4.66l-3.07-.83c-.81-.22-.81-1.38 0-1.6l3.07-.83a6.65 6.65 0 0 0 4.66-4.66z" />
      <path d="m19.3.9.8 2.6c.16.53.58.95 1.12 1.12l2.28.7-2.28.71c-.54.17-.96.59-1.12 1.12l-.8 2.6-.8-2.6a1.7 1.7 0 0 0-1.12-1.12l-2.28-.7 2.28-.71c.54-.17.96-.59 1.12-1.12z" />
    </svg>
  );
}

function PageIcon() {
  return (
    <svg width="15" height="15" viewBox="0 0 18 18" fill="none" stroke="currentColor"
      strokeWidth="1.45" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d="M11 2H4a1 1 0 0 0-1 1v12a1 1 0 0 0 1 1h10a1 1 0 0 0 1-1V6zM11 2v4h4M6 9h6M6 12h4" />
    </svg>
  );
}
