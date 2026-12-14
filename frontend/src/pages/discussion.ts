import type { CommentPage, CommentPath, DiscussionSource, PostComment } from "../services/comments";

export type Thread = {
  root: PostComment;
  replies: PostComment[];
  open: boolean;
  // undefined means we only have selected replies, null means the last page has arrived.
  cursor?: string | null;
};
export type Discussion = { threads: Thread[]; total: number; cursor?: string | null; assistantEnabled?: boolean };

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

export function applyPath(state: Discussion, path: CommentPath): Discussion {
  const { root, parent, target, assistantReply } = path;
  const incoming = [parent, target, assistantReply].filter((item): item is PostComment =>
    item != null && item.id !== root.id);
  const threads = state.threads.map(item => {
    if (item.root.id !== root.id) return item;
    const replies = mergeReplies(item.replies, incoming);
    return { ...item, root, replies, open: item.open || !!assistantReply };
  });
  return { ...state, threads, total: path.total ?? state.total };
}

// Resolve the source against a fresh path. Keep drafts, loaded pages and open
// threads in place even if the cited thread is beyond the current page.
export function matchesSource(path: CommentPath, source: DiscussionSource) {
  const { target } = path;
  return target.id === source.id && !target.assistant && !target.deleted && target.isAuthor === source.isAuthor
    && !!source.quote && !!target.body?.includes(source.quote);
}

export function revealComment(state: Discussion, path: CommentPath): Discussion {
  const { root, target } = path;
  const found = state.threads.some(row => row.root.id === root.id);
  const threads = found ? state.threads : [thread(root), ...state.threads];
  return applyPath({ ...state, threads: threads.map(row =>
    row.root.id === root.id && root.id !== target.id ? { ...row, open: true } : row) }, path);
}

export function awaitingAnswers(state?: Discussion): string[] {
  return state?.threads.flatMap(({ root, replies, open }) => [root, ...(open ? replies : [])])
    .filter(item => item.assistantStatus === "pending" || item.assistantStatus === "running")
    .map(item => item.id) ?? [];
}

// Direct links can point to a root or reply well past the first page. Keep its path
// visible, then merge ordinary pages by ID without walking every preceding page.
export function firstPage(page: CommentPage, path?: CommentPath): Discussion {
  const threads = page.items.filter(item => item.id !== path?.root.id).map(thread);
  const state = { threads, total: page.total, cursor: page.nextCursor, assistantEnabled: page.assistantEnabled };
  if (!path) return state;
  threads.unshift({ ...thread(path.root), open: path.target.id !== path.root.id });
  return applyPath(state, path);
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
  return { ...state, total: page.total, cursor: page.nextCursor, threads: [...state.threads, ...rows] };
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
  let count = 1;
  const threads = state.threads.flatMap(item => {
    if (item.root.id !== comment.rootId) return [item];
    const deletingRoot = comment.id === item.root.id;
    const invalid = new Set([comment.id]);
    for (const reply of item.replies) {
      if (reply.parentId === comment.id && (reply.assistantStatus || reply.assistantReplyId)) invalid.add(reply.id);
    }
    const stale = item.replies.filter(reply => reply.assistant && (deletingRoot || invalid.has(reply.parentId!)));
    count += stale.length;
    const replyCount = Math.max(0, item.root.replyCount - Number(!deletingRoot) - stale.length);
    const root: PostComment = deletingRoot
      ? { id: item.root.id, rootId: item.root.id, createdAt: item.root.createdAt, deleted: true,
          isAuthor: false, mine: false, replyCount }
      : { ...item.root, replyCount };
    if (root.deleted && !root.replyCount) return [];
    const replies = item.replies.filter(reply => reply.id !== comment.id && !stale.includes(reply))
      .map((reply): PostComment => {
        const next = reply.parentId === comment.id ? { ...reply, replyToName: "已删除" } : reply;
        if ((deletingRoot || invalid.has(reply.id)) && (reply.assistantStatus || reply.assistantReplyId)) {
          return { ...next, assistantReplyId: null, assistantStatus: reply.mine ? "cancelled" : null };
        }
        return next;
      });
    return [{ ...item, root, replies }];
  });
  return { ...state, total: Math.max(0, state.total - count), threads };
}
