import { startAiTiming } from "@/services/aiTiming";
import { useEffect, useImperativeHandle, useLayoutEffect, useRef, useState, type Ref, type RefObject } from "react";
import { CreateIcon } from "@/components/icons/Icon";
import { ApiError, getBaseUrl } from "@/services/apiClient";
import { computeSha256 } from "@/services/knowpostService";
import { answerError, ArticleAnswerError, readArticleAnswer, type ArticleExcerpt, type ArticleClaim, type ArticleAnswerEvent } from "@/services/articleAnswer";
import { retryableContextCheck } from "@/services/chatVerification";
import { ChatBookmark } from "./ChatBookmark";
import { chatMessage, openChat } from "@/services/chatArchive";
import { SavedChatError, readingChat, recoverReading, type Bookmark, type SavedChat } from "./savedChats";
import { commentsFor, type CommentPath, type PostComment } from "@/services/comments";
import { focusReference, readingHistory, sameFocus, type Attachment } from "./readingFocus";
import AskSelection from "./AskSelection";
import ReadingReference from "./ReadingReference";
import { displayAnswer } from "./liveAnswer";
import { sourceTargets } from "./articleSource";
import { numberCitations, quotePreview } from "./chatCitations";
import { ChatComposer, ChatExchange, ChatHeading } from "./AssistantChat";
import chat from "./AssistantChat.module.css";
import styles from "./CourseDetailPage.module.css";

export type ReadingActions = { askComment: (item: PostComment) => void; revokeComment: (id?: string) => void };

function commentContext({ target }: CommentPath, id: string) {
  if (target.id !== id || target.deleted || target.assistant || !target.body) {
    throw new SavedChatError("引用的评论已不可用，暂时无法打开对话。");
  }
  return { kind: "comment" as const, id, body: target.body };
}

type Answer = {
  focus?: Attachment;
  id: number;
  question: string;
  phase: "loading" | "done" | "error" | "stopped" | "excerpt";
  claims: (ArticleClaim & { preview: string })[];
  excerpts?: ArticleExcerpt[];
  message: string;
  refresh?: boolean;
  insufficient?: boolean;
  explanation?: string;
  pendingText?: string;
};
type Props = {
  actions: Ref<ReadingActions>;
  revealComment: (path: CommentPath) => void;
  accessToken?: string;
  id: string;
  articleTitle: string;
  savedId?: string;
  source: string;
  article: RefObject<HTMLDivElement>;
  initialQuestion: string;
  reload: (question: string) => void;
};

