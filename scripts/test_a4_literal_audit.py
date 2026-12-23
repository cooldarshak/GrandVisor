import re
import unittest

from a4_literal_audit import PATTERNS, ROOT, scope


class LiteralAuditTest(unittest.TestCase):
    def test_event_id_variants_and_scope(self):
        for value in ('1000010464L', '1_000_010_453', '1000010453'):
            self.assertRegex(value, PATTERNS['eventIdentity'])
        self.assertEqual('test', scope('app/src/test/java/PlanA401Test.kt'))
        self.assertEqual('runtime-tree', scope('app/src/main/java/PlanA401.kt'))

    def test_benchmark_cannot_pin_a_specific_replay(self):
        base = ROOT / 'app/src/main/java/app/grandvisor'
        for file in ('PlanA401.kt', 'PlanRProductionBenchmark.kt'):
            for number, line in enumerate((base / file).read_text().splitlines(), 1):
                code = line.partition('//')[0]
                if re.search(r'\b(?:content(?:Id)?|replay)\b', code, re.I):
                    self.assertNotRegex(code, PATTERNS['eventIdentity'], f'{file}:{number}')
        self.assertNotIn('recordedPositions', (base / 'PlanA401.kt').read_text())
