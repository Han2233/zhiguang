export type ArticleSelection = { kind: "selection"; quote: string; line: number; endLine: number };
const MAX_LENGTH = 500;

function uniqueOffset(text: string, query: string) {
  const index = text.indexOf(query);
  return index >= 0 && index === text.lastIndexOf(query) ? index : -1;
}

function inlineSyntax(markdown: string) {
  const hidden = new Uint8Array(markdown.length);
  function hide(start: number, end: number) {
    hidden.fill(1, start, end);
  }
  // Selectable text is the label, while the URL remains in the verified Markdown span.
  for (const match of markdown.matchAll(/\[([^\[\]\n]+)\]\([^()\n]*\)/g)) {
    const start = match.index!;
    hide(start, start + 1);
    hide(start + 1 + match[1].length, start + match[0].length);
  }
  for (const match of markdown.matchAll(/(`+|\*\*|__|~~|\*|_)([^\n]+?)\1/g)) {
    const start = match.index!;
    const width = match[1].length;
    const end = start + match[0].length;
    // Inline code keeps its literal contents. The scanner skips the matched span.
    hide(start, start + width);
    hide(end - width, end);
  }
  for (const match of markdown.matchAll(/^(?:[ \t]{0,3}(?:#{1,6}|>|[-+*]|\d+[.)])[ \t]+)/gm)) {
    hide(match.index!, match.index! + match[0].length);
  }
  return hidden;
}

function projection(value: string, hidden?: Uint8Array) {
  const offsets: number[] = [];
  const visible: string[] = [];
  for (let i = 0; i < value.length; i++) {
    if (hidden?.[i]) continue;
    const whitespace = /\s/u.test(value[i]);
    if (whitespace && visible.at(-1) === " ") continue;
    visible.push(whitespace ? " " : value[i]);
    offsets.push(i);
  }
  return { text: visible.join(""), offsets };
}

// Return only a literal, uniquely anchored quote from the marked source lines.
export function mapSelection(source: string, selected: string, line: number, endLine: number): ArticleSelection | null {
  const query = selected.trim();
  if (!query || query.length > MAX_LENGTH || !Number.isSafeInteger(line) || !Number.isSafeInteger(endLine) ||
      line < 1 || endLine < line) return null;
  const lines = source.replace(/\r\n?/g, "\n").split("\n");
  if (endLine > lines.length) return null;
  const span = lines.slice(line - 1, endLine).join("\n");
  function found(quote: string, at: number): ArticleSelection | null {
    if (at < 0 || !quote || quote.length > MAX_LENGTH) return null;
    const first = line + span.slice(0, at).split("\n").length - 1;
    const last = first + quote.split("\n").length - 1;
    const anchored = lines.slice(first - 1, last).join("\n");
    return uniqueOffset(anchored, quote) < 0 ? null : { kind: "selection", quote, line: first, endLine: last };
  }
  const plain = projection(query).text;
  const direct = projection(span);
  const marked = projection(span, inlineSyntax(span));
  const mapped = [direct, marked].flatMap(({ text, offsets }) => {
    const out: number[][] = [];
    for (let at = text.indexOf(plain); at >= 0; at = text.indexOf(plain, at + 1)) {
      out.push([offsets[at], offsets[at + plain.length - 1] + 1]);
      if (out.length > 1) break;
    }
    return out;
  });
  // A second match in the same block may be unrelated to the selected occurrence.
  const unique = new Map(mapped.map(pair => [pair.join(","), pair]));
  if (unique.size !== 1) return null;
  const [start, end] = unique.values().next().value!;
  return found(span.slice(start, end), start);
}
