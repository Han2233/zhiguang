"""Export safe AI observability fields from application logs."""
import argparse
from collections import defaultdict, deque
from dashboard import render
import csv
from datetime import datetime
from decimal import Decimal
import json
import math
from pathlib import Path
import re
import sys

MARKER = 'AI_OBS '
OUTCOMES = ('success', 'error', 'cancelled', 'busy', 'fallback', 'refused', 'unknown')
STAGES = ('queue', 'dispatch_queue', 'model_queue', 'cache_wait', 'retrieval', 'read', 'evidence', 'verify', 'publish', 'record_failure')
CACHE_EVENTS = ('summary_hit', 'summary_miss', 'summary_join', 'evidence_hit', 'evidence_miss', 'evidence_join', 'bypass')
CACHE_FIELDS = tuple(f'cache_{event}' for event in CACHE_EVENTS)
CALL_FIELDS = ('seq', 'phase', 'route', 'ms', 'firstMs', 'result', 'input', 'cached', 'output', 'costCny', 'tariff', 'finish')
LATENCY_FIELDS = ('totalMs', 'firstTextMs', 'firstVerifiedMs')


def code(value):
    return value if isinstance(value, str) and re.fullmatch(r'[a-z][a-z0-9_]{0,39}', value) else 'unknown'


def number(value):
    if isinstance(value, bool) or not isinstance(value, (Decimal, int, float)):
        return None
    return value if math.isfinite(value) and 0 <= value <= 10**12 else None


def timestamp(value):
    if not isinstance(value, str) or not re.fullmatch(
        r'\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})', value
    ):
        return ''
    try:
        datetime.fromisoformat(value.replace('Z', '+00:00'))
    except ValueError:
        return ''
    return value


def parse(line):
    _, marker, tail = line.partition(MARKER)
    if not marker or len(tail) > 65536:
        return None
    item = json.loads(tail, parse_float=Decimal)
    if not isinstance(item, dict) or type(item.get('v')) is not int or item['v'] != 1:
        return None
    request_id = item.get('requestId')
    if not isinstance(request_id, str) or not re.fullmatch(r'[0-9a-f]{32}', request_id):
        return None
    outcome = code(item.get('outcome'))
    row = {
        'requestId': request_id,
        'at': timestamp(item.get('at')),
        'entry': code(item.get('entry')),
        'outcome': outcome if outcome in OUTCOMES else 'unknown',
        'reason': code(item.get('reason')),
    }
    row.update({key: number(item.get(key)) for key in LATENCY_FIELDS})
    stages = item.get('stagesMs')
    if not isinstance(stages, dict):
        stages = {}
    row.update({f'{key}Ms': number(stages.get(key)) for key in STAGES})

    counters = item.get('cache')
    if not isinstance(counters, dict):
        counters = {}
    for event, field in zip(CACHE_EVENTS, CACHE_FIELDS):
        value = counters.get(event)
        row[field] = value if type(value) is int and 0 <= value <= 2**31 - 1 else 0

    op = item.get('operation')
    row['operation'] = op if isinstance(op, str) and re.fullmatch('[0-9a-f]{32}', op) else ''
    row['attempt'] = number(item.get('attempt')) if row['operation'] else None
    raw_calls = item.get('calls')
    if not isinstance(raw_calls, list) or len(raw_calls) > 100 or any(
        not isinstance(call, dict) for call in raw_calls
    ):
        return None
    calls = []
    seen_seq = set()
    for call in raw_calls:
        seq = call.get('seq')
        if type(seq) is not int or not 1 <= seq <= 100 or seq in seen_seq:
            return None
        seen_seq.add(seq)
        cells = {'requestId': request_id, 'entry': row['entry'], 'seq': seq}
        for key in CALL_FIELDS[1:]:
            cells[key] = code(call.get(key)) if key in ('phase', 'route', 'result', 'tariff', 'finish') else number(call.get(key))
        calls.append(cells)

    row['calls'] = len(calls)
    row['modelMs'] = sum(c['ms'] for c in calls) if all(c['ms'] is not None for c in calls) else None
    for key in ('input', 'cached', 'output'):
        row[key] = sum(c[key] for c in calls) if all(c[key] is not None for c in calls) else None
    row['callsMissingUsage'] = sum(
        any(call[field] is None for field in ('input', 'output')) for call in calls
    )
    row['callsMissingCost'] = sum(call['costCny'] is None for call in calls)
    known_costs = [call['costCny'] for call in calls if call['costCny'] is not None]
    row['knownPartialCostCny'] = sum(known_costs, Decimal(0)) if known_costs or not calls else None
    row['costCny'] = row['knownPartialCostCny'] if row['callsMissingCost'] == 0 else None
    return row, calls


