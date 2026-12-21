import { useEffect, useRef, useState } from "react";
import Select from "@/components/common/Select";
import { ChevronIcon, RefreshIcon } from "@/components/icons/Icon";
import { canMonitor, duration, formatCost, totalUsage, watchMonitor } from "@/services/aiMonitor";
import type { DispatchSnapshot, MonitorRow, ProtectionSnapshot, Snapshot } from "@/services/aiMonitor";
import styles from "./AiMonitor.module.css";

const ranges = [
  { value: "15", label: "近 15 分钟" },
  { value: "60", label: "近 1 小时" },
  { value: "1440", label: "近 24 小时" }
];
const entries: Record<string, string> = {
  reader: "文章伴读", selection: "划词问答", private_comment: "私下问", search: "搜索问答",
  overview: "多文总结", discussion: "评论总结", public_comment: "公开回复", legacy: "旧版伴读", writing: "创作摘要"
};
const stages: Record<string, string> = {
  queue: "排队", cache_wait: "等待共享结果", dispatch_queue: "调度排队", model_queue: "模型排队", retrieval: "检索", read: "读原文", evidence: "选取依据",
  verify: "核验", publish: "发布", record_failure: "失败登记"
};
const labels: Record<string, string> = {
  success: "完成", error: "失败", busy: "繁忙", cancelled: "取消", refused: "依据不足", fallback: "降级",
  draft: "起草", review: "复核", repair: "重新生成", default: "默认", low: "轻量", quick: "快速",
  rate_limit: "触发限流", timeout: "请求超时", output_limit: "达到输出上限", connection: "连接中断",
  auth: "认证失败", invalid_request: "请求参数有误", processing: "处理失败", filtered: "内容过滤",
  invalid_answer: "答案未通过核验", source_changed: "来源已更新或不可读", focus_unavailable: "引用已失效",
  admission: "并发已满或有重复请求", account_busy: "账号并发已满", guest_busy: "访客并发已满",
  queue_full: "队列已满", cache_timeout: "等待共享结果超时", queue_timeout: "排队超时", model_queue_timeout: "模型排队超时",
  first_text_timeout: "模型首段超时", stream_timeout: "输出中断超时", deadline: "请求已到时限",
  circuit_open: "模型暂时熔断", budget_exhausted: "达到生成预算", call_limit: "达到调用上限", price_unknown: "模型费率未知",
  global_limit: "达到全站限额", downstream: "接收端已取消",
  upstream_5xx: "上游服务异常", insufficient: "依据不足", length: "输出截断", context_expired: "上下文已过期"
};

export function useMonitorAccess(token?: string) {
  const [access, setAccess] = useState<{ token: string; allowed: boolean }>();
  useEffect(() => {
    if (!token) { setAccess(undefined); return; }
    const request = new AbortController();
    const revoke = () => {
      request.abort();
      setAccess({ token, allowed: false });
    };
    const changed = (event: StorageEvent) => {
      if (event.key === "zhiguang_auth_tokens" || event.key === null) revoke();
    };
    window.addEventListener("storage", changed);
    const timeout = setTimeout(revoke, 8000);
    canMonitor(token, request.signal).then(allowed => {
      if (!request.signal.aborted) setAccess({ token, allowed });
    }).catch(revokeIfActive).finally(() => clearTimeout(timeout));
    function revokeIfActive() { if (!request.signal.aborted) revoke(); }
    return () => {
      clearTimeout(timeout);
      request.abort();
      window.removeEventListener("storage", changed);
    };
  }, [token]);
  return {
    allowed: !!token && access?.token === token && access.allowed,
    pending: !!token && access?.token !== token,
    deny: () => setAccess(token ? { token, allowed: false } : undefined)
  };
}

const time = (at: number) => new Date(at).toLocaleTimeString("zh-CN", { hour12: false });
const count = (n?: number | null) => n == null ? "—" : n.toLocaleString("zh-CN");

const cacheLabels = [
  ["summary_hit", "摘要命中"], ["summary_miss", "摘要未命中"], ["summary_join", "摘要请求合并"],
  ["evidence_hit", "证据命中"], ["evidence_miss", "证据未命中"], ["evidence_join", "证据请求合并"],
  ["bypass", "跳过缓存"]
] as const;

function CacheActivity({ cache, aggregate = false }: { cache?: Record<string, number>; aggregate?: boolean }) {
  const events = cacheLabels.filter(([key]) => (cache?.[key] ?? 0) > 0);
  if (!events.length) return null;
  return (
    <div className={styles.cacheActivity} aria-label={aggregate ? "所选时段的缓存记录" : "本次请求的缓存记录"}>
      {aggregate && <span>所选时段 · 缓存</span>}
      {events.map(([key, label]) => <span key={key}>{label} <b>{count(cache?.[key])}</b></span>)}
    </div>
  );
}

