import { useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { avatarFor } from "@/components/cards/artwork";
import { LightMark } from "./AssistantChat";
import type { CommentDraft, PostComment } from "@/services/comments";
import CommentComposer from "./CommentComposer";
import styles from "./ArticleDiscussion.module.css";

export function CommentAvatar({ name, avatar }: { name?: string | null; avatar?: string | null }) {
  const src = avatarFor(avatar ?? undefined);
  return <span className={styles.avatar} aria-hidden>
    {Array.from(name ?? "知")[0]}
    {src && <img key={src} src={src} alt="" loading="lazy" onError={event => { event.currentTarget.hidden = true; }} />}
  </span>;
}

const date = new Intl.DateTimeFormat("zh-CN", { month: "short", day: "numeric", hour: "2-digit", minute: "2-digit" });

type Props = {
  item: PostComment;
  postId: string;
  enabled: boolean;
  hasAnswer: boolean;
  retry: (item: PostComment) => Promise<void>;
  report?: (item: PostComment) => Promise<void>;
  busy: boolean;
  selected: boolean;
  privateAsk?: (comment: PostComment) => void;
  returnToSummary?: () => void;
  replying: boolean;
  reply: (id: string) => void;
  publish: (draft: CommentDraft) => Promise<void>;
  remove: (item: PostComment) => Promise<void>;
};

export default function CommentRow({ item, postId, busy, selected, privateAsk, returnToSummary, replying, reply, publish, remove,
  enabled, hasAnswer, retry, report }: Props) {
  const [confirm, setConfirm] = useState(false);
  const [error, setError] = useState("");
  const [copied, setCopied] = useState(false);
  const [fallback, setFallback] = useState("");
  const [folded, setFolded] = useState(false);
  const [reported, setReported] = useState(false);
  const status = item.assistantStatus;
  const waiting = status === "pending" || status === "running";

  useEffect(() => {
    if (!copied) return;
    const timer = window.setTimeout(() => setCopied(false), 1800);
    return () => window.clearTimeout(timer);
  }, [copied]);

  async function copyLink() {
    const url = location.origin + location.pathname + "#comment=" + item.id;
    try {
      await navigator.clipboard.writeText(url);
      setCopied(true);
    } catch {
      setFallback(url);
    }
  }

  async function deleteComment() {
    setError("");
    try {
      await remove(item);
      setConfirm(false);
    } catch {
      setError("删除失败，请重试。");
    }
  }

  async function reportAnswer() {
    if (!report || !window.confirm("举报这条知光回复？")) return;
    setError("");
    try {
      await report(item);
      setReported(true);
    } catch {
      setError("举报失败，请重试。");
    }
  }

  return (
    <div id={"comment-" + item.id} className={styles.row} tabIndex={-1} data-selected={selected || undefined}>
      {item.deleted ? <p className={styles.deleted}>评论已删除</p> : <>
        {item.assistant ? <span className={styles.avatar}><LightMark /></span>
          : <CommentAvatar name={item.authorName} avatar={item.avatar} />}
        <div className={styles.content}>
          <div className={styles.byline}>
            <strong>{item.authorName}</strong>
            {item.assistant && <span className={styles.author}>AI 回复</span>}
            {item.isAuthor && <span className={styles.author}>作者</span>}
            {item.parentId && item.parentId !== item.rootId && item.replyToName &&
              <span>回复 <strong>{item.replyToName}</strong></span>}
          </div>
          {!folded && <>
            <p className={styles.body}>
              {(status || item.assistantReplyId) && <span className={styles.tag}>@知光 </span>}
              {item.body}
            </p>
            {item.assistant && !!item.citations?.length && <div className={styles.sources}>
              {item.citations.map((source, index) =>
                <Link key={index} title={source.quote}
                  to={"/post/" + source.postId + "#comment-source=" + postId + "." + item.id + "." + index}>
                  <span>{index + 1}</span>
                  {source.postId === postId ? "原文" : source.title}
                  <svg width="12" height="12" viewBox="0 0 16 16" stroke="currentColor" strokeWidth="1.5"
                    fill="none" strokeLinecap="round" aria-hidden><path d="M4 12l8-8m-7 0h7v7" /></svg>
                </Link>)}
            </div>}
          </>}
          {waiting && <span className={styles.thinking} role="status"><LightMark />知光正在回复…</span>}
          {status === "failed" && <div className={styles.feedback} role="status">
            知光暂时未能回复
            {enabled && item.mine && <button type="button" disabled={busy} onClick={() => {
              setError("");
              void retry(item).catch(() => setError("暂时无法重试，请稍后重新提问。"));
            }}>重试</button>}
          </div>}
          {status === "cancelled" && <span className={styles.feedback}>知光回复已失效</span>}
          <div className={styles.actions}>
            <time dateTime={item.createdAt}>{date.format(new Date(item.createdAt))}</time>
            <button type="button" disabled={busy} onClick={() => {
              setConfirm(false);
              reply(replying ? "" : item.id);
            }}>{replying ? "收起" : "回复"}</button>
            {!item.assistant && item.body && privateAsk &&
              <button type="button" className={styles.privateAsk} aria-label="私下问知光" title="私下问知光"
                disabled={busy} onClick={() => privateAsk(item)}><LightMark />私下问</button>}
            {item.assistantReplyId && !hasAnswer &&
              <Link className={styles.tag} to={"#comment=" + item.assistantReplyId}>查看知光回复</Link>}
            {returnToSummary && <button type="button" className={styles.tag} onClick={returnToSummary}>返回总结</button>}
            {item.assistant && <button type="button" aria-expanded={!folded} onClick={() => setFolded(!folded)}>
              {folded ? "展开回答" : "收起回答"}
            </button>}
            <button type="button" className={styles.icon} aria-label="复制评论链接" title="复制评论链接"
              onClick={copyLink}>
              <svg width="15" height="15" viewBox="0 0 20 20" fill="none" stroke="currentColor"
                strokeWidth="1.6" strokeLinecap="round" aria-hidden>
                <path d="m8 12 4-4M7 9l-2 2a3.2 3.2 0 0 0 4.5 4.5l2-2m1.5-2.5 2-2a3.2 3.2 0 0 0-4.5-4.5l-2 2" />
              </svg>
            </button>
            {item.assistant && report && (reported ? <span role="status">已举报</span> :
              <button type="button" disabled={busy} onClick={reportAnswer}>举报</button>)}
            {item.mine && (confirm ? <span className={styles.confirm}>
              <button type="button" disabled={busy} onClick={deleteComment}>确认删除</button>
              <button type="button" disabled={busy} onClick={() => { setConfirm(false); setError(""); }}>取消</button>
            </span> : <button type="button" className={styles.icon} aria-label="删除评论" title="删除评论"
              disabled={busy} onClick={() => setConfirm(true)}>
              <svg width="15" height="15" viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="1.5"
                strokeLinecap="round" strokeLinejoin="round" aria-hidden>
                <path d="M3 5h14M8 5V3h4v2M5 5l.6 11A1 1 0 0 0 6.7 17h6.6a1 1 0 0 0 1.1-1L15 5M8.5 8v6m3-6v6" />
              </svg>
            </button>)}
            {copied && <span role="status">已复制</span>}
          </div>
          {fallback && <input readOnly aria-label="评论链接" className={styles.fallback} value={fallback}
            autoFocus onFocus={event => event.currentTarget.select()} onBlur={() => setFallback("")} />}
          {error && <p role="alert" className={styles.error}>{error}</p>}
          {replying && <CommentComposer parent={item} enabled={enabled} busy={busy} publish={publish} cancel={() => reply("")} />}
        </div>
      </>}
    </div>
  );
}
