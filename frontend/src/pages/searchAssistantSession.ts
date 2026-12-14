import type { AuthenticatedUser } from "@/types/auth";
import type { SearchClaim, SearchSource } from "@/services/searchAnswerEvents";

export type SelectedPost = { id: string; title: string };
export type SearchTurn = {
  id: number;
  question: string;
  sources: SearchSource[];
  claims: SearchClaim[];
  insufficient?: string;
  contextId?: string;
};

export function numberCitations(turn: Pick<SearchTurn, "claims" | "sources">) {
  // Number exact excerpts in reading order. Two passages from one article can lead to different places.
  const references: SearchSource[] = [];
  const passages = turn.claims.map(claim => {
    const numbers = new Set<number>();
    for (const ref of claim.citations) {
      const index = references.findIndex(source => source.postId === ref.postId && source.line === ref.line
        && source.endLine === ref.endLine && source.quote === ref.quote);
      numbers.add(index < 0 ? references.push(ref) : index + 1);
    }
    return { text: claim.text, numbers: [...numbers] };
  });
  for (const preview of turn.sources) {
    if (!references.some(item => item.postId === preview.postId)) references.push(preview);
  }
  return { references, passages };
}

type SearchDraft = { question: string; selected: SelectedPost[] };
type LoginDraft = SearchDraft & { ticket: string; expires: number };
type OpenCitation = SearchDraft & {
  owner: string;
  entryKey: string;
  searchInput: string;
  contextId: string;
  scrollY: number;
  chatScroll: number;
  expandedTurns: number[];
  citationTicket: string;
  source: SearchSource;
  turns: SearchTurn[];
  expires: number;
};

// Keep replies and questions out of URLs, browser history state, and persistent storage.
let loginDraft: LoginDraft | null = null;
let openCitation: OpenCitation | null = null;

export function assistantOwner(user: AuthenticatedUser | null, accessToken: string | undefined): string | null {
  if (!user || !accessToken) return null;
  return user.zhId || String(user.id);
}

export function clearAnotherAccount(owner: string | null) {
  if (openCitation?.owner !== owner) openCitation = null;
}

function newTicket() {
  return Array.from(window.crypto.getRandomValues(new Uint8Array(16)), byte =>
    byte.toString(16).padStart(2, "0")).join("");
}

export function newLoginDraft(draft: SearchDraft, path: string): string {
  const ticket = newTicket();
  loginDraft = { ...draft, ticket, expires: Date.now() + 10 * 60_000 };
  const url = new URL(path, window.location.origin);
  url.searchParams.set("ask", ticket);
  return url.pathname + url.search;
}

export function readLoginDraft(ticket: string | null) {
  if (ticket && loginDraft?.ticket === ticket && Date.now() < loginDraft.expires) return loginDraft;
  return null;
}

export function consumeLoginDraft(ticket: string | null) {
  if (ticket && loginDraft?.ticket === ticket) loginDraft = null;
}

export function saveOpenCitation(citation: Omit<OpenCitation, "citationTicket" | "expires">) {
  const citationTicket = newTicket();
  openCitation = { ...citation, citationTicket, expires: Date.now() + 10 * 60_000 };
  return citationTicket;
}

export function readOpenCitation(owner: string | null) {
  if (owner && openCitation?.owner === owner && Date.now() < openCitation.expires) return openCitation;
  return null;
}

export function discardOpenCitation() {
  openCitation = null;
}