function RequestRow({ row, longest }: { row: MonitorRow; longest: number }) {
  const usage = totalUsage(row.calls);
  const slots = [
    ...Object.entries(row.stagesMs).map(([key, value]) => [stages[key] || key, duration(value)]),
    ["首段正文", duration(row.firstTextMs)], ["首条正式回答", duration(row.firstVerifiedMs)]
  ];
  return (
    <details className={styles.item}>
      <summary className={styles.grid}>
        <span className={styles.entry}><ChevronIcon width={14} height={14} aria-hidden />{entries[row.entry] || row.entry}</span>
        <time dateTime={new Date(row.at).toISOString()}>{time(row.at)}</time>
        <span className={styles.duration}><i aria-hidden><b style={{ width: (row.totalMs * 100 / longest) + "%" }} /></i>{duration(row.totalMs)}</span>
        <span className={styles.tokens}>{count(usage.tokens)}</span>
        <span className={styles.fee}>{formatCost(usage.cost)}</span>
        <span className={styles.outcome} data-state={row.outcome}>{labels[row.outcome] || row.outcome}</span>
      </summary>
      <div className={styles.detail}>
        {row.reason !== "none" && <strong>{labels[row.reason] || row.reason}</strong>}
        <div className={styles.breakdown}>
          {slots.filter(([, value]) => value !== "—").map(([stage, value]) =>
            <span key={stage}>{stage} <b>{value}</b></span>)}
        </div>
        <CacheActivity cache={row.cache} />
        {row.calls.map(call => (
          <div className={styles.call} key={call.seq}>
            <b>{call.seq} · {labels[call.phase] || call.phase}</b>
            <span>{labels[call.route] || call.route} · {duration(call.ms)}</span>
            <span>输入 {count(call.input)}　命中 {count(call.cached)}　输出 {count(call.output)}</span>
            <span>{formatCost(call.costCny)}</span>
            {call.result !== "success" ? <strong>{labels[call.result] || call.result}</strong>
              : (call.finish === "length" || call.finish === "filtered") && <strong>{labels[call.finish]}</strong>}
          </div>
        ))}
        {!row.calls.length && <span>未调用模型</span>}
        <code>{row.requestId}</code>
      </div>
    </details>
  );
}

function Metrics({ data }: { data: Snapshot }) {
  const [filter, setFilter] = useState("all");
  const failures = data.recent.filter(r => r.outcome === "error" || r.outcome === "busy");
  const recent = filter === "errors" ? failures : data.recent;
  const longest = Math.max(1, ...recent.map(row => row.totalMs));
  const tiles = [
    ["请求量", count(data.requests), data.errors ? data.errors + " 次异常" : "无异常"],
    ["首段正文 · P50", duration(data.firstTextP50), "总耗时 P95　" + duration(data.totalP95)],
    [data.missingUsage ? "已知 Token" : "Token 用量", data.calls && data.calls === data.missingUsage ? "—" : count(data.tokens),
      data.missingUsage ? data.missingUsage + " 次用量未知" : count(data.calls) + " 次模型调用"],
    [data.missingCost ? "已知估费" : "预估费用", data.calls && data.calls === data.missingCost ? "—" : formatCost(data.costCny),
      data.missingCost ? data.missingCost + " 次费用未知" : "DeepSeek"]
  ];
  return (
    <>
      <div className={styles.cards}>
        {tiles.map(([title, value, note], index) => (
          <div key={index}><span>{title}</span><strong>{value}</strong>
            <small className={index === 0 && data.errors ? styles.alert : undefined}>{note}</small>
          </div>
        ))}
      </div>
      <section className={styles.list}>
        <div className={styles.heading}>
          <h3>最近请求</h3>
          <div className={styles.switcher}>
            <button type="button" aria-pressed={filter === "all"} onClick={() => setFilter("all")}>全部</button>
            <button type="button" aria-pressed={filter === "errors"} onClick={() => setFilter("errors")}>异常 {failures.length}</button>
          </div>
        </div>
        {recent.length === 0 ? <p className={styles.empty}>{filter === "errors" ? "最近没有异常请求" : "这段时间还没有 AI 请求"}</p> :
          <>
            <div className={styles.grid + " " + styles.columns} aria-hidden>
              <span>入口</span><span>时间</span><span>总耗时</span>
              <span className={styles.tokens}>Token</span><span className={styles.fee}>估费</span><span>状态</span>
            </div>
            {recent.map(row => <RequestRow key={row.requestId} row={row} longest={longest} />)}
          </>}
        {data.requests > 50 && <p className={styles.limit}>明细仅展示最近 50 次请求{data.truncated ? "，概览统计最近 2,000 次" : ""}</p>}
      </section>
    </>
  );
}

