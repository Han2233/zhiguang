import { focusReference, validFocus, type ReadingFocus } from "./readingFocus.ts";
import { articleClaim, type ArticleClaim } from "../services/articleAnswer.ts";
import { searchClaim, searchSource, type SearchSource } from "../services/searchAnswerEvents.ts";
import type { SearchTurn, SelectedPost } from "./searchAssistantSession";

type ReadingTurn = { focus?: ReadingFocus; question: string; claims: ArticleClaim[]; explanation?: string; insufficient?: string };
type ReadingChat = { kind: "article"; articleTitle?: string; hash: string; turns: ReadingTurn[] };
type SearchChatTurn = Omit<SearchTurn, "id" | "contextId" | "sources"> & { sources?: SearchSource[] };
type SearchChat = { kind: "search"; selected: SelectedPost[]; turns: SearchChatTurn[] };
export type SavedChat = ReadingChat | SearchChat;
export type Bookmark = { id: string; updatedAt: number; count: number };
export type Entry = Bookmark & { title: string; postId?: string; articleTitle?: string };
export class SavedChatError extends Error {}

export function chatPrefix(owner: string | null) {
  const account = owner ? "user:" + encodeURIComponent(owner) : "guest";
  return "zhiguang:chat:v1:" + account + ":";
}

export function shelfKey(owner: string | null, postId?: string) {
  return chatPrefix(owner) + (postId ? "article:" + encodeURIComponent(postId) : "search") + ":";
}

// Store one explicit snapshot per conversation. No auth data, drafts, DOM excerpts or expiring context IDs.
export function readingChat(hash: string, turns: (Omit<ReadingTurn, "insufficient"> & {
  phase: string; insufficient?: boolean; message: string;
})[], articleTitle?: string): ReadingChat {
  return { kind: "article", hash, articleTitle, turns: turns.filter(turn => turn.phase === "done").map(turn => ({
    question: turn.question,
    ...(turn.focus && { focus: focusReference(turn.focus) }),
    claims: turn.claims.map(({ type, text, quote, line, endLine }) => ({ type, text, quote, line, endLine })),
    explanation: turn.explanation,
    insufficient: turn.insufficient ? turn.message : undefined
  })) };
}

export function searchChat(turns: SearchTurn[], selected: SelectedPost[]): SearchChat {
  const first = turns[0]?.sources;
  return { kind: "search", selected: selected.map(({ id, title }) => ({ id, title })),
    turns: turns.map(({ question, claims, sources, insufficient, explanation }, i) => {
      const reuse = i > 0 && first?.length > 5 && first.length === sources.length
        && first.every((prior, n) => {
          const current = sources[n];
          return prior.postId === current.postId && prior.version === current.version
            && prior.contentSha256 === current.contentSha256 && prior.title === current.title && prior.author === current.author;
        });
      return { question, claims, ...(reuse ? {} : { sources }), insufficient, explanation };
    }) };
}

function invalid(): never {
  throw new SavedChatError("这条对话已损坏，无法打开。");
}

function checkTurn(turn: SavedChat["turns"][number]) {
  if (!turn || typeof turn.question !== "string" || !turn.question.trim() || turn.question.length > 400 ||
      !Array.isArray(turn.claims) || turn.claims.length > 3 ||
      (turn.insufficient !== undefined && typeof turn.insufficient !== "string") ||
      (turn.explanation !== undefined && (typeof turn.explanation !== "string" || !turn.explanation.trim() ||
        turn.explanation.length > 400 || turn.claims.length > 0 || turn.insufficient !== undefined)) ||
      (!turn.claims.length && !turn.insufficient && !turn.explanation)) invalid();
}

export function recoverReading(data: SavedChat, hash: string, source: string): ReadingTurn[] {
  if (data.kind !== "article") return invalid();
  if (data.hash !== hash) throw new SavedChatError("文章已更新，无法恢复旧版对话。");
  const lines = source.split(/\r\n|[\r\n]/);
  return data.turns.map(turn => {
    checkTurn(turn);
    if (turn.focus !== undefined && !validFocus(turn.focus, lines)) throw new SavedChatError("无法核对这条对话的引用。");
    return { ...(turn.focus && { focus: focusReference(turn.focus) }), question: turn.question, insufficient: turn.insufficient, explanation: turn.explanation,
      claims: turn.claims.map(item => articleClaim(item, lines)) };
  });
}

