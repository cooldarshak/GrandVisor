import unittest
from plan_j_auto_summary import audit, EXPECTED, TV_PROFILES, STEPS
from pathlib import Path

class AutoSummaryTest(unittest.TestCase):
    def fixture(self):
        base={"runId":"test","sourceSha":"a"*40}
        rows=[dict(base,kind="BEGIN")]
        rows.extend(dict(base,kind="STEP_END",profile=p,step=s,saved=True) for p,s in EXPECTED)
        rows.append(dict(base,kind="END"))
        return dict(base,schema=1,expectedSteps=49,status="COMPLETED",saved=49,records=rows)
    def test_exact_complete_inventory(self):
        self.assertEqual(audit(self.fixture())["saved"],49)
    def test_role_scoped_tv_inventory_matches_canonical_registry_contract(self):
        profiles=list(TV_PROFILES)
        begin={"kind":"BEGIN","deviceRole":"tv","profileRegistryVersion":1,
               "profileInventoryVersion":1,"profiles":",".join(profiles)}
        end={"kind":"END","status":"STOPPED","attempted":0,"saved":0,"reused":0,"failedOrSkipped":0}
        summary={"schema":4,"runId":"tv-run","sourceSha":"a"*40,"status":"STOPPED",
                 "deviceRole":"tv","profileRegistryVersion":1,"profileInventoryVersion":1,
                 "profiles":profiles,"expectedSteps":len(profiles)*len(STEPS),"attempted":0,
                 "saved":0,"reused":0,"failedOrSkipped":0,"records":[
                     dict(begin,runId="tv-run",sourceSha="a"*40),
                     dict(end,runId="tv-run",sourceSha="a"*40)]}
        result=audit(summary)
        self.assertEqual(result["deviceRole"],"tv")
        self.assertEqual(result["profiles"],profiles)
        self.assertEqual(result["expected"],63)
        for bad in (dict(summary,profiles=profiles[:-1]),
                    dict(summary,profiles=profiles+[profiles[0]]),
                    dict(summary,profileRegistryVersion=99),
                    dict(summary,deviceRole="phone")):
            with self.assertRaises(ValueError):audit(bad)
    def test_registry_inventory_matches_kotlin_profile_contract(self):
        root=Path(__file__).resolve().parents[1]
        registry=(root/"app/src/main/java/app/grandvisor/PlanJProfileRegistry.kt").read_text()
        for profile in ("J-MOB-00","J-MOB-01","J-MOB-02","J-MOB-03","J-MOB-04","J-MOB-05","J-MOB-06","J-TV-03","J-TV-05"):
            self.assertIn(f'Entry("{profile}"',registry)
        schedule=(root/"app/src/main/java/app/grandvisor/PlanJAutoSchedule.kt").read_text()
        self.assertIn("distinctBy{it.canonical}",schedule)
        self.assertRegex((root/"app/src/main/java/app/grandvisor/PlanJProfileRegistry.kt").read_text(),r"const val VERSION\s*=\s*1")
    def test_duplicate_and_missing_stages_rejected(self):
        row=self.fixture();row["records"].insert(2,row["records"][1])
        with self.assertRaises(ValueError):audit(row)
        row=self.fixture();row["records"].pop(2)
        with self.assertRaises(ValueError):audit(row)
    def test_partial_is_not_complete(self):
        row=self.fixture();row["records"]=row["records"][:3]+row["records"][-1:]
        row.update(status="STOPPED: User stopped",saved=2)
        self.assertEqual(audit(row)["unrecorded"],47)
    def test_skipped_profile_is_not_saved(self):
        row=self.fixture();base=row["records"][1]
        row["records"][1:8]=[dict(base,kind="PROFILE_SKIPPED",saved=False)]
        row["saved"]=42
        self.assertEqual(audit(row)["failedOrSkipped"],7)
    def test_runtime_uses_production_controls_and_not_concurrent_windows(self):
        root=Path(__file__).resolve().parents[1]/"app/src/main/java/app/grandvisor"
        s=(root/"PlanJAutoBenchmark.kt").read_text()
        self.assertIn("app.seekTo(target)",s)
        self.assertIn("app.settings.applyPlanJSelection(PlanJSelection(profile.id))",s)
        self.assertIn("DiagnosticLogs.planJWindowOutcome!=null&&!DiagnosticLogs.planJWindowBusy",s)
        self.assertIn("ShizukuDiagnostics.lastTraceOutcome?.mode==mode&&!ShizukuDiagnostics.operationActive",s)
        self.assertIn("app.settings.applyPlanJSelection(original)",s)
        self.assertIn("SAVED_NOT_RANKED",s)

    def test_no_preseek_baseline_and_five_minute_capture(self):
        root=Path(__file__).resolve().parents[1]/"app/src/main/java/app/grandvisor"
        s=(root/"PlanJAutoBenchmark.kt").read_text()
        self.assertIn("PlanJAutoSchedule.seekCommitted(before,app.benchmarkSeekDispatch,app.benchmarkSeekPending",s)
        self.assertIn("committedSeek(target)\n            val owner",s)
        self.assertIn("PlanJAutoSchedule.progressed(initial,app.castFramePositionMs,initialFrames,frames(owner))",s)
        self.assertIn('ENDURANCE("Battery / endurance",300)',(root/"PlanJAutoSchedule.kt").read_text())
        self.assertIn("setOf(0,30,120,300,600)",(root/"DiagnosticLogs.kt").read_text())
        self.assertIn("requestPlanJWindow(300)",(root/"Viewer.kt").read_text())
        self.assertIn('"ENERGY":300000',(root.parents[5]/"scripts/plan_j_compare.py").read_text())


