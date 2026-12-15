import { useEffect, useRef, useState } from "react";
import { Link, useLocation, useNavigate, useParams } from "react-router-dom";
import AppLayout from "@/components/layout/AppLayout";
import { avatarFor, coverFor } from "@/components/cards/artwork";
import { ChevronIcon } from "@/components/icons/Icon";
import styles from "./CourseDetailPage.module.css";
import { computeSha256, knowpostService } from "@/services/knowpostService";
import { useAuth } from "@/context/AuthContext";
import type { KnowpostDetailResponse } from "@/types/knowpost";
import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import LikeFavBar from "@/components/common/LikeFavBar";
import FollowButton from "@/components/common/FollowButton";

import type { CommentPath } from "@/services/comments";
import ArticleCompanion, { type ReadingActions } from "./ArticleCompanion";
import ArticleDiscussion from "./ArticleDiscussion";
import CommentSource, { commentSourceAnchor } from "./CommentSource";
import { LightMark } from "./AssistantChat";
import { markSourceLines, sourceTargets } from "./articleSource";
import { assistantOwner, readOpenCitation } from "./searchAssistantSession";
import { checkSearchAnswer } from "@/services/searchAssistant";
import { planCitation } from "./learningPlan";

const CourseDetail = ({ id }: { id?: string }) => {
  const navigate = useNavigate();
  const location = useLocation();
  const { tokens, user } = useAuth();
  const owner = assistantOwner(user, tokens?.accessToken);
  const commentSource = commentSourceAnchor(location.hash);
  const snapshot = commentSource ? null : readOpenCitation(owner);
  const study = commentSource ? null : planCitation(owner, location.state?.studyCitation, id);
  const citation = snapshot && snapshot.source.postId === id && snapshot.citationTicket === location.state?.assistantCitation
    ? snapshot : study;
  const [detail, setDetail] = useState<KnowpostDetailResponse | null>(null);
  const [attempt, setAttempt] = useState(0);
  const [retryQuestion, setRetryQuestion] = useState("");
  const [body, setBody] = useState<{ text: string; version: number; hash?: string }>({ text: "", version: 0 });
  const [citationError, setCitationError] = useState("");
  const contentText = body.text;
  const [error, setError] = useState<string | null>(null);
  const [previewIndex, setPreviewIndex] = useState(0);
  const dialog = useRef<HTMLDialogElement>(null);
  const [contentError, setContentError] = useState<string | null>(null);
  const [reading, setReading] = useState(false);
  const [commentCount, setCommentCount] = useState<number>();
  const sourceRef = useRef<HTMLDivElement>(null);
  const readingActions = useRef<ReadingActions>(null);
  const revealComment = useRef<(path: CommentPath) => void>(null);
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
      setBody(previous => ({ text: "", version: previous.version }));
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
          const response = await fetch(resp.contentUrl, { credentials: "omit", cache: (attempt || citation) ? "reload" : "default", signal });
          if (!response.ok) throw new Error("加载正文失败");
          const text = await response.text();
          const hash = citation && window.crypto?.subtle ? await computeSha256(new Blob([text])) : undefined;
          if (!signal.aborted) setBody(previous => ({ text, hash, version: previous.version + 1 }));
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
  }, [attempt, id, tokens?.accessToken, citation]);

  useEffect(() => {
    if (!citation || !body.text || !tokens?.accessToken || !sourceRef.current) return;
    const controller = new AbortController();
    const { signal } = controller;
    const { source, contextId } = citation;
    let blocks: HTMLElement[] = [];
    setCitationError("");
    const verify = async () => {
      try {
        const current = await checkSearchAnswer(contextId, tokens.accessToken, signal);
        if (signal.aborted) return;
        const excerpt = body.text.split(/\r\n|[\r\n]/).slice(source.line - 1, source.endLine).join("\n");
        if (current && detail?.visible === "public" && body.hash === source.contentSha256.toLowerCase() &&
            excerpt.includes(source.quote.replace(/\r\n?/g, "\n"))) {
          blocks = sourceTargets(sourceRef.current, source.line, source.endLine);
        }
        if (!blocks.length) {
          setCitationError("引用版本已过期或原文位置有变化。");
          return;
        }
        for (const block of blocks) block.setAttribute("data-search-cited", "");
        blocks[0].scrollIntoView({ block: "center" });
      } catch {
        if (!signal.aborted) setCitationError("暂时无法核对这条引用。");
      }
    };
    void verify();
    return () => {
      controller.abort();
      for (const block of blocks) block.removeAttribute("data-search-cited");
    };
  }, [body, citation, detail?.visible, tokens?.accessToken]);

  const returnToAssistant = citation && <button className={styles.searchReturn} type="button"
    onClick={() => navigate(-1)}>{study ? "返回学习路线" : "返回问知光"} ↑</button>;
  const returnToComment = commentSource && <CommentSource key={location.hash} anchor={commentSource}
    article={sourceRef} accessToken={tokens?.accessToken} postId={id} content={contentText}
    ready={!!error || (!!detail && !reading)} isPublic={detail?.visible === "public"} />;

  const goBack = () => {
    if (window.history.state?.idx > 0) navigate(-1);
    else navigate("/");
  };
  const back = <button className={styles.back} onClick={goBack}><ChevronIcon width={17} height={17} />返回</button>;
  if (!detail) return (
    <AppLayout>
      <div className={styles.loading}>
        {back}
        {returnToAssistant}
        {returnToComment}
        {error ? <p role="alert">{error} <button className="ghost-button" onClick={() => setAttempt(attempt + 1)}>重试</button></p>
          : <p role="status">正在载入文章…</p>}
      </div>
    </AppLayout>
  );

  const images = (detail.images ?? []).map(coverFor);
  const authorId = detail.authorId ?? parseAvatarUserId(detail.authorAvatar);
  const step = (offset: number) => setPreviewIndex(i => (i + offset + images.length) % images.length);
  const canAsk = detail.visible === "public" && !!contentText.trim();
  const jumpTo = (sectionId: string) => {
    const section = document.getElementById(sectionId);
    section?.focus({ preventScroll: true });
    section?.scrollIntoView({ block: "start" });
  };
  const markdown = (text: string) => (
    <div className={styles.markdown} ref={sourceRef}>
      <ReactMarkdown remarkPlugins={[remarkGfm]} rehypePlugins={[markSourceLines]} components={{
        a: ({ node, ...props }) => <a {...props} target="_blank" rel="noreferrer" />
      }}>{text}</ReactMarkdown>
    </div>
  );
  return (
    <AppLayout>
      <div className={styles.reader} data-loading-source={reading && detail.visible === "public" || undefined}>
        <article className={styles.article}>
          {back}
          {citationError && citation && <p className={styles.citationError} role="status">{citationError}</p>}
          <h1>{detail.title}</h1>
          <div className={styles.meta}>
            {detail.authorAvatar && <img src={avatarFor(detail.authorAvatar)} alt="" />}
            <strong>{detail.authorNickname}</strong>
            {authorId && String(user?.id) !== String(authorId) ? <FollowButton targetUserId={authorId} /> : null}
            {detail.publishTime && <time dateTime={detail.publishTime}>{new Date(detail.publishTime).toLocaleDateString("zh-CN")}</time>}
            <div className={styles.engagement} data-public={detail.visible === "public" || undefined}>
              {canAsk && <button type="button" className={styles.mobileCompanion} aria-controls="article-companion"
                onClick={() => jumpTo("article-companion")}>
                <LightMark />问这篇文章<ChevronIcon width={13} height={13} aria-hidden />
              </button>}
              <LikeFavBar entityId={detail.id}
                initialCounts={{ like: detail.likeCount ?? 0, fav: detail.favoriteCount ?? 0 }}
                initialState={{ liked: detail.liked, faved: detail.faved }}
              />
              {detail.visible === "public" && <button type="button" className={styles.jump} title="查看评论"
                aria-label="查看评论" aria-controls="comments" onClick={() => jumpTo("comments")}>
                <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor"
                  strokeWidth="1.6" strokeLinejoin="round" strokeLinecap="round" aria-hidden>
                  <path d="M20.5 11.4a8.2 8.2 0 0 1-8.5 8 9.4 9.4 0 0 1-3.4-.6L4 20l1.1-4.1a7.8 7.8 0 0 1-1.6-4.5 8.5 8.5 0 0 1 17 0Z" />
                  <path d="M8.5 11.5h.1m3.3 0h.1m3.3 0h.1" />
                </svg>
                {commentCount}
              </button>}
            </div>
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
        {canAsk && <ArticleCompanion key={JSON.stringify([id, body.version, owner])} accessToken={tokens?.accessToken} id={id ?? detail.id}
          actions={readingActions} revealComment={path => revealComment.current?.(path)}
          articleTitle={detail.title} savedId={attempt === 0 ? location.state?.savedChatId : undefined} source={contentText} article={sourceRef} initialQuestion={retryQuestion}
          reload={question => { setRetryQuestion(question); setAttempt(value => value + 1); }} />}
        {detail.visible === "public" && <ArticleDiscussion key={owner ?? "guest"} postId={detail.id}
          reading={reading} onTotal={setCommentCount} revealRef={revealComment}
          privateAsk={canAsk ? item => readingActions.current?.askComment(item) : undefined}
          onRevoke={id => readingActions.current?.revokeComment(id)}
          isOwner={detail.authorId != null && user != null && String(detail.authorId) === String(user.id)} />}
      </div>
      {location.state?.savedChatId && !reading && !canAsk && !contentError &&
        <p role="alert" className={styles.citationError}>当前文章无法伴读，这条对话暂时无法打开。</p>}
      {returnToAssistant}
      {returnToComment}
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

export default function CourseDetailPage() {
  const { id } = useParams<{ id: string }>();
  return <CourseDetail key={id} id={id} />;
}
