import { useEffect, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { BookmarkIcon } from "@/components/icons/Icon";
import { listChats, readChat, SavedChatError, writeChat, type Bookmark, type Entry, type SavedChat } from "./savedChats";
import styles from "./ChatBookmark.module.css";

type Props = {
  shelf: string;
  bookmark: Bookmark | null;
  setBookmark: (bookmark: Bookmark | null) => void;
  count: number;
  disabled: boolean;
  snapshot: () => SavedChat;
  restore: (data: SavedChat, signal: AbortSignal) => Promise<void>;
};

function hasSaved(shelf: string) {
  try { return Object.keys(localStorage).some(key => key.startsWith(shelf)); }
  catch { return false; }
}

const date = new Intl.DateTimeFormat("zh-CN", { month: "short", day: "numeric", hour: "2-digit", minute: "2-digit" });

export function ChatBookmark({ shelf, bookmark, setBookmark, count, disabled, snapshot, restore }: Props) {
  const [hasItems, setHasItems] = useState(() => hasSaved(shelf));
  const [items, setItems] = useState<Entry[]>([]);
  const [removing, setRemoving] = useState("");
  const [opening, setOpening] = useState("");
  const [notice, setNotice] = useState("");
  const [below, setBelow] = useState(false);
  const [error, setError] = useState("");
  const dialog = useRef<HTMLDialogElement>(null);
  const request = useRef<AbortController | null>(null);
  const current = !!bookmark && count === bookmark.count;
  const save = count > 0 && !current;
  const label = save ? "保存对话" : current ? "已保存对话" : "查看已保存对话";

  useEffect(() => {
    if (!notice) return;
    const timer = window.setTimeout(() => setNotice(""), 2000);
    return () => window.clearTimeout(timer);
  }, [notice]);

  useEffect(() => {
    const sync = (event: StorageEvent) => {
      if (event.key && !event.key.startsWith(shelf)) return;
      setHasItems(hasSaved(shelf));
      if (!event.key || event.key === shelf + bookmark?.id) setBookmark(null);
      if (dialog.current?.open) dialog.current.close();
    };
    window.addEventListener("storage", sync);
    return () => window.removeEventListener("storage", sync);
  }, [shelf, bookmark, setBookmark]);
  useEffect(() => () => request.current?.abort(), []);

  function click(button: HTMLButtonElement) {
    setBelow(button.getBoundingClientRect().top < 106);
    try {
      if (save) {
        setBookmark(writeChat(localStorage, shelf, bookmark, snapshot()));
        setHasItems(true);
        setNotice(bookmark ? "对话已更新" : "已保存到此浏览器");
        return;
      }
      const entries = listChats(localStorage, shelf);
      setHasItems(!!entries.length);
      setItems(entries);
      if (!entries.length) { setBookmark(null); return; }
      setNotice("");
      setError("");
      setRemoving("");
      dialog.current?.showModal();
    } catch (reason) {
      setNotice(reason instanceof SavedChatError ? reason.message : "浏览器存储不可用，请检查权限和空间。");
    }
  }

  async function open(entry: Entry) {
    if (request.current) return;
    const controller = new AbortController();
    request.current = controller;
    setError("");
    setRemoving("");
    setOpening(entry.id);
    try {
      const { data, updatedAt } = readChat(localStorage, shelf, entry.id);
      await restore(data, controller.signal);
      if (controller.signal.aborted) return;
      setBookmark({ id: entry.id, updatedAt, count: data.turns.length });
      dialog.current?.close();
    } catch (reason) {
      if (controller.signal.aborted) return;
      setError(reason instanceof SavedChatError ? reason.message : "暂时无法核对原文，请重试。");
    } finally {
      if (request.current === controller) {
        request.current = null;
        setOpening("");
      }
    }
  }

  function remove(id: string) {
    try {
      localStorage.removeItem(shelf + id);
      if (bookmark?.id === id) setBookmark(null);
      const remaining = items.filter(item => item.id !== id);
      setItems(remaining);
      setHasItems(!!remaining.length);
      setError("");
      setRemoving("");
      if (!remaining.length) dialog.current?.close();
    } catch { setError("删除未成功，请重试。"); }
  }

  if (!count && !hasItems) return null;
  return (
    <span className={styles.wrap}>
      <button type="button" aria-label={label} title={current ? "已保存，查看全部" : label}
        className={styles.bookmark} data-filled={!save || undefined} disabled={disabled}
        aria-haspopup={save ? undefined : "dialog"} onClick={event => click(event.currentTarget)}>
        <BookmarkIcon width={19} height={19} fill={save ? "none" : "currentColor"} aria-hidden />
      </button>
      {notice && <span role="status" className={styles.notice} data-below={below || undefined}>{notice}</span>}
      {createPortal(
        <dialog ref={dialog} className={styles.dialog} role="dialog" aria-label="已保存的对话"
          onClick={e => { if (e.target === e.currentTarget) dialog.current?.close(); }}
          onClose={() => { request.current?.abort(); request.current = null; setOpening(""); setItems([]); }}>
          <div className={styles.body}>
            <div className={styles.heading}>
              <h3>已保存的对话</h3>
              <button type="button" aria-label="关闭" onClick={() => dialog.current?.close()}>
                <svg width="18" height="18" viewBox="0 0 20 20" stroke="currentColor" strokeWidth="1.6" aria-hidden>
                  <path d="m4 4 12 12M16 4 4 16" />
                </svg>
              </button>
            </div>
            {error && <p role="alert">{error}</p>}
            <ul>{items.map(item => (
              <li key={item.id}>
                <button type="button" className={styles.row} aria-label={"打开对话 " + item.title}
                  disabled={!!opening} onClick={() => void open(item)}>
                  <strong>{item.title}</strong>
                  <span>{opening === item.id ? "正在核对原文…" : item.updatedAt ?
                    date.format(item.updatedAt) + " · " + item.count + " 轮" : ""}</span>
                </button>
                {removing === item.id ? <>
                  <button type="button" className={styles.confirm} onClick={() => remove(item.id)}>确认删除</button>
                  <button type="button" onClick={() => setRemoving("")}>取消</button>
                </> : <button type="button" disabled={!!opening} aria-label={"删除对话 " + item.title} title="删除对话"
                  onClick={() => setRemoving(item.id)}>
                  <svg width="17" height="17" viewBox="0 0 20 20" fill="none" stroke="currentColor"
                    strokeWidth="1.4" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
                    <path d="M3 5h14M8 5V3h4v2M5 5l.6 11A1 1 0 0 0 6.7 17h6.6a1 1 0 0 0 1.1-1L15 5M8.5 8v6m3-6v6" />
                  </svg>
                </button>}
              </li>
            ))}</ul>
          </div>
        </dialog>, document.body)}
    </span>
  );
}
