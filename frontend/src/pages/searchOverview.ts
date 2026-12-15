type SearchHit = { id: string; visible?: string | null };

export function overviewScope(term: string, hits: readonly SearchHit[]) {
  const topic = term.trim();
  if (!topic) return null;
  const eligible = new Set(hits
    .filter(hit => (!hit.visible || hit.visible === "public") && /^\d{1,19}$/.test(hit.id))
    .map(hit => hit.id));
  if (eligible.size < 2) return null;
  const ids = Array.from(eligible).slice(0, 100);
  const prefix = eligible.size > 100 ? "前" : "这";
  const label = `总结${prefix} ${ids.length} 篇`;
  const excerpt = Array.from(topic).slice(0, 120).join("");
  return {
    ids, label,
    question: `请总结这 ${ids.length} 篇关于「${excerpt}」的知文，整理共同发现、不同观点和适用条件，并注明出处。`
  };
}

export function matchesOverview(ids: readonly string[], sources: readonly { postId: string }[]) {
  return ids.length === sources.length && new Set(sources.map(source => source.postId)).size === ids.length
    && sources.every(source => ids.includes(source.postId));
}