export function recoverSearch(data: SavedChat) {
  if (data.kind !== "search" || !Array.isArray(data.selected) || data.selected.length > 5) return invalid();
  const documents = new Map<string, SearchSource>();
  const questions: string[] = [];
  let firstSources: SearchSource[] = [];
  const turns: SearchTurn[] = data.turns.map((turn, index) => {
    checkTurn(turn);
    const savedSources = turn.sources === undefined && index > 0 && firstSources.length > 5
      ? firstSources : turn.sources;
    if (!Array.isArray(savedSources) || savedSources.length > 100) return invalid();
    const sources = savedSources.map(searchSource);
    if (index === 0) firstSources = sources;
    if (sources.length) {
      // All follow-ups in a context depend on the same full set, even uncited documents.
      if (documents.size && documents.size !== sources.length) return invalid();
      for (const source of sources) {
        const prior = documents.get(source.postId);
        if (prior && (prior.version !== source.version || prior.contentSha256 !== source.contentSha256)) return invalid();
        documents.set(source.postId, source);
      }
      if (documents.size !== sources.length || new Set(sources.map(item => item.postId)).size !== sources.length) return invalid();
      questions.push(turn.question);
    } else if (documents.size) return invalid();
    return { id: index + 1, question: turn.question, insufficient: turn.insufficient, explanation: turn.explanation, sources,
      claims: turn.claims.map(claim => searchClaim(claim, sources)) };
  });
  const hasSourceFreeExplanation = turns.some(turn => !turn.sources.length && turn.explanation !== undefined);
  if (hasSourceFreeExplanation && (documents.size || data.selected.length)) return invalid();
  const general = hasSourceFreeExplanation;
  if (general) questions.push(...turns.map(turn => turn.question));
  const selected = data.selected.map(post => {
    const source = documents.get(post?.id);
    if (!source) return invalid();
    return { id: source.postId, title: source.title };
  });
  const sources = Array.from(documents.values(), ({ postId, version, contentSha256 }) => ({ postId, version, contentSha256 }));
  // The server retains the opening question and the two most recent ones. Never send stored answers back.
  const request = { sources, ...(general ? { general: true as const } : {}), questions: questions.length > 3 ? [questions[0], ...questions.slice(-2)] : questions };
  return { turns, selected, request };
}

// A single scan covers every article and search conversation in this account, including v1 bookmarks.
export function listChats(storage: Storage, prefix: string): Entry[] {
  const entries: Entry[] = [];
  for (let i = 0; i < storage.length; i++) {
    const key = storage.key(i);
    if (!key?.startsWith(prefix)) continue;
    const match = /:(?:article:([1-9]\d{0,18})|search):([^:]+)$/.exec(key);
    if (!match) continue;
    const [, postId, id] = match;
    try {
      const { updatedAt, data } = readChat(storage, key.slice(0, -id.length), id);
      const articleTitle = data.kind === "article" && typeof data.articleTitle === "string" ? data.articleTitle : undefined;
      entries.push({ id, postId, articleTitle, updatedAt, count: data.turns.length, title: data.turns[0].question });
    } catch {
      // A damaged item should remain removable without hiding other conversations.
      entries.push({ id, postId, updatedAt: 0, count: 0, title: "无法读取的对话" });
    }
  }
  return entries.sort((a, b) => b.updatedAt - a.updatedAt);
}

export function readChat(storage: Storage, shelf: string, id: string): { updatedAt: number; data: SavedChat } {
  const raw = storage.getItem(shelf + id);
  if (raw === null) throw new SavedChatError("对话已被删除。");
  try {
    const { updatedAt, data } = JSON.parse(raw);
    if (!Number.isSafeInteger(updatedAt) || updatedAt < 1 || updatedAt > 8.64e15 || !Array.isArray(data?.turns) || !data.turns.length) return invalid();
    checkTurn(data.turns[0]);
    return { updatedAt, data };
  } catch {
    return invalid();
  }
}

export function newChatId() {
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), byte =>
    byte.toString(16).padStart(2, "0")).join("");
}

export function writeChat(storage: Storage, shelf: string, current: Bookmark | null, data: SavedChat): Bookmark {
  if (!data.turns.length) return invalid();
  data.turns.forEach(checkTurn);
  const id = current?.id ?? newChatId();
  if (current && readChat(storage, shelf, id).updatedAt !== current.updatedAt) {
    throw new SavedChatError("另一页已更新这条对话，请重新打开。");
  }
  const updatedAt = Math.max(Date.now(), (current?.updatedAt ?? 0) + 1);
  storage.setItem(shelf + id, JSON.stringify({ updatedAt, data }));
  return { id, updatedAt, count: data.turns.length };
}
