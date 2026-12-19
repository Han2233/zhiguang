import { useLayoutEffect, type MouseEvent, type ReactNode, type RefObject } from "react";
import { ChevronIcon } from "@/components/icons/Icon";
import styles from "./AssistantChat.module.css";

type HeadingProps = { id: string; title: string; children?: ReactNode };

export function ChatHeading({ id, title, children }: HeadingProps) {
  return (
    <header className={styles.heading}>
      <h2 id={id}><LightMark />{title}</h2>
      {children}
    </header>
  );
}

type ComposerProps = {
  id: string;
  inputRef: RefObject<HTMLTextAreaElement>;
  draft: string;
  setDraft: (value: string) => void;
  placeholder: string;
  busy: boolean;
  onSubmit: () => void;
  onStop?: () => void;
  sendLabel?: string;
  suggestion?: string;
  children?: ReactNode;
};

export function ChatComposer({
  id, inputRef, draft, setDraft, placeholder, busy, onSubmit, onStop, sendLabel = "发送", suggestion, children
}: ComposerProps) {
  useLayoutEffect(() => {
    const field = inputRef.current;
    if (!field) return;
    field.style.height = "auto";
    field.style.height = field.scrollHeight + "px";
  }, [draft, inputRef]);

  return (
    <form className={styles.composer} onSubmit={event => {
      event.preventDefault();
      if (busy) return;
      inputRef.current?.focus({ preventScroll: true });
      onSubmit();
    }}>
      {children}
      <div className={styles.inputRow}>
        <textarea id={id} ref={inputRef} rows={1} maxLength={400} value={draft}
          aria-label="给知光发消息" placeholder={onStop ? "可以先写下一个问题…" : placeholder}
          enterKeyHint="send" readOnly={busy && !onStop} onChange={event => setDraft(event.target.value)}
          onKeyDown={event => {
            if (event.key !== "Enter" || event.shiftKey || event.altKey || event.metaKey || event.ctrlKey ||
                event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229) return;
            event.preventDefault();
            if (!busy) onSubmit();
          }} />
        {!draft && !busy && suggestion && <button className={styles.insert}
          type="button" title={"填入搜索词 · " + suggestion} aria-label="填入搜索词"
          onClick={() => { setDraft(suggestion.slice(0, 400)); inputRef.current?.focus(); }}>
          <svg width="18" height="18" viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="1.6"
            strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <path d="M16 4 5 15M5 6v9h9" />
          </svg>
        </button>}
        {onStop ? <button key="stop" className={styles.send} type="button" aria-label="停止回答" title="停止回答"
          onClick={() => { onStop(); inputRef.current?.focus(); }}>
          <svg width="18" height="18" viewBox="0 0 18 18" aria-hidden="true">
            <rect x="3" y="3" width="12" height="12" rx="2.5" fill="currentColor" />
          </svg>
        </button> :
        <button key="send" className={styles.send} type="submit" disabled={busy || !draft.trim()}
          aria-label={sendLabel} title={sendLabel}>
          <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.3"
            strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <path d="M12 20V4m-7 7 7-7 7 7" />
          </svg>
        </button>}
      </div>
    </form>
  );
}

type Reference = { title?: string; author?: string; quote: string; preview?: string };
type ExchangeProps<T extends Reference> = {
  question: string;
  questionContext?: ReactNode;
  passages: { text: string; numbers: number[] }[];
  references: T[];
  onOpen: (source: T, index: number, button: HTMLButtonElement) => void;
  disabled?: boolean;
  selectedIndex?: number | null;
  progress?: string;
  pendingText?: string;
  expandSources?: boolean;
  children?: ReactNode;
};

