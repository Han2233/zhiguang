import { useEffect, useRef, useState } from "react";
import { Link, useNavigate } from "react-router-dom";
import { BookmarkIcon } from "@/components/icons/Icon";
import { chatMessage, saveChat } from "@/services/chatArchive";
import { shelfKey, type Bookmark, type SavedChat } from "./savedChats";
import styles from "./ChatBookmark.module.css";

type Props = {
  accessToken?: string;
  postId?: string;
  bookmark: Bookmark | null;
  setBookmark: (bookmark: Bookmark | null) => void;
  count: number;
  disabled: boolean;
  snapshot: () => SavedChat;
};

function hasSaved(shelf: string) {
  try { return Object.keys(localStorage).some(key => key.startsWith(shelf)); }
  catch { return false; }
}

export function ChatBookmark({ accessToken, postId, bookmark, setBookmark, count, disabled, snapshot }: Props) {
  const navigate = useNavigate();
  const shelf = shelfKey(null, postId);
  const [hasItems, setHasItems] = useState(() => !accessToken && hasSaved(shelf));
  const [saving, setSaving] = useState(false);
  const writing = useRef<Promise<Bookmark> | null>(null);
  const [notice, setNotice] = useState("");
  const [below, setBelow] = useState(false);
  const [error, setError] = useState("");
  const current = !!bookmark && count === bookmark.count;
  const save = count > 0 && !current;
  const label = save ? "保存对话" : current ? "已保存对话" : "查看已保存对话";

  useEffect(() => {
    if (!notice && !error) return;
    const timer = window.setTimeout(() => { setNotice(""); setError(""); }, error ? 4000 : 2400);
    return () => window.clearTimeout(timer);
  }, [notice, error]);

  // An earlier request can finish after starting a new conversation.
  useEffect(() => {
    if (count === 0) {
      writing.current = null;
      setSaving(false);
      setNotice("");
      setError("");
    }
  }, [count]);
  useEffect(() => () => { writing.current = null; }, []);

  useEffect(() => {
    if (accessToken) return;
    const sync = (event: StorageEvent) => {
      if (event.key && !event.key.startsWith(shelf)) return;
      setHasItems(hasSaved(shelf));
      if (!event.key || event.key === shelf + bookmark?.id) setBookmark(null);
    };
    window.addEventListener("storage", sync);
    return () => window.removeEventListener("storage", sync);
  }, [accessToken, shelf, bookmark, setBookmark]);

  async function click(button: HTMLButtonElement) {
    if (writing.current) return;
    if (!save) return navigate("/profile?tab=chats");
    setBelow(button.getBoundingClientRect().top < 106);
    setSaving(true);
    setError("");
    setNotice("");
    const task = saveChat(accessToken, postId, bookmark, snapshot());
    writing.current = task;
    try {
      const mark = await task;
      if (writing.current !== task) return;
      setBookmark(mark);
      if (!accessToken) setHasItems(true);
      setNotice(accessToken ? (bookmark ? "已更新" : "已保存到") : "已存本机 · ");
    } catch (reason) {
      if (writing.current !== task) return;
      setError(chatMessage(reason, accessToken ? "保存未成功，请重试。" : "浏览器存储不可用，请检查权限和空间。"));
    } finally {
      if (writing.current === task) {
        writing.current = null;
        setSaving(false);
      }
    }
  }

  if (!count && !hasItems) return null;
  return (
    <span className={styles.wrap}>
      <button type="button" aria-label={saving ? "正在保存对话" : label} title={save ? "保存对话" : "查看我的对话"}
        className={styles.bookmark} data-filled={!save || undefined} disabled={disabled || saving} aria-busy={saving}
        onClick={event => void click(event.currentTarget)}>
        <BookmarkIcon width={19} height={19} fill={save ? "none" : "currentColor"} aria-hidden />
      </button>
      {notice && <span role="status" className={styles.notice} data-below={below || undefined}>
        <Link to="/profile?tab=chats">{notice}「我的对话」</Link>
      </span>}
      {error && <span role="alert" className={styles.notice} data-below={below || undefined}>{error}</span>}
    </span>
  );
}
