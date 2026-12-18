import unittest
import plan_i_history as h
import plan_i
import plan_i_campaign as c
import rust_feed_benchmark as r
from pathlib import Path
import tempfile
class HistoricalTests(unittest.TestCase):
    def test_historical_rows_remain_distinct(self):
        j=plan_i.make_job("tv31-lowram","sd576",25,1,"OFF","screen","off",control_variant="off",plan_i_variants=["off"])
        row=dict(job=j,case=r.cases(j)[0],status="PASS",activation="ACTIVE_REFERENCE",metrics={"submitted_1x_per_s":25})
        d=h.historical_row(row,{"run":h.STAGE_RUN,"artifact":{"id":99}})
        self.assertEqual(plan_i.SOURCE,d["source"])
        self.assertEqual("HISTORICAL_DUAL_RATE",d["measurement_protocol"])
        self.assertEqual("NOT_ESTABLISHED",d["physical"])
        self.assertEqual(25,d["metrics"]["submitted_1x_per_s"])
    def test_missing_shard_cannot_pass(self):
        j=plan_i.make_job("tv31-lowram","sd576",25,1,"OFF","screen","off",control_variant="off",plan_i_variants=["off"])
        with tempfile.TemporaryDirectory() as temp:
            with self.assertRaises(OSError):h.validate_stage_group(Path(temp),j)
    def test_extended_inventory_preserves_original_and_adds_exact_inputs(self):
        base=c.inventory()
        extended=c.extended_inventory()
        self.assertEqual(base,[{k:v for k,v in j.items() if k!="trace_schema"} for j in extended[:len(base)]])
        self.assertEqual(12298,sum(len(r.cases(j)) for j in extended))
        self.assertEqual(11578,sum(len(r.cases(j)) for j in extended if "feature_contrast" not in j))
        for profile in r.PROOF_PROFILES:
            self.assertEqual({25,50},{j["fps"] for j in extended if j["profile_id"]==profile and j["quality"]=="hud_only" and j["scope"]=="OFF"})
            for q,f in (("hd704",25),("fhd1088",25),("mixed",25),("mixed",50)):
                self.assertEqual(set(r.ALL_VARIANTS),{case["variant"] for j in extended if j["profile_id"]==profile and j["quality"]==q and j["fps"]==f for case in r.cases(j)})
