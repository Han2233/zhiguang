import { apiFetch } from "./apiClient.ts";

export type PostComment = {
  id: string;
  rootId: string;
  parentId?: string | null;
  authorId?: string | null;
  authorName?: string | null;
  avatar?: string | null;
  replyToName?: string | null;
  isAuthor: boolean;
  mine: boolean;
  body?: string | null;
  deleted: boolean;
  createdAt: string;
  replyCount: number;
};

export type CommentPage = { items: PostComment[]; total: number; nextCursor?: string | null };
export type CommentPath = { root: PostComment; parent?: PostComment | null; target: PostComment };
export type CommentDraft = { body: string; parentId?: string; requestId: string };

// A retry after a lost response must send the same key and exactly the same content.
export function commentDraft(body: string, parentId?: string, last?: CommentDraft): CommentDraft {
  const text = body.trim();
  if (last && last.body === text && last.parentId === parentId) return last;
  const requestId = Array.from(crypto.getRandomValues(new Uint8Array(16)),
    byte => byte.toString(16).padStart(2, "0")).join("");
  return { body: text, parentId, requestId };
}

export function commentsFor(postId: string, token?: string) {
  const path = "/api/v1/knowposts/" + encodeURIComponent(postId) + "/comments";
  const accessToken = token ?? null;
  return {
    page(signal: AbortSignal, cursor?: string | null, rootId?: string) {
      const params = new URLSearchParams({ limit: "10" });
      if (rootId) params.set("rootId", rootId);
      if (cursor) params.set("cursor", cursor);
      return apiFetch<CommentPage>(path + "?" + params, { accessToken, signal });
    },
    locate(id: string, signal: AbortSignal) {
      return apiFetch<CommentPath>(path + "/" + encodeURIComponent(id), { accessToken, signal });
    },
    publish(body: CommentDraft, signal: AbortSignal) {
      return apiFetch<PostComment>(path, { method: "POST", accessToken, body, signal });
    },
    remove(id: string, signal: AbortSignal) {
      return apiFetch<void>(path + "/" + encodeURIComponent(id), { method: "DELETE", accessToken, signal });
    }
  };
}
