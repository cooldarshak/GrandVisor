import unittest
import collections
from pathlib import Path
import plan_i_tranche as t
import plan_i_campaign as c
import plan_i_evidence as e
import rust_feed_benchmark as r

class TrancheTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.jobs=c.inventory();cls.units=t.units(cls.jobs)
    def test_full_inventory_and_budget(self):
        p=t.make_schedule(self.jobs)
        self.assertEqual(7794,sum(x["cases"] for x in p["counts"].values()))
        self.assertEqual(7552,sum(x["observations"] for x in p["counts"].values()))
        self.assertEqual(112260,sum(x["measurement_seconds"] for x in p["counts"].values()))
        self.assertLessEqual(p["assumptions"]["estimated_critical_seconds"],3600)
        self.assertEqual(len(self.units),len(p["selected"])+len(p["outstanding"]))
        workers=[w for m in p["matrices"].values() for w in m["include"]]
        self.assertLessEqual(len(workers),t.MAX_WORKERS)
        for u in self.units:
            n=sum(set(u["jobs"])<=set(w["jobs"]) for w in workers)
            self.assertEqual(int(u["key"] in p["selected"]),n)
        self.assertFalse(p["complete_evidence"])
    def test_resumable_exclusion_is_exact_and_atomic(self):
        first=t.make_schedule(self.jobs)
        reused={k:{"proof":"fixture"} for k in first["selected"]}
        p=t.make_schedule(self.jobs,reused)
        self.assertFalse(set(p["selected"])&set(reused))
        self.assertEqual(set(reused),set(p["reused"]))
        self.assertEqual(7794,sum(x["cases"] for x in p["counts"].values()))
        with self.assertRaises(ValueError):t.make_schedule(self.jobs,{"fake":{}})
    def test_complete_unit_matches_across_worker_names(self):
        u=next(u for u in self.units if "session" not in u)
        lookup={j["id"]:j for j in self.jobs};old=lookup[u["jobs"][0]]
        j=dict(old,id="different-worker-group")
        old_unit=t.units([j])[0]
        self.assertEqual(u["key"],old_unit["key"])
        self.assertEqual([(u,old_unit)],t.matching_units([u],[old_unit]))
    def test_pilot_not_falsely_counted_as_full_larger_groups(self):
        pilot=t.units(c.inventory("campaign-pilot"))
        matches=t.matching_units(self.units,pilot)
        self.assertLess(len(matches),len(pilot))
        for a,b in matches:self.assertEqual(a["key"],b["key"])
        self.assertFalse(any("session" in a for a,b in matches))
    def test_bad_budget_rejected_and_oversize_explicit(self):
        with self.assertRaises(ValueError):t.make_schedule(self.jobs,budget=3601)
        p=t.make_schedule(self.jobs,max_workers=1,budget=300,reserve=200)
        self.assertFalse(p["selected"])
        self.assertTrue(p["outstanding"])
    def test_workflow_bounded_mode_and_report(self):
        wf=(Path(__file__).resolve().parents[1]/".github/workflows/android-debug-apk.yml").read_text()
        self.assertIn("campaign-tranche",wf)
        self.assertIn("scripts/plan_i_tranche.py prepare",wf)
        self.assertIn("scripts/plan_i_tranche.py report",wf)
        self.assertIn("plan-i-prior-raw",wf)

    def test_first_tranche_covers_both_guests_and_all_stages(self):
        jobs=c.extended_inventory();p=t.make_schedule(jobs)
        workers=[w for m in p["matrices"].values() for w in m["include"]]
        self.assertEqual(set(c.STAGES),{w["stage"] for w in workers})
        self.assertEqual(set(r.PROOF_PROFILES),{w["profile_id"] for w in workers})
        lookup={j["id"]:j for j in jobs}
        for profile in r.PROOF_PROFILES:
            self.assertTrue(any(lookup[j]["quality"]=="mixed" for w in workers if w["profile_id"]==profile for j in w["jobs"]))
    def test_negative_admission_does_not_override_measured_success(self):
        import plan_i_continuous as cont
        jobs=[j for j in c.extended_inventory() if j["quality"]=="mixed"]
        j=jobs[0];case=r.cases(j)[0]
        row=dict(job=j,case=case,status=cont.CAPABILITY_STATUS,measurement_protocol="SOURCE_ADMISSION_ONLY",capability={"state":"DECODER_CAPABILITY_REJECTED"},observation_key="original")
        self.assertEqual(row,t.admission_rows([row])[t.source_admission_key(j)])
        with self.assertRaises(ValueError):t.admission_rows([row,dict(row,status="PASS")])
        d=t.source_disposition(row,j,case)
        self.assertEqual("original",d["observation_key"])
        self.assertEqual(cont.CAPABILITY_STATUS,d["status"])

    def test_partial_worker_preserves_only_atomic_complete_units(self):
        lookup={j["id"]:j for j in self.jobs}
        u=next(u for u in self.units if "session" in u and len(u["jobs"])>1)
        rows=[dict(job=lookup[j],case=case,status="PASS") for j in u["jobs"] for case in r.cases(lookup[j])]
        self.assertEqual(rows,t.complete_unit_rows(u,rows,lookup))
        self.assertFalse(t.complete_unit_rows(u,rows[:-1],lookup))
        self.assertFalse(t.complete_unit_rows(u,rows+[rows[0]],lookup))
        self.assertFalse(t.complete_unit_rows(u,[dict(rows[0],status="FAIL")]+rows[1:],lookup))

    def test_prior_harness_identity_explicit_and_never_relabelled(self):
        import plan_i_reuse as reuse
        current=dict(source="a"*40,bundle="b"*64,apks={"debug":"c"*64})
        self.assertEqual(current,t.prior_measurement_identity({},**current))
        old=dict(run=reuse.PRE_RAW_GATE_RUN,source=reuse.PRE_RAW_GATE_TOOLING,
            measurement_identity=reuse.PRE_RAW_GATE_MEASURED,
            measurement_qualification=reuse.PRE_RAW_GATE_QUALIFICATION)
        self.assertEqual(reuse.PRE_RAW_GATE_MEASURED,t.prior_measurement_identity(old,**current))
        with self.assertRaises(ValueError):t.prior_measurement_identity(dict(old,run=123),**current)
        with self.assertRaises(ValueError):t.prior_measurement_identity(dict(old,measurement_identity=current),**current)

    def test_prior_failed_units_prioritized_without_repeating_accepted(self):
        jobs=c.extended_inventory();units=t.units(jobs)
        lookup={j["id"]:j for j in jobs}
        u=next(u for u in units if u["stage"]=="priority_tv" and "session" in u)
        verified={x["key"]:{"proof":"test"} for x in units if x["key"]!=u["key"] and x["stage"]=="priority_tv"}
        p=t.make_schedule(jobs,verified,repair=[u["key"]])
        self.assertIn(u["key"],p["selected"])
        self.assertFalse(set(p["selected"])&set(verified))

    def test_second_prior_harness_epoch_keeps_exact_original_hashes(self):
        import plan_i_reuse as reuse
        e=reuse.PRIOR_HARNESS_EPOCHS[reuse.POST_RAW_GATE_RUN]
        old=dict(run=reuse.POST_RAW_GATE_RUN,source=e["tooling"],measurement_identity=e["identity"],
            measurement_qualification=e["qualification"])
        current=dict(source="a"*40,bundle="b"*64,apks={"debug":"c"*64})
        self.assertEqual(e["identity"],t.prior_measurement_identity(old,**current))
        with self.assertRaises(ValueError):t.prior_measurement_identity(dict(old,measurement_qualification="fake"),**current)
