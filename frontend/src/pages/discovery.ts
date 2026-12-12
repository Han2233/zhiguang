import type { FeedItem } from "@/types/knowpost";

// Keep opaque IDs as strings, even when their decimal values only differ by one.
export function appendPosts(previous: FeedItem[], incoming: FeedItem[]) {
  const seen = new Set(previous.map(item => item.id));
  const result = [...previous];
  for (const item of incoming) {
    if (seen.has(item.id)) continue;
    seen.add(item.id);
    result.push(item);
  }
  return result;
}

export function popularFirst(a: FeedItem, b: FeedItem) {
  return (b.likeCount ?? 0) - (a.likeCount ?? 0)
    || (b.favoriteCount ?? 0) - (a.favoriteCount ?? 0);
}

export function filterPublic(items: FeedItem[], term: string) {
  const keyword = term.trim().toLowerCase();
  if (!keyword) return [];
  // Match a single English word as a token (Java is distinct from JavaScript).
  // Keep Chinese phrases and text with punctuation as literal substring queries.
  const word = /^[a-z]+$/.test(keyword);
  return items.filter(item => {
    if (item.visible && item.visible !== "public") return false;
    return [item.title, item.description, ...(item.tags ?? [])].some(field => {
      const text = field?.toLowerCase() ?? "";
      return word ? text.split(/[^a-z]+/).includes(keyword) : text.includes(keyword);
    });
  });
}
