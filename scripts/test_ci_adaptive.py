import unittest
import ci_adaptive as c
import rust_feed_benchmark as b
class AdaptiveTests(unittest.TestCase):
    def summary(self,tier="quick"):
        rows=[]
        for job in b.matrix(tier)["include"]:
            for case in b.cases(job):
                name=case["variant"]
                active="ACTIVE_REFERENCE" if name in ("native","off","compose") else "ACTIVE_COMBINATION"
                if name=="hybrid_gles_native":active="PARTIAL_OR_UNSUPPORTED"
                fixture="other" if name=="hybrid_gles_compose" else "x"
                fps,ram,cpu=(12,130,45) if name=="hybrid_compose_native" else (10,150,50)
                if name in ("hybrid_gles_native","hybrid_gles_compose"):fps,ram,cpu=99,10,1
                rows.append(dict(job=job,case=case,status="PASS",activation=active,fixtureSha256=fixture,metrics=dict(submitted_1x_per_s=fps,submitted_15x_per_s=fps,peak_pss_mib=ram,cpu_core_pct=cpu)))
        return dict(source="sha",research_tier=tier,errors=[],counts={"PASS":len(rows)},planned_cases=len(rows),bundle="bundle",apks={"debug":"debug"},results=rows)
    def test_only_active_matched_candidates_and_full_duration(self):
        result=c.select(self.summary(),"sha")
        self.assertEqual(36,len(result["decisions"]))
        self.assertEqual(36,len(result["jobs"]))
        job=next(j for j in result["jobs"] if j["scope"]=="BOTH")
        self.assertEqual("hybrid_compose_native",job["selected_variant"])
        trials=b.cases(job)
        self.assertEqual(12,len(trials))
        self.assertTrue(all(b.phase_ms(job,t)==30000 for t in trials))
        self.assertEqual(["native","hybrid_compose_native"],[t["variant"] for t in trials[:2]])
        self.assertEqual(["hybrid_compose_native","native"],[t["variant"] for t in trials[2:4]])
    def test_partial_screen_not_eligible(self):
        d=self.summary();d["counts"]["PASS"]-=1
        with self.assertRaisesRegex(ValueError,"incomplete screen"):c.select(d,"sha")
        d=self.summary();d["results"].pop()
        with self.assertRaisesRegex(ValueError,"missing summary inventory"):c.select(d,"sha")
    def test_focused_inventory_and_production_only_fallback(self):
        data=self.summary("focused")
        selected=c.select(data,"sha")
        self.assertEqual(12,len(selected["decisions"]))
        repeat=[j for j in selected["jobs"] if j["kind"]=="repeat"]
        self.assertGreaterEqual(len(repeat),12)
        self.assertLessEqual(len(repeat),36)
        self.assertTrue(all(len(b.cases(j))==12 for j in repeat))
        self.assertTrue(all(j["control_variant"]=="compose" for j in selected["jobs"]))
        self.assertTrue(all(b.cases(j)[0]["variant"]=="compose" for j in repeat))
        for r in data["results"]:
            if r["case"]["variant"] not in ("compose","off"):
                r["activation"]="PARTIAL_OR_UNSUPPORTED"
        selected=c.select(data,"sha")
        self.assertEqual(12,len(selected["jobs"]))
        self.assertTrue(all(j["selected_variant"] is None for j in selected["jobs"]))
        rows=[dict(job=j,case=t,status="PASS") for j in selected["jobs"] for t in b.cases(j)]
        report=dict(source="sha",research_tier="adaptive",errors=[],counts={"PASS":len(rows)},planned_cases=len(rows),bundle="bundle",apks={"debug":"debug"},results=rows,repeat_statistics=[])
        sustained=c.select_endurance(report,selected,"sha")
        self.assertEqual(10,len(sustained["jobs"]))
        self.assertTrue(all(len(b.cases(j))==1 for j in sustained["jobs"]))
        self.assertTrue(all(b.phase_ms(j,t)==300000 for j in sustained["jobs"] for t in b.cases(j)))
        native=next(r for r in data["results"] if r["case"]["variant"]=="compose" and r["job"]["fps"]==50 and r["job"]["feeds"]==4 and r["job"]["scope"]=="BOTH" and r["job"]["kind"]=="screen" and not r["job"].get("focused_extra"))
        native["activation"]="PARTIAL_OR_UNSUPPORTED"
        with self.assertRaisesRegex(ValueError,"No active compose control"):
            c.select(data,"sha")

    def test_separate_memory_and_smoothness_contenders_and_matched_controls(self):
        data=self.summary("focused")
        group=[r for r in data["results"] if r["job"]["profile_id"]=="tv31-lowram" and r["job"]["fps"]==50 and r["job"]["feeds"]==8 and r["job"]["scope"]=="BOTH" and r["job"]["kind"]=="screen"]
        for r in group:
            name=r["case"]["variant"]
            if name=="atlas":
                r["metrics"].update(peak_pss_mib=80,submitted_1x_per_s=8,submitted_15x_per_s=8)
            elif name=="gles":
                r["metrics"].update(peak_pss_mib=160,submitted_1x_per_s=18,submitted_15x_per_s=18)
            elif name=="compose_edge":
                r["metrics"].update(peak_pss_mib=1)
            elif name=="engine_edge":
                r["metrics"].update(peak_pss_mib=1,submitted_1x_per_s=1000,submitted_15x_per_s=1000)
            elif name=="hybrid_gles_compose":
                r["metrics"].update(peak_pss_mib=1,submitted_1x_per_s=1000,submitted_15x_per_s=1000)
        decision=next(d for d in c.select(data,"sha")["decisions"] if d["group"]==("tv31-lowram",50,8,"BOTH"))
        self.assertEqual({"atlas","gles"},{r["variant"] for r in decision["candidates"]})
        self.assertNotIn("engine_edge",{r["variant"] for r in decision["matched"]})
        self.assertIn("hybrid_gles_compose",{r["variant"] for r in decision["unmatched"]})
        picked=c.select(data,"sha")
        rows=[dict(job=j,case=t,status="PASS",activation="ACTIVE_REFERENCE",fixtureSha256="x") for j in picked["jobs"] for t in b.cases(j)]
        matching=[j for j in picked["jobs"] if j["kind"]=="repeat" and j["profile_id"]=="tv31-lowram" and j["fps"]==50 and j["feeds"]==8 and j["scope"]=="BOTH"]
        stats=[dict(group=[j["profile_id"],j["quality"],j["fps"],j["feeds"],j["scope"],"repeat"],shard=j["id"],variant=j["selected_variant"],blocks=6,complete_six_blocks=True) for j in matching]
        report=dict(source="sha",research_tier="adaptive",errors=[],counts={"PASS":len(rows)},planned_cases=len(rows),bundle="bundle",apks={"debug":"debug"},results=rows,repeat_statistics=stats)
        endurance=c.select_endurance(report,picked,"sha")
        qualified=[j for j in endurance["jobs"] if j["profile_id"]=="tv31-lowram" and j["fps"]==50 and j["scope"]=="BOTH"]
        self.assertEqual({"atlas","gles"},{j["selected_variant"] for j in qualified})
        self.assertEqual(2,len({j["id"] for j in qualified}))
        self.assertTrue(all(len(b.cases(j))==2 for j in qualified))
        target=next(r for r in rows if r["job"]["id"]==stats[0]["shard"] and r["case"]["variant"]==stats[0]["variant"])
        target["activation"]="PARTIAL_OR_UNSUPPORTED"
        with self.assertRaisesRegex(ValueError,"repeat aggregate disagrees"):
            c.select_endurance(report,picked,"sha")
        target["activation"]="ACTIVE_COMBINATION"
        stats[0]["shard"]="wrong"
        with self.assertRaisesRegex(ValueError,"wrong repeat qualification identity"):
            c.select_endurance(report,picked,"sha")

    def test_consolidated_evidence_requires_complete_source_matched_reports(self):
        screen=self.summary("focused")
        plan=c.select(screen,"sha")
        def make_report(selection):
            rows=[]
            for j in selection["jobs"]:
                for t in b.cases(j):
                    reference=t["variant"]==j.get("control_variant") or t["variant"]=="off"
                    m=dict(submitted_1x_per_s=10 if reference else 12,submitted_15x_per_s=10 if reference else 12,
                           peak_pss_mib=150 if reference else 135,cpu_core_pct=50,
                           flowMaxGapNs1x=100 if reference else 80,flowMaxGapNs15x=100 if reference else 80,
                           sampled_pss_growth_mib=0,retired_pss_delta_mib=0,bufferingMs=0,droppedEvents=0,gcMs=0)
                    rows.append(dict(job=j,case=t,status="PASS",activation="ACTIVE_REFERENCE",fixtureSha256="x",metrics=m))
            stats=[dict(group=[j["profile_id"],j["quality"],j["fps"],j["feeds"],j["scope"],"repeat"],
                        shard=j["id"],variant=j["selected_variant"],blocks=6,complete_six_blocks=True)
                   for j in selection["jobs"] if j["kind"]=="repeat" and j.get("selected_variant")]
            return dict(source="sha",research_tier="adaptive",errors=[],counts={"PASS":len(rows)},planned_cases=len(rows),
                        bundle="bundle",apks={"debug":"debug"},results=rows,repeat_statistics=stats)
        repeat=make_report(plan)
        soak_plan=c.select_endurance(repeat,plan,"sha")
        soak=make_report(soak_plan)
        result=c.decision_evidence(screen,repeat,plan,soak,soak_plan,"sha")
        self.assertTrue(c.verify_decision(result,soak,"sha"))
        damaged=dict(result,coverage=result["coverage"][:-1])
        with self.assertRaisesRegex(ValueError,"renderer coverage incomplete"):
            c.verify_decision(damaged,soak,"sha")
        self.assertEqual(88,len(result["coverage"]))
        self.assertEqual("PHYSICAL_ACCEPTANCE_REQUIRED",result["status"])
        self.assertEqual(562,result["cases"]["screen"])
        self.assertTrue(any(r["cross_workload"] for r in result["candidates"]))
        self.assertTrue(any(r["qualification"]=="ELIGIBLE_FOR_PHYSICAL_COMPARISON_NOT_PROMOTED" for r in result["candidates"]))
        self.assertTrue(any("MATCHED_ENDURANCE_NOT_EXECUTED_FOR_THIS_WORKLOAD" in r["issues"] for r in result["candidates"]))
        matched=[r for r in result["candidates"] if r["workload"][3]==8 and r["endurance"]]
        self.assertTrue(matched)
        self.assertTrue(all("MATCHED_ENDURANCE_NOT_EXECUTED_FOR_THIS_WORKLOAD" not in r["issues"] for r in matched))
        soak["bundle"]="wrong"
        with self.assertRaisesRegex(ValueError,"decision APK identity mismatch"):
            c.decision_evidence(screen,repeat,plan,soak,soak_plan,"sha")

    def test_actual_flow_metric_names_and_missing_speed(self):
        baseline=dict(metrics=dict(submitted_1x_per_s=10,submitted_15x_per_s=10,peak_pss_mib=100,cpu_core_pct=50,flowMaxGapNs1x=100,flowMaxGapNs15x=200))
        candidate=dict(job={"id":"case"},case={"variant":"engine"},metrics=dict(baseline["metrics"],flowMaxGapNs1x=50,flowMaxGapNs15x=300))
        self.assertEqual(1.5,c.relative(candidate,baseline)["max_gap_ratio"])
        del candidate["metrics"]["flowMaxGapNs15x"]
        self.assertIsNone(c.relative(candidate,baseline)["max_gap_ratio"])

    def test_wrong_source_rejected(self):
        with self.assertRaisesRegex(ValueError,"source"):c.select(self.summary(),"different")
    def test_endurance_requires_six_active_pairs(self):
        selected=c.select(self.summary(),"sha")
        rows=[dict(job=j,case=case,status="PASS") for j in selected["jobs"] for case in b.cases(j)]
        j=next(j for j in selected["jobs"] if j["feeds"]==8 and j["scope"]=="BOTH")
        group=[j["profile_id"],j["quality"],j["fps"],j["feeds"],j["scope"],"repeat"]
        report=dict(source="sha",research_tier="adaptive",errors=[],counts={"PASS":len(rows)},planned_cases=len(rows),bundle="bundle",apks={"debug":"debug"},results=rows,repeat_statistics=[dict(group=group,variant=j["selected_variant"],blocks=6,complete_six_blocks=True)])
        final=c.select_endurance(report,selected,"sha")
        self.assertEqual(16,len(final["jobs"]))
        self.assertEqual(17,sum(len(b.cases(j)) for j in final["jobs"]))
        self.assertTrue(all(b.phase_ms(j,case)==300000 for j in final["jobs"] for case in b.cases(j)))
