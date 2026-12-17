import { conversationHistory } from "./conversationHistory.ts";
import type { ArticleSelection } from "./selection";

export type ReadingFocus = ArticleSelection | { kind: "comment"; id: string };
export type Attachment = ArticleSelection | { kind: "comment"; id: string; body: string };

// Never send or archive the comment body, the author's identity, or rendered previews.
export function focusReference(focus?: ReadingFocus): ReadingFocus | undefined {
  if (!focus) return undefined;
  if (focus.kind === "comment") return { kind: "comment", id: focus.id };
  return { kind: "selection", quote: focus.quote, line: focus.line, endLine: focus.endLine };
}

export function validFocus(focus: ReadingFocus, lines: string[]) {
  if (!focus) return false;
  if (focus.kind === "comment") {
    return typeof focus.id === "string" && /^[1-9]\d{0,18}$/.test(focus.id) && BigInt(focus.id) <= 9223372036854775807n;
  }
  const { line, endLine, quote } = focus;
  if (focus.kind !== "selection" || !Number.isSafeInteger(line) || !Number.isSafeInteger(endLine) ||
      line < 1 || endLine < line || endLine > lines.length || typeof quote !== "string" || !quote.trim() ||
      quote.length > 500 || quote.split("\n").length !== endLine - line + 1) return false;
  const span = lines.slice(line - 1, endLine).join("\n");
  return span.includes(quote) && span.indexOf(quote) === span.lastIndexOf(quote);
}

export function sameFocus(a?: ReadingFocus, b?: ReadingFocus) {
  if (!a || !b) return a === b;
  if (a.kind === "comment") return b.kind === "comment" && a.id === b.id;
  return b.kind === "selection" && a.quote === b.quote && a.line === b.line && a.endLine === b.endLine;
}

// Switching or removing a reference starts a fresh topic without deleting earlier turns.
export function readingHistory(
  turns: (Parameters<typeof conversationHistory>[0][number] & { focus?: ReadingFocus })[],
  focus?: ReadingFocus
) {
  const start = turns.findLastIndex(turn => !sameFocus(turn.focus, focus)) + 1;
  return conversationHistory(turns.slice(start));
}