class ModernContinuationTest(unittest.TestCase):
    def fixture(self,run="prior",reuse=False):
        base={"runId":run,"sourceSha":"a"*40}
        begin=dict(base,kind="BEGIN",apkSha256="b"*64,deviceFingerprint="device",pid=42,logEpoch=1,layout="layout",environment="environment")
        trace=dict(profile="J-MOB-00",step="NATIVE",durationSeconds=90,actualDurationMs=90100,route="actual",
                   captureId=None,traceFile="native.pftrace",traceSha256="c"*64,traceBytes=100)
        row=dict(base,**trace,kind="STEP_REUSED" if reuse else "STEP_END",uptimeMs=10)
        if reuse:row.update(priorRunId="prior",priorUptimeMs=10,qualification="REUSED_NOT_RANKED")
        else:row.update(saved=True,qualification="SAVED_NOT_RANKED")
        counters=dict(status="STOPPED: User stopped",attempted=0 if reuse else 1,saved=0 if reuse else 1,
                      reused=1 if reuse else 0,failedOrSkipped=0)
        return dict(base,schema=2,expectedSteps=49,**counters,records=[begin,dict(base,kind="PREFLIGHT",passed=True),row,dict(base,kind="END",**counters)])
    def test_reused_is_separate_not_fresh_success(self):
        p=self.fixture();r=self.fixture("next",True)
        self.assertEqual(audit(r)["unverifiedReused"],1)
        report=audit(r,[p])
        self.assertEqual((report["saved"],report["reused"],report["unverifiedReused"]),(0,1,0))
        self.assertTrue(report["stages"][0]["originVerified"])
    def test_reuse_rejects_wrong_identity_or_tampered_stage(self):
        p=self.fixture();r=self.fixture("next",True)
        r["records"][0]["environment"]="changed"
        with self.assertRaises(ValueError):audit(r,[p])
        r=self.fixture("next",True);r["records"][2]["traceSha256"]="d"*64
        with self.assertRaises(ValueError):audit(r,[p])
    def test_saved_requires_duration_trace_metadata_and_preflight(self):
        for field,value in (("actualDurationMs",1000),("traceSha256","bad"),("route","")):
            r=self.fixture();r["records"][2][field]=value
            with self.assertRaises(ValueError):audit(r)
        r=self.fixture();r["records"][1]["passed"]=False
        with self.assertRaises(ValueError):audit(r)
    def test_interrupt_is_an_attempted_failure_not_unrecorded(self):
        r=self.fixture()
        r["records"][2].update(saved=False,qualification="INTERRUPTED_NOT_RANKED")
        for target in (r,r["records"][-1]):target.update(saved=0,failedOrSkipped=1)
        report=audit(r)
        self.assertEqual((report["failedOrSkipped"],report["unrecorded"]),(1,48))



