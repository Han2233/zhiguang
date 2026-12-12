import { useEffect, useRef, useState } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import AppLayout from "@/components/layout/AppLayout";
import { avatarFor, coverFor } from "@/components/cards/artwork";
import { ChevronIcon } from "@/components/icons/Icon";
import styles from "./CourseDetailPage.module.css";
import { knowpostService } from "@/services/knowpostService";
import { useAuth } from "@/context/AuthContext";
import type { KnowpostDetailResponse } from "@/types/knowpost";
import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import LikeFavBar from "@/components/common/LikeFavBar";
import FollowButton from "@/components/common/FollowButton";

const CourseDetailPage = () => {
  const { id } = useParams<{ id: string }>();
  const navigate = useNavigate();
  const { tokens, user } = useAuth();
  const [detail, setDetail] = useState<KnowpostDetailResponse | null>(null);
  const [attempt, setAttempt] = useState(0);
  const [contentText, setContentText] = useState<string>("");
  const [error, setError] = useState<string | null>(null);
  const [previewIndex, setPreviewIndex] = useState(0);
  const dialog = useRef<HTMLDialogElement>(null);
  const [contentError, setContentError] = useState<string | null>(null);
  const [reading, setReading] = useState(false);
  // RAG 问答状态
  const [ragQuestion, setRagQuestion] = useState<string>("");
  const [ragAnswer, setRagAnswer] = useState<string>("");
  const [ragLoading, setRagLoading] = useState<boolean>(false);
  const [ragError, setRagError] = useState<string | null>(null);
  const ragESRef = useRef<EventSource | null>(null);
  const ragTopK = 5;
  const ragMaxTokens = 1024;
  // 从头像 URL 推断作者 ID（示例：.../avatars/3-xxxx.jpg → 3）
  const parseAvatarUserId = (url?: string): string | undefined => {
    if (!url) return undefined;
    const m = url.match(/\/avatars\/(\d+)-/);
    return m?.[1];
  };

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    const run = async () => {
      if (signal.aborted || !id) return;
      setError(null);
      setDetail(null);
      setContentText("");
      setContentError(null);
      setReading(false);
      try {
        const resp = await knowpostService.detail(id, tokens?.accessToken, signal);
        if (signal.aborted) return;
        setDetail(resp);
        if (!resp.contentUrl) return;
        if (resp.visible !== "public" && !tokens?.accessToken) {
          setContentError("该知文非公开，请登录后查看正文");
          return;
        }
        setReading(true);
        try {
          const response = await fetch(resp.contentUrl, { credentials: "omit", signal });
          if (!response.ok) throw new Error("加载正文失败");
          const text = await response.text();
          if (!signal.aborted) setContentText(text);
        } catch {
          if (!signal.aborted) setContentError("暂时无法载入正文。");
        } finally {
          if (!signal.aborted) setReading(false);
        }
      } catch (err) {
        if (!signal.aborted) setError(err instanceof Error ? err.message : "加载失败");
      }
    };
    queueMicrotask(run);
    return () => controller.abort();
  }, [attempt, id, tokens?.accessToken]);

  // 启动 RAG 流式问答
  const startRag = () => {
    if (!id) return;
    const q = ragQuestion.trim();
    if (!q) return;
    if (detail && detail.visible !== "public") {
      setRagError("仅公开知文支持问答");
      return;
    }
    setRagError(null);
    setRagAnswer("");
    // 关闭之前的连接
    if (ragESRef.current) {
      try { ragESRef.current.close(); } catch {}
      ragESRef.current = null;
    }
    const url = `/api/v1/knowposts/${id}/qa/stream?question=${encodeURIComponent(q)}&topK=${ragTopK}&maxTokens=${ragMaxTokens}`;
    const es = new EventSource(url);
    ragESRef.current = es;
    setRagLoading(true);
    es.onmessage = (e) => {
      setRagAnswer((prev) => prev + (e.data ?? ""));
    };
    es.onerror = () => {
      setRagLoading(false);
      // 不展示“连接中断或后端异常”，静默关闭连接
      try { es.close(); } catch {}
      ragESRef.current = null;
    };
  };

  const stopRag = () => {
    if (ragESRef.current) {
      try { ragESRef.current.close(); } catch {}
      ragESRef.current = null;
    }
    setRagLoading(false);
  };

  useEffect(() => {
    return () => {
      // 页面卸载时关闭 SSE
      if (ragESRef.current) {
        try { ragESRef.current.close(); } catch {}
        ragESRef.current = null;
      }
    };
  }, []);

  const goBack = () => {
    if (window.history.state?.idx > 0) navigate(-1);
    else navigate("/");
  };
  const back = <button className={styles.back} onClick={goBack}><ChevronIcon width={17} height={17} />返回</button>;
  if (!detail) return (
    <AppLayout>
      <div className={styles.loading}>
        {back}
        {error ? <p role="alert">{error} <button className="ghost-button" onClick={() => setAttempt(attempt + 1)}>重试</button></p>
          : <p role="status">正在载入文章…</p>}
      </div>
    </AppLayout>
  );

  const images = (detail.images ?? []).map(coverFor);
  const authorId = detail.authorId ?? parseAvatarUserId(detail.authorAvatar);
  const step = (offset: number) => setPreviewIndex(i => (i + offset + images.length) % images.length);
  const markdown = (text: string) => (
    <div className={styles.markdown}>
      <ReactMarkdown remarkPlugins={[remarkGfm]} components={{
        a: ({ node, ...props }) => <a {...props} target="_blank" rel="noreferrer" />
      }}>{text}</ReactMarkdown>
    </div>
  );
  return (
    <AppLayout>
      <div className={styles.reader}>
        <article className={styles.article}>
          {back}
          <h1>{detail.title}</h1>
          <div className={styles.meta}>
            {detail.authorAvatar && <img src={avatarFor(detail.authorAvatar)} alt="" />}
            <strong>{detail.authorNickname}</strong>
            {authorId && String(user?.id) !== String(authorId) ? <FollowButton targetUserId={authorId} /> : null}
            {detail.publishTime && <time dateTime={detail.publishTime}>{new Date(detail.publishTime).toLocaleDateString("zh-CN")}</time>}
            <LikeFavBar entityId={detail.id}
              initialCounts={{ like: detail.likeCount ?? 0, fav: detail.favoriteCount ?? 0 }}
              initialState={{ liked: detail.liked, faved: detail.faved }}
            />
          </div>
          {images.length > 0 && <div className={styles.gallery}>
            {images.map((src, index) => (
              <button key={index} onClick={() => { setPreviewIndex(index); dialog.current?.showModal(); }}
                aria-label={"查看大图 " + (index + 1)}>
                <img src={src} alt="" />
              </button>
            ))}
          </div>}
          {reading ? <p role="status">正在载入正文…</p> :
            contentError ? <p role="alert">{contentError} <a href={detail.contentUrl} target="_blank" rel="noreferrer">查看原文</a></p>
            : contentText ? markdown(contentText) : <p>{detail.description || "这篇知文没有正文。"}</p>}
          <div className={styles.tags}>
            {detail.tags?.map(tag => <Link key={tag} to={"/search?" + new URLSearchParams({q:tag})}>#{tag}</Link>)}
          </div>
        </article>
        {detail.visible === "public" && <aside className={styles.panel}>
          <h2>文章问答</h2>
          <p>根据这篇知文的内容回答。</p>
          <textarea aria-label="提问" placeholder="这篇文章的核心观点是什么？" value={ragQuestion}
            onChange={event => setRagQuestion(event.target.value)} />
          {ragLoading ? <button onClick={stopRag}>停止生成</button>
            : <button onClick={startRag} disabled={!ragQuestion.trim()}>发送</button>}
          {ragError && <p role="alert">{ragError}</p>}
          {ragAnswer ? markdown(ragAnswer) : ragLoading && <p role="status">正在生成…</p>}
        </aside>}
      </div>
      {images.length > 0 && (
        <dialog ref={dialog} aria-label="图片预览" className={styles.preview}
          onClick={e => { if (e.target === e.currentTarget) dialog.current?.close(); }}
          onKeyDown={e => {
            if (e.key === "ArrowLeft") step(-1);
            if (e.key === "ArrowRight") step(1);
          }}>
          <img src={images[previewIndex]} alt={detail.title} />
          <button aria-label="关闭" className={styles.close} onClick={() => dialog.current?.close()}>×</button>
          {images.length > 1 && <>
            <button aria-label="上一张" className={styles.prev} onClick={() => step(-1)}><ChevronIcon /></button>
            <button aria-label="下一张" className={styles.next} onClick={() => step(1)}><ChevronIcon /></button>
          </>}
        </dialog>
      )}
    </AppLayout>
  );
};

export default CourseDetailPage;
