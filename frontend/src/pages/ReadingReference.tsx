import type { Attachment } from "./readingFocus";
import styles from "./ReadingReference.module.css";

function Mark({ focus }: { focus: Attachment }) {
  return focus.kind === "comment" ?
    <svg viewBox="0 0 16 16" width="14" height="14" fill="none" stroke="currentColor" strokeWidth="1.45" aria-hidden>
      <rect x="3" y="6.5" width="10" height="8" rx="2" />
      <path d="M5 6.5v-2a3 3 0 0 1 6 0v2M8 9.5v2" strokeLinecap="round" />
    </svg> :
    <svg viewBox="0 0 16 16" width="14" height="14" fill="currentColor" aria-hidden>
      <path d="M1.5 9c0-4 1.8-6 5-6v2C5 5 4 6 4 8h3v5H1.5zm8 0c0-4 1.8-6 5-6v2C13 5 12 6 12 8h3v5H9.5z" />
    </svg>;
}

export default function ReadingReference({ focus, open, remove }: {
  focus: Attachment;
  open: (button: HTMLButtonElement) => void;
  remove?: () => void;
}) {
  const comment = focus.kind === "comment";
  const text = comment ? focus.body : focus.quote;
  return <span className={remove ? styles.attached : styles.previous}>
    <button type="button" className={styles.preview} title={text}
      aria-label={(comment ? "查看私下询问的评论，" : "查看划选原文，") + text}
      onClick={event => open(event.currentTarget)}>
      <Mark focus={focus} />
      {comment && <strong>私下问</strong>}
      <span>{text}</span>
    </button>
    {remove && <button type="button" className={styles.clear} aria-label="移除引用" title="移除引用" onClick={remove}>
      <svg width="13" height="13" viewBox="0 0 14 14" fill="none" stroke="currentColor" strokeWidth="1.5"
        strokeLinecap="round" aria-hidden><path d="m3 3 8 8M3 11l8-8" /></svg>
    </button>}
  </span>;
}
