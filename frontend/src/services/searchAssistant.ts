import { apiFetch, getBaseUrl } from "./apiClient.ts";
import { readSearchAnswer, searchAnswerError } from "./searchAnswerEvents.ts";
import type { SearchAnswerEvent } from "./searchAnswerEvents.ts";

type SearchAnswerRequest = { question: string } & (
  { postIds?: string[]; overviewPostIds?: never; contextId?: never }
  | { postIds?: never; overviewPostIds: string[]; contextId?: never }
  | { postIds?: never; overviewPostIds?: never; contextId: string }
);

export async function askSearchAssistant(
  request: SearchAnswerRequest, accessToken: string, signal: AbortSignal,
  onEvent: (event: SearchAnswerEvent) => void, onResponse?: (response: Response) => void
) {
  const response = await fetch(getBaseUrl() + "/api/v1/assistant/answers?streamText=true", {
    method: "POST", credentials: "omit", signal,
    headers: { "Accept": "text/event-stream", "Content-Type": "application/json", "Authorization": "Bearer " + accessToken },
    body: JSON.stringify(request)
  });
  onResponse?.(response);
  if (!response.ok) {
    const error = await response.json().catch(() => null);
    throw searchAnswerError(response.status, error?.code);
  }
  if (!response.body || !/^text\/event-stream(?:\s*;|$)/i.test(response.headers.get("content-type") ?? "")) {
    throw searchAnswerError(0, null);
  }
  await readSearchAnswer(response.body, onEvent);
}

export async function checkSearchAnswer(contextId: string, accessToken: string, signal: AbortSignal) {
  const response = await apiFetch<{ valid: boolean }>("/api/v1/assistant/check", {
    method: "POST", accessToken, signal, body: { contextId }
  });
  if (typeof response?.valid !== "boolean") throw new SyntaxError("Invalid response from assistant context check");
  return response.valid;
}

export function restoreSearchAnswer(
  request: { sources: { postId: string; version: string; contentSha256: string }[]; questions: string[]; previousAnswers?: string[]; general?: true },
  accessToken: string, signal: AbortSignal
) {
  return apiFetch<{ valid: boolean; contextId?: string }>("/api/v1/assistant/restore", {
    method: "POST", accessToken, signal, body: request
  });
}
