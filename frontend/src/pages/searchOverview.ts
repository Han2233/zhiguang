type SearchHit = { id: string; visible?: string | null };

export const OVERVIEW_LIMIT = 100;

function eligibleId(hit: SearchHit) {
  return (!hit.visible || hit.visible === "public") && /^[1-9][0-9]{0,18}$/.test(hit.id);
}

export function overviewScope(term: string, hits: readonly SearchHit[]) {
  const topic = term.trim();
  if (!topic) return null;
  const eligible = new Set(hits
    .filter(eligibleId)
    .map(hit => hit.id));
  if (eligible.size < 2) return null;
  const ids = Array.from(eligible).slice(0, OVERVIEW_LIMIT);
  const prefix = eligible.size > OVERVIEW_LIMIT ? "前" : "这";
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

type OverviewPage = { items: SearchHit[]; hasMore: boolean; nextAfter: string | null };

export async function loadOverview(
  term: string,
  loaded: readonly SearchHit[],
  nextAfter: string,
  fetchPage: (after: string, signal: AbortSignal) => Promise<OverviewPage>,
  signal: AbortSignal,
) {
  const ids = new Set<string>();
  const add = (items: readonly SearchHit[]) => {
    for (const item of items) {
      if (eligibleId(item)) ids.add(item.id);
      if (ids.size >= OVERVIEW_LIMIT) break;
    }
  };
  add(loaded);
  const seen = new Set<string>();
  let cursor: string | null = nextAfter;
  while (cursor && ids.size < OVERVIEW_LIMIT) {
    signal.throwIfAborted();
    if (seen.has(cursor) || seen.size >= OVERVIEW_LIMIT) throw new Error("Invalid search pagination");
    seen.add(cursor);
    const page = await fetchPage(cursor, signal);
    signal.throwIfAborted();
    add(page.items);
    if (page.hasMore && !page.nextAfter) throw new Error("Missing search cursor");
    cursor = page.hasMore ? page.nextAfter : null;
  }
  signal.throwIfAborted();
  return overviewScope(term, Array.from(ids, id => ({ id })));
}
