import { useEffect, useLayoutEffect, useRef, useState } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { useAuth } from "@/context/AuthContext";
import { CreateIcon } from "@/components/icons/Icon";
import { askSearchAssistant, checkSearchAnswer, restoreSearchAnswer } from "@/services/searchAssistant";
import { SearchAnswerError, type SearchSource, type SearchAnswerEvent } from "@/services/searchAnswerEvents";
import {
  discardOpenCitation, newLoginDraft, readOpenCitation, saveOpenCitation,
  type SearchTurn, type SelectedPost
} from "./searchAssistantSession";
import { ChatBookmark } from "./ChatBookmark";
import { chatMessage, openChat } from "@/services/chatArchive";
import { recoverSearch, SavedChatError, searchChat, type Bookmark, type SavedChat } from "./savedChats";
import { displayAnswer } from "./liveAnswer";
import { numberCitations } from "./chatCitations";
import { ChatComposer, ChatExchange, ChatHeading, PageIcon } from "./AssistantChat";
import chat from "./AssistantChat.module.css";
import styles from "./SearchAssistantPanel.module.css";
import { matchesOverview, type overviewScope } from "./searchOverview";

type Props = {
  accessToken?: string;
  owner: string | null;
  selected: SelectedPost[];
  onRestoreSelected: (posts: SelectedPost[]) => void;
  onRemove: (id: string) => void;
  searchInput: string;
  initialQuestion: string;
  overview: ReturnType<typeof overviewScope>;
  collectOverview?: (signal: AbortSignal) => Promise<ReturnType<typeof overviewScope>>;
};

