"""Offline drill-down. Only receives the sanitized columns exported by report.py."""
from datetime import datetime, timezone, timedelta
from decimal import Decimal
from html import escape

LABELS = {
    'reader': '文章伴读', 'search': '搜索问答', 'overview': '多文总结', 'selection': '划词问答',
    'discussion': '评论总结', 'writing': '创作摘要', 'legacy': '旧版伴读',
    'private_comment': '私下问', 'public_comment': '公开回复',
    'draft': '起草', 'review': '复核', 'repair': '重新生成',
    'success': '完成', 'error': '失败', 'fallback': '降级', 'refused': '依据不足',
    'busy': '繁忙', 'cancelled': '取消', 'unknown': '未知',
    'invalid_request': '请求参数无效', 'source_changed': '来源已变更或不可读',
    'invalid_answer': '未通过答案校验', 'output_limit': '达到输出上限',
    'connection': '连接失败', 'timeout': '超时', 'rate_limit': '限流',
    'first_text_timeout': '模型首段超时', 'stream_timeout': '输出中断超时', 'deadline': '请求已到时限',
    'circuit_open': '模型暂时熔断', 'budget_exhausted': '达到生成预算', 'call_limit': '达到调用上限',
    'price_unknown': '模型费率未知', 'quick': '快速', 'low': '轻量', 'default': '默认',
    'processing': '处理失败', 'downstream': '接收端取消',
}
STEPS = {'queueMs':'排队', 'cache_waitMs':'等待缓存结果', 'retrievalMs':'检索', 'readMs':'读原文', 'evidenceMs':'选证据',
         'modelMs':'模型', 'verifyMs':'核验', 'publishMs':'发布', 'record_failureMs':'失败登记',
         'firstTextMs':'首段正文', 'firstVerifiedMs':'首条正式答案'}
CACHE_LABELS = {
    'cache_summary_hit':'总结命中', 'cache_summary_miss':'总结未命中', 'cache_summary_join':'等待同一份总结',
    'cache_evidence_hit':'证据命中', 'cache_evidence_miss':'证据未命中', 'cache_evidence_join':'等待同一份证据',
    'cache_bypass':'跳过缓存',
}



def label(key):
    return escape(LABELS.get(key, key or '—'))


def seconds(ms):
    return f'{ms / 1000:.3f} s' if ms is not None else '—'


def money(value):
    return f'¥{value:.6f}' if value is not None else '未知'


def detail(row, calls):
    time = datetime.fromisoformat(row['at'].replace('Z', '+00:00')).astimezone(
        timezone(timedelta(hours=8))).strftime('%m-%d %H:%M:%S') if row['at'] else '—'
    steps = ''.join(f'<span>{title} <b>{row[key]} ms</b></span>' for key, title in STEPS.items()
                    if row[key] is not None)
    steps += ''.join(f'<span>{title} <b>{row[key]} 次</b></span>'
                     for key, title in CACHE_LABELS.items() if row.get(key))
    attempts = ''.join(
        f'<tr><td>{c["seq"]} · {label(c["phase"])}</td><td>{label(c["route"])}</td>'
        f'<td>{seconds(c["ms"])}</td><td>{c["input"] if c["input"] is not None else "—"}</td>'
        f'<td>{c["cached"] if c["cached"] is not None else "—"}</td>'
        f'<td>{c["output"] if c["output"] is not None else "—"}</td>'
        f'<td>{money(c["costCny"])}</td><td>{label(c["finish"] or c["result"])}</td></tr>' for c in calls)
    table = ('<div class="scroll"><table><thead><tr><th>调用</th><th>推理档位</th><th>耗时</th>'
             '<th>输入</th><th>命中</th><th>输出</th><th>估费</th><th>结束</th></tr></thead>'
             f'<tbody>{attempts}</tbody></table></div>') if calls else '没有发起生成调用'
    reason = '' if row['reason'] == 'none' else f'<em>{label(row["reason"])}</em>'
    return f"""<details><summary><strong>{label(row['entry'])}</strong><small>{time}</small>
        <span class="{row['outcome']}">{label(row['outcome'])}</span>
        <span>{seconds(row['totalMs'])}</span><span>{len(calls)} 次</span>
        <span>{money(row['costCny'])}</span></summary>
        <article><code>{row['requestId']}</code>{reason}<div class="stages">{steps}</div>{table}</article></details>"""


