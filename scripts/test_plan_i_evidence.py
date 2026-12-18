import unittest
import plan_i_campaign as c
import plan_i_evidence as e
import rust_feed_benchmark as r
import plan_i_continuous as continuous

class EvidenceTests(unittest.TestCase):
    def setUp(self):
        self.job=next(j for j in c.inventory() if j["kind"]=="repeat")
        self.cases=r.cases(self.job)
    def rows(self):
        rows=[]
        for case in self.cases:
            a=case["variant"]==self.job["selected_variant"]
            rows.append(dict(job=self.job,case=case,status="PASS",activation="ACTIVE_REFERENCE",
                fixtureSha256="a"*64,route="PASSTHROUGH",hardwareProof="NOT_TESTED_SOFTWARE_GUEST",
                publication_qualification="LIVE_1X_ONLY",metrics=dict(displayHz="60",
                    submitted_1x_per_s=20 if a else 25,peak_pss_mib=110 if a else 100,
                    flowMaxGapNs1x=120 if a else 100,sampled_pss_growth_mib=12 if a else 0,
                    retired_pss_delta_mib=0,bufferingMs=0,cpu_core_pct=30)))
        return rows
    def test_numeric_regression_all_six_blocks(self):
        p=e.matched(self.job,self.rows())
        self.assertEqual(12,p["qualified"])
        self.assertAlmostEqual(-.2,p["metrics"]["submitted_1x_per_s"]["median"])
        self.assertEqual(6,p["metrics"]["peak_pss_mib"]["unfavorable"])
        self.assertIn("SUBMITTED_1X_PER_S_REGRESSION",p["issues"])
        self.assertIn("PEAK_PSS_MIB_REGRESSION",p["issues"])
        self.assertIn("FLOWMAXGAPNS1X_REGRESSION",p["issues"])
        self.assertIn("SAMPLED_PSS_GROWTH_MIB_REGRESSION",p["issues"])
        self.assertEqual([self.job["selected_variant"],self.job["control_variant"]],p["pairs"][1]["order"])
    def test_missing_inactive_and_mismatched_are_not_qualified(self):
        rows=self.rows()
        rows[0]["activation"]="PARTIAL_OR_UNSUPPORTED"
        rows[2]["fixtureSha256"]="b"*64
        rows[4]["metrics"]["displayHz"]="120"
        p=e.matched(self.job,rows)
        self.assertEqual(6,p["qualified"])
        self.assertIn("INCOMPLETE_ACTIVE_MATCHED_EVIDENCE",p["issues"])
        self.assertIn("UNMATCHED_MEASUREMENT_CONDITIONS",p["issues"])
        self.assertIn("PEAK_PSS_MIB_UNAVAILABLE",p["issues"])
    def test_duplicate_block_and_buffered_publication(self):
        rows=self.rows()
        rows.append(rows[0])
        for row in rows:row["publication_qualification"]=r.BUFFERED_1X
        p=e.matched(self.job,rows)
        self.assertEqual(10,p["qualified"])
        self.assertIn("BUFFERED_1X_NOT_LIVE_STITCHING",p["issues"])
    def test_canonical_keys_ignore_names_not_protocol_or_conditions(self):
        j=self.job
        self.assertEqual(e.group_key(j),e.group_key(dict(j,id="repacked",pilot=True)))
        self.assertNotEqual(e.group_key(j),e.group_key(dict(j,protocol=None)))
        self.assertNotEqual(e.group_key(j),e.group_key(dict(j,ram="2048M")))
        self.assertNotEqual(e.group_key(j),e.group_key(dict(j,fps=25 if j["fps"]==50 else 50)))
    def test_unavailable_and_zero_denominator(self):
        self.assertIsNone(e.metric_delta({"x":"UNAVAILABLE"},{"x":1},"x","relative"))
        self.assertIsNone(e.metric_delta({"x":2},{"x":0},"x","relative"))
        self.assertIsNone(e.metric_delta({"x":float("nan")},{"x":1},"x","absolute"))
        self.assertEqual(2,e.metric_delta({"x":2},{"x":0},"x","absolute"))
    def test_shared_observation_key_not_logical_group_count(self):
        row=self.rows()[0]
        row["observation_id"]="continuous-1:0"
        a=e.observed_key(row,"s",{},"b",[],{"log":"d"},{"run":1})
        b=e.observed_key(dict(row,case={"id":"another"}),"s",{},"b",[],{"log":"d"},{"run":1})
        self.assertEqual(a,b)
        self.assertNotEqual(a,e.observed_key(row,"s",{},"b",[],{"log":"e"},{"run":1}))
    def test_proxies_never_physical(self):
        m=e.hud_metrics(dict(hud_trace={"stages":[dict(owner="map",phase="1x",qualification="DRAW_OR_SUBMIT_PROXY_NOT_SCANOUT",
            summary=dict(elapsedNs=1000000000,count=60,freshMedia=25,changed=100))]}))
        self.assertEqual(60,m["stages"][0]["draw_or_submit_per_s"])
        self.assertEqual("UNAVAILABLE",m["actual_visible_fps"])

    def test_cross_epoch_matched_pairs_not_pooled(self):
        rows=self.rows()
        for i,row in enumerate(rows):row["measurement_identity"]={"source":"old" if i<6 else "new"}
        result=e.matched(self.job,rows)
        self.assertEqual(0,result["qualified"])
        self.assertIn("DISTINCT_APK_IDENTITIES_NO_CROSS_EPOCH_POOLING",result["issues"])
        for row in rows:row["measurement_identity"]={"source":"old"}
        self.assertEqual(12,e.matched(self.job,rows)["qualified"])