export default function ArticleCompanion({ actions, revealComment, accessToken, id, articleTitle, savedId, source, article, initialQuestion, reload }: Props) {
  const [focus, setFocus] = useState<Attachment>();
  const locateRun = useRef<AbortController>();
  const [draft, setDraft] = useState(initialQuestion);
  const [answer, setAnswer] = useState<Answer | null>(null);
  const [bookmark, setBookmark] = useState<Bookmark | null>(null);
  const [opening, setOpening] = useState(!!savedId);
  const [retryOpen, setRetryOpen] = useState(false);
  const [openAttempt, setOpenAttempt] = useState(0);
  const [openError, setOpenError] = useState("");
  const sourceHash = useRef("");
  // Only explicitly bookmarked turns survive navigation.
  const [history, setHistory] = useState<Answer[]>([]);
  const [cited, setCited] = useState<{ turnId: number; index: number } | null>(null);
  const nextTurn = useRef(0);
  const topicStartedAfter = useRef(0);
  const thread = useRef<HTMLDivElement>(null);
  const followLatest = useRef(true);
  const controller = useRef<AbortController | null>(null);
  const highlighted = useRef<HTMLElement[]>([]);
  const returnTo = useRef<HTMLButtonElement | null>(null);
  const inputRef = useRef<HTMLTextAreaElement>(null);
  const loading = answer?.phase === "loading";
  const isLongArticle = source.length > 8000 && source.replace(/\r\n/g, "\n").length > 8000;

  function forgetSource() {
    locateRun.current?.abort();
    for (const node of highlighted.current) {
      node.removeAttribute("data-cited");
      node.removeAttribute("tabindex");
    }
    highlighted.current = [];
    returnTo.current = null;
  }
  useEffect(() => () => {
    controller.current?.abort();
    forgetSource();
  }, []);

  useEffect(() => {
    if (initialQuestion) {
      inputRef.current?.focus({ preventScroll: true });
      inputRef.current?.scrollIntoView({ block: "center" });
    }
  }, [initialQuestion]);

  useLayoutEffect(() => {
    const log = thread.current;
    if (!answer || !log || !followLatest.current || returnTo.current) return;
    log.scrollTop = log.scrollHeight;
    // On small screens the companion sits at the end of the article.
    const top = log.getBoundingClientRect().top;
    if (window.matchMedia?.("(max-width: 940px)").matches && top >= 0 && top < window.innerHeight) {
      inputRef.current?.scrollIntoView({ block: "nearest" });
    }
  }, [answer]);

  function attach(next?: Attachment) {
    forgetSource();
    setCited(null);
    setOpenError("");
    if (!sameFocus(focus, next)) topicStartedAfter.current = nextTurn.current;
    setFocus(next);
    window.requestAnimationFrame(() => {
      const input = inputRef.current;
      if (!input) return;
      input.focus({ preventScroll: true });
      const bounds = input.getBoundingClientRect();
      if (bounds.top < 120 || bounds.bottom > window.innerHeight - 90 || window.matchMedia?.("(max-width: 940px)").matches) {
        input.scrollIntoView({ block: "center" });
      }
    });
  }

  function revokeComment(commentId?: string) {
    const affected = (item?: Attachment) => item?.kind === "comment" && (!commentId || item.id === commentId);
    const current = affected(answer?.focus);
    if (!current && !affected(focus) && !history.some(turn => affected(turn.focus))) return;
    topicStartedAfter.current = nextTurn.current;
    if (affected(focus)) setFocus(undefined);
    if (current) {
      controller.current?.abort();
      controller.current = null;
      setAnswer(null);
    }
    forgetSource();
    setCited(null);
    setHistory(turns => turns.filter(turn => !affected(turn.focus)));
    setBookmark(null);
    setOpenError("这条评论已不可见，请选另一条评论。");
  }

  useImperativeHandle(actions, () => ({
    askComment(item) {
      if (!item.assistant && !item.deleted && item.body) attach({ kind: "comment", id: item.id, body: item.body });
    },
    revokeComment
  }));

  async function visitFocus(target: Attachment, button: HTMLButtonElement, turnId = 0) {
    if (target.kind === "selection") return showSource(turnId, target, -1, button);
    forgetSource();
    setCited(null);
    const run = new AbortController();
    locateRun.current = run;
    try {
      const path = await commentsFor(id, accessToken).locate(target.id, run.signal);
      if (run.signal.aborted) return;
      if (commentContext(path, target.id).body !== target.body) throw new SavedChatError("原评论已更新。");
      returnTo.current = button;
      setCited({ turnId, index: -1 });
      setOpenError("");
      revealComment(path);
    } catch (error) {
      if (run.signal.aborted) return;
      if (error instanceof SavedChatError || (error instanceof ApiError && error.status === 404)) revokeComment(target.id);
      else setOpenError("暂时无法定位原评论。");
    }
  }

  function showSource(turnId: number, claim: Pick<ArticleClaim, "line" | "endLine">, index: number, button: HTMLButtonElement) {
    forgetSource();
    const nodes = sourceTargets(article.current, claim.line, claim.endLine);
    if (!nodes.length) return;
    highlighted.current = nodes;
    returnTo.current = button;
    setCited({ turnId, index });
    for (const node of nodes) node.setAttribute("data-cited", "");
    nodes[0].tabIndex = -1;
    nodes[0].focus({ preventScroll: true });
    nodes[0].scrollIntoView({ block: "center" });
  }

  function backToAnswer() {
    const button = returnTo.current;
    forgetSource();
    setCited(null);
    button?.focus({ preventScroll: true });
    button?.scrollIntoView({ block: "center" });
  }

  function withPreview(claim: ArticleClaim) {
    const blocks = sourceTargets(article.current, claim.line, claim.endLine);
    if (!blocks.length) throw new ArticleAnswerError("无法定位这条原文，请刷新后重试。", true);
    return { ...claim, preview: quotePreview(claim.quote, blocks.map(block => block.textContent).join("\n")) };
  }

  async function restore(data: SavedChat, signal: AbortSignal) {
    const hash = await computeSha256(new Blob([source]));
    if (signal.aborted) return;
    const recovered = recoverReading(data, hash, source);
    const api = commentsFor(id, accessToken);
    // Account bookmarks already passed server-side checks. Local bookmarks have not.
    if (!accessToken && recovered.some(turn => turn.focus?.kind === "comment") &&
        (await api.page(signal)).assistantEnabled === false) {
      throw new SavedChatError("本篇已关闭评论助手，暂时无法打开对话。");
    }
    const comments = new Map<string, Attachment>();
    for (const { focus } of recovered) {
      if (focus?.kind !== "comment" || comments.has(focus.id)) continue;
      const path = await api.locate(focus.id, signal).catch(error => {
        if (error instanceof ApiError && error.status === 404) {
          throw new SavedChatError("引用的评论已不可用，暂时无法打开对话。");
        }
        throw error;
      });
      if (signal.aborted) return;
      comments.set(focus.id, commentContext(path, focus.id));
    }
    const saved: Answer[] = recovered.map(turn => ({
      focus: turn.focus?.kind === "comment" ? comments.get(turn.focus.id) : turn.focus,
      id: ++nextTurn.current, question: turn.question, phase: "done", claims: turn.claims.map(withPreview),
      insufficient: !!turn.insufficient, explanation: turn.explanation, message: turn.insufficient ?? ""
    }));
    forgetSource();
    setCited(null);
    sourceHash.current = hash;
    followLatest.current = true;
    topicStartedAfter.current = 0;
    setHistory(saved.slice(0, -1));
    setAnswer(saved.at(-1)!);
    setFocus(saved.at(-1)?.focus);
  }

  useEffect(() => {
    if (!savedId) return;
    const run = new AbortController();
    const { signal } = run;
    const load = async () => {
      try {
        const mark = await openChat(accessToken, id, savedId, signal, restore);
        if (!signal.aborted) setBookmark(mark);
      } catch (reason) {
        if (!signal.aborted) {
          setRetryOpen(retryableContextCheck(reason));
          setOpenError(chatMessage(reason, "无法核对这条对话的原文。"));
        }
      } finally {
        if (!signal.aborted) {
          setOpening(false);
          window.requestAnimationFrame(() => {
            if (!signal.aborted) thread.current?.closest("aside")?.scrollIntoView({ block: "start" });
          });
        }
      }
    };
    void load();
    return () => run.abort();
  }, [savedId, id, source, openAttempt]);

  async function ask(input: string, target: Attachment | undefined = focus, fromComposer = false) {
    const question = input.trim();
    if (!question || question.length > 400 || controller.current || opening) return;
    setOpenError("");
    setRetryOpen(false);
    const run = new AbortController();
    controller.current = run;
    const { signal } = run;
    const timing = startAiTiming(target?.kind === "comment" ? "private_comment" : target ? "selection" : "reader");
    forgetSource();
    setCited(null);
    if (fromComposer) setDraft("");
    const turnId = ++nextTurn.current;
    followLatest.current = true;
    const completed = answer?.phase === "done" ? [...history, answer] : history;
    const { questions: previousQuestions, previousAnswers } = readingHistory(
      completed.filter(turn => turn.id > topicStartedAfter.current), target);
    setFocus(target);
    if (answer?.phase === "done") setHistory(previous => [...previous, answer]);
    setAnswer({ id: turnId, question, focus: target, phase: "loading", claims: [], message: "正在读取原文…" });
    try {
      const contentSha256 = await computeSha256(new Blob([source]));
      if (signal.aborted) return;
      sourceHash.current = contentSha256;
      const response = await fetch(getBaseUrl() + "/api/v1/knowposts/" + encodeURIComponent(id) + "/qa/answer?streamText=true", {
        method: "POST", credentials: "omit", signal,
        headers: { "Accept": "text/event-stream, application/json", "Content-Type": "application/json" },
        body: JSON.stringify({ question, contentSha256, focus: focusReference(target), ...(previousQuestions.length ? { previousQuestions, previousAnswers } : {}) })
      });
      timing.response(response);
      if (!response.ok) {
        const data = await response.json().catch(() => null);
        throw answerError(response.status, data?.message, data?.code);
      }
      if (!response.body || !/^text\/event-stream(?:\s*;|$)/i.test(response.headers.get("content-type") || "")) {
        throw answerError(0, null);
      }
      const stream = response.body;
      await displayAnswer<ArticleAnswerEvent>(signal, emit => readArticleAnswer(stream, source, emit), event => {
        if (signal.aborted) return;
        timing.event(event);
        if (event.type === "claim") {
          const claim = withPreview(event);
          setAnswer(previous => previous?.id === turnId
            ? { ...previous, claims: [...previous.claims, claim], pendingText: undefined, message: "" } : previous);
          return;
        }
        setAnswer(previous => {
          if (previous?.id !== turnId) return previous;
          switch (event.type) {
            case "progress": return { ...previous, message: event.text };
            case "delta": return { ...previous, pendingText: (previous.pendingText ?? "") + event.text };
            case "discard": return { ...previous, pendingText: undefined };
            case "insufficient": return { ...previous, pendingText: undefined, message: event.text, insufficient: true };
            case "explanation": return { ...previous, pendingText: undefined, explanation: event.text, message: "" };
            case "excerpt": return { ...previous, excerpts: [...(previous.excerpts ?? []), event], pendingText: undefined, message: "" };
            case "done": return { ...previous, phase: previous.excerpts?.length ? "excerpt" : "done", pendingText: undefined, message: previous.insufficient ? previous.message : "" };
          }
        });
      });
      timing.finish(signal.aborted ? "cancelled" : "completed");
    } catch (error) {
      timing.finish(signal.aborted ? "cancelled" : "failed");
      if (signal.aborted) return;
      run.abort();
      forgetSource();
      setCited(null);
      const reason = error instanceof ArticleAnswerError ? error : new ArticleAnswerError("连接暂时不可用，请重试。");
      if (reason.lostFocus) {
        topicStartedAfter.current = nextTurn.current;
        if (target?.kind === "comment") setHistory(turns => turns.filter(turn => !sameFocus(target, turn.focus)));
        setBookmark(null);
        setFocus(current => sameFocus(current, target) ? undefined : current);
        setAnswer(null);
        setDraft(current => current || question);
        setOpenError(reason.message);
        return;
      }
      if (reason.refresh) { setHistory([]); setBookmark(null); setFocus(undefined); }
      setAnswer({ id: turnId, question, focus: reason.refresh ? undefined : target, phase: "error", claims: [], message: reason.message, refresh: reason.refresh });
    } finally {
      if (controller.current === run) controller.current = null;
    }
  }

  function stop() {
    controller.current?.abort();
    controller.current = null;
    forgetSource();
    setCited(null);
    setAnswer(previous => previous && { ...previous, phase: "stopped", claims: [], excerpts: undefined, pendingText: undefined, insufficient: undefined, explanation: undefined, message: "已停止回答。" });
  }

  function newChat() {
    controller.current?.abort();
    controller.current = null;
    forgetSource();
    setCited(null);
    topicStartedAfter.current = nextTurn.current;
    setHistory([]);
    setFocus(undefined);
    setOpenError("");
    setBookmark(null);
    setAnswer(null);
    setDraft("");
    inputRef.current?.focus();
  }

  const turns = answer ? [...history, answer] : history;
  return (
    <aside id="article-companion" tabIndex={-1} aria-labelledby="companion-title"
      className={chat.chat + " " + chat.companion}>
      {!opening && <AskSelection article={article} source={source} onAsk={attach} />}
      <ChatHeading id="companion-title" title={focus?.kind === "comment" ? "私下问知光" : "文章伴读"}>
        <div className={styles.tools}>
          <button type="button" className={styles.quickAsk} disabled={loading || opening}
            title={focus ? "解释这段引用" : isLongArticle ? "根据文章关键段落概括要点" : "总结本文要点"}
            onClick={() => void ask(focus ? "这是什么意思？" : isLongArticle ? "请概括这篇文章的核心内容，保留重要条件和结尾的补充。" : "这篇文章的要点是什么？")}>
            {focus ? "解释一下" : "读这篇"}
          </button>
          <ChatBookmark accessToken={accessToken} postId={id} bookmark={bookmark} setBookmark={setBookmark}
            count={history.length + (answer?.phase === "done" ? 1 : 0)} disabled={loading || opening}
            snapshot={() => readingChat(sourceHash.current, turns.filter(turn => turn.phase === "done"), articleTitle)} />
          {turns.length > 0 && <button type="button" aria-label="新对话" title="新对话" onClick={newChat}>
            <CreateIcon width={18} height={18} aria-hidden />
          </button>}
        </div>
      </ChatHeading>
      <div className={chat.thread} ref={thread} role="log" aria-label="对话"
        onScroll={({ currentTarget: el }) => {
          followLatest.current = el.scrollHeight - el.clientHeight - el.scrollTop < 28;
        }}>
        {turns.map((turn, position) => {
          const citations = numberCitations({
            claims: turn.claims.map(claim => ({ text: claim.text, citations: [claim] }))
          });
          const waiting = turn.phase === "loading" && !turn.excerpts?.length && !turn.insufficient && !turn.explanation;
          const message = waiting ? "" : turn.message || (turn.claims.length || turn.excerpts?.length || turn.explanation ? "" : "这次没能核对清楚。");
          return (
            <ChatExchange key={turn.id} question={turn.question} {...citations}
              questionContext={turn.focus && !sameFocus(turn.focus, turns[position - 1]?.focus) &&
                <ReadingReference focus={turn.focus} open={button => void visitFocus(turn.focus!, button, turn.id)} />}
              pendingText={turn.pendingText}
              progress={waiting ? turn.message || "正在核对原句…" : undefined}
              selectedIndex={cited?.turnId === turn.id ? cited.index : null}
              onOpen={(claim, index, button) => showSource(turn.id, claim, index, button)}>
              {!!turn.excerpts?.length && <>
                <p role="status">原文摘录</p>
                {turn.excerpts.map((excerpt, index) => <button className={styles.retry} type="button"
                  key={index} onClick={event => showSource(turn.id, excerpt, index + 1, event.currentTarget)}>
                  {excerpt.quote}
                </button>)}
              </>}
              {turn.explanation && <p>{turn.explanation}</p>}
              {message && <p role={turn.phase === "error" ? "alert" : "status"}>{message}</p>}
              {(turn.phase === "error" || turn.phase === "stopped" || turn.phase === "excerpt") &&
                <button className={styles.retry} type="button"
                  onClick={() => turn.refresh ? reload(turn.question) : void ask(turn.question, turn.focus)}>
                  {turn.refresh ? "重新载入正文" : "再试一次"}
                </button>}
            </ChatExchange>
          );
        })}
      </div>
      {opening && <p role="status" className={chat.restore}>正在核对原文…</p>}
      {openError && <p role="alert" className={chat.restore}>{openError}</p>}
      {retryOpen && <button className={styles.retry} type="button" onClick={() => {
        setRetryOpen(false);
        setOpenError("");
        setOpening(true);
        setOpenAttempt(attempt => attempt + 1);
      }}>重新核对</button>}
      <ChatComposer id="article-question" inputRef={inputRef} draft={draft} setDraft={setDraft}
        sendLabel={focus?.kind === "comment" ? "私下发送" : "发送"}
        placeholder={answer?.phase === "done" && sameFocus(focus, answer.focus) && answer.id > topicStartedAfter.current
          ? "继续追问…" : focus?.kind === "comment" ? "问问这条评论…" : focus ? "问问这段话…" : "问问这篇文章…"}
        busy={loading || opening} onSubmit={() => void ask(draft, focus, true)} onStop={loading ? stop : undefined}>
        {focus && <ReadingReference focus={focus} open={button => void visitFocus(focus, button)} remove={() => attach()} />}
      </ChatComposer>
      {cited && <button className={styles.returnAnswer} type="button" onClick={backToAnswer}>{cited.turnId ? "返回回答" : "返回提问"} ↑</button>}
    </aside>
  );
}
