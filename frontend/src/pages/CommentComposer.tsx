import { useRef, useState, type FormEvent } from "react";
import { commentDraft, type CommentDraft, type PostComment } from "@/services/comments";
import { ApiError } from "@/services/apiClient";
import { LightMark } from "./AssistantChat";
import styles from "./ArticleDiscussion.module.css";

type Props = {
  parent?: PostComment;
  busy: boolean;
  enabled: boolean;
  publish: (draft: CommentDraft) => Promise<void>;
  cancel?: () => void;
};

export default function CommentComposer({ parent, busy, enabled, publish, cancel }: Props) {
  const [value, setValue] = useState("");
  const [asking, setAsking] = useState(false);
  const [candidate, setCandidate] = useState<{ start: number; end: number }>();
  const [sending, setSending] = useState(false);
  const [error, setError] = useState("");
  const previous = useRef<CommentDraft>();
  const input = useRef<HTMLTextAreaElement>(null);
  const length = Array.from(value.trim()).length;
  const label = parent ? "回复 " + parent.authorName : "写评论";
  const showMenu = enabled && !asking && !!candidate;
  const blocked = busy || sending || !length || length > 500 || (asking && !enabled);

  function selectAssistant() {
    if (!enabled || sending) return;
    // The mention is structured metadata. Retain all text outside the selected token.
    if (candidate) setValue(value.slice(0, candidate.start) + value.slice(candidate.end));
    setAsking(true);
    setError("");
    setCandidate(undefined);
    input.current?.focus();
    if (candidate) requestAnimationFrame(() => input.current?.setSelectionRange(candidate.start, candidate.start));
  }

  async function submit(event: FormEvent) {
    event.preventDefault();
    if (blocked) return;
    const draft = commentDraft(value, parent?.id, previous.current, asking);
    previous.current = draft;
    setSending(true);
    setError("");
    try {
      await publish(draft);
      previous.current = undefined;
      setValue("");
      setAsking(false);
      setCandidate(undefined);
      if (input.current) input.current.style.height = "";
    } catch (reason) {
      if (reason instanceof ApiError && reason.status === 401) setError("登录已过期，请重新登录。");
      else if (reason instanceof ApiError && [400, 404, 409, 429].includes(reason.status)) setError(reason.message);
      else setError("没有确认发送结果，请重试。");
    } finally {
      setSending(false);
    }
  }

  return (
    <form className={styles.compose} onSubmit={submit}>
      <div className={styles.editor}>
        <div className={styles.field}>
          {asking && <button type="button" className={styles.chip} aria-label="取消 @知光" disabled={sending}
            onClick={() => { setAsking(false); setError(""); input.current?.focus(); }}>
            <LightMark /> @知光{!enabled && " · 本篇已关闭"} <span aria-hidden>×</span>
          </button>}
          <textarea ref={input} rows={1} aria-label={asking ? "公开问知光" : label} placeholder={asking ? "公开问知光…" : label + "…"} autoFocus={!!parent}
            readOnly={sending} value={value} aria-invalid={length > 500}
            onBlur={() => setCandidate(undefined)}
            onSelect={event => {
              const field = event.currentTarget;
              if (candidate && (field.selectionStart !== candidate.end || field.selectionEnd !== candidate.end)) {
                setCandidate(undefined);
              }
            }}
            onChange={event => {
              const field = event.currentTarget;
              const end = field.selectionStart;
              const native = event.nativeEvent as InputEvent;
              const token = enabled && !asking && native.inputType !== "insertFromPaste" &&
                /(?:^|[\s，。！？])([@＠](?:知光?)?)$/.exec(field.value.slice(0, end));
              setCandidate(token ? { start: end - token[1].length, end } : undefined);
              field.style.height = "auto";
              field.style.height = field.scrollHeight + "px";
              setValue(field.value);
              setError("");
            }}
            onKeyDown={event => {
              if (event.nativeEvent.isComposing || event.keyCode === 229) return;
              if (showMenu && !event.shiftKey) {
                if (event.key === "Enter" || event.key === "Tab") {
                  event.preventDefault();
                  selectAssistant();
                  return;
                }
                if (event.key === "Escape") {
                  setCandidate(undefined);
                  return;
                }
              }
              if (event.key === "Escape" && !sending) cancel?.();
              if (event.key === "Enter" && !event.shiftKey) {
                event.preventDefault();
                event.currentTarget.form?.requestSubmit();
              }
            }} />
          {showMenu && <button className={styles.candidate} type="button" onMouseDown={event => event.preventDefault()}
            onClick={selectAssistant}><LightMark />知光 <span>公开回复</span></button>}
        </div>
        {enabled && !asking && <button className={styles.mention} type="button" disabled={sending}
          aria-label="@知光" title="公开问知光" onMouseDown={event => event.preventDefault()} onClick={selectAssistant}>
          <LightMark /><span>@知光</span>
        </button>}
        {cancel && <button type="button" className={styles.icon} disabled={sending}
          onClick={cancel} aria-label="取消回复" title="取消回复">
          <svg width="16" height="16" viewBox="0 0 16 16" stroke="currentColor" strokeWidth="1.5" aria-hidden>
            <path d="m4 4 8 8m0-8-8 8" />
          </svg>
        </button>}
        <button type="submit" className={asking ? styles.publicSend : styles.send}
          aria-label={asking ? "公开发送" : parent ? "发送回复" : "发布评论"}
          aria-busy={sending} disabled={blocked}>
          {asking ? "公开发送" : <svg width="17" height="17" viewBox="0 0 20 20" stroke="currentColor" strokeWidth="1.9"
            fill="none" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
            <path d="M10 16V4m-6 6 6-6 6 6" />
          </svg>}
        </button>
      </div>
      {length >= 450 && <span className={length > 500 ? styles.error : styles.counter}>{length} / 500</span>}
      {error && <p role="alert" className={styles.error}>{error}</p>}
    </form>
  );
}