export function ChatExchange<T extends Reference>({
  question, questionContext, passages, references, onOpen, disabled, selectedIndex, progress, pendingText, expandSources, children
}: ExchangeProps<T>) {
  function sourceButton(source: T, index: number, full: boolean) {
    const label = [source.title, (full || !source.title) && (source.preview ?? source.quote)].filter(Boolean).join("，");
    return {
      disabled,
      "aria-label": "查看原文 " + (index + 1) + "，" + label,
      "aria-pressed": selectedIndex === undefined ? undefined : selectedIndex === index,
      onClick: (event: MouseEvent<HTMLButtonElement>) => onOpen(source, index, event.currentTarget)
    };
  }

  return (
    <section className={styles.exchange}>
      {questionContext}
      <p className={styles.question} data-message="user" aria-label="我">{question}</p>
      <div className={styles.reply} data-message="assistant" aria-label="知光">
        <span className={styles.avatar}><LightMark /></span>
        <div className={styles.bubble}>
          {passages.map(({ text, numbers }, i) => <p key={i}>{text}
            {numbers.map(n => {
              const source = references[n - 1];
              return <button key={n} type="button" className={styles.citation} data-citation={n}
                title={[source.title, source.preview ?? source.quote].filter(Boolean).join("\n")}
                {...sourceButton(source, n - 1, false)}>{n}</button>;
            })}
          </p>)}
          {children}
          {pendingText && <p data-pending-text aria-live="off">
            {pendingText}<span className={styles.cursor} aria-hidden="true" />
          </p>}
          {progress && !pendingText && <span className={styles.typing} role="status" aria-label={progress}>
            <i /><i /><i />
          </span>}
          {!!references.length && <details className={styles.sources} open={expandSources || undefined}>
            <summary onClick={event => {
              // Only reveal a list opened by the reader. Restored lists keep their saved position.
              const details = event.currentTarget.closest("details");
              window.requestAnimationFrame(() => {
                if (details?.open) details.scrollIntoView({ block: "nearest" });
              });
            }}>
              <PageIcon />{references.length} 处原文<ChevronIcon width={14} height={14} aria-hidden />
            </summary>
            <ol>{references.map((source, i) => (
              <li key={i}>
                <button type="button" {...sourceButton(source, i, true)}>
                  <span className={styles.ordinal}>{i + 1}</span>
                  <span className={styles.excerpt}>
                    {source.title && <strong>{source.title}{source.author && <span> · {source.author}</span>}</strong>}
                    <q>{source.preview ?? source.quote}</q>
                  </span>
                  <ChevronIcon width={16} height={16} aria-hidden />
                </button>
              </li>
            ))}</ol>
          </details>}
        </div>
      </div>
    </section>
  );
}

export function LightMark() {
  return (
    <svg width="24" height="24" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
      <path d="M10.3 3.1c.23-.83 1.4-.83 1.62 0l1.06 3.94c.62 2.27 2.39 4.05 4.66 4.66l3.07.83c.81.22.81 1.38 0 1.6l-3.07.83a6.65 6.65 0 0 0-4.66 4.66l-.69 2.55a1.22 1.22 0 0 1-2.36 0l-.69-2.55a6.65 6.65 0 0 0-4.66-4.66l-3.07-.83c-.81-.22-.81-1.38 0-1.6l3.07-.83a6.65 6.65 0 0 0 4.66-4.66z" />
      <path d="m19.3.9.8 2.6c.16.53.58.95 1.12 1.12l2.28.7-2.28.71c-.54.17-.96.59-1.12 1.12l-.8 2.6-.8-2.6a1.7 1.7 0 0 0-1.12-1.12l-2.28-.7 2.28-.71c.54-.17.96-.59 1.12-1.12z" />
    </svg>
  );
}

export function PageIcon() {
  return (
    <svg width="15" height="15" viewBox="0 0 18 18" fill="none" stroke="currentColor"
      strokeWidth="1.45" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d="M11 2H4a1 1 0 0 0-1 1v12a1 1 0 0 0 1 1h10a1 1 0 0 0 1-1V6zM11 2v4h4M6 9h6M6 12h4" />
    </svg>
  );
}
