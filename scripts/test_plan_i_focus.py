import unittest
import plan_i_focus as f
import plan_i_tranche as t
import rust_feed_benchmark as r
import plan_i_campaign as c

# Pinned coverage from the verified immutable 1027 report; no test can
# silently reduce this inventory or call diagnostic-only paths promoted.
BOTH=['atlas', 'atlas_instanced', 'compose', 'engine', 'engine_adpf', 'engine_damage', 'engine_damage_adpf', 'engine_raw_combined', 'engine_raw_combined_adpf', 'engine_raw_combined_damage', 'engine_raw_combined_damage_adpf', 'engine_raw_combined_swappy', 'engine_raw_combined_swappy_adpf', 'engine_raw_full', 'engine_raw_full_adpf', 'engine_raw_full_damage', 'engine_raw_full_damage_adpf', 'engine_raw_full_swappy', 'engine_raw_full_swappy_adpf', 'engine_raw_markers', 'engine_raw_markers_adpf', 'engine_raw_markers_damage', 'engine_raw_markers_damage_adpf', 'engine_raw_markers_swappy', 'engine_raw_markers_swappy_adpf', 'engine_swappy', 'engine_swappy_adpf', 'gles', 'hwui_combined', 'hwui_independent', 'hybrid_compose_gles', 'hybrid_compose_native', 'hybrid_gles_compose', 'hybrid_gles_native', 'hybrid_native_compose', 'hybrid_native_gles', 'native']
COVERED=sorted([p,s,v] for p in r.PROOF_PROFILES for s,vs in
    (("BOTH",BOTH),("MAP",["atlas","compose","engine","native"]),("TOWER",["compose","engine","native"]),("OFF",["off"])) for v in vs)

class FocusTests(unittest.TestCase):
    def test_exact_workload_and_all_missing_configurations(self):
        jobs=f.inventory(COVERED)
        keys={(j["profile_id"],j["scope"],case["variant"]) for j in jobs for case in r.cases(j)}
        self.assertEqual(358,len(f.all_keys()))
        self.assertEqual(268,len(f.all_keys()-set(map(tuple,COVERED))))
        self.assertEqual(268,len(keys-set(map(tuple,COVERED))))
        self.assertEqual(324,sum(len(r.cases(j)) for j in jobs))
        for j in jobs:
            self.assertEqual((4,"sd576",50,"screen",r.FOCUS_PROTOCOL,4),(j["feeds"],j["quality"],j["fps"],j["kind"],j["protocol"],j["trace_schema"]))
            self.assertEqual(("1x",),tuple(r.speeds(j)))
            self.assertTrue(all(r.phase_ms(j,case)==120000 for case in r.cases(j)))
        self.assertEqual(set(r.PROOF_PROFILES),{j["profile_id"] for j in jobs})
        with self.assertRaises(ValueError):f.inventory(COVERED[:-1])

    def test_balanced_single_session_per_parallel_worker(self):
        jobs=f.inventory(COVERED);plan=f.schedule(jobs);units=t.units(jobs)
        workers=[w for m in plan["matrices"].values() for w in m["include"]]
        self.assertEqual(30,len(workers))
        self.assertEqual(30,len(units))
        self.assertEqual(302,plan["counts"]["SELECTED_FRESH"]["observations"])
        self.assertEqual([],plan["outstanding"])
        for u in units:
            self.assertEqual(1,sum(set(u["jobs"])<=set(w["jobs"]) for w in workers))
            self.assertLessEqual(len(u["session"]["windows"]),11)
        self.assertEqual(1970,plan["assumptions"]["estimated_critical_seconds"])

    def test_focused_selection_read_and_tamper_rejection(self):
        jobs=f.inventory(COVERED);p=dict(schema=6,mode=t.MODE,focus=f.FOCUS,covered=COVERED,
            source="a"*40,bundle="b"*64,apks={},jobs=jobs,variants=r.ALL_VARIANTS,
            duration_protocol=r.FOCUS_PROTOCOL,continuous_sessions=[u["session"] for u in t.units(jobs)],
            planned_cases=324,schedule=f.schedule(jobs))
        self.assertIs(p,t.verify_selection(p,p["source"],p["bundle"],p["apks"]))
        with self.assertRaises(ValueError):t.verify_selection(dict(p,jobs=jobs[:-1]),p["source"],p["bundle"],p["apks"])
        with self.assertRaises(ValueError):t.verify_selection(dict(p,planned_cases=323),p["source"],p["bundle"],p["apks"])

    def test_old_evidence_is_not_promoted_or_counted_as_fresh(self):
        baseline=dict(results=[],historical_evidence=dict(rows=[],pilot=dict(rows=[]),decision={}),matched_qualification=[])
        d=f.analyse(baseline,[],COVERED)
        self.assertEqual(268,len(d["outstanding"]))
        self.assertEqual(0,d["new_configurations"])
        self.assertEqual("ENGINEERING_SHORTLIST_NOT_PHYSICAL_ACCEPTANCE",d["qualification"])
