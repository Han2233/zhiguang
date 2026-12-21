// Only display known scheduling messages. Provider errors may contain private details.
const messages = new Set([
  "上一条还在处理，等它答完再问吧。",
  "提问有点快，稍等片刻再试吧。",
  "现在提问的人有点多，稍后再试吧。",
  "同时提问的人较多，请稍后再试。",
  "知光这次有点慢，请稍后再试。",
  "知光暂时忙不过来，请稍后再试。",
  "本次 AI 额度不足，稍后再试吧。"
]);

export function dispatchMessage(text: unknown): string | undefined {
  return typeof text === "string" && messages.has(text) ? text : undefined;
}

// Match only application-defined reasons. Never render provider error details.
export function resilienceMessage(code: unknown): string | undefined {
  if (typeof code !== "string") return undefined;
  switch (code.toLowerCase()) {
    case "first_text_timeout":
    case "stream_timeout":
    case "deadline":
      return "这次回答等得有点久，请稍后重试。";
    case "circuit_open":
      return "知光暂时连不上模型，请稍后重试。";
    case "call_limit":
    case "price_unknown":
    case "budget_exhausted":
      return "本次生成已达到用量上限，请稍后重试。";
    default:
      return undefined;
  }
}
