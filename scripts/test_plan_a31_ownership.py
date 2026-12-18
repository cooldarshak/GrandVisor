import unittest
from plan_a31_ownership import audit, arm_work


def sample():
    block = dict(boundaryBusyThreads=0, boundaryDroppedThreadCalls=0,
                 counts={"HUD_RETAINED_POSE_APPLIED": 4, "SELECTION_SHADOW_MATCH": 1},
                 boundaryMetrics={"HUD_LEASED_POSITION_FRAMES": 4},
                 boundaryThreads=[dict(operation="HUD_GL_POSE_JNI", calls=2, accepted=2,
                     declaredInputBytes=64, acceptedOutputBytes=0, wallNs=200)]*2)
    return dict(cell="retained",pair="A3_RUST_RETAINED_HUD_4", candidate=True,
                nativeActivation=block, nativeActivationWindow=dict(block))


class Ownership(unittest.TestCase):
    def test_selection_and_steady_are_separate_subsets_of_the_arm(self):
        def block(start,end,n):
            return dict(scope="WINDOW",startMonoNs=start,endMonoNs=end,counts={"LANE_APPLIED":n},
                        metrics={},boundaryBusyThreads=0,boundaryDroppedThreadCalls=0,
                        boundaryThreads=[dict(operation="ARCHIVE_WORKERS_JNI",threadId=2,linuxTid=3,
                            calls=n,accepted=n,declaredInputBytes=0,acceptedOutputBytes=0,wallNs=n)])
        row = dict(nativeActivation=dict(block(1,10,3),sampleMonoNs=10,boundaryMetrics={}),
                   selectionNativeWindow=block(2,4,2),nativeActivationWindow=block(5,9,1))
        checked=arm_work(row)
        self.assertEqual([],checked["findings"])
        self.assertEqual(2,checked["selectionEvents"]["LANE_APPLIED"])
        self.assertEqual(2,checked["operations"]["selection"]["ARCHIVE_WORKERS_JNI"]["calls"])
        row["selectionNativeWindow"]=block(2,4,3)
        issues=arm_work(row)["findings"]
        self.assertIn("SELECTION_CALLS_EXCEED_ARM",issues)
        self.assertIn("SELECTION_COUNTERS_EXCEED_ARM",issues)
        row["selectionNativeWindow"]=block(2,6,3)
        issues=arm_work(row)["findings"]
        self.assertIn("SELECTION_STEADY_ORDER_UNPROVEN",issues)
        self.assertNotIn("SELECTION_CALLS_EXCEED_ARM",issues)

    def test_missing_and_invalid_selection_evidence_is_not_zero_work(self):
        self.assertEqual("UNOBSERVED",arm_work(sample())["selectionCoverage"])
        row=sample()
        row["selectionNativeWindow"]=dict(scope="WINDOW",boundaryThreads=[None],metrics=5,counts=[1])
        issues=arm_work(row)["findings"]
        for code in ("INVALID_SELECTION_COUNTER","SELECTION_OUTSIDE_ARM","selection_INVALID_THREAD_ROWS"):
            self.assertIn(code,issues)

    def test_partial_cpu_is_distinct_from_time_to_readiness(self):
        row=sample()
        row["selectionTransitionObservation"]=dict(scope="PROCESS_CPU_DURING_INCOMPLETE_SELECTION",
                                                    elapsedMs=250,processCpuMs=315)
        result=arm_work(row)
        self.assertEqual(126.0,result["selectionObservation"]["processCpuPct"])
        self.assertIn("INCOMPLETE_SELECTION",result["findings"])
        row["selectionTransitionObservation"]["elapsedMs"]=0
        self.assertIsNone(arm_work(row)["selectionObservation"]["processCpuPct"])
        row["selectionTransitionObservation"]["processCpuMs"]=False
        self.assertIn("INVALID_SELECTION_OBSERVATION",arm_work(row)["findings"])

    def test_legacy_missing_references_cannot_prove_native_only(self):
        row=sample()
        block=row["nativeActivation"]
        block["counts"].update(SEEK_CANDIDATE_MATCH=2,INDEX_CANDIDATE_HIT=1,INDEX_CANDIDATE_MISS=3)
        self.assertEqual("UNMEASURED",arm_work(row)["reducerWork"]["arm"]["seek"]["state"])
        block["boundaryMetrics"].update(SEEK_REFERENCE_DECISION=0,INDEX_REFERENCE_LOOKUP=1,
            SELECTION_NATIVE_DECISION=0,SELECTION_REFERENCE_DECISION=3)
        work=arm_work(row)["reducerWork"]["arm"]
        self.assertEqual("NATIVE_OBSERVED",work["seek"]["state"])
        self.assertEqual("REFERENCE_OBSERVED",work["selection"]["state"])
        self.assertEqual("MIXED_WINDOW",work["metadata"]["state"])
        self.assertEqual(4,work["metadata"]["native"])

    def test_native_decisions_need_explicit_zero_reference_counts_and_complete_jni(self):
        row=sample()
        block=row["nativeActivation"]
        block.update(scope="ARM",startMonoNs=1,sampleMonoNs=11)
        block["counts"]=dict(CONTROL_CANDIDATE_MATCH=1,CONTROL_SHADOW_MATCH=0,SELECTION_FALLBACK=0)
        block["boundaryThreads"]=[dict(operation="CONTROL_JNI",calls=1,accepted=1,
                                       declaredInputBytes=44,acceptedOutputBytes=4,wallNs=1)]
        def state():
            return arm_work(row)["controlWork"]["arm"]["state"]
        self.assertEqual("MISSING_COUNTERS",state())
        block["boundaryMetrics"]["CONTROL_REFERENCE_DECISION"]=0
        self.assertEqual("NATIVE_COUNTS_ONLY",state())
        def effects():
            return arm_work(row)["controlWork"]["arm"]["platformEffects"]
        self.assertEqual("UNVERIFIED",effects())
        counters=block["boundaryMetrics"].copy()
        counters["CONTROL_DISCARDED"]=0
        block["boundaryMetrics"],original=counters,block["boundaryMetrics"]
        self.assertEqual("MISSING_COUNTERS",effects())
        for op in ("QUALITY","AUDIO","SPEED","DECODER","CAST","LAYOUT"):
            for kind in ("REQUESTED","COMPLETED","FAILED","SKIPPED"):
                counters[f"CONTROL_{op}_{kind}"]=0
        counters["CONTROL_SPEED_REQUESTED"]=1
        self.assertEqual("UNRECONCILED",effects())
        counters["CONTROL_SPEED_FAILED"]=1
        self.assertEqual("CALLBACK_FAILED",effects())
        counters.update(CONTROL_SPEED_FAILED=0,CONTROL_SPEED_COMPLETED=1)
        self.assertEqual("CALLBACKS_RETURNED",effects())
        counters["CONTROL_SPEED_SKIPPED"]=1
        self.assertEqual("UNRECONCILED",effects())
        block["boundaryMetrics"]=original
        block["boundaryThreads"][0]["declaredInputBytes"]=20
        self.assertEqual("UNRECONCILED",state())
        block["boundaryThreads"][0]["declaredInputBytes"]=44
        block["boundaryMetrics"]["CONTROL_REFERENCE_DECISION"]=1
        self.assertEqual("MIXED_REQUIRES_OPERATION_TRACE",state())
        block["counts"].update(CONTROL_CANDIDATE_MATCH=0,CONTROL_SHADOW_MATCH=1)
        self.assertEqual("SHADOW",state())
        block["boundaryThreads"][0]["accepted"]=0
        self.assertEqual("UNRECONCILED",state())
        block["boundaryBusyThreads"]=1
        self.assertEqual("INCOMPLETE_BOUNDARY",state())

    def test_permission_receipts_do_not_inflate_native_user_controls(self):
        row=sample()
        block=row["nativeActivation"]
        block.update(scope="ARM",startMonoNs=1,sampleMonoNs=11)
        block["counts"]=dict(CONTROL_CANDIDATE_MATCH=1,CONTROL_SHADOW_MATCH=0,SELECTION_FALLBACK=0)
        block["boundaryMetrics"]["CONTROL_REFERENCE_DECISION"]=0
        block["boundaryThreads"]=[dict(operation=op,calls=1,accepted=1,threadId=7,linuxTid=9,
            declaredInputBytes=44,acceptedOutputBytes=4,wallNs=1) for op in
            ("CONTROL_JNI","EFFECT_RESERVE_JNI","EFFECT_CLAIM_JNI","RESTORE_CLAIM_JNI")]
        work=arm_work(row)["controlWork"]["arm"]
        self.assertEqual("NATIVE_COUNTS_ONLY",work["state"])
        self.assertEqual(1,work["calls"])
        self.assertEqual(3,len(work["permissions"]))
        block["boundaryThreads"][-1]["declaredInputBytes"]=20
        self.assertIn("arm_RESTORE_CLAIM_JNI_UNRECONCILED",arm_work(row)["findings"])

    def test_process_counts_are_not_exclusive_or_shadow_credit(self):
        result = arm_work(sample())
        self.assertEqual([], result["findings"])
        self.assertEqual(4, result["operations"]["arm"]["HUD_GL_POSE_JNI"]["accepted"])
        self.assertEqual("UNVERIFIED",result["frameExclusiveOwnership"])
        self.assertNotIn("SELECTION_SHADOW_MATCH",result["events"])

    def test_stale_missing_and_duplicate(self):
        report = dict(sourceSha="1"*40, apkSha256="2"*64, artifactIdentityVerified=True, cells=[sample()])
        self.assertTrue(audit(report)["identified"])
        report["cells"].append(sample())
        self.assertFalse(audit(report)["identified"])
        report["cells"].pop()
        report["apkSha256"] = "old"
        self.assertFalse(audit(report)["identified"])
        self.assertFalse(audit({})["identified"])

    def test_negative_leases_activation_and_fallback(self):
        row = sample()
        row["nativeActivation"]["boundaryMetrics"] = {}
        row["nativeActivationWindow"]["counts"] = {}
        row["nativeActivation"]["counts"].update(MAP_FALLBACK=1, MAP_FUSED_DRAW=4, MAP_LEGACY_PACKET_DRAW=1)
        result = arm_work(row)
        self.assertIn("DIRECT_POSE_LEASE_UNPROVEN",result["findings"])
        self.assertIn("NO_STEADY_RENDER_EVENT",result["findings"])
        self.assertIn("MAP_FALLBACK",result["findings"])
        self.assertIn("MIXED_MAP_PATHS_REQUIRE_FRAME_ATTRIBUTION",result["findings"])

    def test_upload_bytes_are_overlapping_breakdowns_and_only_counted_once(self):
        row=sample()
        values=dict(HUD_NATIVE_UPLOAD_BYTES=32, HUD_ATLAS_UPLOAD_BYTES=128,
                    TOWER_BASE_UPLOAD_BYTES=30,TOWER_TYRE_UPLOAD_BYTES=10,TOWER_ROW_REPLAY=8)
        row["nativeActivation"]["boundaryMetrics"].update(values)
        row["nativeActivationWindow"]["metrics"]=dict(values)
        work=arm_work(row)
        self.assertEqual([],work["findings"])
        self.assertEqual(dict(uploadedBytes=160,towerSubsetBytes=40,measured=True),work["uploads"]["steady"])
        row["nativeActivationWindow"]["metrics"].update(TOWER_TYRE_UPLOAD_BYTES=1000,TOWER_ROW_REPLAY=-1)
        findings=arm_work(row)["findings"]
        self.assertIn("steady_TOWER_BYTES_EXCEED_TOTAL",findings)
        self.assertIn("INCONSISTENT_STEADY_METRICS",findings)
        self.assertIn("INVALID_STEADY_METRIC",findings)

    def test_only_rejected_retained_ranks_can_reuse_a_packet(self):
        row=sample()
        block=row["nativeActivation"]
        block.update(scope="ARM",startMonoNs=1,sampleMonoNs=10)
        block["boundaryMetrics"].update(TOWER_RANK_PACK=2,TOWER_RANK_PACKET_REUSE=1,MAP_POSE_FUSED_FRAME=0)
        threads=block["boundaryThreads"]
        threads.extend(dict(operation=op,calls=count,accepted=1,declaredInputBytes=64,
                            acceptedOutputBytes=4,wallNs=10)
                       for op,count in (("TOWER_ORDER_JNI",2),("TOWER_BATCH_ORDER_JNI",1)))
        block["boundaryThreads"]=[dict(t,threadId=i,linuxTid=100+i) for i,t in enumerate(threads,1)]
        self.assertEqual([],arm_work(row)["findings"])
        block["boundaryThreads"][-2]["accepted"]=2
        block["boundaryMetrics"].update(TOWER_RANK_PACK=3,MAP_POSE_FUSED_FRAME=1)
        issues=arm_work(row)["findings"]
        self.assertIn("arm_TOWER_RANK_PACK_MISMATCH",issues)
        self.assertIn("arm_UNEXPLAINED_RANK_RETRY",issues)
        self.assertIn("arm_MAP_POSE_FUSED_FRAME_WITHOUT_ACCEPTANCE",issues)

    def test_full_packet_and_pose_attribution_does_not_assume_frame_exclusivity(self):
        row=sample()
        active=row["nativeActivation"]
        events=[dict(v,threadId=i,linuxTid=20+i) for i,v in enumerate(active["boundaryThreads"],1)]
        events.append(dict(events[0],operation="HUD_GL_FULL_JNI",declaredInputBytes=104))
        metrics=dict(active["boundaryMetrics"],HUD_DRAW_JNI_CALLS=6,HUD_PLACEMENT_PACKET_BYTES=232,
                     HUD_KOTLIN_PLACEMENT_RECORDS=2,HUD_UPLOAD_PIXEL_COPY_BYTES=0)
        active.update(scope="arm",startMonoNs=0,sampleMonoNs=4_000_000_000,boundaryThreads=events,
                      boundaryMetrics=metrics)
        steady=row["nativeActivationWindow"]
        steady.update(scope="window",startMonoNs=1_000_000_000,endMonoNs=3_000_000_000,
                      boundaryThreads=list(events),metrics=dict(metrics))
        result=arm_work(row)
        self.assertFalse(result["findings"])
        self.assertEqual(1,result["boundaryReconciliation"]["steady"]["threadCalls"][0]["callsPerSecond"])
        self.assertEqual("UNVERIFIED",result["frameExclusiveOwnership"])
        steady["metrics"].update(HUD_UPLOAD_PIXEL_COPY_BYTES=4,HUD_KOTLIN_PLACEMENT_RECORDS=1)
        steady["boundaryThreads"].append(events[0])
        steady["endMonoNs"]=5_000_000_000
        result=arm_work(row)
        for reason in ("steady_UNACCOUNTED_UPLOAD_COPY","steady_INCONSISTENT_KOTLIN_PLACEMENTS",
                       "steady_DUPLICATE_OR_REASSIGNED_THREAD","STEADY_CALLS_EXCEED_ARM","STEADY_OUTSIDE_ARM"):
            self.assertIn(reason,result["findings"])

    def test_real_lease_and_retry_counts_require_each_texture_and_descriptor_once(self):
        row=sample()
        base=row["nativeActivation"]
        stats=dict(base["boundaryMetrics"], HUD_DRAW_JNI_CALLS=4, HUD_PLACEMENT_PACKET_BYTES=128,
                   HUD_KOTLIN_PLACEMENT_RECORDS=0, HUD_DESCRIPTOR_PACKS=0,
                   HUD_UPLOAD_JNI_CALLS=3, HUD_DIRECT_TEXTURE_ACCEPTED=1,
                   HUD_TEXTURE_CONVERSIONS=1, HUD_UPLOAD_PIXEL_COPY_BYTES=64)
        calls=[dict(v,threadId=i,linuxTid=40+i) for i,v in enumerate(base["boundaryThreads"],1)]
        calls.append(dict(calls[0],operation="HUD_GL_UPLOAD_JNI",calls=3,accepted=2,declaredInputBytes=64))
        base.update(boundaryThreads=calls,scope="arm",startMonoNs=0,sampleMonoNs=1000,boundaryMetrics=stats)
        checked=arm_work(row)
        self.assertFalse(checked["findings"])
        self.assertEqual(128,checked["boundaryReconciliation"]["arm"]["leasedPositionBytes"])
        stats.update(HUD_DESCRIPTOR_PACKS=1,HUD_TEXTURE_CONVERSIONS=2,HUD_DRAW_JNI_CALLS=3)
        issues=arm_work(row)["findings"]
        for code in ("arm_DESCRIPTOR_PACK_WITHOUT_FULL_DRAW","arm_HUD_UPLOAD_PATH_UNRECONCILED",
                     "arm_HUD_DRAW_ATTEMPTS_UNRECONCILED"):
            self.assertIn(code,issues)

    def test_raster_lifetimes_are_window_deltas_and_wall_clocks_are_separate(self):
        from plan_a31_ownership import tower_costs
        self.assertEqual("UNAVAILABLE", tower_costs({})["status"])
        costs=tower_costs(dict(TOWER_TEXT_DRAW_CALLS=3, TOWER_TEXT_MEASURE_NS=100000,
            TOWER_TEXT_DRAW_NS=2500000,TOWER_RASTER_PAINT_NS=2800000,
            TOWER_RASTER_CREATED_BYTES=1024,TOWER_RASTER_RECYCLED_BYTES=600,
            TOWER_RASTER_PIN_BYTES=0,TOWER_RASTER_UNPIN_BYTES=1024,
            TOWER_BASELINE_MEASURE=1,TOWER_BASELINE_HIT=2))
        self.assertEqual(-1024,costs["pinnedByteChange"])
        self.assertEqual(424,costs["residentByteChange"])
        self.assertEqual(2.5,costs["drawTextMs"])
        self.assertEqual(2.8,costs["rasterPaintMs"])

    def test_bad_counter_and_busy_thread(self):
        row = sample()
        row["nativeActivationWindow"]["boundaryBusyThreads"] = 2
        row["nativeActivation"]["boundaryThreads"][0]["accepted"] = 8
        findings = arm_work(row)["findings"]
        self.assertIn("steady_INCOMPLETE_THREAD_SNAPSHOT",findings)
        self.assertIn("arm_INVALID_COUNTER",findings)