def percentile(values, p):
    ordered = sorted(value for value in values if value is not None)
    return ordered[math.ceil(len(ordered) * p) - 1] if ordered else None


SUMMARY_TIMES = (*LATENCY_FIELDS, 'modelMs', *(f'{key}Ms' for key in STAGES))


def summarize(groups):
    for entry, rows in sorted(groups.items()):
        yield {
            'entry': entry,
            'requests': len(rows),
            **{field: sum(row[field] for row in rows) for field in CACHE_FIELDS},
            **{outcome: sum(row['outcome'] == outcome for row in rows) for outcome in OUTCOMES},
            'calls': sum(row['calls'] for row in rows),
            'callsMissingUsage': sum(row['callsMissingUsage'] for row in rows),
            'callsMissingCost': sum(row['callsMissingCost'] for row in rows),
            'requestsMissingCost': sum(row['costCny'] is None for row in rows),
            'knownPartialCostCny': (
                sum((row['knownPartialCostCny'] or Decimal(0) for row in rows), Decimal(0))
                if any(row['knownPartialCostCny'] is not None for row in rows) else None
            ),
            **{
                f'{field}{label}': percentile((row[field] for row in rows), percent)
                for field in SUMMARY_TIMES
                for label, percent in (('P50', 0.50), ('P95', 0.95))
            },
        }


REQUEST_FIELDS = (
    'requestId', 'at', 'entry', 'operation', 'attempt', 'input', 'cached', 'output', 'modelMs', 'outcome', 'reason', *LATENCY_FIELDS,
    *(f'{stage}Ms' for stage in STAGES), *CACHE_FIELDS,
    'calls', 'callsMissingUsage', 'callsMissingCost', 'knownPartialCostCny', 'costCny',
)
SUMMARY_FIELDS = (
    'entry', 'requests', *OUTCOMES, 'calls', 'callsMissingUsage', 'callsMissingCost',
    'requestsMissingCost', 'knownPartialCostCny', *CACHE_FIELDS,
    *(f'{field}{label}' for field in SUMMARY_TIMES for label in ('P50', 'P95')),
)


def writer(file, fields):
    output = csv.DictWriter(file, fieldnames=fields)
    output.writeheader()
    return output


def export(lines, output_dir):
    output_dir.mkdir(parents=True, exist_ok=True)
    groups = defaultdict(list)
    recent = deque(maxlen=100)
    seen = set()
    invalid = duplicates = 0
    with (output_dir / 'requests.csv').open('w', encoding='utf-8', newline='') as requests, (
        output_dir / 'calls.csv'
    ).open('w', encoding='utf-8', newline='') as calls:
        request_csv = writer(requests, REQUEST_FIELDS)
        call_csv = writer(calls, ('requestId', 'entry', *CALL_FIELDS))
        for line in lines:
            if MARKER not in line:
                continue
            try:
                data = parse(line)
            except (ValueError, ArithmeticError, RecursionError):
                data = None
            if data is None:
                invalid += 1
                continue
            row, attempts = data
            if row['requestId'] in seen:
                duplicates += 1
                continue
            seen.add(row['requestId'])
            request_csv.writerow(row)
            call_csv.writerows(attempts)
            groups[row['entry']].append(row)
            recent.append((row, attempts))
    with (output_dir / 'summary.csv').open('w', encoding='utf-8', newline='') as summary:
        writer(summary, SUMMARY_FIELDS).writerows(summarize(groups))
    render(output_dir, groups, recent, percentile)
    return len(seen), duplicates, invalid


def log_lines(paths):
    for path in paths:
        with path.open(encoding='utf-8', errors='replace') as log:
            yield from log


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--out', type=Path, required=True, help='output CSV directory')
    parser.add_argument('logs', type=Path, nargs='*', help='logs to read, or stdin if omitted')
    args = parser.parse_args()
    requests, duplicates, invalid = export(log_lines(args.logs) if args.logs else sys.stdin, args.out)
    print(f'requests={requests} duplicates={duplicates} invalid={invalid}', file=sys.stderr)


if __name__ == '__main__':
    main()
