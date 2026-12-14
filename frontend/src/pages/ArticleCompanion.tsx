import { useEffect, useLayoutEffect, useRef, useState, type RefObject } from "react";
import { CreateIcon } from "@/components/icons/Icon";
import { getBaseUrl } from "@/services/apiClient";
import { computeSha256 } from "@/services/knowpostService";
import { answerError, ArticleAnswerError, readArticleAnswer, type ArticleClaim, type ArticleAnswerEvent } from "@/services/articleAnswer";
import { displayAnswer } from "./liveAnswer";
import { sourceTargets } from "./articleSource";
import { numberCitations, quotePreview } from "./chatCitations";
import { ChatComposer, ChatExchange, ChatHeading } from "./AssistantChat";
import chat from "./AssistantChat.module.css";
import styles from "./CourseDetailPage.module.css";

type Answer = {
  id: number;
  question: string;
  phase: "loading" | "done" | "error" | "stopped";
  claims: (ArticleClaim & { preview: string })[];
  message: string;
  refresh?: boolean;
  insufficient?: boolean;
  pendingText?: string;
};
type Props = {
  id: string;
  source: string;
  article: RefObject<HTMLDivElement>;
  initialQuestion: string;
  reload: (question: string) => void;
};

export default function ArticleCompanion({ id, source, article, initialQuestion, reload }: Props) {
  const [draft, setDraft] = useState(initialQuestion);
  const [answer, setAnswer] = useState<Answer | null>(null);
  // History belongs to this mounted article version only. The model receives each question independently.
  const [history, setHistory] = useState<Answer[]>([]);
  const [cited, setCited] = useState<{ turnId: number; index: number } | null>(null);
  const nextTurn = useRef(0);
  const thread = useRef<HTMLDivElement>(null);
  const followLatest = useRef(true);
  const controller = useRef<AbortController | null>(null);
  const highlighted = useRef<HTMLElement[]>([]);
  const returnTo = useRef<HTMLButtonElement | null>(null);
  const inputRef = useRef<HTMLTextAreaElement>(null);
  const loading = answer?.phase === "loading";
  const excerptsOnly = source.length > 8000 && source.replace(/\r\n/g, "\n").length > 8000;

  function forgetSource() {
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

  function showSource(turnId: number, claim: ArticleClaim, index: number, button: HTMLButtonElement) {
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

  async function ask(input: string) {
    const question = input.trim();
    if (!question || question.length > 400 || controller.current) return;
    const run = new AbortController();
    controller.current = run;
    const { signal } = run;
    forgetSource();
    setCited(null);
    if (question === draft.trim()) setDraft("");
    const turnId = ++nextTurn.current;
    followLatest.current = true;
    if (answer?.phase === "done") setHistory(previous => [...previous.slice(-6), answer]);
    setAnswer({ id: turnId, question, phase: "loading", claims: [], message: "正在读取原文…" });
    try {
      const contentSha256 = await computeSha256(new Blob([source]));
      if (signal.aborted) return;
      const response = await fetch(getBaseUrl() + "/api/v1/knowposts/" + encodeURIComponent(id) + "/qa/answer?streamText=true", {
        method: "POST", credentials: "omit", signal,
        headers: { "Accept": "text/event-stream", "Content-Type": "application/json" },
        body: JSON.stringify({ question, contentSha256 })
      });
      if (!response.ok) {
        const data = await response.json().catch(() => null);
        throw answerError(response.status, data?.message);
      }
      if (!response.body || !/^text\/event-stream(?:\s*;|$)/i.test(response.headers.get("content-type") || "")) {
        throw answerError(0, null);
      }
      const stream = response.body;
      await displayAnswer<ArticleAnswerEvent>(signal, emit => readArticleAnswer(stream, source, emit), event => {
        if (signal.aborted) return;
        if (event.type === "claim") {
          const blocks = sourceTargets(article.current, event.line, event.endLine);
          if (!blocks.length) throw new ArticleAnswerError("无法定位这条原文，请刷新后重试。", true);
          const visibleText = blocks.map(block => block.textContent).join("\n");
          const claim = { ...event, preview: quotePreview(event.quote, visibleText) };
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
            case "done": return { ...previous, phase: "done", pendingText: undefined, message: previous.insufficient ? previous.message : "" };
          }
        });
      });
    } catch (error) {
      if (signal.aborted) return;
      run.abort();
      forgetSource();
      setCited(null);
      const reason = error instanceof ArticleAnswerError ? error : new ArticleAnswerError("连接暂时不可用，请重试。");
      if (reason.refresh) setHistory([]);
      setAnswer({ id: turnId, question, phase: "error", claims: [], message: reason.message, refresh: reason.refresh });
    } finally {
      if (controller.current === run) controller.current = null;
    }
  }

  function stop() {
    controller.current?.abort();
    controller.current = null;
    forgetSource();
    setCited(null);
    setAnswer(previous => previous && { ...previous, phase: "stopped", claims: [], pendingText: undefined, message: "已停止本次回答。" });
  }

  function newChat() {
    controller.current?.abort();
    controller.current = null;
    forgetSource();
    setCited(null);
    setHistory([]);
    setAnswer(null);
    setDraft("");
    inputRef.current?.focus();
  }

  const turns = answer ? [...history, answer] : history;
  return (
    <aside id="article-companion" tabIndex={-1} aria-labelledby="companion-title"
      className={chat.chat + " " + chat.companion}>
      <ChatHeading id="companion-title" title="文章伴读">
        <div className={styles.tools}>
          <button type="button" className={styles.quickAsk} disabled={loading}
            title={excerptsOnly ? "长文仅读取相关选段" : "总结本文要点"}
            onClick={() => void ask(excerptsOnly ? "选段中的要点是什么？" : "这篇文章的要点是什么？")}>
            {excerptsOnly ? "读选段" : "读这篇"}
          </button>
          {turns.length > 0 && <button type="button" aria-label="新对话" title="新对话" onClick={newChat}>
            <CreateIcon width={18} height={18} aria-hidden />
          </button>}
        </div>
      </ChatHeading>
      <div className={chat.thread} ref={thread} role="log" aria-label="对话"
        onScroll={({ currentTarget: el }) => {
          followLatest.current = el.scrollHeight - el.clientHeight - el.scrollTop < 28;
        }}>
        {turns.map(turn => {
          const citations = numberCitations({
            claims: turn.claims.map(claim => ({ text: claim.text, citations: [claim] }))
          });
          const waiting = turn.phase === "loading" && !turn.insufficient;
          const message = waiting ? "" : turn.message || (turn.claims.length ? "" : "这次未返回可核对的结论。");
          return (
            <ChatExchange key={turn.id} question={turn.question} {...citations}
              pendingText={turn.pendingText}
              progress={waiting ? turn.message || "正在核对原句…" : undefined}
              selectedIndex={cited?.turnId === turn.id ? cited.index : null}
              onOpen={(claim, index, button) => showSource(turn.id, claim, index, button)}>
              {message && <p role={turn.phase === "error" ? "alert" : "status"}>{message}</p>}
              {(turn.phase === "error" || turn.phase === "stopped") &&
                <button className={styles.retry} type="button"
                  onClick={() => turn.refresh ? reload(turn.question) : void ask(turn.question)}>
                  {turn.refresh ? "重新载入正文" : "重新提问"}
                </button>}
            </ChatExchange>
          );
        })}
      </div>
      <ChatComposer id="article-question" inputRef={inputRef} draft={draft} setDraft={setDraft}
        placeholder={excerptsOnly ? "问问相关选段…" : "问问这篇文章…"}
        busy={loading} onSubmit={() => void ask(draft)} onStop={loading ? stop : undefined} />
      {cited && <button className={styles.returnAnswer} type="button" onClick={backToAnswer}>返回回答 ↑</button>}
    </aside>
  );
}
