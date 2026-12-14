import { useRef, useState, type FormEvent } from "react";
import { commentDraft, type CommentDraft, type PostComment } from "@/services/comments";
import { ApiError } from "@/services/apiClient";
import styles from "./ArticleDiscussion.module.css";

type Props = {
  parent?: PostComment;
  busy: boolean;
  publish: (draft: CommentDraft) => Promise<void>;
  cancel?: () => void;
};

export default function CommentComposer({ parent, busy, publish, cancel }: Props) {
  const [value, setValue] = useState("");
  const [sending, setSending] = useState(false);
  const [error, setError] = useState("");
  const previous = useRef<CommentDraft>();
  const input = useRef<HTMLTextAreaElement>(null);
  const length = Array.from(value.trim()).length;
  const label = parent ? "回复 " + parent.authorName : "写评论";

  async function submit(event: FormEvent) {
    event.preventDefault();
    if (busy || sending || !length || length > 500) return;
    const draft = commentDraft(value, parent?.id, previous.current);
    previous.current = draft;
    setSending(true);
    setError("");
    try {
      await publish(draft);
      previous.current = undefined;
      setValue("");
      if (input.current) input.current.style.height = "";
    } catch (reason) {
      if (reason instanceof ApiError && reason.status === 401) setError("登录已过期，请重新登录。");
      else if (reason instanceof ApiError && [400, 404, 409].includes(reason.status)) setError(reason.message);
      else setError("没有确认发送结果，请重试。");
    } finally {
      setSending(false);
    }
  }

  return (
    <form className={styles.compose} onSubmit={submit}>
      <div className={styles.editor}>
        <textarea ref={input} rows={1} aria-label={label} placeholder={label + "…"} autoFocus={!!parent}
          readOnly={sending} value={value} aria-invalid={length > 500}
          onChange={event => {
            const field = event.currentTarget;
            field.style.height = "auto";
            field.style.height = field.scrollHeight + "px";
            setValue(field.value);
            setError("");
          }}
          onKeyDown={event => {
            if (event.nativeEvent.isComposing || event.keyCode === 229) return;
            if (event.key === "Escape" && !sending) cancel?.();
            if (event.key === "Enter" && !event.shiftKey) {
              event.preventDefault();
              event.currentTarget.form?.requestSubmit();
            }
          }} />
        {cancel && <button type="button" className={styles.icon} disabled={sending}
          onClick={cancel} aria-label="取消回复" title="取消回复">
          <svg width="16" height="16" viewBox="0 0 16 16" stroke="currentColor" strokeWidth="1.5" aria-hidden>
            <path d="m4 4 8 8m0-8-8 8" />
          </svg>
        </button>}
        <button type="submit" className={styles.send} aria-label={parent ? "发送回复" : "发布评论"}
          aria-busy={sending} disabled={busy || sending || !length || length > 500}>
          <svg width="17" height="17" viewBox="0 0 20 20" stroke="currentColor" strokeWidth="1.9"
            fill="none" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
            <path d="M10 16V4m-6 6 6-6 6 6" />
          </svg>
        </button>
      </div>
      {length >= 450 && <span className={length > 500 ? styles.error : styles.counter}>{length} / 500</span>}
      {error && <p role="alert" className={styles.error}>{error}</p>}
    </form>
  );
}
