import { dispatchMessage, resilienceMessage } from "./dispatchMessage.ts";
import { IncompleteEventStreamError, readSseJson } from "./readSseJson.ts";

export type ArticleClaim = { type: "claim"; text: string; quote: string; line: number; endLine: number };
export type ArticleExcerpt = Omit<ArticleClaim, "type"> & { type: "excerpt" };
export type ArticleAnswerEvent =
  | ArticleClaim
  | ArticleExcerpt
  | { type: "progress" | "insufficient" | "explanation" | "delta"; text: string }
  | { type: "done" | "discard" };

const retryText = "暂时无法生成回答，请稍后重试。";
const refreshText = "原文已更新或暂不可读，请刷新后重试。";

export class ArticleAnswerError extends Error {
  refresh: boolean;
  lostFocus: boolean;
  constructor(message: string, refresh = false, lostFocus = false) {
    super(message);
    this.refresh = refresh;
    this.lostFocus = lostFocus;
  }
}

export function answerError(status: number, message: unknown, code?: unknown): ArticleAnswerError {
  if (message === "这条评论已不可见，请选另一条评论。" || message === "无法核对这段划选，请重新选择。" ||
      message === "划选或评论的请求格式有误。") return new ArticleAnswerError(message, false, true);
  if (status === 409 || message === refreshText) return new ArticleAnswerError(refreshText, true);
  const resilience = resilienceMessage(code);
  if (resilience) return new ArticleAnswerError(resilience);
  const busy = dispatchMessage(message);
  if (busy && (status === 0 || status === 429)) return new ArticleAnswerError(busy);
  if (status === 429) return new ArticleAnswerError("提问有些频繁，请稍后重试。");
  if ([401, 403, 404].includes(status)) return new ArticleAnswerError("这篇文章暂时无法公开伴读，请刷新正文。", true);
  if (status === 400) return new ArticleAnswerError("请确认问题在 1 至 400 字以内，再试一次。");
  return new ArticleAnswerError(retryText);
}

function invalidAnswer(): never {
  throw new ArticleAnswerError("这次回答未能完整核对，请重试。");
}

export function articleClaim(value: unknown, sourceLines: string[]): ArticleClaim {
  if (!value || typeof value !== "object") return invalidAnswer();
  const { text, quote, line, endLine } = value as Record<string, unknown>;
  if (typeof text !== "string" || !text.trim() || typeof quote !== "string" || !quote.trim() ||
      typeof line !== "number" || !Number.isSafeInteger(line) || typeof endLine !== "number" ||
      !Number.isSafeInteger(endLine) || line < 1 || endLine < line || endLine > sourceLines.length) return invalidAnswer();
  const normalized = quote.replace(/\r\n?/g, "\n");
  if (!sourceLines.slice(line - 1, endLine).join("\n").includes(normalized)) return invalidAnswer();
  return { type: "claim", text, quote, line, endLine };
}

export async function readArticleAnswer(
  stream: ReadableStream<Uint8Array>, source: string, onEvent: (event: ArticleAnswerEvent) => void
): Promise<void> {
  const sourceLines = source.split(/\r\n|[\r\n]/);
  let claims = 0;
  let excerpts = 0;
  let sawDraft = false;
  let finished = false;
  let draftLength = 0;

  try {
    await readSseJson(stream, event => {
      if (!event || typeof event !== "object") return invalidAnswer();
      const { type, text } = event as Record<string, unknown>;
      if (type === "error") throw answerError(0, text, (event as Record<string, unknown>).code);
      if (type === "done") {
        onEvent({ type });
        return true;
      }
      if (type === "delta") {
        if (excerpts || finished || claims >= 3 || typeof text !== "string" || !text.length) return invalidAnswer();
        sawDraft = true;
        draftLength += text.length;
        if (draftLength > 4096) return invalidAnswer();
        onEvent({ type, text });
        return false;
      }
      if (type === "discard") {
        if (finished) return invalidAnswer();
        draftLength = 0;
        onEvent({ type });
        return false;
      }
      if (type === "excerpt") {
        if (claims || finished || sawDraft || excerpts >= 2 || text !== "原文摘录") return invalidAnswer();
        excerpts++;
        onEvent({ ...articleClaim(event, sourceLines), type });
        return false;
      }
      if (excerpts || typeof text !== "string" || !text.trim()) return invalidAnswer();
      if (type === "progress" && !claims && !finished) {
        onEvent({ type, text });
      } else if ((type === "insufficient" || type === "explanation") && !claims && !finished) {
        if (type === "explanation" && (text.length > 400 || "quote" in event || "line" in event || "endLine" in event)) return invalidAnswer();
        finished = true;
        onEvent({ type, text });
      } else if (type === "claim" && !finished && claims < 3) {
        claims++;
        draftLength = 0;
        onEvent(articleClaim(event, sourceLines));
      } else {
        return invalidAnswer();
      }
      return false;
    });
  } catch (error) {
    if (error instanceof ArticleAnswerError) throw error;
    if (error instanceof SyntaxError) return invalidAnswer();
    if (error instanceof IncompleteEventStreamError) throw new ArticleAnswerError("连接已中断，请重新提问。");
    throw error;
  }
}
