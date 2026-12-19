// Only display known scheduling messages. Provider errors may contain private details.
const messages = new Set([
  "上一条还在处理，等它答完再问吧。",
  "提问有点快，稍等片刻再试吧。",
  "现在提问的人有点多，稍后再试吧。",
  "同时提问的人较多，请稍后再试。"
]);

export function dispatchMessage(text: unknown): string | undefined {
  return typeof text === "string" && messages.has(text) ? text : undefined;
}
