import { useEffect, useState } from "react";
import { Link, useNavigate } from "react-router-dom";
import { BookmarkIcon } from "@/components/icons/Icon";
import { SavedChatError, writeChat, type Bookmark, type SavedChat } from "./savedChats";
import styles from "./ChatBookmark.module.css";

type Props = {
  shelf: string;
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

export function ChatBookmark({ shelf, bookmark, setBookmark, count, disabled, snapshot }: Props) {
  const navigate = useNavigate();
  const [hasItems, setHasItems] = useState(() => hasSaved(shelf));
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

  useEffect(() => {
    const sync = (event: StorageEvent) => {
      if (event.key && !event.key.startsWith(shelf)) return;
      setHasItems(hasSaved(shelf));
      if (!event.key || event.key === shelf + bookmark?.id) setBookmark(null);
    };
    window.addEventListener("storage", sync);
    return () => window.removeEventListener("storage", sync);
  }, [shelf, bookmark, setBookmark]);

  function click(button: HTMLButtonElement) {
    if (!save) return navigate("/profile?tab=chats");
    setBelow(button.getBoundingClientRect().top < 106);
    try {
      setBookmark(writeChat(localStorage, shelf, bookmark, snapshot()));
      setHasItems(true);
      setError("");
      setNotice(bookmark ? "已更新" : "已保存到");
    } catch (reason) {
      setNotice("");
      setError(reason instanceof SavedChatError ? reason.message : "浏览器存储不可用，请检查权限和空间。");
    }
  }

  if (!count && !hasItems) return null;
  return (
    <span className={styles.wrap}>
      <button type="button" aria-label={label} title={save ? "保存对话" : "查看我的对话"}
        className={styles.bookmark} data-filled={!save || undefined} disabled={disabled}
        onClick={event => click(event.currentTarget)}>
        <BookmarkIcon width={19} height={19} fill={save ? "none" : "currentColor"} aria-hidden />
      </button>
      {notice && <span role="status" className={styles.notice} data-below={below || undefined}>
        <Link to="/profile?tab=chats">{notice}「我的对话」</Link>
      </span>}
      {error && <span role="alert" className={styles.notice} data-below={below || undefined}>{error}</span>}
    </span>
  );
}
