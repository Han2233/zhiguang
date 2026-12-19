import csv
import json
from pathlib import Path
import tempfile
import unittest

from report import export


def logged(**updates):
    row = {
        'v': 1,
        'requestId': 'a' * 32,
        'at': '2026-12-19T10:00:00.123456789Z',
        'entry': 'reader',
        'outcome': 'success',
        'reason': 'none',
        'totalMs': 900,
        'firstTextMs': 140,
        'firstVerifiedMs': 175,
        'stagesMs': {'queue': 1, 'retrieval': 36, 'unlisted': 4},
        'calls': [{
            'seq': 1, 'phase': 'draft', 'route': 'default', 'result': 'success',
            'input': 50, 'cached': 18, 'output': 80, 'costCny': 0.00035236,
        }],
        'question': 'A field that must never be exported',
    }
    row.update(updates)
    return 'server INFO AI_OBS ' + json.dumps(row)


class ReportTest(unittest.TestCase):
    def test_reports_allowlisted_cache_counts_and_wait(self):
        _, requests, _, summary = self.run_export([
            logged(cache={'summary_hit': 2, 'summary_join': True, 'bypass': -1, 'secret': 8},
                   stagesMs={'cache_wait': 42}),
            logged(requestId='b' * 32, cache={'summary_hit': 1, 'evidence_join': 2}),
        ])
        self.assertEqual('42', requests[0]['cache_waitMs'])
        self.assertEqual('2', requests[0]['cache_summary_hit'])
        self.assertEqual('0', requests[0]['cache_summary_join'])
        self.assertEqual('0', requests[0]['cache_bypass'])
        self.assertNotIn('cache_secret', requests[0])
        self.assertEqual('3', summary[0]['cache_summary_hit'])
        self.assertEqual('2', summary[0]['cache_evidence_join'])
        self.assertEqual('42', summary[0]['cache_waitMsP95'])

    def run_export(self, logs):
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory)
            counts = export(logs, target)
            rows = []
            for name in ('requests', 'calls', 'summary'):
                with (target / f'{name}.csv').open(newline='') as stream:
                    rows.append(list(csv.DictReader(stream)))
            return counts, *rows

    def test_dashboard_handles_missing_usage_and_limits_rows(self):
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory)
            logs = [logged(requestId=f'{n:032x}', reason='<script>not trusted</script>',
                           calls=[{'seq': 1, 'phase': 'draft', 'result': 'cancelled'}]) for n in range(103)]
            export(logs, target)
            page = (target / 'index.html').read_text()
            self.assertEqual(page.count('<details>'), 100)
            self.assertNotIn('not trusted', page)
            self.assertNotIn('A field that must never be exported', page)
            self.assertIn('费用不明的调用共 103 次', page)
            self.assertIn('已知估费<b>未知</b>', page)

    def test_unknown_usage_and_cost_remain_empty(self):
        known = json.loads(logged().split('AI_OBS ', 1)[1])['calls'][0]
        missing = {'seq': 2, 'phase': 'review', 'result': 'cancelled', 'costCny': None, 'input': None}
        counts, requests, calls, summary = self.run_export([logged(calls=[known, missing])])
        self.assertEqual(counts, (1, 0, 0))
        self.assertEqual(requests[0]['knownPartialCostCny'], '0.00035236')
        self.assertEqual(requests[0]['costCny'], '')
        self.assertEqual(calls[1]['input'], '')
        self.assertEqual(calls[1]['costCny'], '')
        self.assertEqual(summary[0]['requestsMissingCost'], '1')
        self.assertEqual(summary[0]['callsMissingUsage'], '1')
        self.assertNotIn('question', requests[0])
        self.assertNotIn('unlistedMs', requests[0])

    def test_duplicate_malformed_and_untrusted_cells(self):
        unsafe = logged(entry='=CMD()', reason='private question text', at='=TODAY()')
        counts, requests, calls, summary = self.run_export(
            [unsafe, unsafe, 'noise AI_OBS {', 'ordinary line']
        )
        self.assertEqual(counts, (1, 1, 1))
        self.assertEqual(requests[0]['entry'], 'unknown')
        self.assertEqual(requests[0]['reason'], 'unknown')
        self.assertEqual(requests[0]['at'], '')
        self.assertEqual(len(calls), 1)
        self.assertEqual(summary[0]['requests'], '1')

    def test_summary_nearest_rank_and_no_model_call(self):
        counts, requests, _, summary = self.run_export([
            logged(),
            logged(requestId='b' * 32, outcome='busy', reason='queue_full',
                   calls=[], totalMs=100, firstTextMs=None, firstVerifiedMs=None),
        ])
        self.assertEqual(counts, (2, 0, 0))
        self.assertEqual(requests[1]['costCny'], '0')
        self.assertEqual(summary[0]['totalMsP50'], '100')
        self.assertEqual(summary[0]['totalMsP95'], '900')
        self.assertEqual(summary[0]['firstTextMsP50'], '140')
        self.assertEqual(summary[0]['busy'], '1')


if __name__ == '__main__':
    unittest.main()