class DurableContinuationTest(ModernContinuationTest):
    def fixture3(self):
        prior=self.fixture()
        run=self.fixture("next",True)
        run["schema"]=3
        old_begin=prior["records"][0]
        current=run["records"][0]
        old_begin["workloadKey"]=current["workloadKey"]="common-renderer-code"
        current.update(sourceSha="e"*40,apkSha256="f"*64,pid=51,logEpoch=2)
        run["sourceSha"]="e"*40
        for record in run["records"]:record["sourceSha"]="e"*40
        original=prior["records"][2]
        original.update(measurementKey="native-v1",startPositionMs=3613000)
        run["records"][2].update(origin=old_begin,originRecord=original,measurementKey="native-v1",startPositionMs=3613000,originLogProofs=[dict(bytes=100,sha256="d"*64)])
        return run
    def test_compatible_updated_apk_and_process(self):
        r=self.fixture3()
        report=audit(r)
        self.assertEqual(report["reused"],1)
        self.assertEqual(report["unverifiedReused"],1)
    def test_changed_workload_or_measurement_rejected(self):
        for change in ("workloadKey","measurementKey"):
            r=self.fixture3()
            r["records"][0 if change=="workloadKey" else 2][change]="changed"
            with self.assertRaises(ValueError):audit(r)
    def test_original_provenance_cannot_be_replaced(self):
        r=self.fixture3()
        r["records"][2]["originRecord"]["sourceSha"]="c"*40
        with self.assertRaises(ValueError):audit(r)


class OneGiBTraceLimitTest(unittest.TestCase):
    def test_each_full_trace_mode_accepts_one_gib_and_rejects_larger(self):
        from plan_j_auto_summary import verify_saved, SECONDS
        for step in ("NATIVE","JAVA","SYSTEM"):
            row=dict(durationSeconds=SECONDS[step],actualDurationMs=SECONDS[step]*1000,
                     route="verified",traceFile="trace.pftrace",traceSha256="a"*64,traceBytes=1024**3)
            verify_saved(row,step)
            row["traceBytes"]+=1
            with self.assertRaises(ValueError):verify_saved(row,step)

