type Excerpt = { postId?: string; line: number; endLine: number; quote: string };

export function numberCitations<T extends Excerpt>(turn: {
  claims: { text: string; citations: T[] }[];
  sources?: T[];
}) {
  // Number exact excerpts in reading order. Two passages from one article can lead to different places.
  const references: T[] = [];
  const passages = turn.claims.map(claim => {
    const numbers = new Set<number>();
    for (const ref of claim.citations) {
      const index = references.findIndex(source => source.postId === ref.postId && source.line === ref.line
        && source.endLine === ref.endLine && source.quote === ref.quote);
      numbers.add(index < 0 ? references.push(ref) : index + 1);
    }
    return { text: claim.text, numbers: [...numbers] };
  });
  for (const preview of turn.sources ?? []) {
    if (!references.some(item => item.postId === preview.postId)) references.push(preview);
  }
  return { references, passages };
}

// Keep the verified quote for identity and navigation. Only simplify formatting
// when the same wording is present in the rendered passage, including punctuation.
export function quotePreview(quote: string, rendered: string) {
  if (rendered.includes(quote)) return quote;
  const plain = quote.replace(/\*\*([^*\n]+)\*\*/g, "$1").replace(/`([^`\n]+)`/g, "$1");
  return rendered.includes(plain) ? plain : quote;
}
