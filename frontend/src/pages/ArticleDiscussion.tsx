import { useEffect, useImperativeHandle, useRef, useState, type Ref } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { ProfileIcon, RefreshIcon, ChevronIcon } from "@/components/icons/Icon";
import { useAuth } from "@/context/AuthContext";
import { ApiError } from "@/services/apiClient";
import { commentsFor, type CommentDraft, type CommentPath, type PostComment } from "@/services/comments";
import DiscussionSummary from "./DiscussionSummary";
import CommentComposer from "./CommentComposer";
import CommentRow, { CommentAvatar } from "./CommentRow";
import { LightMark } from "./AssistantChat";
import { applyPath, awaitingAnswers, commentAnchor, firstPage, moreComments, posted, removed, revealComment, type Discussion, type Thread } from "./discussion";
import styles from "./ArticleDiscussion.module.css";

type Props = {
  postId: string;
  reading: boolean;
  isOwner?: boolean;
  privateAsk?: (item: PostComment) => void;
  onRevoke: (id?: string) => void;
  revealRef: Ref<(path: CommentPath) => void>;
  onTotal: (total?: number) => void;
};

export default function ArticleDiscussion({ postId, reading, onTotal, isOwner, privateAsk, onRevoke, revealRef }: Props) {
  const { tokens, user } = useAuth();
  const { hash, pathname, search, key } = useLocation();
  const navigate = useNavigate();
  const api = commentsFor(postId, tokens?.accessToken);
  const [state, setState] = useState<Discussion>();
  const [pending, setPending] = useState<string>("start");
  const [error, setError] = useState("");
  const [replyId, setReplyId] = useState("");
  const [highlight, setHighlight] = useState("");
  const [summaryOpen, setSummaryOpen] = useState(false);
  const [summaryTarget, setSummaryTarget] = useState("");
  const [jump, setJump] = useState("");
  const [refresh, setRefresh] = useState(0);
  const session = useRef<AbortController>();
  const writing = useRef(false);
  const busy = !!pending;
  const enabled = state?.assistantEnabled !== false;
  const waiting = awaitingAnswers(state).join(",");

  useEffect(() => { onTotal(state?.total); }, [onTotal, state?.total]);

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    session.current = controller;
    const anchor = commentAnchor(hash);
    const load = async () => {
      if (signal.aborted) return;
      setPending("start");
      closeSummary();
      setError("");
      setHighlight("");
      try {
        const [page, path] = await Promise.all([
          api.page(signal),
          // A broken or stale deep link must not hide the rest of the discussion.
          anchor.id ? api.locate(anchor.id, signal).catch(() => null) : undefined
        ]);
        if (signal.aborted) return;
        setState(firstPage(page, path ?? undefined));
        if (path) {
          setHighlight(path.target.id);
          if (anchor.reply && tokens && !path.target.deleted) setReplyId(path.target.id);
        } else if (anchor.id) setError("暂时无法定位这条评论。");
        if (anchor.id || anchor.section) setJump(path ? "comment-" + path.target.id : "comments");
      } catch (reason) {
        if (signal.aborted) return;
        if (reason instanceof ApiError && reason.status === 404) setState(undefined);
        setError("暂时无法加载评论。");
        if (anchor.id || anchor.section) setJump("comments");
      } finally {
        if (!signal.aborted) setPending("");
      }
    };
    queueMicrotask(load);
    return () => controller.abort();
  }, [postId, hash, key, refresh, tokens?.accessToken]);

  // Only the requester receives a job state. Check one visible question at a time
  // and stop as soon as the server returns its final reply or the user leaves.
  useEffect(() => {
    if (!waiting || busy) return;
    const controller = new AbortController();
    const { signal } = controller;
    const ids = waiting.split(",");
    let index = 0;
    let timer: number;
    let fetching = false;
    async function poll() {
      if (signal.aborted || fetching || document.visibilityState === "hidden") return;
      fetching = true;
      try {
        const path = await api.locate(ids[index++ % ids.length], signal);
        if (!signal.aborted) setState(current => current && applyPath(current, path));
      } catch (reason) {
        if (signal.aborted) return;
        if (reason instanceof ApiError && reason.status === 404) {
          setRefresh(number => number + 1);
          return;
        }
        if (reason instanceof ApiError && reason.status === 401) return;
      } finally {
        fetching = false;
      }
      if (!signal.aborted) timer = window.setTimeout(poll, 1800);
    }
    function resume() {
      window.clearTimeout(timer);
      if (document.visibilityState !== "hidden") timer = window.setTimeout(poll, 250);
    }
    timer = window.setTimeout(poll, 1400);
    document.addEventListener("visibilitychange", resume);
    return () => {
      controller.abort();
      window.clearTimeout(timer);
      document.removeEventListener("visibilitychange", resume);
    };
  }, [postId, tokens?.accessToken, waiting, busy]);

  useEffect(() => {
    if (!jump || reading) return;
    const element = document.getElementById(jump);
    if (!element) return;
    if (!element.contains(document.activeElement)) element.focus({ preventScroll: true });
    element.scrollIntoView({ block: jump === "comments" || jump === "discussion-summary" ? "start" : "center" });
    setJump("");
  }, [jump, reading]);

  function closeSummary() {
    setSummaryOpen(false);
    setSummaryTarget("");
  }

  useImperativeHandle(revealRef, () => path => reveal(path, false));

  function reveal(path: CommentPath, fromSummary = true) {
    setState(current => current && revealComment(current, path));
    setHighlight(path.target.id);
    setSummaryTarget(fromSummary ? path.target.id : "");
    setJump("comment-" + path.target.id);
  }

  function reply(id: string) {
    if (id && !tokens) return navigate("/login", { state: { from: pathname + search + "#reply=" + id } });
    setReplyId(id);
  }

  async function more(thread?: Thread) {
    const signal = session.current?.signal;
    if (!state || !signal || busy) return;
    setPending(thread ? "more-" + thread.root.id : "next");
    setError("");
    try {
      const page = await api.page(signal, thread ? thread.cursor : state.cursor, thread?.root.id);
      if (!signal.aborted) setState(moreComments(state, page, thread?.root.id));
    } catch (reason) {
      if (signal.aborted) return;
      if (reason instanceof ApiError && reason.status === 404) setRefresh(value => value + 1);
      else setError("加载失败，请重试。");
    } finally {
      if (!signal.aborted) setPending("");
    }
  }

  async function change(key: string, work: (signal: AbortSignal, current: Discussion) => Promise<void>) {
    const signal = session.current?.signal;
    if (writing.current || !state || busy || !signal || !tokens) throw new Error("请稍后重试");
    writing.current = true;
    setPending(key);
    setError("");
    try {
      await work(signal, state);
    } finally {
      writing.current = false;
      if (!signal.aborted) setPending("");
    }
  }

  function publish(draft: CommentDraft) {
    return change("send", async (signal, current) => {
      const comment = await api.publish(draft, signal);
      if (signal.aborted) return;
      closeSummary();
      setState(posted(current, comment));
      if (comment.parentId) setReplyId("");
      setHighlight(comment.id);
      setJump("comment-" + comment.id);
    });
  }

  function remove(comment: PostComment) {
    return change("delete", async (signal, current) => {
      await api.remove(comment.id, signal);
      if (signal.aborted) return;
      closeSummary();
      onRevoke(comment.id);
      const next = removed(current, comment);
      setState(next);
      if (replyId === comment.id) setReplyId("");
      // A withdrawn question can also hide AI answers on later pages.
      // Reconcile just this thread so open replies and other drafts stay in place.
      const thread = next.threads.find(row => row.root.id === comment.rootId);
      if (!thread || thread.root.replyCount <= thread.replies.filter(reply => !reply.deleted).length) return;
      try {
        const path = await api.locate(comment.rootId, signal);
        if (!signal.aborted) setState({ ...next, total: path.total ?? next.total, threads: next.threads.map(row =>
          row === thread ? { ...row, root: path.root } : row) });
      } catch (reason) {
        if (!signal.aborted && reason instanceof ApiError && reason.status === 404) setRefresh(n => n + 1);
      }
    });
  }

  async function retry(comment: PostComment) {
    await change("retry", async (signal, current) => {
      const updated = await api.retry(comment.id, signal);
      if (signal.aborted) return;
      const root = current.threads.find(item => item.root.id === updated.rootId)?.root;
      if (root) setState(applyPath(current, { root: updated.parentId ? root : updated, target: updated }));
    });
  }

  function report(comment: PostComment) {
    return change("report", signal => api.report(comment.id, signal));
  }

  async function toggleAssistant() {
    if (enabled && !window.confirm("关闭本篇 @知光、私下问和评论总结？正在生成的回复也会停止。")) return;
    try {
      await change("setting", async (signal, current) => {
        await api.setEnabled(!enabled, signal);
        if (signal.aborted) return;
        if (enabled) onRevoke();
        setState({ ...current, assistantEnabled: !enabled });
        setRefresh(n => n + 1);
      });
    } catch {
      setError("未能更新 @知光 设置。");
    }
  }

  function toggle(thread: Thread) {
    if (!state || busy) return;
    if (!thread.open && !thread.replies.length) return void more(thread);
    setState({ ...state, threads: state.threads.map(item =>
      item === thread ? { ...item, open: !item.open } : item) });
  }

  const row = (item: PostComment, thread: Thread) => (
    <CommentRow key={item.id} item={item} postId={postId} busy={busy} selected={item.id === highlight}
      privateAsk={enabled ? privateAsk : undefined}
      returnToSummary={summaryTarget === item.id ? () => setJump("discussion-summary") : undefined}
      enabled={enabled && !thread.root.deleted} retry={retry} report={tokens ? report : undefined}
      hasAnswer={thread.open && thread.replies.some(reply => reply.id === item.assistantReplyId)}
      replying={replyId === item.id} reply={reply} publish={publish} remove={remove} />
  );

  return (
    <section id="comments" tabIndex={-1} className={styles.discussion} aria-labelledby="comments-heading">
      <header className={styles.heading}>
        <h2 id="comments-heading">评论{state && <span>{state.total}</span>}</h2>
        {enabled && !!state?.total && <button type="button" className={styles.summarize}
          aria-expanded={summaryOpen} aria-controls={summaryOpen ? "discussion-summary" : undefined}
          onClick={() => summaryOpen ? closeSummary() : setSummaryOpen(true)}>
          <LightMark />大家怎么说<ChevronIcon width={12} height={12} aria-hidden />
        </button>}
        {isOwner && state && <button type="button" className={styles.setting} disabled={busy}
          aria-pressed={enabled} aria-label={(enabled ? "关闭" : "开启") + "本篇 @知光"}
          title={(enabled ? "关闭" : "开启") + "本篇 @知光"} onClick={toggleAssistant}>
          <LightMark />@知光<span />
        </button>}
        <button className={styles.icon} type="button" aria-label="刷新评论" title="刷新评论" disabled={busy}
          onClick={() => setRefresh(n => n + 1)}>
          <RefreshIcon width={17} height={17} aria-hidden />
        </button>
      </header>
      {summaryOpen && enabled && !!state?.total && <DiscussionSummary postId={postId} token={tokens?.accessToken}
        busy={busy} reveal={reveal} />}
      <div className={styles.start}>
        {tokens && user ? <>
          <CommentAvatar name={user.nickname} avatar={user.avatar} />
          <CommentComposer enabled={enabled} busy={busy || !state} publish={publish} />
        </> : <>
          <span className={styles.avatar}><ProfileIcon width={21} height={21} aria-hidden /></span>
          <button className={styles.login} type="button"
            onClick={() => navigate("/login", { state: { from: pathname + search + "#comments" } })}>
            <span>登录后发表评论</span><ChevronIcon width={16} height={16} aria-hidden />
          </button>
        </>}
      </div>
      {pending === "start" && !state && <p role="status" className={styles.status}>正在加载评论…</p>}
      {error && <p role="alert" className={styles.status}>{error}
        <button type="button" disabled={busy} onClick={() => setRefresh(n => n + 1)}>重新加载</button>
      </p>}
      {state?.threads.map(thread => {
        const { root, replies, open, cursor } = thread;
        const loading = pending === "more-" + root.id;
        const remaining = root.replyCount - replies.filter(item => !item.deleted).length;
        return <div key={root.id} className={styles.thread}>
          {row(root, thread)}
          {root.replyCount > 0 && <div className={styles.replies}>
            {open && replies.map(item => row(item, thread))}
            <div className={styles.expand}>
              {open && (cursor || (cursor === undefined && remaining > 0)) &&
                <button type="button" disabled={busy} onClick={() => void more(thread)}>
                  {loading ? "加载中…" : "加载更多回复"}
                </button>}
              <button type="button" disabled={busy} aria-expanded={open} onClick={() => toggle(thread)}>
                {open ? "收起回复" : loading ? "加载中…" : "展开 " + root.replyCount + " 条回复"}
                <ChevronIcon width={13} height={13} aria-hidden />
              </button>
            </div>
          </div>}
        </div>;
      })}
      {state?.cursor && <button type="button" className={styles.more} disabled={busy} onClick={() => void more()}>
        {pending === "next" ? "加载中…" : "加载更多评论"}
      </button>}
    </section>
  );
}
