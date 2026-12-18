import unittest
from pathlib import Path
import plan_j_inherited_audit as audit
import plan_i_requirements as prior
class InheritedAuditTest(unittest.TestCase):
    def test_all_28_paths_and_hashes(self):
        rows=audit.audit(Path(__file__).resolve().parents[1])["requirements"]
        self.assertEqual(set(rows),set(prior.REQUIREMENTS))
        self.assertEqual(len(rows),28)
        for row in rows.values():
            self.assertTrue(row["sources"] and row["tests"])
            self.assertEqual(row["acceptance"],"NOT_ESTABLISHED")
            self.assertTrue(all(len(x)==64 for x in [*row["sources"].values(),*row["tests"].values()]))
        self.assertTrue(any("PlanJ" in p for p in rows["R4-06"]["sources"]))
