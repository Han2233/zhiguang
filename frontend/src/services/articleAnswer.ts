export type ArticleClaim = { type: "claim"; text: string; quote: string; line: number; endLine: number };
type AnswerEvent = ArticleClaim | { type: "progress" | "insufficient"; text: string } | { type: "done" };

const retryText = "暂时无法生成回答，请稍后重试。";
const refreshText = "原文已更新或暂不可读，请刷新后重试。";

export class ArticleAnswerError extends Error {
  refresh: boolean;
  constructor(message: string, refresh = false) {
    super(message);
    this.refresh = refresh;
  }
}

export function answerError(status: number, message: unknown): ArticleAnswerError {
  if (status === 409 || message === refreshText) return new ArticleAnswerError(refreshText, true);
  if (status === 429) return new ArticleAnswerError("提问有些频繁，请稍后重试。");
  if ([401, 403, 404].includes(status)) return new ArticleAnswerError("这篇文章暂时无法公开伴读，请刷新正文。", true);
  if (status === 400) return new ArticleAnswerError("请确认问题在 1 至 400 字以内，再试一次。");
  return new ArticleAnswerError(retryText);
}

function invalidAnswer(): never {
  throw new ArticleAnswerError("这次回答未能完整核对，请重试。");
}

export async function readArticleAnswer(
  stream: ReadableStream<Uint8Array>, source: string, onEvent: (event: AnswerEvent) => void
): Promise<void> {
  const sourceLines = source.split(/\r\n|[\r\n]/);
  const reader = stream.getReader();
  const decoder = new TextDecoder("utf-8", { fatal: true });
  let buffer = "";
  let data: string[] = [];
  let claims = 0;
  let insufficient = false;
  let done = false;

  const dispatch = () => {
    if (!data.length) return;
    let value;
    try { value = JSON.parse(data.join("\n")); } catch { return invalidAnswer(); }
    data = [];
    if (!value || typeof value !== "object") return invalidAnswer();
    const { type, text, quote, line, endLine } = value;
    if (type === "error") throw answerError(0, text);
    if (type === "done") {
      done = true;
      onEvent({ type });
      return;
    }
    if (typeof text !== "string" || !text.trim()) return invalidAnswer();
    if (type === "progress" && !claims && !insufficient) {
      onEvent({ type, text });
    } else if (type === "insufficient" && !claims && !insufficient) {
      insufficient = true;
      onEvent({ type, text });
    } else if (type === "claim" && !insufficient && claims < 3) {
      if (typeof quote !== "string" || !quote.trim() || !Number.isSafeInteger(line) ||
          !Number.isSafeInteger(endLine) || line < 1 || endLine < line || endLine > sourceLines.length) return invalidAnswer();
      const normalized = quote.replace(/\r\n?/g, "\n");
      if (!sourceLines.slice(line - 1, endLine).join("\n").includes(normalized)) return invalidAnswer();
      claims++;
      onEvent({ type, text, quote, line, endLine });
    } else {
      return invalidAnswer();
    }
  };

  // SSE 分隔符可为 CR、LF 或 CRLF。块尾的 CR 要等到下一个网络块才能判定。
  const consumeLines = (eof: boolean) => {
    let start = 0;
    for (let i = 0; i < buffer.length && !done; i++) {
      const char = buffer[i];
      if (char !== "\r" && char !== "\n") continue;
      if (!eof && char === "\r" && i + 1 === buffer.length) break;
      const row = buffer.slice(start, i);
      if (char === "\r" && buffer[i + 1] === "\n") i++;
      start = i + 1;
      if (row === "") dispatch();
      else if (row === "data" || row.startsWith("data:")) data.push(row.slice(5).replace(/^ /, ""));
    }
    buffer = buffer.slice(start);
  };

  try {
    while (!done) {
      const chunk = await reader.read();
      buffer += decoder.decode(chunk.value, { stream: !chunk.done });
      consumeLines(chunk.done);
      if (chunk.done && !done) throw new ArticleAnswerError("连接已中断，请重新提问。");
    }
  } finally {
    // 收到结束事件即主动结束读取，也释放格式错误和已撤回流的连接。
    void reader.cancel().catch(() => {});
    reader.releaseLock();
  }
}
