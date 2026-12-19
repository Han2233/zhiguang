export type AiEntry = "reader" | "selection" | "private_comment" | "search" | "discussion" | "writing";
type Outcome = "completed" | "insufficient" | "cancelled" | "failed";

const measures: string[] = [];
const limit = 100;

export function startAiTiming(entry: AiEntry) {
  const started = performance.now();
  let requestId: string | undefined;
  let firstTextMs: number | undefined;
  let firstAnswerMs: number | undefined;
  let insufficient = false;
  let finished = false;

  return {
    response(response: Response) {
      const id = response.headers.get("X-AI-Request-Id");
      if (id && /^[a-f0-9]{32}$/.test(id)) requestId = id;
    },
    event(event: { type: string; text?: string }) {
      if (!requestId || finished) return;
      if (event.type === "insufficient") insufficient = true;
      const answer = event.type === "claim" || event.type === "explanation";
      if ((!answer && event.type !== "delta") || !event.text?.trim()) return;
      const elapsed = performance.now() - started;
      firstTextMs ??= elapsed;
      if (answer) firstAnswerMs ??= elapsed;
    },
    finish(outcome: Exclude<Outcome, "insufficient">) {
      if (finished || !requestId) return;
      finished = true;
      const name = "zhiguang.ai." + requestId;
      try {
        performance.measure(name, {
          start: started,
          end: performance.now(),
          detail: {
            requestId, entry, firstTextMs, firstAnswerMs,
            outcome: outcome === "completed" && insufficient ? "insufficient" : outcome
          }
        });
        measures.push(name);
        if (measures.length > limit) performance.clearMeasures(measures.shift());
      } catch {
        // User Timing support varies by browser. Answer delivery takes precedence.
      }
    }
  };
}
