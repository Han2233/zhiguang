import { useEffect, useRef, useState, type RefObject } from "react";
import { ArrowRightIcon, SparkIcon } from "@/components/icons/Icon";
import { getBaseUrl } from "@/services/apiClient";
import { computeSha256 } from "@/services/knowpostService";
import { answerError, ArticleAnswerError, readArticleAnswer, type ArticleClaim } from "@/services/articleAnswer";
import { sourceTargets } from "./articleSource";
import styles from "./CourseDetailPage.module.css";

type Answer = {
  question: string;
  phase: "loading" | "done" | "error" | "stopped";
  claims: ArticleClaim[];
  message: string;
  refresh?: boolean;
  insufficient?: boolean;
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
  const [cited, setCited] = useState<number | null>(null);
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

  function showSource(claim: ArticleClaim, index: number, button: HTMLButtonElement) {
    forgetSource();
    const nodes = sourceTargets(article.current, claim.line, claim.endLine);
    if (!nodes.length) return;
    highlighted.current = nodes;
    returnTo.current = button;
    setCited(index);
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
    setAnswer({ question, phase: "loading", claims: [], message: "正在读取原文…" });
    try {
      const contentSha256 = await computeSha256(new Blob([source]));
      if (signal.aborted) return;
      const response = await fetch(getBaseUrl() + "/api/v1/knowposts/" + encodeURIComponent(id) + "/qa/answer", {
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
      await readArticleAnswer(response.body, source, event => {
        if (signal.aborted) return;
        if (event.type === "claim" && !sourceTargets(article.current, event.line, event.endLine).length) {
          throw new ArticleAnswerError("无法定位这条原文，请刷新后重试。", true);
        }
        setAnswer(previous => {
          if (!previous) return previous;
          switch (event.type) {
            case "progress": return { ...previous, message: event.text };
            case "insufficient": return { ...previous, message: event.text, insufficient: true };
            case "claim": return { ...previous, claims: [...previous.claims, event], message: "" };
            case "done": return { ...previous, phase: "done", message: previous.insufficient ? previous.message : "" };
          }
        });
      });
    } catch (error) {
      if (signal.aborted) return;
      forgetSource();
      setCited(null);
      const reason = error instanceof ArticleAnswerError ? error : new ArticleAnswerError("连接暂时不可用，请重试。");
      setAnswer({ question, phase: "error", claims: [], message: reason.message, refresh: reason.refresh });
    } finally {
      if (controller.current === run) controller.current = null;
    }
  }

  function stop() {
    controller.current?.abort();
    controller.current = null;
    forgetSource();
    setCited(null);
    setAnswer(previous => previous && { ...previous, phase: "stopped", claims: [], message: "已停止本次回答。" });
  }

  return (
    <aside id="article-companion" tabIndex={-1} aria-labelledby="companion-title" className={styles.panel}>
      <div className={styles.panelBody}>
        <h2 id="companion-title"><SparkIcon width={20} height={20} />文章伴读</h2>
        <p className={styles.panelIntro}>
          {excerptsOnly ? "本文较长，AI 只读检索到的相关段落。" : "AI 根据本文回答，点引文核对原文。"}
        </p>
        <form onSubmit={event => { event.preventDefault(); void ask(draft); }}>
          <label className={styles.promptLabel} htmlFor="article-question">你想了解什么？</label>
          <textarea ref={inputRef} id="article-question" placeholder="例如，作者为什么这样判断？" rows={3} maxLength={400}
            value={draft} onChange={event => setDraft(event.target.value)} />
          <div className={styles.actions}>
            <button type="button" className={styles.quickAsk} disabled={loading}
              onClick={() => void ask(excerptsOnly ? "选段中的要点是什么？" : "这篇文章的要点是什么？")}>
              {excerptsOnly ? "读选段" : "读这篇"}
            </button>
            {loading ? <button type="button" className={styles.primary} onClick={stop}>停止回答</button>
              : <button className={styles.primary} type="submit" disabled={!draft.trim()}>提问 <ArrowRightIcon width={15} height={15} /></button>}
          </div>
        </form>
        {answer && <section className={styles.answer} aria-label="本次回答">
          <h3>{answer.question}</h3>
          {answer.claims.map((claim, index) => <div key={index} className={styles.claim}>
            <p>{claim.text}</p>
            <button type="button" className={styles.citation} aria-pressed={cited === index}
              onClick={event => showSource(claim, index, event.currentTarget)}>
              <span className={styles.quote}>{claim.quote}</span>
              <span className={styles.quoteLink}>查看原文 <ArrowRightIcon width={14} height={14} /></span>
            </button>
          </div>)}
          <div role={answer.phase === "error" ? "alert" : "status"} className={styles.answerStatus}>
            {answer.message || (loading ? "正在核对原句…" : answer.claims.length ? "" : "这次未返回可核对的结论。")}
          </div>
          {(answer.phase === "error" || answer.phase === "stopped") &&
            <button className={styles.retry} type="button" onClick={() => answer.refresh ? reload(answer.question) : void ask(answer.question)}>
              {answer.refresh ? "重新载入正文" : "重新提问"}
            </button>}
        </section>}
      </div>
      {cited !== null && <button className={styles.returnAnswer} type="button" onClick={backToAnswer}>返回回答 ↑</button>}
    </aside>
  );
}
