import unittest
from analyze_hud_candidates import activation, compare, stats, flow_metrics, matched_flow

def row(trial,**kw):
    r=dict(proof="atlas50",scope="MAP",trial=str(trial),overlaySwaps="100",
      atlasFrames="100",atlasFallbackFrames="0",instancedFrames="0",damagedFrames="0",
      hintedFrames="0",coordinatedTicks="0",overlayDrawCalls="200",overlayUploads="20",
      cpuMs="15000",elapsedMs="60000",pssBeforeKiB="102400",pssAfterKiB="112640",
      p95Ns="20000000",gpuP95Ns="-1",videoPhase1xMs="30000",videoPhase15xMs="30000",
      videoSubmitted1x="600",videoSubmitted15x="300",videoCodecCallbacks1x="650",
      videoCodecCallbacks15x="400")
    r.update(kw)
    return r

class HudAnalysisTest(unittest.TestCase):
    def test_delta_and_explicit_unsupported(self):
        a,b=compare([row(1,atlasFrames="0"),row(2,videoSubmitted15x="330"),
                     row(3,instancedFrames="0",videoSubmitted15x="600")])
        self.assertEqual(a["delta"]["submitted_15x_per_s"],1)
        self.assertEqual(b["activation"],"NOT_ACTIVE")
        self.assertEqual(b["conclusion"],"SCREENING_ONLY_NO_ACCEPTANCE")
        self.assertIsNone(a["candidate_metrics"]["window_gpu_p95_ms"])
    def test_control_fallback_blocks_comparison(self):
        a,b=compare([row(1,atlasFrames="0"),row(2,atlasFrames="90",atlasFallbackFrames="10"),
                     row(3,instancedFrames="100")])
        self.assertEqual(a["activation"],"MIXED_ATLAS_FALLBACK")
        self.assertEqual(b["activation"],"CONTROL_NOT_FULLY_ACTIVE")
    def test_combined_engine_compared_directly_to_native(self):
        for fps in (25,50):
            proof=f"coord{fps}"
            control=row(1,proof=proof,scope="BOTH")
            coordinated=row(2,proof=proof,scope="BOTH",coordinatedTicks="100")
            combined=row(3,proof=proof,scope="BOTH",instancedFrames="100",coordinatedTicks="100",fineFrames="30",videoSubmitted1x="630")
            native=row(4,proof=proof,scope="BOTH",mapBackend="NATIVE",towerBackend="NATIVE",overlaySwaps="0",atlasFrames="0",overlayDrawCalls="0",overlayUploads="0")
            result=compare([control,coordinated,combined,native])
            self.assertEqual(2,len(result))
            self.assertEqual("ACTIVE_COMBINED_ENGINE",result[1]["activation"])
            self.assertEqual("CONTROL_NATIVE_REFERENCE",result[1]["control_activation"])
            self.assertEqual(1,result[1]["delta"]["submitted_1x_per_s"])
            self.assertEqual("NOT_ACTIVE",activation(dict(combined,fineFrames="0"),proof,3))
            self.assertEqual("MIXED_ACTIVATION",activation(dict(combined,instancedFrames="50"),proof,3))

    def test_duplicate_rejected(self):
        with self.assertRaises(ValueError): compare([row(1),row(1)])

    def test_complete_panel_activation_requires_every_owner(self):
        for fps in (25, 50):
            with self.subTest(fps=fps):
                raw=f"raw{fps}"
                panel=f"surface{fps}"
                self.assertEqual("MIXED_ACTIVATION",activation(row(2,scope="BOTH",fullRawViews="1"),raw,2))
                self.assertEqual("ACTIVE_COMPLETE_RAW",activation(row(2,scope="BOTH",fullRawViews="2"),raw,2))
                self.assertEqual("MIXED_ACTIVATION",activation(row(3,scope="BOTH",fullRawViews="2"),raw,3))
                self.assertEqual("ACTIVE_COMPLETE_RAW",activation(row(3,scope="BOTH",fullRawViews="1"),raw,3))
                self.assertEqual("MIXED_ACTIVATION",activation(row(2,scope="BOTH",panelDraws="5",panelActive="1",panelArea="100"),panel,2))
                self.assertEqual("ACTIVE_EMBEDDED_PANEL",activation(row(2,scope="BOTH",panelDraws="5",panelActive="2",panelArea="100"),panel,2))
                self.assertEqual("MIXED_ACTIVATION",activation(row(3,scope="BOTH",panelDraws="5",panelActive="1",panelArea="0"),panel,3))
                with self.assertRaises(ValueError):
                    activation(row(3,scope="MAP",fullRawViews="1"),raw,3)

    def test_measured_damage_memory_and_latch_metrics_keep_unknown_separate(self):
        metrics=stats(row(4,damagedFrames="25",instancedFrames="0",peakPssKiB="122880",
            graphicsAfterKiB="0",latch1x="300",latch15x="-1",incrementalUploads="5",
            frames="200",deadlineMisses="50",maxWorkerTextureBytes="1048576",
            maxWorkerUploadScratchBytes="65536"))
        self.assertEqual(0.25,metrics["damage_fraction"])
        self.assertEqual(120,metrics["peak_pss_mib"])
        self.assertIsNone(metrics["graphics_after_mib"])
        self.assertEqual(10,metrics["latched_1x_per_s"])
        self.assertIsNone(metrics["latched_15x_per_s"])
        self.assertEqual(0.05,metrics["incremental_uploads_per_swap"])
        self.assertEqual(0.25,metrics["window_deadline_miss_fraction"])
        self.assertEqual(1.0,metrics["max_worker_logical_texture_mib"])
        self.assertEqual(0.0625,metrics["max_worker_upload_scratch_mib"])
        self.assertIsNone(stats(row(1))["max_worker_logical_texture_mib"])
        with self.assertRaisesRegex(ValueError,"logical budget"):
            stats(row(4,maxWorkerTextureBytes="4194305"))
        self.assertIsNone(stats(row(1))["peak_pss_mib"])
        with self.assertRaisesRegex(ValueError,"activation exceeds"):
            stats(row(4,damagedFrames="101"))
        with self.assertRaisesRegex(ValueError,"peak PSS"):
            stats(row(4,peakPssKiB="1"))
        with self.assertRaisesRegex(ValueError,"deadline misses"):
            stats(row(4,frames="10",deadlineMisses="11"))

    def test_actual_flow_separates_repeat_deferral_and_gap(self):
        r=row(2,flowSchema="1",fixtureSha256="a"*64)
        for phase in ("1x","15x"):
            for key,value in dict(Fresh=300,LayoutRepeat=5,PendingRepeat=2,Deferred=20,
                                  NoImage=0,Unavailable=0,LongGaps=1,MaxGapNs=120000000,
                                  TailNs=20000000,MinHz=60,MaxHz=60).items():
                r["flow"+key+phase]=str(value)
        self.assertEqual(20,stats(r)["flow_Deferred_1x"])
        self.assertEqual(2,stats(r)["flow_PendingRepeat_1x"])
        self.assertTrue(matched_flow(r,dict(r)))
        self.assertFalse(matched_flow(r,dict(r,flowMaxHz1x="120")))
        with self.assertRaisesRegex(ValueError,"display range"):
            flow_metrics(dict(r,flowMinHz1x="NaN"),"1x")
        with self.assertRaisesRegex(ValueError,"flow counters"):
            flow_metrics(dict(r,flowFresh1x="-1"),"1x")