const protectionState = { closed: "正常", open: "熔断中", half_open: "恢复试探" } as const;
const budgetMoney = new Intl.NumberFormat("zh-CN", { style: "currency", currency: "CNY", maximumFractionDigits: 4 });

function DispatchStatus({ dispatch, cache, protection }: {
  dispatch: DispatchSnapshot;
  cache?: Record<string, number>;
  protection?: ProtectionSnapshot | null;
}) {
  const loads = [
    { label: "处理中", used: dispatch.running, limit: dispatch.capacity },
    { label: "排队", used: dispatch.waiting, limit: dispatch.queueCapacity },
    { label: "模型调用", used: dispatch.models, limit: dispatch.modelCapacity }
  ];

  return (
    <details aria-label="调度概况" className={styles.dispatch}>
      <summary className={styles.dispatchSummary}>
        {loads.map(({ label, used, limit }) => (
          <span className={styles.dispatchLoad} key={label}>
            <span className={styles.dispatchLabel}>{label} <b>{count(used)}/{count(limit)}</b></span>
            <span className={styles.dispatchTrack} aria-hidden="true">
              <span style={{ width: Math.min(100, limit > 0 ? used * 100 / limit : 0) + "%" }} />
            </span>
          </span>
        ))}
        <ChevronIcon width={14} height={14} aria-hidden />
      </summary>
      <div className={styles.dispatchDetail}>
        <span>模型排队 <b>{count(dispatch.modelWaiting)}</b></span>
        <span>启动以来</span>
        <span>拒绝 <b>{count(dispatch.rejected)}</b></span>
        <span>超时 <b>{count(dispatch.timedOut)}</b></span>
        <span>限流 <b>{count(dispatch.throttled)}</b></span>
      </div>
      {protection && <div className={styles.dispatchDetail} aria-label="模型保护与今日预算">
        <span>模型保护 <b>{protectionState[protection.state]}</b></span>
        <span>今日预算已用 <b>{budgetMoney.format(protection.spentCny)} / {budgetMoney.format(protection.dailyCny)}</b></span>
        <span>已预留 <b>{budgetMoney.format(protection.reservedCny)}</b></span>
        <span>拦截 <b>{count(protection.blocked)}</b></span>
        {!!protection.unknown && <span>缺用量按预留计 <b>{count(protection.unknown)}</b> 次</span>}
      </div>}
      <CacheActivity cache={cache} aggregate />
    </details>
  );
}

export default function AiMonitor({ token, onDenied }: { token: string; onDenied: () => void }) {
  const [minutes, setMinutes] = useState(60);
  const [data, setData] = useState<Snapshot>();
  const [failed, setFailed] = useState(false);
  const refresh = useRef<() => void>();
  const deny = useRef(onDenied);
  deny.current = onDenied;
  useEffect(() => {
    setFailed(false);
    setData(undefined);
    const stream = watchMonitor(token, minutes, next => {
      setData(next);
      setFailed(false);
    }, () => setFailed(true), () => { setData(undefined); deny.current(); });
    refresh.current = stream.refresh;
    return stream.stop;
  }, [token, minutes]);

  return (
    <section aria-label="AI 监控中心" className={styles.monitor}>
      <div className={styles.toolbar}>
        <div className={styles.live} data-error={failed}>
          <span>{failed ? "连接中断" : data ? "实时" : "连接中"}</span>
          {data && !failed && <time>{time(data.asOf)}</time>}
          {!!data?.active && !data.dispatch && !failed && <b>{data.active} 进行中</b>}
        </div>
        <div className={styles.controls}>
          <Select label="时间范围" value={String(minutes)} options={ranges}
            className={styles.range} onChange={value => setMinutes(Number(value))} />
          <button type="button" title="刷新" aria-label="刷新监控" onClick={() => refresh.current?.()}>
            <RefreshIcon width={16} height={16} aria-hidden />
          </button>
        </div>
      </div>
      {failed && <p className={styles.alert} role="alert">更新失败，正在重试…</p>}
      {data?.dispatch && !failed && <DispatchStatus dispatch={data.dispatch} cache={data.cache} protection={data.protection} />}
      {data && !data.dispatch && !failed && <CacheActivity cache={data.cache} aggregate />}
      {data && <Metrics data={data} />}
    </section>
  );
}