export default function SearchAssistantPanel({ accessToken, owner, selected, onRestoreSelected, onRemove, searchInput, initialQuestion, overview, collectOverview }: Props) {
  const location = useLocation();
  const { logout, isLoading } = useAuth();
  const navigate = useNavigate();
  const [restored] = useState(() => {
    const snapshot = readOpenCitation(owner);
    return snapshot?.entryKey === location.key ? snapshot : null;
  });
  // A round trip to a citation can contain follow-ups newer than the saved snapshot.
  const savedId = !restored && owner ? location.state?.savedChatId : undefined;
  const [draft, setDraft] = useState(restored?.question ?? initialQuestion);
  const [bookmark, setBookmark] = useState<Bookmark | null>(null);
  const [turns, setTurns] = useState<SearchTurn[]>([]);
  const [active, setActive] = useState<(SearchTurn & { pendingText?: string; overview?: boolean }) | null>(null);
  const [checking, setChecking] = useState(!!restored || !!savedId);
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
    if ((!restored && !savedId) || !accessToken) return;
    const controller = new AbortController();
    restoreRequest.current = controller;
    const { signal } = controller;
    const verify = async () => {
      if (signal.aborted) return;
      try {
        if (!restored) {
          const mark = await openChat(accessToken, undefined, savedId, signal, restore);
          if (!signal.aborted) setBookmark(mark);
          return;
        }
        const valid = await checkSearchAnswer(restored.contextId, accessToken, signal);
        if (signal.aborted) return;
        if (valid) {
          setTurns(restored.turns);
          setBookmark(restored.bookmark);
        } else setNotice("参考文章已经更新或回答已过期，请重新提问。");
      } catch (reason) {
        if (!signal.aborted) setNotice(chatMessage(reason, "暂时无法核对原回答，请重试。"));
      } finally {
        if (!signal.aborted) {
          discardOpenCitation();
          setChecking(false);
          restoreRequest.current = null;
          window.requestAnimationFrame(() => {
            if (signal.aborted) return;
            if (restored) window.scrollTo(0, restored.scrollY);
            else panel.current?.scrollIntoView({ block: "start" });
          });
        }
      }
    };
    queueMicrotask(verify);
    return () => controller.abort();
  }, [restored, savedId]); // This effect validates the initial snapshot once, using the current account's token.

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
    setBookmark(null);
    setNotice(message);
  }

  function stop() {
    request.current?.abort();
    request.current = null;
    if (active && !active.overview) setDraft(current => current || active.question);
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

  async function restore(data: SavedChat, signal: AbortSignal) {
    if (!owner || !accessToken) throw new SavedChatError("请登录后再打开。");
    const saved = recoverSearch(data);
    if (saved.request.sources.length || saved.request.general) {
      const result = await restoreSearchAnswer(saved.request, accessToken, signal);
      if (signal.aborted) return;
      if (!result.valid || !result.contextId) throw new SavedChatError("原文已更新或暂时无法访问，无法恢复对话。");
      for (const turn of saved.turns) if (turn.sources.length || saved.request.general) turn.contextId = result.contextId;
    }
    if (signal.aborted) return;
    discardOpenCitation();
    priorScope.current = saved.selected.map(post => post.id).join(",");
    onRestoreSelected(saved.selected);
    followLatest.current = true;
    setDraft("");
    setNotice("");
    setStatus("");
    setTurns(saved.turns);
  }

  async function login(question: string) {
    const from = newLoginDraft({ question, selected }, location.pathname + location.search);
    if (needsLogin) await logout();
    navigate("/login", { state: { from } });
  }

  async function submit(batch?: NonNullable<Props["overview"]>, expand?: Props["collectOverview"]) {
    const isOverview = !!(batch || expand);
    if (isOverview && (contextId || turns.length || selected.length || !accessToken || !owner || needsLogin)) return;
    let question = batch?.question ?? (expand ? "总结最多前 100 篇" : draft.trim());
    if (busy || !question || question.length > 400 || request.current) return;
    if (!accessToken || !owner || needsLogin) {
      await login(question);
      return;
    }
    const controller = new AbortController();
    request.current = controller;
    const { signal } = controller;
    let turn: SearchTurn = { id: (turns.at(-1)?.id ?? 0) + 1, question, sources: [], claims: [] };
    let pendingText = "";
    followLatest.current = true;
    setActive({ ...turn, question: expand ? "总结最多前 100 篇" : question, overview: isOverview });
    setStatus(expand ? "正在收集搜索结果…" : "正在查找相关原文…");
    setNotice("");
    if (!isOverview) setDraft("");
    try {
      if (expand) {
        try {
          const frozen = await expand(signal);
          if (signal.aborted) return;
          if (!frozen) throw new SearchAnswerError("当前结果不足两篇，无法总结。");
          batch = frozen;
          question = frozen.question;
          turn = { ...turn, question };
          setActive({ ...turn, overview: true });
          setStatus(`正在核对 ${frozen.ids.length} 篇知文…`);
        } catch (error) {
          if (signal.aborted) return;
          if (error instanceof SearchAnswerError) throw error;
          throw new SearchAnswerError("搜索结果加载失败，请重新尝试总结。");
        }
      }
      const payload = batch ? { question, overviewPostIds: batch.ids } : contextId ? { question, contextId } : {
        question, ...(selected.length ? { postIds: selected.map(post => post.id) } : {})
      };
      await displayAnswer<SearchAnswerEvent>(signal, emit => askSearchAssistant(payload, accessToken, signal, emit), event => {
        if (signal.aborted) return;
        switch (event.type) {
          case "progress":
            setStatus(event.text);
            return;
          case "sources":
            if (batch && !matchesOverview(batch.ids, event.sources)) {
              throw new SearchAnswerError("未能完整核对这批知文，请重新搜索后再试。");
            }
            turn = { ...turn, sources: event.sources };
            setStatus(batch ? `正在整理 ${event.sources.length} 篇知文…` : "正在根据原文整理回答…");
            break;
          case "delta":
            pendingText += event.text;
            break;
          case "discard":
            pendingText = "";
            break;
          case "claim":
            pendingText = "";
            turn = { ...turn, claims: [...turn.claims, { text: event.text, citations: event.citations }] };
            break;
          case "insufficient":
            pendingText = "";
            turn = { ...turn, insufficient: event.text };
            break;
          case "explanation":
            pendingText = "";
            turn = { ...turn, explanation: event.text };
            break;
          case "done":
            pendingText = "";
            turn = { ...turn, contextId: event.contextId };
            break;
        }
        setActive({ ...turn, pendingText, overview: !!batch });
      });
      if (!signal.aborted) {
        setTurns(previous => [...previous, turn]);
        setStatus("");
      }
    } catch (error) {
      if (signal.aborted) return;
      const failure = error instanceof SearchAnswerError ? error : new SearchAnswerError("连接中断，请重新提问。");
      if (failure.invalidatesContext) invalidate(failure.message);
      else setNotice(failure.message);
      setNeedsLogin(failure.needsLogin);
      if (!isOverview) setDraft(current => current || question);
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
        owner, bookmark, entryKey: location.key,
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
    <section id="search-assistant" ref={panel} className={chat.chat} aria-labelledby="search-assistant-title">
      <ChatHeading id="search-assistant-title" title="问知光">
        <div className={styles.tools}>
          {owner && accessToken && !needsLogin && (overview || collectOverview) && !selected.length && !shown.length && <>
            {overview && <button type="button" className={styles.overview} disabled={busy}
              title="总结当前已显示的公开知文" onClick={() => void submit(overview)}>
              <PageIcon />{overview.label}
            </button>}
            {collectOverview && <button type="button" className={styles.overview} disabled={busy}
              title="继续读取搜索结果，最多总结前 100 篇"
              onClick={() => void submit(overview ?? undefined, collectOverview)}>
              最多前 100 篇
            </button>}
          </>}
          {owner && <ChatBookmark accessToken={accessToken} bookmark={bookmark} setBookmark={setBookmark}
            count={turns.length} disabled={busy} snapshot={() => searchChat(turns, selected)} />}
          {shown.length > 0 && <button type="button" aria-label="新对话" title="新对话" onClick={() => {
            newQuestion();
            setDraft("");
            inputRef.current?.focus();
          }}><CreateIcon width={18} height={18} aria-hidden /></button>}
        </div>
      </ChatHeading>

      <div className={[chat.thread, selected.length ? styles.withSelection : ""].join(" ")} role="log" aria-label="对话" ref={thread}
        onScroll={({currentTarget: el}) => {
          followLatest.current = el.scrollHeight - el.clientHeight - el.scrollTop < 28;
        }}>
        {shown.map(turn => (
          <ChatExchange key={turn.id} question={turn.question} {...numberCitations(turn.explanation ? { ...turn, sources: [] } : turn)}
            disabled={busy || !turn.contextId} expandSources={!!turn.insufficient}
            pendingText={turn === active ? active.pendingText : undefined}
            progress={turn === active && !turn.insufficient && !turn.explanation ? status || "正在回答" : undefined}
            onOpen={source => turn.contextId && void openSource(source, turn.contextId)}>
            {turn.id === 1 && /^请总结这 \d+ 篇关于「/.test(turn.question) && turn.sources.length > 0
              && <span className={styles.overviewScope}>已核对 {turn.sources.length} 篇</span>}
            {turn.explanation && <p>{turn.explanation}</p>}
            {turn.insufficient && <p>{turn.insufficient}</p>}
          </ChatExchange>
        ))}
      </div>
      {waiting && <p className={styles.notice} role="status">正在核对原文…</p>}
      {notice && <p className={styles.notice} role="alert">{notice}</p>}

      <ChatComposer id="search-question" inputRef={inputRef} draft={draft} setDraft={setDraft}
        busy={busy} sendLabel={sendLabel} suggestion={contextId ? undefined : searchInput.trim()}
        placeholder={contextId ? "继续追问…" : "给知光发消息…"} onSubmit={() => void submit()}
        onStop={active ? () => { stop(); setNotice("已停止回答。"); } : undefined}>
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
      </ChatComposer>
    </section>
  );
}
