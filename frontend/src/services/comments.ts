import { apiFetch } from "./apiClient.ts";
import type { SearchSource } from "./searchAnswerEvents";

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
  assistant?: boolean;
  assistantStatus?: "pending" | "running" | "succeeded" | "failed" | "cancelled" | null;
  assistantReplyId?: string | null;
  citations?: SearchSource[] | null;
};

export type CommentPage = { items: PostComment[]; total: number; nextCursor?: string | null; assistantEnabled?: boolean };
export type CommentPath = {
  root: PostComment; parent?: PostComment | null; target: PostComment;
  total?: number; assistantReply?: PostComment | null;
};
export type DiscussionSource = { id: string; quote: string; isAuthor: boolean };
export type DiscussionDigest = {
  total: number;
  sampled: number;
  generatedAt: string;
  mode: "summary" | "quotes" | "empty";
  degraded?: boolean;
  points: { kind: "author" | "reader" | "question" | "contrast"; text: string; sources: DiscussionSource[] }[];
};
export type CommentDraft = { body: string; parentId?: string; requestId: string; askAssistant?: true };

// A retry after a lost response must send the same key and exactly the same content.
export function commentDraft(body: string, parentId?: string, last?: CommentDraft, askAssistant = false): CommentDraft {
  const text = body.trim();
  if (last && last.body === text && last.parentId === parentId && !!last.askAssistant === askAssistant) return last;
  const requestId = Array.from(crypto.getRandomValues(new Uint8Array(16)),
    byte => byte.toString(16).padStart(2, "0")).join("");
  return { body: text, parentId, requestId, ...(askAssistant && { askAssistant: true as const }) };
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
    summary(signal: AbortSignal) {
      return apiFetch<DiscussionDigest>(path + "/summary", { method: "POST", accessToken, signal, aiEntry: "discussion" });
    },
    locate(id: string, signal: AbortSignal) {
      return apiFetch<CommentPath>(path + "/" + encodeURIComponent(id), { accessToken, signal });
    },
    publish(body: CommentDraft, signal: AbortSignal) {
      return apiFetch<PostComment>(path, { method: "POST", accessToken, body, signal });
    },
    retry(id: string, signal: AbortSignal) {
      return apiFetch<PostComment>(path + "/" + encodeURIComponent(id) + "/retry", { method: "POST", accessToken, signal });
    },
    report(id: string, signal: AbortSignal) {
      return apiFetch<void>(path + "/" + encodeURIComponent(id) + "/report", { method: "POST", accessToken, signal });
    },
    setEnabled(enabled: boolean, signal: AbortSignal) {
      return apiFetch<void>(path + "/assistant?enabled=" + enabled, { method: "POST", accessToken, signal });
    },
    remove(id: string, signal: AbortSignal) {
      return apiFetch<void>(path + "/" + encodeURIComponent(id), { method: "DELETE", accessToken, signal });
    }
  };
}
