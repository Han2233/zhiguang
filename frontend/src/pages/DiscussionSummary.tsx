import { useEffect, useRef, useState } from "react";
import { ChevronIcon } from "@/components/icons/Icon";
import { ApiError } from "@/services/apiClient";
import { commentsFor, type CommentPath, type DiscussionDigest, type DiscussionSource } from "@/services/comments";
import { LightMark } from "./AssistantChat";
import { matchesSource } from "./discussion";
import styles from "./ArticleDiscussion.module.css";

const labels = { author: "作者补充", reader: "读者看法", question: "大家在问", contrast: "不同看法" };
const date = new Intl.DateTimeFormat("zh-CN", { month: "short", day: "numeric", hour: "2-digit", minute: "2-digit" });

type Props = {
  postId: string;
  token?: string;
  busy: boolean;
  reveal: (path: CommentPath) => void;
};

export default function DiscussionSummary({ postId, token, busy, reveal }: Props) {
  const [digest, setDigest] = useState<DiscussionDigest>();
  const [error, setError] = useState("");
  const [attempt, setAttempt] = useState(0);
  const [location, setLocation] = useState<{ key: string; status: "loading" | "error" }>();
  const session = useRef<AbortController>();

  useEffect(() => {
    const controller = new AbortController();
    session.current = controller;
    const { signal } = controller;
    setDigest(undefined);
    setError("");
    setLocation(undefined);
    // React can replay effects on mount. Only start the request for the live panel.
    queueMicrotask(async () => {
      if (signal.aborted) return;
      try {
        const data = await commentsFor(postId, token).summary(signal);
        if (!signal.aborted) setDigest(data);
      } catch (reason) {
        if (signal.aborted) return;
        if (reason instanceof ApiError && reason.status === 409) setError("评论有更新，再看一次吧。");
        else if (reason instanceof ApiError && reason.status === 404) setError("当前讨论无法总结。");
        else setError("暂时没能整理好评论。");
      }
    });
    return () => controller.abort();
  }, [postId, token, attempt]);

  async function locate(source: DiscussionSource, key: string) {
    const signal = session.current?.signal;
    if (!signal || signal.aborted || busy || location?.status === "loading") return;
    setLocation({ key, status: "loading" });
    try {
      const path = await commentsFor(postId, token).locate(source.id, signal);
      if (signal.aborted) return;
      if (matchesSource(path, source)) reveal(path);
      else {
        setDigest(undefined);
        setError("原评论有变化，请重新查看。");
      }
      setLocation(undefined);
    } catch (reason) {
      if (signal.aborted) return;
      if (reason instanceof ApiError && [400, 401, 403, 404, 409, 410, 412].includes(reason.status)) {
        setDigest(undefined);
        setError("无法核对原评论，请重新载入总结。");
        setLocation(undefined);
      } else {
        setLocation({ key, status: "error" });
      }
    }
  }

  return (
    <section className={styles.summary} id="discussion-summary" tabIndex={-1} aria-label="大家怎么说">
      {error ? <div className={styles.feedback} role="alert">{error}
        <button type="button" onClick={() => setAttempt(n => n + 1)}>重试</button>
      </div> : !digest ? <span className={styles.thinking} role="status"><LightMark />正在读评论…</span>
        : digest.mode === "empty" ? <span role="status">还没有可以整理的留言。</span> : <>
          <div className={styles.summaryMeta}>
            <span>{digest.mode === "quotes" ? "原评论摘录" : "AI 总结"} · 参考 {digest.sampled} / {digest.total} 条真人评论</span>
            <time dateTime={digest.generatedAt}>{date.format(new Date(digest.generatedAt))}</time>
          </div>
          {digest.mode === "quotes" && digest.degraded && <div className={styles.feedback} role="status">
            暂时没能生成总结。
            <button type="button" disabled={busy} onClick={() => setAttempt(n => n + 1)}>重试</button>
          </div>}
          {digest.points.map((point, index) => <div key={index} className={styles.point}>
            <p><strong>{digest.mode === "quotes" ? (point.kind === "author" ? "作者" : "读者") : labels[point.kind]}</strong>
              {point.text}</p>
            {point.sources.map(source => {
              const key = index + "-" + source.id;
              const status = location?.key === key ? location.status : undefined;
              const disabled = busy || location?.status === "loading";
              return <div key={source.id}>
                <button type="button" className={styles.quote} title={source.quote}
                  aria-label={"查看原评论，" + source.quote} disabled={disabled}
                  onClick={() => void locate(source, key)}>
                  <span>{source.quote}</span><ChevronIcon width={13} height={13} aria-hidden />
                </button>
                {status === "loading" && <div className={styles.feedback} role="status">正在打开原评论…</div>}
                {status === "error" && <div className={styles.feedback}>
                  <span role="alert">暂时打不开原评论。</span>
                  <button type="button" disabled={disabled} onClick={() => void locate(source, key)}>重试</button>
                </div>}
              </div>;
            })}
          </div>)}
        </>}
    </section>
  );
}
