import { useEffect, useState } from "react";
import { useNavigate, useSearchParams } from "react-router-dom";
import { PageIcon } from "./AssistantChat";
import { useAuth } from "@/context/AuthContext";
import { ApiError } from "@/services/apiClient";
import { chatMessage, finishGuestTransfer, guestTransferPath, listAccountChats, migrateAccountChats, removeAccountChat } from "@/services/chatArchive";
import { chatPrefix, listChats, readChat, shelfKey, type Entry } from "./savedChats";
import styles from "./ProfilePage.module.css";

const date = new Intl.DateTimeFormat("zh-CN", {
  year: "numeric", month: "short", day: "numeric", hour: "2-digit", minute: "2-digit"
});

export default function ProfileChats({ owner, requested }: { owner: string | null; requested: boolean }) {
  const navigate = useNavigate();
  const { tokens, isLoading } = useAuth();
  const accessToken = tokens?.accessToken;
  const [params] = useSearchParams();
  const transfer = params.get("sync");
  const [entries, setEntries] = useState<Entry[]>([]);
  const [loading, setLoading] = useState(true);
  const [removing, setRemoving] = useState("");
  const [deleting, setDeleting] = useState(false);
  const [error, setError] = useState("");
  const [refresh, reload] = useState(0);

  useEffect(() => {
    const sync = (event: StorageEvent) => {
      if (!event.key || event.key.startsWith(chatPrefix(null))) reload(n => n + 1);
    };
    const visible = () => { if (!document.hidden) reload(n => n + 1); };
    if (owner) document.addEventListener("visibilitychange", visible);
    else window.addEventListener("storage", sync);
    return () => {
      window.removeEventListener("storage", sync);
      document.removeEventListener("visibilitychange", visible);
    };
  }, [owner]);

  useEffect(() => {
    if (owner && (isLoading || !accessToken)) return;
    const run = new AbortController();
    const { signal } = run;
    const load = async () => {
      if (signal.aborted) return;
      setError("");
      setRemoving("");
      try {
        if (!owner || !accessToken) {
          setEntries(listChats(localStorage, chatPrefix(null)));
          return;
        }
        const failed = await migrateAccountChats(owner, accessToken);
        if (signal.aborted) return;
        if (failed) setError("部分旧对话未能同步，已保留本机副本。");
        if (transfer) {
          try {
            await finishGuestTransfer(transfer, owner, accessToken);
          } catch {
            if (!signal.aborted) setError("同步未成功，访客记录仍保留在本机。");
          }
        }
        if (signal.aborted) return;
        const remote = await listAccountChats(accessToken, signal);
        if (!signal.aborted) setEntries(remote);
      } catch (reason) {
        if (!signal.aborted) setError(chatMessage(reason, "暂时无法加载对话。"));
      } finally {
        if (!signal.aborted) setLoading(false);
      }
    };
    queueMicrotask(load);
    return () => run.abort();
  }, [owner, accessToken, isLoading, transfer, refresh]);

  async function remove(item: Entry) {
    if (deleting) return;
    setDeleting(true);
    setError("");
    try {
      if (owner && accessToken) {
        await removeAccountChat(accessToken, item);
      } else if (!owner) {
        const shelf = shelfKey(null, item.postId);
        if (item.updatedAt && readChat(localStorage, shelf, item.id).updatedAt !== item.updatedAt) {
          reload(n => n + 1);
          return;
        }
        localStorage.removeItem(shelf + item.id);
      } else return;
      setEntries(previous => previous.filter(entry => entry.id !== item.id));
    } catch (reason) {
      if (reason instanceof ApiError && [404, 409].includes(reason.status)) reload(n => n + 1);
      else setError(chatMessage(reason, "删除未成功，请重试。"));
    } finally {
      setRemoving("");
      setDeleting(false);
    }
  }

  if (!requested && !entries.length && !error) return null;
  return (
    <section aria-label="保存的对话" className={styles.posts}>
      {!owner && <h2 className={styles.guestChats}>我的对话</h2>}
      {error && <p role="alert" className={styles.error}>{error} <button type="button" onClick={() => reload(n => n + 1)}>重试</button></p>}
      {loading ? <p role="status" className={styles.status}>正在加载对话…</p> :
        !entries.length ? (!error && <p className={styles.empty}>还没有保存的对话。</p>) :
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
                {!owner && item.count > 0 && removing !== key && (
                  <button type="button" className={styles.sync} onClick={() =>
                    navigate("/login", { state: { from: guestTransferPath(item) } })}>登录同步</button>
                )}
                {removing === key ? <div className={styles.confirm}>
                  <button type="button" disabled={deleting} onClick={() => void remove(item)}>确认删除</button>
                  <button type="button" onClick={() => setRemoving("")}>取消</button>
                </div> : <button type="button" disabled={deleting} className={styles.remove} title="删除对话" aria-label={"删除对话 " + item.title}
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
