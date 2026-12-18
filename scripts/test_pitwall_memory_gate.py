import hashlib
import tempfile
import unittest
from pathlib import Path
from pitwall_memory_gate import evaluate, evaluate_run, FIELDS, CANDIDATE_TERMINAL_FIELDS, CANDIDATE_FAILURE_FIELDS, inspect_atlas_log


class MemoryGateTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.scenario = dict(device="SM-S908E", firmware="firmware", content_id="replay",
            source_profile="1080p+3x540p@50", decoder_mode="SINGLE", protection="CLEAR_HEVC",
            output_geometry="FIXED:1631x730", playback_start_ms=123000,
            delivery="PHONE", feed_count=4, overlay="BOTH", speed=1, display_policy="FIXED",
            display_hz=100, cache_state="warm", network_profile="wifi", renderer="surface",
            software_drm=False, screen_state="ON", codec="codec", thermal_start=0)

    def evidence(self, name, content):
        data = content.encode()
        (self.root / name).write_bytes(data)
        return {"path": name, "sha256": hashlib.sha256(data).hexdigest()}

    def run_data(self, index, candidate, pss=500, missing=False, retained=None):
        active_start, active_end, stop = 40000, 640000, 650000
        rows = []
        for tick in range(0, 810000, 10000):
            active = active_start <= tick <= active_end
            f = dict.fromkeys((*FIELDS, *((*CANDIDATE_TERMINAL_FIELDS, *CANDIDATE_FAILURE_FIELDS) if candidate else ())), 0)
            if retained and tick >= stop + 120000:
                f[retained] = 1
            f.update(pssKiB=(pss if active else 100) * 1024,
                     platformGraphicsKiB=(200 if active else 10) * 1024,
                     media3InUseBytes=48*1024*1024 if active else 0,
                     nativeFragmentCapacityBytes=8*1024*1024 if active else 0,
                     sceneGraphicsOwners=int(active),
                     nativeOwnedOutputAllocations=tick//100000,
                     nativeOwnedOutputReuses=tick//10000)
            if missing:
                del f["platformGraphicsKiB"]
            rows.append("GC_PROCESS_MEMORY uptimeMs=%d pid=%d %s" % (
                tick, 42+index, " ".join("%s=%s" % x for x in f.items())))
        name = ("c" if candidate else "b") + str(index)
        return dict(commit=("a" if candidate else "b")*40,
            apk_sha256=("c" if candidate else "d")*64, pid=42+index,
            scenario=dict(self.scenario), thermal_end=0, profiled=False,
            idle_ms=[0,30000], active_ms=[active_start,active_end], terminal_stop_ms=stop,
            quality_and_function_review="PASS",
            memory_log=self.evidence(name+".log", "\n".join(rows)),
            presentation_evidence=self.evidence(name+".csv", "synthetic unit test only " + name))

    def manifest(self, candidate_pss=500):
        return dict(schema_version=1, baseline_commit="b"*40, baseline_apk_sha256="d"*64,
            candidate_commit="a"*40, candidate_apk_sha256="c"*64, pairs=[
            dict(baseline=self.run_data(i,False,530),candidate=self.run_data(i+3,True,candidate_pss))
            for i in range(3)])

    def test_matching_repetitions_and_real_target(self):
        self.assertEqual(0,evaluate(self.manifest(),self.root)["issues"])
        self.assertGreater(evaluate(self.manifest(570),self.root)["issues"],0)

    def test_missing_counter_and_artifact_hash_fail(self):
        with self.assertRaisesRegex(ValueError,"counter unavailable"):
            evaluate_run(self.run_data(0,True,missing=True),self.root)
        run=self.run_data(0,True)
        (self.root/run["memory_log"]["path"]).write_text("changed")
        with self.assertRaisesRegex(ValueError,"digest mismatch"):
            evaluate_run(run,self.root)

    def test_unmatched_reused_and_insufficient_evidence_fail(self):
        manifest=self.manifest()
        manifest["pairs"][0]["candidate"]["scenario"]["source_profile"]="different"
        with self.assertRaisesRegex(ValueError,"Mismatched"):
            evaluate(manifest,self.root)
        manifest=self.manifest()
        manifest["pairs"][1]=manifest["pairs"][0]
        with self.assertRaisesRegex(ValueError,"Reused"):
            evaluate(manifest,self.root)
        manifest=self.manifest()
        manifest["pairs"].pop()
        with self.assertRaisesRegex(ValueError,"three independent"):
            evaluate(manifest,self.root)

    def test_baseline_cannot_change_between_routes_or_repetitions(self):
        manifest=self.manifest()
        manifest["pairs"][1]["baseline"]["commit"]="e"*40
        with self.assertRaisesRegex(ValueError,"fixed baseline"):
            evaluate(manifest,self.root)

    def test_profiled_and_unreviewed_do_not_pass(self):
        run=self.run_data(0,True)
        run["profiled"]=True
        with self.assertRaisesRegex(ValueError,"Profiler"):
            evaluate_run(run,self.root)
        run["profiled"]=False
        run["quality_and_function_review"]="PENDING"
        with self.assertRaisesRegex(ValueError,"review"):
            evaluate_run(run,self.root)

    def test_candidate_retirement_checks_every_new_owner(self):
        for field in CANDIDATE_TERMINAL_FIELDS:
            with self.subTest(field=field):
                run = self.run_data(0, True, retained=field)
                with self.assertRaisesRegex(ValueError, "Terminal owner"):
                    evaluate_run(run, self.root, candidate=True)

    def test_old_baseline_cannot_masquerade_as_candidate(self):
        run = self.run_data(0, False)
        evaluate_run(run, self.root)
        with self.assertRaisesRegex(ValueError, "counter unavailable"):
            evaluate_run(run, self.root, candidate=True)

    def test_failed_player_release_cannot_disappear_from_gate(self):
        run = self.run_data(0, True, retained="media3UnverifiedRetirements")
        with self.assertRaisesRegex(ValueError, "Unverified Media3 retirement"):
            evaluate_run(run, self.root, candidate=True)

    def test_individual_peak_cannot_hide_behind_group_median(self):
        manifest = self.manifest()
        run = manifest["pairs"][0]["candidate"]
        name = run["memory_log"]["path"]
        content = (self.root / name).read_text()
        run["memory_log"] = self.evidence(name, content.replace("pssKiB=512000", "pssKiB=561152", 1))
        report = evaluate(manifest, self.root)
        self.assertGreater(report["issues"], 0)
        self.assertIn("pss_peak_mib paired repetition regressed", report["routes"][0]["issues"])
        self.assertNotIn("pss_p95_mib paired repetition regressed", report["routes"][0]["issues"])

    def test_extra_scenario_dimensions_cannot_pool_repetitions(self):
        manifest = self.manifest()
        for i, pair in enumerate(manifest["pairs"]):
            for side in ("baseline", "candidate"):
                pair[side]["scenario"]["selected_feed_ids"] = ["main", str(i)]
        with self.assertRaisesRegex(ValueError, "three independent"):
            evaluate(manifest, self.root)

    def test_presentation_evidence_cannot_be_reused(self):
        manifest = self.manifest()
        pair = manifest["pairs"][0]
        pair["candidate"]["presentation_evidence"] = pair["baseline"]["presentation_evidence"]
        with self.assertRaisesRegex(ValueError, "Reused presentation evidence"):
            evaluate(manifest, self.root)

    def test_eight_feed_has_independent_relative_targets_and_report(self):
        manifest = self.manifest()
        self.scenario.update(feed_count=8, source_profile="1080p+7x540p@50")
        manifest["pairs"].extend(dict(
            baseline=self.run_data(i, False, 950), candidate=self.run_data(i+3, True, 800))
            for i in range(10, 13))
        report = evaluate(manifest, self.root)
        self.assertEqual(0, report["issues"])
        self.assertEqual([4, 8], [r["scenario"]["feed_count"] for r in report["routes"]])
        eight = report["routes"][1]
        self.assertEqual(800, eight["paired_results"][0]["candidate"]["pss_peak_mib"])
        self.assertEqual(950, eight["paired_results"][0]["baseline"]["pss_peak_mib"])

    def test_explicit_synthetic_scope_and_unbound_atlas_experiment_rejected(self):
        manifest = self.manifest()
        manifest["evidence_scope"] = "HOST_SYNTHETIC"
        with self.assertRaisesRegex(ValueError, "Nonphysical"):
            evaluate(manifest, self.root)
        manifest["evidence_scope"] = "PHYSICAL_ANDROID"
        manifest["atlas_experiment"] = {"variable": "coded_geometry"}
        with self.assertRaisesRegex(ValueError, "monotonic binding"):
            evaluate(manifest, self.root)

    def test_codec_binding_requires_exact_publication_session_parameters_and_clock(self):
        header = "=== PITWALL_CAPTURE id=42-123 segment=1 utc=2026-11-29T00:00:00Z uptimeMs=1000 ===\n"
        atlas = ("11-29 00:00:01.000 42 43 I GrandVisorSingleDecoder: ARCHIVE_VOD_ATLAS "
                 "feeds=2 cells=2x1 mixed=false sourceCoded=64x64 sourceDisplay=64x64 ctb=64 "
                 "decodedPixels=8192 uniqueSourcePixels=8192 atlasExtraPixels=0 "
                 "atlasSession=7 atlasEpoch=0 atlasPublicationElapsedMs=2000 "
                 "atlasCoded=128x64 atlasDisplay=128x64 atlasRate=50/1 "
                 "sourceGeometry=0:64x64:64x64:64:1x1,1:64x64:64x64:64:1x1 "
                 "atlasParameterSets="+"a"*64+" sourceParameterSets="+"b"*64+","+"c"*64+"\n")
        codec = ("11-29 00:00:02.000 42 43 I PitwallGraphics: CODEC_ATLAS_CONFIGURED "
                 "atlasSession=7 atlasParameterSets="+"a"*64+" elapsedMs=3000 codec=hw canonical=hw "
                 "hardware=true coded=128x64 configured=128x64 formatRate=50.0 surfaceId=123 protected=false "
                 "scope=ACTUAL_CREATED_CODEC_NOT_PRESENTATION\n")
        path = self.root/"codec.log"
        path.write_text(header+atlas+codec)
        result = inspect_atlas_log([path],42)
        self.assertEqual("CLEAR_PUBLICATION_TO_CODEC_ONLY",result["monotonic_event_binding"])
        self.assertEqual(1,len(result["clear_codec_bindings"]))
        self.assertEqual("NOT_ELIGIBLE",result["physical_release"])
        # Historical capture tags are recognized without changing its scope.
        path.write_text(header+atlas.replace("GrandVisorSingleDecoder","LegacyViewerSingleDecoder")+codec)
        self.assertEqual("NOT_ELIGIBLE",inspect_atlas_log([path],42)["physical_release"])
        for bad in (codec.replace("atlasSession=7","atlasSession=8"),
                    codec.replace("a"*64,"d"*64),
                    codec.replace("coded=128x64","coded=64x128"),
                    codec.replace("elapsedMs=3000","elapsedMs=1999")):
            path.write_text(header+atlas+bad)
            self.assertEqual([],inspect_atlas_log([path],42)["clear_codec_bindings"])

    def test_exact_filler_inventory_rejects_inconsistent_and_unavailable_claims(self):
        head = "=== PITWALL_CAPTURE id=42-123 segment=1 utc=2026-11-29T00:00:00Z uptimeMs=1000 ===\n"
        prefix = "11-29 00:00:01.000 42 43 I GrandVisorSingleDecoder: ARCHIVE_ATLAS_FILLER atlasSession=1 epoch=0 number=3 elapsedMs=2000 durationMs=1 "
        valid = "scope=EXACT_CLEAR_EMITTED_VCL samples=12 cells=4 fillerCells=1 uniqueVclBytes=300 fillerVclBytes=100 containerBytes=32 mediaBytes=432"
        path = self.root/"filler.log"
        path.write_text(head+prefix+valid+"\n")
        result = inspect_atlas_log([path],42)
        self.assertEqual("NOT_ELIGIBLE",result["physical_release"])
        self.assertEqual("100",result["observations"][0]["fields"]["fillerVclBytes"])
        for bad in (valid.replace("mediaBytes=432","mediaBytes=431"),
                    valid.replace("fillerCells=1","fillerCells=0"),
                    valid.replace("samples=12","samples=100000"),
                    valid.replace("EXACT_CLEAR_EMITTED_VCL","UNAVAILABLE")):
            path.write_text(head+prefix+bad+"\n")
            with self.assertRaises(ValueError): inspect_atlas_log([path],42)

    def test_atlas_inventory_ignores_prior_context_and_distinguishes_proof(self):
        header = "=== PITWALL_CAPTURE id=42-100 segment=1 utc=2026-11-28T00:00:00Z uptimeMs=100 ==="
        event = ("11-28 05:30:00.100 42 43 I GrandVisorSingleDecoder: ARCHIVE_VOD_ATLAS "
                 "feeds=4 cells=2x2 mixed=false decodedPixels=100 uniqueSourcePixels=75 "
                 "atlasExtraPixels=25 atlasMinimumAreaProven=true atlasSearchBudgetLimited=false")
        codec = ("11-28 05:30:00.200 42 43 I PitwallGraphics: CODEC_BUFFER_POLICY "
                 "codec=test coded=1920x2176 adaptiveMax=1920x2176 protected=false vendorPoolBytes=NOT_MEASURED")
        secret = event + " private=not-for-report"
        self.evidence("atlas.log", "\n".join([header, "=== CONTEXT FROM PRIOR SEGMENTS ===",
            event.replace("feeds=4", "feeds=8"), "=== END CONTEXT ===", secret, secret, codec]))
        result = inspect_atlas_log([self.root/"atlas.log"],42)
        self.assertEqual("DIAGNOSTIC_INVENTORY_ONLY", result["scope"])
        self.assertEqual("NOT_ELIGIBLE", result["physical_release"])
        self.assertEqual(2,len(result["observations"]))
        observed=result["observations"][0]
        self.assertEqual(2,observed["count"])
        self.assertEqual("UNVERIFIED_UNIFORM",observed["fields"]["minimum_area_proof"])
        self.assertEqual(.25,observed["fields"]["filler_fraction"])
        self.assertNotIn("private",observed["fields"])

    def test_atlas_inventory_explicit_proof_scope_is_consistent(self):
        header = "=== PITWALL_CAPTURE id=42-100 segment=1 utc=2026-11-28T00:00:00Z uptimeMs=100 ==="
        event = ("11-28 05:30:00.100 42 43 I GrandVisorSingleDecoder: ARCHIVE_VOD_ATLAS "
                 "feeds=4 mixed=true decodedPixels=100 uniqueSourcePixels=75 atlasExtraPixels=25 "
                 "atlasMinimumAreaProven=false atlasSearchBudgetLimited=false atlasProofScope=BOUNDED_MIXED_DOMAIN")
        self.evidence("scope.log", "\n".join([header,event]))
        result = inspect_atlas_log([self.root/"scope.log"],42)
        self.assertEqual("BOUNDED_PLANNER_REPORTED",result["observations"][0]["fields"]["minimum_area_proof"])
        for bad in (event.replace("mixed=true","mixed=false"),
                    event.replace("atlasMinimumAreaProven=false","atlasMinimumAreaProven=true"),
                    event.replace("atlasSearchBudgetLimited=false","atlasSearchBudgetLimited=true"),
                    event.replace("BOUNDED_MIXED_DOMAIN","SOURCE_LOWER_BOUND")):
            self.evidence("invalid.log", "\n".join([header,bad]))
            with self.assertRaisesRegex(ValueError,"proof scope"):
                inspect_atlas_log([self.root/"invalid.log"],42)

    def test_atlas_inventory_rejects_wrong_pid_inconsistent_area_and_reused_segment(self):
        header="=== PITWALL_CAPTURE id=42-100 segment=1 utc=2026-11-28T00:00:00Z uptimeMs=100 ==="
        event=("11-28 05:30:00.100 42 43 I GrandVisorSingleDecoder: ARCHIVE_VOD_ATLAS "
               "feeds=4 decodedPixels=100 uniqueSourcePixels=75 atlasExtraPixels=25 mixed=true")
        for name,lines,pattern in [
            ("pid",[header,event.replace(" 42 43 "," 99 43 ")],"PID"),
            ("area",[header,event.replace("atlasExtraPixels=25","atlasExtraPixels=0")],"area"),
            ("repeat",[header,event,header,event],"unordered"),
            ("missing",[event],"No scoped"),
        ]:
            with self.subTest(name=name):
                self.evidence(name+".log","\n".join(lines))
                with self.assertRaisesRegex(ValueError,pattern):
                    inspect_atlas_log([self.root/(name+".log")],42)

    def test_atlas_publication_identity_validates_sources_and_remains_nonphysical(self):
        header = "=== PITWALL_CAPTURE id=42-100 segment=1 utc=2026-11-28T00:00:00Z uptimeMs=100 ==="
        event = ("11-28 05:30:00.100 42 43 I GrandVisorSingleDecoder: ARCHIVE_VOD_ATLAS "
                 "feeds=3 mixed=false decodedPixels=24576 uniqueSourcePixels=24576 atlasExtraPixels=0 "
                 "atlasSession=7 atlasEpoch=0 atlasPublicationElapsedMs=200 atlasCoded=128x192 "
                 "atlasDisplay=128x192 atlasRate=50/1 "
                 "sourceGeometry=0:128x64:128x64:64:1x1,1:128x64:128x64:64:1x1,2:128x64:128x64:64:1x1")
        self.evidence("publication.log", "\n".join([header,event]))
        result = inspect_atlas_log([self.root/"publication.log"],42)
        pub = result["observations"][0]["fields"]["publication"]
        self.assertEqual(7, pub["session"])
        self.assertEqual(200, pub["elapsed_ms"])
        self.assertEqual([50,1], pub["rate"])
        self.assertEqual(3, len(pub["sources"]))
        self.assertEqual("PARTIAL_CAPTURE", result["atlas_publication_clock"])
        self.assertEqual("NOT_MEASURED", result["monotonic_event_binding"])
        self.assertEqual("NOT_ELIGIBLE", result["physical_release"])
        for old,new,error in [
            ("atlasSession=7 ", "", "Partial"),
            ("atlasSession=7", "atlasSession=0", "identity"),
            ("atlasEpoch=0", "atlasEpoch=-1", "identity"),
            ("atlasPublicationElapsedMs=200", "atlasPublicationElapsedMs=-1", "identity"),
            ("atlasCoded=128x192", "atlasCoded=128x128", "area mismatch"),
            ("atlasDisplay=128x192", "atlasDisplay=129x192", "area mismatch"),
            ("atlasRate=50/1", "atlasRate=50/0", "rate"),
            ("2:128x64", "1:128x64", "source order"),
            ("0:128x64", "0:64x64", "source display"),
            ("0:128x64:128x64:64:1x1", "0:64x64:64x64:64:1x1", "source area"),
            ("0:128x64:128x64:64:1x1", "0:128x64:128x64:64:1x2", "tile count"),
        ]:
            with self.subTest(old=old,new=new):
                self.evidence("invalid-publication.log", "\n".join([header,event.replace(old,new)]))
                with self.assertRaisesRegex(ValueError,error):
                    inspect_atlas_log([self.root/"invalid-publication.log"],42)

    def test_rectangle_bound_is_recomputed_not_trusted(self):
        header = "=== PITWALL_CAPTURE id=42-100 segment=1 utc=2026-11-28T00:00:00Z uptimeMs=100 ==="
        sources = ",".join(f"{i}:{w}x{h}:{w}x{h}:32:1x1"
                           for i,(w,h) in enumerate([(1920,1088)]*2+[(960,544)]*6))
        event = ("11-28 05:30:00.100 42 43 I GrandVisorSingleDecoder: ARCHIVE_VOD_ATLAS "
                 "feeds=8 mixed=true decodedPixels=8355840 uniqueSourcePixels=7311360 atlasExtraPixels=1044480 "
                 "atlasMinimumAreaProven=true atlasSearchBudgetLimited=true atlasProofScope=RECTANGLE_LOWER_BOUND "
                 "atlasSession=7 atlasEpoch=0 atlasPublicationElapsedMs=200 atlasCoded=3840x2176 "
                 "atlasDisplay=3840x2176 atlasRate=50/1 "
                 f"sourceGeometry={sources} atlasRectBoundMax=4096x2176 atlasRectBoundPixels=8355840 atlasSearchNodes=100")
        self.evidence("rectangle.log", "\n".join([header,event]))
        result = inspect_atlas_log([self.root/"rectangle.log"],42)
        fields = result["observations"][0]["fields"]
        self.assertEqual("RECTANGLE_LOWER_BOUND", fields["minimum_area_proof"])
        self.assertEqual(8355840, fields["verified_rectangle_lower_bound_pixels"])
        self.assertEqual("NOT_ELIGIBLE", result["physical_release"])
        for old,new,error in [
            ("atlasRectBoundPixels=8355840", "atlasRectBoundPixels=7311360", "bound mismatch"),
            ("atlasRectBoundMax=4096x2176", "atlasRectBoundMax=2880x2176", "exceeds envelope"),
            ("atlasSearchNodes=100", "atlasSearchNodes=0", "lacks mixed"),
            ("atlasRectBoundPixels=8355840", "atlasRectBoundPixels=0", "proof scope"),
            ("atlasMinimumAreaProven=true", "atlasMinimumAreaProven=false", "proof scope"),
        ]:
            self.evidence("invalid-rectangle.log", "\n".join([header,event.replace(old,new)]))
            with self.assertRaisesRegex(ValueError,error):
                inspect_atlas_log([self.root/"invalid-rectangle.log"],42)
