import { dispatchMessage, resilienceMessage } from "./dispatchMessage.ts";
import { readSseJson } from "./readSseJson.ts";

export type SearchSource = {
  postId: string;
  title: string;
  author: string;
  version: string;
  contentSha256: string;
  quote: string;
  line: number;
  endLine: number;
};

export type SearchClaim = { text: string; citations: SearchSource[] };
export type SearchAnswerEvent =
  | { type: "progress" | "insufficient" | "explanation" | "delta"; text: string }
  | { type: "discard" }
  | { type: "sources"; sources: SearchSource[] }
  | ({ type: "claim" } & SearchClaim)
  | { type: "done"; contextId?: string };

export class SearchAnswerError extends Error {
  readonly invalidatesContext: boolean;
  readonly needsLogin: boolean;
  readonly retainSources: boolean;

  constructor(message: string, invalidatesContext = false, needsLogin = false, retainSources = false) {
    super(message);
    this.invalidatesContext = invalidatesContext;
    this.needsLogin = needsLogin;
    this.retainSources = retainSources;
  }
}

export function searchAnswerError(status: number, code: unknown, text?: unknown): SearchAnswerError {
  if (status === 401) return new SearchAnswerError("登录状态已失效，请重新登录。", true, true);
  if (code === "SOURCE_CHANGED") return new SearchAnswerError("参考文章已经更新或撤回，请重新提问。", true);
  if (code === "CONTEXT_EXPIRED" || status === 409) return new SearchAnswerError("原回答已失效，请重新提问。", true);
  const resilience = resilienceMessage(code);
  if (resilience) return new SearchAnswerError(resilience, false, false, status === 0 && String(code).toLowerCase() !== "deadline");
  if (code === "BUSY" || status === 429) return new SearchAnswerError(dispatchMessage(text) ?? "提问的人较多，请稍后重试。");
  if (status === 403) return new SearchAnswerError("当前账号暂时无法使用问知光。", true);
  if (status === 400) return new SearchAnswerError("请确认问题在 1 至 400 字以内，并确认所选知文可用。");
  return new SearchAnswerError("暂时无法回答，请稍后重试。");
}

function invalidAnswer(): never {
  throw new SearchAnswerError("这次回答未能核对，请重新提问。");
}

function record(value: unknown): Record<string, unknown> {
  if (!value || typeof value !== "object" || Array.isArray(value)) return invalidAnswer();
  return value as Record<string, unknown>;
}

function string(value: unknown): string {
  if (typeof value !== "string" || !value.trim()) return invalidAnswer();
  return value;
}

export function searchSource(value: unknown): SearchSource {
  const row = record(value);
  const postId = string(row.postId);
  const version = string(row.version);
  const contentSha256 = string(row.contentSha256);
  const quote = string(row.quote);
  const { line, endLine } = row;
  if (!/^\d{1,19}$/.test(postId) || !/^[a-f0-9]{64}$/i.test(contentSha256) ||
      quote.length > 1200 || typeof line !== "number" || !Number.isSafeInteger(line) || line < 1 ||
      typeof endLine !== "number" || !Number.isSafeInteger(endLine) || endLine < line || endLine - line > 1200) {
    return invalidAnswer();
  }
  return {
    postId, version, contentSha256, quote, line, endLine, title: string(row.title),
    author: typeof row.author === "string" ? row.author : ""
  };
}

function sameDocument(a: SearchSource, b: SearchSource): boolean {
  return a.postId === b.postId && a.version === b.version && a.contentSha256 === b.contentSha256 &&
    a.title === b.title && a.author === b.author;
}

export function searchClaim(value: unknown, sources: SearchSource[]): SearchClaim {
  const row = record(value);
  if (!Array.isArray(row.citations) || !row.citations.length || row.citations.length > 3) return invalidAnswer();
  const citations = row.citations.map(searchSource);
  if (!citations.every(citation => sources.some(item => sameDocument(citation, item)))) return invalidAnswer();
  return { text: string(row.text), citations };
}

export async function readSearchAnswer(
  stream: ReadableStream<Uint8Array>, onEvent: (event: SearchAnswerEvent) => void
): Promise<void> {
  let sources: SearchSource[] | null = null;
  let claims = 0;
  let terminal: "insufficient" | "explanation" | undefined;
  let draftLength = 0;
  try {
    await readSseJson(stream, value => {
      const event = record(value);
      switch (event.type) {
        case "error":
          throw searchAnswerError(0, event.code, event.text);
        case "progress":
          onEvent({ type: "progress", text: string(event.text) });
          break;
        case "sources":
          if (sources || terminal || !Array.isArray(event.sources) || event.sources.length > 100) return invalidAnswer();
          sources = event.sources.map(searchSource);
          onEvent({ type: "sources", sources });
          break;
        case "delta":
          if (!sources || terminal || claims >= 3 ||
              typeof event.text !== "string" || !event.text.length) return invalidAnswer();
          draftLength += event.text.length;
          if (draftLength > 4096) return invalidAnswer();
          onEvent({ type: "delta", text: event.text });
          break;
        case "discard":
          if (terminal) return invalidAnswer();
          draftLength = 0;
          onEvent({ type: "discard" });
          break;
        case "claim": {
          if (!sources || terminal || claims >= 3) return invalidAnswer();
          const claim = searchClaim(event, sources);
          claims++;
          draftLength = 0;
          onEvent({ type: "claim", ...claim });
          break;
        }
        case "explanation": {
          const text = string(event.text);
          if (!sources || claims || terminal || text.length > 400 || "citations" in event) return invalidAnswer();
          terminal = "explanation";
          onEvent({ type: "explanation", text });
          break;
        }
        case "insufficient":
          if (terminal) return invalidAnswer();
          terminal = "insufficient";
          onEvent({ type: "insufficient", text: string(event.text) });
          break;
        case "done":
          if (!claims && !terminal) return invalidAnswer();
          if ((claims || terminal === "explanation" || sources?.length) && !event.contextId) return invalidAnswer();
          onEvent({ type: "done", contextId: event.contextId == null ? undefined : string(event.contextId) });
          return true;
        default:
          return invalidAnswer();
      }
      return false;
    });
  } catch (error) {
    if (error instanceof SearchAnswerError) throw error;
    if (error instanceof SyntaxError) return invalidAnswer();
    throw new SearchAnswerError("连接已中断，请重新提问。");
  }
}
