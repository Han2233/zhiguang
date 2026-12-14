import { useEffect, useState, type RefObject } from "react";
import { Link } from "react-router-dom";
import { commentsFor } from "@/services/comments";
import { computeSha256 } from "@/services/knowpostService";
import { searchSource } from "@/services/searchAnswerEvents";
import { sourceTargets } from "./articleSource";
import styles from "./CourseDetailPage.module.css";

export function commentSourceAnchor(hash: string) {
  const match = /^#comment-source=([1-9]\d{0,18})\.([1-9]\d{0,18})\.([0-2])$/.exec(hash);
  if (match) return { postId: match[1], commentId: match[2], index: Number(match[3]) };
}

type Props = {
  anchor: NonNullable<ReturnType<typeof commentSourceAnchor>>;
  postId?: string;
  accessToken?: string;
  content: string;
  article: RefObject<HTMLDivElement>;
  ready: boolean;
  isPublic: boolean;
};

export default function CommentSource({ anchor, postId, accessToken, content, article, ready, isPublic }: Props) {
  const { postId: originPost, commentId, index } = anchor;
  const [error, setError] = useState("");

  useEffect(() => {
    if (!ready) return;
    const controller = new AbortController();
    const { signal } = controller;
    let blocks: HTMLElement[] = [];

    async function locate() {
      setError("");
      try {
        if (!isPublic || !content) throw new Error();
        const { target } = await commentsFor(originPost, accessToken).locate(commentId, signal);
        if (target.id !== commentId || target.deleted || target.assistant !== true) throw new Error();
        const source = searchSource(target.citations?.[index]);
        if (source.postId !== postId) throw new Error();
        const excerpt = content.split(/\r\n|[\r\n]/).slice(source.line - 1, source.endLine).join("\n");
        const hash = await computeSha256(new Blob([content]));
        if (signal.aborted) return;
        if (hash !== source.contentSha256.toLowerCase() || !excerpt.includes(source.quote.replace(/\r\n?/g, "\n"))) {
          throw new Error();
        }
        blocks = sourceTargets(article.current, source.line, source.endLine);
        if (!blocks.length) throw new Error();
        for (const block of blocks) block.setAttribute("data-comment-cited", "");
        blocks[0].scrollIntoView({ block: "center" });
      } catch {
        if (!signal.aborted) setError("原文引用暂时无法定位。");
      }
    }

    void locate();
    return () => {
      controller.abort();
      for (const block of blocks) block.removeAttribute("data-comment-cited");
    };
  }, [accessToken, article, commentId, content, index, isPublic, originPost, postId, ready]);

  return <div className={styles.commentSource}>
    {error && <span role="status">{error}</span>}
    <Link to={"/post/" + originPost + "#comment=" + commentId} replace>返回评论</Link>
  </div>;
}
