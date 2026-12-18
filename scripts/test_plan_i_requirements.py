import unittest
import plan_i
import plan_i_requirements as req
class RequirementTests(unittest.TestCase):
    def test_all_28_real_source_and_test_paths(self):
        rows=req.ledger([])
        self.assertEqual(set(plan_i.REQUIREMENTS),set(rows))
        self.assertEqual(28,len(rows))
        self.assertEqual(28,len({x["remaining"] for x in rows.values()}))
        self.assertTrue(all(x["sources"] and x["tests"] and x["acceptance"]=="NOT_ESTABLISHED" for x in rows.values()))
    def test_benchmark_evidence_does_not_pass_functional_requirement(self):
        import plan_i_campaign as c
        import rust_feed_benchmark as r
        job=next(j for j in c.inventory() if j["kind"]=="screen" and any(r.ALL_VARIANTS[x["variant"]].get("atlas") for x in r.cases(j)))
        case=next(x for x in r.cases(job) if r.ALL_VARIANTS[x["variant"]].get("atlas"))
        rows=req.ledger([dict(job=job,case=case,status="PASS",activation="ACTIVE_COMBINATION",observation_key="a")])
        self.assertEqual(["a"],rows["HUD-01"]["active_observations"])
        self.assertEqual("NOT_ESTABLISHED",rows["HUD-01"]["acceptance"])
        self.assertEqual("NO_ACTIVE_RESEARCH_EVIDENCE",rows["B972-09"]["benchmark_status"])