class WorkloadRecoveryTest(DurableContinuationTest):
    layout="FEATURED|TRACK|true|1.0|1.0|false|audio=en|captions=false|softwareDrm=false|quality=P1080|map=1127.9194,0.13183594,788.7739,405.65616|tower=1740.6941,0.0,575.3059,1080.0|1000010453:1025:P1080:0.0,150.79169,1383.8518,778.4166:5.0:true|1000010453:1008:P480:1383.8518,238.9143,356.8423,200.72379:2.0:false|1000010453:1011:P540:1383.8518,439.6381,356.8423,200.72379:3.0:false|1000010453:1009:P540:1383.8518,640.3619,356.8423,200.72379:4.0:false"
    def test_actual_1048_signatures_reuse_across_pid_apk_and_counter(self):
        for z in (1,6,7):
            r=self.fixture3()
            r["records"][2]["origin"]["layout"]=self.layout
            r["records"][0]["layout"]=self.layout.replace(":5.0:true",f":{z}.0:true")
            self.assertEqual(audit(r)["reused"],1)
    def test_geometry_and_order_guard(self):
        from plan_j_auto_summary import layout_difference
        self.assertIsNone(layout_difference(self.layout,self.layout.replace("1127.9194","1128.0")))
        self.assertIsNotNone(layout_difference(self.layout,self.layout.replace("1127.9194","1130.0")))
        overlapping=self.layout.replace("1383.8518,238.9143,356.8423","1300.0,238.9143,356.8423")
        self.assertIsNone(layout_difference(overlapping,overlapping.replace(":5.0:true",":7.0:true")))
        self.assertIsNotNone(layout_difference(overlapping,overlapping.replace(":5.0:true",":1.0:true")))
        self.assertIsNotNone(layout_difference(self.layout,self.layout.replace(":P480:",":P540:")))
    def test_recovery_preserves_origin_and_fresh_checkpoint(self):
        root=Path(__file__).resolve().parents[1]/"app/src/main/java/app/grandvisor"
        src=(root/"PlanJAutoBenchmark.kt").read_text()
        self.assertIn("recoverManifests(context,actualIdentity)",src)
        self.assertIn("stageLogPresent(context,stage)",src)
        self.assertIn("tracePresent(context,record)",src)
        self.assertIn("previous_journal",src)
        self.assertNotIn("checkpoint=null;canResume=false",src)
        self.assertNotIn("journal?.stages?.remove(key)",src)
        self.assertIn("checkpoint=journal",src)
        self.assertIn("Playback layout did not stabilise",src)
        self.assertIn("WORKLOAD_MISMATCH",src)


class IndependentCollectionTest(WorkloadRecoveryTest):
    def test_adaptive_brightness_preserved_and_manual_change_rejected(self):
        r=self.fixture3()
        origin=r["records"][2]["origin"]
        origin["environment"]="display=0:2316x1080 brightness=82 autoBrightness=1 volume=0 plugged=0"
        r["records"][0]["environment"]=origin["environment"].replace("brightness=82","brightness=95")
        self.assertEqual(audit(r)["reused"],1)
        r["records"][0]["environment"]=r["records"][0]["environment"].replace("autoBrightness=1","autoBrightness=0")
        with self.assertRaises(ValueError):audit(r)
    def test_failed_preflight_does_not_discard_independent_verified_trace(self):
        r=self.fixture3()
        r["records"][1]["passed"]=False
        r["records"][2]["captureVerified"]=True
        self.assertEqual(audit(r)["reused"],1)
        r["records"][2]["captureVerified"]=False
        with self.assertRaises(ValueError):audit(r)
    def test_collected_unqualified_not_counted_as_complete(self):
        r=self.fixture()
        r["schema"]=3
        row=r["records"][2]
        row.update(saved=False,collected=True,captureVerified=True,qualification="COLLECTED_UNQUALIFIED")
        for obj in (r,r["records"][-1]):obj.update(saved=0,failedOrSkipped=1)
        result=audit(r)
        self.assertEqual(result["collectedUnqualified"],1)
        self.assertEqual(result["saved"],0)
        self.assertEqual(result["unrecorded"],48)
    def test_real_controller_prepares_before_releasing_and_persists_receipts(self):
        root=Path(__file__).resolve().parents[1]/"app/src/main/java/app/grandvisor"
        src=(root/"PlanJAutoBenchmark.kt").read_text()
        prep=src.index("DiagnosticLogs.requestAutomatedWindow")
        seek=src.index("settle(PlanJAutoSchedule.ANCHOR_MS)",prep)
        release=src.index("DiagnosticLogs.releaseAutomatedWindow()",seek)
        self.assertLess(prep,seek)
        self.assertLess(seek,release)
        self.assertIn("COLLECTED_UNQUALIFIED",src)
        self.assertIn("sealBenchmarkRecord",src)
        self.assertIn("pitwall-auto-receipt-",src)
        self.assertIn("if(!ShizukuDiagnostics.traceRetirementConfirmed)",src)
        self.assertNotIn("STOPPED: Advanced diagnostic failed:",src)
