import { ApiError, apiFetch } from "./apiClient.ts";
import {
  chatPrefix, listChats, newChatId, readChat, SavedChatError, shelfKey, writeChat,
  type Bookmark, type Entry, type SavedChat
} from "../pages/savedChats.ts";

const root = "/api/v1/assistant/chats";
type Snapshot = { data: SavedChat; postId?: string; updatedAt: number };

function path(id: string) {
  if (!/^(?:[0-9a-f]{32}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})$/.test(id)) {
    throw new SavedChatError("这条对话的编号无效。");
  }
  return root + "/" + id;
}

export function chatMessage(error: unknown, fallback: string) {
  if (error instanceof SavedChatError) return error.message;
  if (error instanceof ApiError) {
    if (error.status === 401 || error.status === 403) return "登录已失效，请重新登录。";
    if (error.status === 404) return "对话已被删除或无法访问。";
    if (error.status === 409) return error.message.includes("500") ? "对话已达上限，请先删除不需要的记录。" : "对话已在另一处更新，请重新打开。";
    if (error.status === 410) return "引用的评论已不可用，暂时无法访问这条对话。";
    if (error.status === 413) return "对话太长，无法保存。";
  }
  return fallback;
}

export async function listAccountChats(accessToken: string, signal: AbortSignal) {
  const response = await apiFetch<{ items: Entry[] }>(root, { accessToken, signal });
  if (!Array.isArray(response?.items)) throw new SavedChatError("暂时无法读取对话。");
  return response.items;
}

export async function removeAccountChat(accessToken: string, item: Entry) {
  await apiFetch<void>(path(item.id) + "?expectedUpdatedAt=" + item.updatedAt, { method: "DELETE", accessToken });
}

async function put(accessToken: string, id: string, postId: string | undefined, data: SavedChat, expectedUpdatedAt?: number) {
  const entry = await apiFetch<Entry>(path(id), { method: "PUT", accessToken, body: { postId, data, expectedUpdatedAt } });
  if (entry?.id !== id || (entry.postId ?? undefined) !== postId || entry.count !== data.turns.length ||
      !Number.isSafeInteger(entry.updatedAt) || entry.updatedAt <= (expectedUpdatedAt ?? 0)) {
    throw new SavedChatError("未能确认保存结果，请刷新对话列表。");
  }
  return entry;
}

export async function saveChat(accessToken: string | undefined, postId: string | undefined,
  current: Bookmark | null, data: SavedChat): Promise<Bookmark> {
  if (!accessToken) return writeChat(localStorage, shelfKey(null, postId), current, data);
  const entry = await put(accessToken, current?.id ?? newChatId(), postId, data, current?.updatedAt);
  return { id: entry.id, updatedAt: entry.updatedAt, count: entry.count };
}

// Only the ID travels in navigation state. The server resolves the owner from the current access token.
export async function openChat(accessToken: string | undefined, postId: string | undefined, id: string,
  signal: AbortSignal, restore: (data: SavedChat, signal: AbortSignal) => Promise<void>): Promise<Bookmark> {
  const endpoint = path(id);
  const result: Snapshot = accessToken
    ? await apiFetch<Snapshot>(endpoint, { accessToken, signal })
    : { ...readChat(localStorage, shelfKey(null, postId), id), postId };
  if ((result.postId ?? undefined) !== postId || result.data.kind !== (postId ? "article" : "search")) {
    throw new SavedChatError("对话与原文不匹配。");
  }
  if (!signal.aborted) await restore(result.data, signal);
  return { id, updatedAt: result.updatedAt, count: result.data.turns.length };
}

// MySQL may reorder object keys inside JSON. Compare values before clearing a retried import.
function canonical(data: SavedChat) {
  return JSON.stringify(data, (_, value) => value && typeof value === "object" && !Array.isArray(value)
    ? Object.fromEntries(Object.entries(value).sort(([a], [b]) => a.localeCompare(b))) : value);
}

async function importOne(owner: string | null, accessToken: string, item: Entry) {
  const shelf = shelfKey(owner, item.postId);
  const local = readChat(localStorage, shelf, item.id);
  if (local.updatedAt !== item.updatedAt) throw new SavedChatError("本机的对话已更新，请重新选择。");
  try {
    await put(accessToken, item.id, item.postId, local.data);
  } catch (reason) {
    if (!(reason instanceof ApiError) || reason.status !== 409) throw reason;
    const remote = await apiFetch<Snapshot>(path(item.id), { accessToken });
    if ((remote.postId ?? undefined) !== item.postId || canonical(remote.data) !== canonical(local.data)) throw reason;
  }
  // A second tab may have edited the local copy during the request.
  if (localStorage.getItem(shelf + item.id) && readChat(localStorage, shelf, item.id).updatedAt === local.updatedAt) {
    localStorage.removeItem(shelf + item.id);
  }
}

const imports = new Map<string, Promise<number>>();

// Only the signed-in account's legacy snapshots qualify for automatic migration.
export function migrateAccountChats(owner: string, accessToken: string) {
  const pending = imports.get(owner);
  if (pending) return pending;
  const importAll = async () => {
    let entries: Entry[];
    try { entries = listChats(localStorage, chatPrefix(owner)); }
    catch { return 0; } // Browser storage can be disabled without affecting cloud access.
    let failed = 0;
    // The server timestamps each import. Upload oldest first to preserve the local order.
    for (const item of entries.reverse()) {
      try { await importOne(owner, accessToken, item); }
      catch { failed++; }
    }
    return failed;
  };
  const task = importAll().finally(() => imports.delete(owner));
  imports.set(owner, task);
  return task;
}

// A guest must choose a specific conversation before login. No content goes into the URL.
let transfer: { ticket: string; item: Entry; expires: number; owner?: string; task?: Promise<void> } | undefined;
export function guestTransferPath(item: Entry) {
  const ticket = newChatId();
  transfer = { ticket, item, expires: Date.now() + 10 * 60_000 };
  return "/profile?tab=chats&sync=" + ticket;
}

export function finishGuestTransfer(ticket: string, owner: string, accessToken: string) {
  const pending = transfer;
  if (!pending || ticket !== pending.ticket || pending.expires <= Date.now() ||
      (pending.owner && pending.owner !== owner)) return;
  pending.owner = owner;
  pending.task ??= importOne(null, accessToken, pending.item).catch(error => {
    pending.task = undefined;
    throw error;
  });
  return pending.task;
}
