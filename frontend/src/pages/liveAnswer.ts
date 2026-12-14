const segmenter = typeof Intl.Segmenter === "function" ? new Intl.Segmenter() : null;

type Delta = { type: "delta"; text: string };

// Keep reading SSE while painting a burst of model text. A withdrawal must never wait
// for the animation, and a citation must never overtake its own sentence.
export async function displayAnswer<E extends { type: string; text?: string }>(
  signal: AbortSignal, read: (emit: (event: E) => void) => Promise<void>, render: (event: E | Delta) => void
) {
  if (signal.aborted) return;
  if (globalThis.matchMedia?.("(prefers-reduced-motion: reduce)").matches) return read(render);

  const queue: (E | Delta)[] = [];
  let timer: ReturnType<typeof setTimeout> | undefined;
  let reading = true;
  let draft = "";
  let closed = false;
  let finish!: () => void;
  try {
    await new Promise<void>((resolve, reject) => {
      finish = () => resolve();
      signal.addEventListener("abort", finish, { once: true });
      function paint() {
        timer = undefined;
        try {
          // Catch up on long bursts, without replaying characters in a background tab.
          let budget = globalThis.document?.hidden ? Infinity : Math.ceil(queue.length / 32);
          while (queue.length) {
            if (queue[0].type === "delta" && budget-- <= 0) break;
            render(queue.shift()!);
          }
          if (queue.length) timer = setTimeout(paint, 16);
          else if (!reading) resolve();
        } catch (error) {
          closed = true;
          reject(error);
        }
      }
      function append(text: string) {
        const characters = segmenter ? Array.from(segmenter.segment(text), item => item.segment) : Array.from(text);
        for (const character of characters) queue.push({ type: "delta", text: character });
      }
      function receive(event: E) {
        if (closed || signal.aborted) return;
        if (event.type === "delta" && event.text) {
          draft += event.text;
          append(event.text);
        } else {
          if ((event.type === "claim" || event.type === "explanation") && event.text?.startsWith(draft)) {
            // One provider chunk may include the end of the sentence or even an entire short claim.
            append(event.text.slice(draft.length));
            draft = "";
          } else if (event.type === "discard" || event.type === "insufficient" ||
                     (draft && (event.type === "done" || event.type === "claim" || event.type === "explanation"))) {
            clearTimeout(timer);
            timer = undefined;
            for (const item of queue.splice(0)) if (item.type !== "delta") render(item);
            draft = "";
          }
          queue.push(event);
        }
        if (timer === undefined) paint();
      }
      read(receive).then(() => {
        reading = false;
        if (!queue.length) resolve();
      }, reject);
    });
  } finally {
    closed = true;
    clearTimeout(timer);
    signal.removeEventListener("abort", finish);
  }
}
