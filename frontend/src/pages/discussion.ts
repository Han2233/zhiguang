import type { CommentPage, CommentPath, PostComment } from "../services/comments";

export type Thread = {
  root: PostComment;
  replies: PostComment[];
  open: boolean;
  // undefined means we only have selected replies, null means the last page has arrived.
  cursor?: string | null;
};
export type Discussion = { threads: Thread[]; total: number; cursor?: string | null };

export function commentAnchor(hash: string) {
  const match = /^#(comment|reply)=([1-9]\d{0,18})$/.exec(hash);
  return { id: match?.[2], reply: match?.[1] === "reply", section: hash === "#comments" };
}

function mergeReplies(known: PostComment[], more: PostComment[]) {
  const byId = new Map([...known, ...more].map(item => [item.id, item]));
  return Array.from(byId.values()).sort((a, b) =>
    Date.parse(a.createdAt) - Date.parse(b.createdAt) || a.id.length - b.id.length || a.id.localeCompare(b.id));
}

function thread(root: PostComment): Thread {
  return { root, replies: [], open: false };
}

// Direct links can point to a root or reply well past the first page. Keep its path
// visible, then merge ordinary pages by ID without walking every preceding page.
export function firstPage(page: CommentPage, path?: CommentPath): Discussion {
  const threads = page.items.filter(item => item.id !== path?.root.id).map(thread);
  if (path) {
    const pinned = thread(path.root);
    if (path.target.id !== path.root.id) {
      const parent = path.parent && path.parent.id !== path.root.id ? [path.parent] : [];
      pinned.replies = mergeReplies(parent, [path.target]);
      pinned.open = true;
    }
    threads.unshift(pinned);
  }
  return { threads, total: page.total, cursor: page.nextCursor };
}

export function moreComments(state: Discussion, page: CommentPage, rootId?: string): Discussion {
  if (rootId) {
    const threads = state.threads.map(item => item.root.id === rootId
      ? { ...item, replies: mergeReplies(item.replies, page.items), open: true, cursor: page.nextCursor ?? null }
      : item);
    return { ...state, total: page.total, threads };
  }
  const known = new Set(state.threads.map(item => item.root.id));
  const rows = page.items.filter(item => !known.has(item.id)).map(thread);
  return { total: page.total, cursor: page.nextCursor, threads: [...state.threads, ...rows] };
}

export function posted(state: Discussion, comment: PostComment): Discussion {
  if (!comment.parentId) {
    if (state.threads.some(item => item.root.id === comment.id)) return state;
    return { ...state, total: state.total + 1, threads: [thread(comment), ...state.threads] };
  }
  const current = state.threads.find(item => item.root.id === comment.rootId);
  if (!current || current.replies.some(reply => reply.id === comment.id)) return state;
  const next = { ...current, open: true, replies: mergeReplies(current.replies, [comment]),
    root: { ...current.root, replyCount: current.root.replyCount + 1 } };
  return { ...state, total: state.total + 1, threads: state.threads.map(item => item === current ? next : item) };
}

export function removed(state: Discussion, comment: PostComment): Discussion {
  const threads = state.threads.flatMap(item => {
    if (item.root.id !== comment.rootId) return [item];
    const deletingRoot = comment.id === item.root.id;
    const root: PostComment = deletingRoot
      ? { id: item.root.id, rootId: item.root.id, createdAt: item.root.createdAt, deleted: true,
          isAuthor: false, mine: false, replyCount: item.root.replyCount }
      : { ...item.root, replyCount: Math.max(0, item.root.replyCount - 1) };
    if (root.deleted && !root.replyCount) return [];
    const replies = item.replies.filter(reply => reply.id !== comment.id)
      .map(reply => reply.parentId === comment.id ? { ...reply, replyToName: "已删除" } : reply);
    return [{ ...item, root, replies }];
  });
  return { ...state, total: Math.max(0, state.total - 1), threads };
}
