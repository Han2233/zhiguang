import { useEffect, useState } from "react";
import { useNavigate } from "react-router-dom";
import { PageIcon } from "./AssistantChat";
import { chatPrefix, listChats, shelfKey } from "./savedChats";
import styles from "./ProfilePage.module.css";

const date = new Intl.DateTimeFormat("zh-CN", {
  year: "numeric", month: "short", day: "numeric", hour: "2-digit", minute: "2-digit"
});

export default function ProfileChats({ owner, requested }: { owner: string | null; requested: boolean }) {
  const navigate = useNavigate();
  const prefix = chatPrefix(owner);
  function read() {
    try { return listChats(localStorage, prefix); }
    catch { return null; }
  }
  const [entries, setEntries] = useState(read);
  const [removing, setRemoving] = useState("");
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    const sync = (event: StorageEvent) => {
      if (event.key && !event.key.startsWith(prefix)) return;
      setRemoving("");
      setEntries(read());
    };
    window.addEventListener("storage", sync);
    return () => window.removeEventListener("storage", sync);
  }, [prefix]);

  function remove(key: string) {
    try {
      localStorage.removeItem(key);
      setRemoving("");
      setFailed(false);
      setEntries(read());
    } catch { setFailed(true); }
  }

  if (!requested && !entries?.length) return null;
  return (
    <section aria-label="保存的对话" className={styles.posts}>
      {!owner && <h2 className={styles.guestChats}>我的对话</h2>}
      {failed && <p role="alert" className={styles.error}>删除未成功，请重试。</p>}
      {!entries ? <p role="alert" className={styles.error}>浏览器存储不可用，无法读取对话。</p> :
        !entries.length ? <p className={styles.empty}>还没有保存的对话。</p> :
        <ul className={styles.chatList}>
          {entries.map(item => {
            const key = shelfKey(owner, item.postId) + item.id;
            return (
              <li key={key}>
                <button type="button" className={styles.openChat} aria-label={"打开对话 " + item.title}
                  disabled={!item.count} onClick={() => navigate(item.postId ? "/post/" + item.postId : "/search",
                    { state: { savedChatId: item.id } })}>
                  <span className={styles.chatIcon} aria-hidden>
                    {item.postId ? <PageIcon /> :
                      <svg width="18" height="18" viewBox="0 0 20 20" fill="none" stroke="currentColor"
                        strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                        <path d="M4 3h12a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H9l-4 3v-3H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2ZM6 8h8M6 11h5" />
                      </svg>}
                  </span>
                  <span className={styles.chatInfo}>
                    <strong>{item.title}</strong>
                    <span>{[item.postId ? "文章伴读" : "问知光", item.articleTitle,
                      item.count ? item.count + " 轮" : ""].filter(Boolean).join(" · ")}</span>
                  </span>
                  {item.updatedAt > 0 && <time dateTime={new Date(item.updatedAt).toISOString()}>{date.format(item.updatedAt)}</time>}
                </button>
                {removing === key ? <div className={styles.confirm}>
                  <button type="button" onClick={() => remove(key)}>确认删除</button>
                  <button type="button" onClick={() => setRemoving("")}>取消</button>
                </div> : <button type="button" className={styles.remove} title="删除对话" aria-label={"删除对话 " + item.title}
                  onClick={() => setRemoving(key)}>
                  <svg width="17" height="17" viewBox="0 0 20 20" fill="none" stroke="currentColor"
                    strokeWidth="1.4" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
                    <path d="M3 5h14M8 5V3h4v2M5 5l.6 11A1 1 0 0 0 6.7 17h6.6a1 1 0 0 0 1.1-1L15 5M8.5 8v6m3-6v6" />
                  </svg>
                </button>}
              </li>
            );
          })}
        </ul>}
    </section>
  );
}
