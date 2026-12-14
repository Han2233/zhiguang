import { useEffect, useRef, useState } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { ProfileIcon, RefreshIcon, ChevronIcon } from "@/components/icons/Icon";
import { useAuth } from "@/context/AuthContext";
import { ApiError } from "@/services/apiClient";
import { commentsFor, type CommentDraft, type PostComment } from "@/services/comments";
import CommentComposer from "./CommentComposer";
import CommentRow, { CommentAvatar } from "./CommentRow";
import { commentAnchor, firstPage, moreComments, posted, removed, type Discussion, type Thread } from "./discussion";
import styles from "./ArticleDiscussion.module.css";

type Props = {
  postId: string;
  reading: boolean;
  onTotal: (total?: number) => void;
};

export default function ArticleDiscussion({ postId, reading, onTotal }: Props) {
  const { tokens, user } = useAuth();
  const { hash, pathname, search } = useLocation();
  const navigate = useNavigate();
  const api = commentsFor(postId, tokens?.accessToken);
  const [state, setState] = useState<Discussion>();
  const [pending, setPending] = useState<string>("start");
  const [error, setError] = useState("");
  const [replyId, setReplyId] = useState("");
  const [highlight, setHighlight] = useState("");
  const [jump, setJump] = useState("");
  const [refresh, setRefresh] = useState(0);
  const session = useRef<AbortController>();
  const writing = useRef(false);
  const busy = !!pending;

  useEffect(() => { onTotal(state?.total); }, [onTotal, state?.total]);

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    session.current = controller;
    const anchor = commentAnchor(hash);
    const load = async () => {
      if (signal.aborted) return;
      setPending("start");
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
  }, [postId, hash, refresh]);

  useEffect(() => {
    if (!jump || reading) return;
    const element = document.getElementById(jump);
    if (!element) return;
    if (!element.contains(document.activeElement)) element.focus({ preventScroll: true });
    element.scrollIntoView({ block: jump === "comments" ? "start" : "center" });
    setJump("");
  }, [jump, reading]);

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
      setState(removed(current, comment));
      if (replyId === comment.id) setReplyId("");
    });
  }

  function toggle(thread: Thread) {
    if (!state || busy) return;
    if (!thread.open && !thread.replies.length) return void more(thread);
    setState({ ...state, threads: state.threads.map(item =>
      item === thread ? { ...item, open: !item.open } : item) });
  }

  const row = (item: PostComment) => (
    <CommentRow key={item.id} item={item} busy={busy} selected={item.id === highlight}
      replying={replyId === item.id} reply={reply} publish={publish} remove={remove} />
  );

  return (
    <section id="comments" tabIndex={-1} className={styles.discussion} aria-labelledby="comments-heading">
      <header className={styles.heading}>
        <h2 id="comments-heading">评论{state && <span>{state.total}</span>}</h2>
        <button className={styles.icon} type="button" aria-label="刷新评论" title="刷新评论" disabled={busy}
          onClick={() => setRefresh(n => n + 1)}>
          <RefreshIcon width={17} height={17} aria-hidden />
        </button>
      </header>
      <div className={styles.start}>
        {tokens && user ? <>
          <CommentAvatar name={user.nickname} avatar={user.avatar} />
          <CommentComposer busy={busy || !state} publish={publish} />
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
          {row(root)}
          {root.replyCount > 0 && <div className={styles.replies}>
            {open && replies.map(row)}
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