def render(output_dir, entries, recent, percent):
    rows = [row for group in entries.values() for row in group]
    count = sum(r['calls'] for r in rows)
    missing = sum(r['callsMissingCost'] for r in rows)
    known = sum((r['knownPartialCostCny'] or Decimal(0) for r in rows), Decimal(0))
    metrics = [
        ('请求总数', str(len(rows))),
        ('首段正文 · P50', seconds(percent((r['firstTextMs'] for r in rows), .5))),
        ('模型调用', str(count)),
        ('已知估费' if missing else '生成估费', money(known) if count == 0 or count > missing else '未知'),
    ]
    cards = ''.join(f'<div>{key}<b>{value}</b></div>' for key, value in metrics)
    groups = sorted(((k, percent((r['totalMs'] for r in v), .5), len(v))
                     for k, v in entries.items()), key=lambda item: item[1] or 0, reverse=True)
    limit = max((n or 0 for _, n, _ in groups), default=0) or 1
    chart = ''.join(f'<div class="bar"><span>{label(k)}</span><i><u style="width:{(n or 0)*100/limit:.2f}%"></u></i>'
                    f'<b>{seconds(n)}</b><small>{size} 次</small></div>' for k,n,size in groups)
    details = ''.join(detail(row, calls) for row,calls in reversed(recent))
    page = f"""<!doctype html><html lang="zh-CN"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>知光 · AI 请求分析</title>
<style>
*{{box-sizing:border-box}}body{{margin:0 auto;padding:38px 18px;max-width:1000px;background:#f7f8fa;
font:14px/1.5 system-ui,sans-serif;color:#21252d;font-variant-numeric:tabular-nums}}
header{{font-weight:700;letter-spacing:.08em;color:#ba391a}}h1{{margin:6px 0 24px;font-size:28px}}
h2{{margin:0 0 16px;font-size:17px}}h2 small{{float:right;font-size:12px;font-weight:400}}
section,nav div{{background:white;border:1px solid #e7e8eb;border-radius:16px;padding:21px}}
nav{{display:grid;grid-template-columns:repeat(4,1fr);gap:12px}}nav b{{display:block;font-size:23px;margin-top:5px;color:#1d2128}}
nav,small,p,article,code{{color:#656b77}}section{{margin-top:16px}}.bar,summary,.head{{display:grid;align-items:center;gap:12px}}
.bar{{grid-template-columns:76px 1fr 83px 44px;padding:5px 0}}.bar b,.bar small{{text-align:right}}
i,u{{display:block;height:9px;border-radius:6px;background:#f1f2f4}}u{{background:#e46542}}
summary,.head{{grid-template-columns:1.2fr 1.4fr 1fr 1fr .8fr 1fr;padding:12px 6px}}
summary{{cursor:pointer;list-style:none}}summary::-webkit-details-marker{{display:none}}
summary strong:before{{content:'＋';color:#c73e19;margin-right:7px}}details[open] summary strong:before{{content:'－'}}
details{{border-top:1px solid #eee}}summary:hover,details[open]{{background:#fafbfc}}.success{{color:#08775f}}.error,em{{color:#b53113}}
article{{padding:5px 14px 20px}}code{{overflow-wrap:anywhere}}em{{font-style:normal;display:block}}
.stages{{display:flex;gap:7px 19px;flex-wrap:wrap;margin:12px 0}}.stages b{{color:#292d35}}
.scroll{{overflow:auto}}table{{border-collapse:collapse;width:100%;font-size:13px;white-space:nowrap}}td,th{{text-align:left;padding:6px 10px}}
th{{background:#eff1f5}}p{{font-size:12px}}@media(max-width:700px){{nav{{grid-template-columns:repeat(2,1fr)}}
nav b{{font-size:18px}}section,nav div{{padding:13px}}.head{{display:none}}summary{{grid-template-columns:1.2fr 1fr 1fr;font-size:12px}}
summary small{{font-size:11px}}.bar{{grid-template-columns:64px 1fr 74px 36px;gap:5px}}}}
</style><header>知光 · AI</header><h1>请求分析</h1>
<nav>{cards}</nav><section><h2>各入口耗时 <small>全部请求 · 中位数</small></h2>{chart}</section>
<section><h2>请求明细 <small>最近写入的 {len(recent)} 条</small></h2>
<div class="head"><small>入口</small><small>开始时间 · 北京</small><small>结果</small><small>总耗时</small><small>模型调用</small><small>估费</small></div>
{details}</section>
<p>费用不明的调用共 {missing} 次。估费仅含已知的生成用量。首段正文只统计获得正文的流式请求。模型生成可能与核验重叠，各阶段耗时无法直接相加。</p></html>"""
    (output_dir / 'index.html').write_text(page, encoding='utf-8')
