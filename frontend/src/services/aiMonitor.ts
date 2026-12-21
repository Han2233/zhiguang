import { ApiError, apiFetch } from "./apiClient.ts";

export type MonitorCall = {
  seq: number; phase: string; route: string; ms: number; firstMs?: number | null;
  result: string; input?: number | null; cached?: number | null; output?: number | null;
  costCny?: number | null; finish?: string | null;
};
export type MonitorRow = {
  requestId: string; at: number; entry: string; outcome: string; reason: string;
  totalMs: number; firstTextMs?: number | null; firstVerifiedMs?: number | null;
  stagesMs: Record<string, number>; calls: MonitorCall[];
  cache?: Record<string, number>;
};
export type DispatchSnapshot = {
  running: number; capacity: number; waiting: number; queueCapacity: number;
  models: number; modelCapacity: number; modelWaiting: number;
  rejected: number; timedOut: number; throttled: number;
};
export type ProtectionSnapshot = {
  state: "closed" | "open" | "half_open";
  reservedCny: number;
  spentCny: number;
  dailyCny: number;
  blocked: number;
  unknown: number;
};
export type Snapshot = {
  asOf: number; active: number; requests: number; truncated: boolean; errors: number;
  calls: number; tokens: number; missingUsage: number; costCny: number; missingCost: number;
  firstTextP50?: number | null; totalP95?: number | null; recent: MonitorRow[];
  dispatch?: DispatchSnapshot | null;
  protection?: ProtectionSnapshot | null;
  cache?: Record<string, number>;
};

const path = "/api/v1/ai-monitor";

export async function canMonitor(accessToken: string, signal: AbortSignal) {
  const result = await apiFetch<{ allowed: boolean }>(path + "/access", { accessToken, signal });
  return result?.allowed === true;
}

// Schedule after completion. A slow request must never overlap the next poll.
export function watchMonitor(accessToken: string, minutes: number, receive: (value: Snapshot) => void,
  unavailable: () => void, denied: () => void) {
  let timer: ReturnType<typeof setTimeout> | undefined;
  let current: AbortController | undefined;
  let closed = false;

  function stop() {
    closed = true;
    document.removeEventListener("visibilitychange", refresh);
    clearTimeout(timer);
    current?.abort();
    current = undefined;
  }

  async function refresh() {
    if (closed) return;
    clearTimeout(timer);
    current?.abort();
    current = undefined;
    if (document.hidden) return;
    const request = new AbortController();
    current = request;
    const timeout = setTimeout(() => request.abort(), 10000);
    try {
      const data = await apiFetch<Snapshot>(path + "?minutes=" + minutes, {
        accessToken, signal: request.signal
      });
      if (request === current) receive(data);
    } catch (error) {
      if (request !== current) return;
      if (error instanceof ApiError && (error.status === 401 || error.status === 403)) {
        stop();
        denied();
      } else unavailable();
    } finally {
      clearTimeout(timeout);
      if (!closed && request === current) {
        current = undefined;
        timer = setTimeout(refresh, 3000);
      }
    }
  }
  document.addEventListener("visibilitychange", refresh);
  void refresh();
  return { stop, refresh };
}

export function totalUsage(calls: MonitorCall[]) {
  let tokens = 0, cost = 0, unknownTokens = false, unknownCost = false;
  for (const call of calls) {
    if (call.input == null || call.output == null) unknownTokens = true;
    else tokens += call.input + call.output;
    if (call.costCny == null) unknownCost = true;
    else cost += call.costCny;
  }
  return { tokens: unknownTokens ? null : tokens, cost: unknownCost ? null : cost };
}

export function formatCost(value?: number | null) {
  if (value == null) return "—";
  if (!value) return "¥0";
  if (value < 0.0001) return "< ¥0.0001";
  return "¥" + value.toFixed(value >= 1 ? 2 : 4);
}

export function duration(value?: number | null) {
  if (value == null) return "—";
  return value < 1000 ? value + " ms" : (value / 1000).toFixed(2) + " s";
}
