export class IncompleteEventStreamError extends Error {}

/** Consume JSON events until the caller recognizes the terminal event. */
export async function readSseJson(
  stream: ReadableStream<Uint8Array>, onEvent: (value: unknown) => boolean
): Promise<void> {
  const reader = stream.getReader();
  const decoder = new TextDecoder("utf-8", { fatal: true });
  let buffer = "";
  let data: string[] = [];
  let dataLength = 0;
  let done = false;

  const dispatch = () => {
    if (!data.length) return;
    const value: unknown = JSON.parse(data.join("\n"));
    data = [];
    dataLength = 0;
    done = onEvent(value);
  };

  // SSE 分隔符可为 CR、LF 或 CRLF。块尾的 CR 要等到下一个网络块才能判定。
  const consumeLines = (eof: boolean) => {
    let start = 0;
    for (let i = 0; i < buffer.length && !done; i++) {
      const char = buffer[i];
      if (char !== "\r" && char !== "\n") continue;
      if (!eof && char === "\r" && i + 1 === buffer.length) break;
      const row = buffer.slice(start, i);
      if (char === "\r" && buffer[i + 1] === "\n") i++;
      start = i + 1;
      if (row === "") dispatch();
      else if (row === "data" || row.startsWith("data:")) {
        dataLength += row.length;
        if (dataLength > 128_000) throw new Error("Oversized event");
        data.push(row.slice(5).replace(/^ /, ""));
      }
    }
    buffer = buffer.slice(start);
  };

  try {
    while (!done) {
      const chunk = await reader.read();
      buffer += decoder.decode(chunk.value, { stream: !chunk.done });
      consumeLines(chunk.done);
      if (buffer.length > 128_000) throw new Error("Oversized event");
      if (chunk.done && !done) throw new IncompleteEventStreamError("Incomplete event stream");
    }
  } finally {
    // 收到结束事件即主动结束读取，也释放格式错误和已撤回流的连接。
    void reader.cancel().catch(() => {});
    reader.releaseLock();
  }
}
