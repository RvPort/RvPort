"""摘要及嵌套计时的反例。"""
import unittest

from tests.performance.analyzer_compare import CHECKS, STEPS, verify


class ComparisonTests(unittest.TestCase):
    def test_reference_and_failures(self):
        ref = {key: (2, key) for key in CHECKS}
        rows = [dict(part="index", seconds=0.5)]
        rows += [dict(part=k, seconds=1) for k in STEPS]
        rows += [dict(event="end", stage="analyzer", elapsedSeconds=8, peakKiB=10)]
        rows += [dict(check=k, count=2, digest=k) for k in CHECKS]
        elapsed, steps = verify(rows, ref, 0)
        self.assertEqual((elapsed, sum(steps.values())), (8, 8))
        for sample, code in [(rows, 2), (rows[2:], 0), (rows + rows, 0),
                             (rows + rows[-1:], 0), (rows[:-1], 0),
                             (rows[:-1] + [dict(rows[-1], digest="changed")], 0),
                             ([dict(r, peakKiB=0) for r in rows], 0)]:
            with self.assertRaises(ValueError):
                verify(sample, ref, code)
