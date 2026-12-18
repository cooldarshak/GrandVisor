import tempfile
import unittest
import json
from pathlib import Path
from unittest.mock import patch
from hud_deep_proof import control_trial, rows_for, select, shortlist, summarize, validate_requested_candidate, MEMORY_FIELDS
from test_analyze_hud_candidates import row


def comparison(fps=25, candidate=3, active="ACTIVE", speed1=11, speed15=11, pss=100):
    from analyze_hud_candidates import LABELS
    return dict(proof=f"atlas{fps}", scope="MAP", candidate=LABELS[f"atlas{fps}"][candidate],
        activation=active, flow_and_fixture_matched=True,
        control_metrics=dict(submitted_1x_per_s=10, submitted_15x_per_s=10, pss_after_mib=100),
        candidate_metrics=dict(submitted_1x_per_s=speed1, submitted_15x_per_s=speed15, pss_after_mib=pss))


def trial_line(fps, block, trial, *, fixture_fps=None):
    r = row(trial, proof=f"atlas{fps}", scope="MAP", instancedFrames="100" if trial == 3 else "0",
        runKind="repeat", block=str(block), chosen="3", fixture=f"22drivers_22rows_clear_atlas{fixture_fps or fps}",
        sourceFps=str(fps), correlationOwned="true", peakPssKiB="120000", maxThermal="-1",
        energyDeltaNWh="unavailable", seeks="0", displayHz="60", atlasRequested="true",
        instancingRequested=str(trial == 3).lower(), damageRequested="false", coordinatedRequested="false",
        hints="false", rawRequested="false", swappyRequested="false", fineTower="false")
    r.update(flowSchema="1",fixtureSha256="a"*64)
    for phase in ("1x","15x"):
        for key,value in dict(Fresh=300,LayoutRepeat=0,PendingRepeat=0,Deferred=0,NoImage=0,
                              Unavailable=0,LongGaps=0,MaxGapNs=40000000,TailNs=20000000,MinHz=60,MaxHz=60).items():
            r["flow"+key+phase]=str(value)
    result="PitwallOverlayTrial " + " ".join(f"{key}={value}" for key, value in r.items()) + "\n"
    for name,pss in (("before",r["pssBeforeKiB"]),("after",r["pssAfterKiB"]),("sampledPeak",r["peakPssKiB"])):
        m={k:"UNAVAILABLE" for k in MEMORY_FIELDS}
        m.update(pssKiB=pss,externalCodecGpu="NOT_MEASURED",memorySchema="1",memoryTrial=str(trial),memorySample=name,
                 proof=r["proof"],scope=r["scope"],runKind=r["runKind"],block=r["block"],fixtureSha256=r["fixtureSha256"])
        result+="PitwallOverlayTrial "+" ".join(f"{k}={v}" for k,v in m.items())+"\n"
    return result


class DeepProofTest(unittest.TestCase):
    def test_endurance_phase_duration_and_seek_count_preserved(self):
        root = Path(__file__).resolve().parents[1]
        kotlin = (root / "app/src/androidTest/java/app/grandvisor/OverlayProductionComparisonAndroidTest.kt").read_text()
        parser = (root / "scripts/hud_deep_proof.py").read_text()
        self.assertIn('"endurance"->300_000L',kotlin)
        self.assertIn('"endurance":300000',parser)
        self.assertIn('if(runKind=="endurance")50 else 60',kotlin)
        self.assertIn('assertEquals(100,seeks)',kotlin)
        self.assertIn('100 if kind=="endurance" else 0',parser)
        self.assertIn('"thermal"->300_000L',kotlin)


    def test_missing_blocks_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaisesRegex(ValueError,"block inventory"):
                rows_for(Path(tmp),dict(kind="repeat"))
    def test_missing_footer_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)
            (root/"block-0.txt").write_text("FAIL")
            (root/"block-0.log").write_text("")
            with self.assertRaisesRegex(ValueError,"footer"):
                rows_for(root,dict(kind="endurance"))

    def test_shortlist_keeps_exploratory_repeats_without_claiming_a_win(self):
        candidates = [comparison(active="NOT_ACTIVE", speed1=30),
            comparison(speed1=9), comparison(speed15=9), comparison(pss=101),
            comparison(speed1=10, speed15=10)]
        self.assertEqual(("atlas25", 3, False), shortlist(candidates, "MAP", 25))
        self.assertEqual(("atlas25", 3, True), shortlist([comparison()], "MAP", 25))
        self.assertIsNone(shortlist([comparison(active="NOT_ACTIVE")], "MAP", 25))
        self.assertIsNone(shortlist([dict(comparison(),flow_and_fixture_matched=False)], "MAP", 25))
        self.assertIsNone(shortlist([comparison(fps=50)], "MAP", 25))
        self.assertIsNone(shortlist([comparison()], "TOWER", 25))

    def test_25fps_and_50fps_have_separate_jobs_and_mandatory_controls(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for profile in ("phone31", "tv31-lowram"):
                for mode in ("hud-map25", "hud-map50"):
                    folder = root / f"{profile}-{mode}"
                    folder.mkdir()
                    (folder / "pitwall-shard-manifest.json").write_text(json.dumps(
                        dict(profile=profile, mode=mode, bundle="bundle")))
            def screening_rows(folder):
                fps = 25 if folder.name.endswith("25") else 50
                rows = [row(1, proof=f"atlas{fps}", atlasFrames="0"),
                    row(2, proof=f"atlas{fps}"),
                    row(3, proof=f"atlas{fps}", instancedFrames="100",
                        videoSubmitted1x="660", videoSubmitted15x="330")]
                for r in rows:
                    r.update(flowSchema="1",fixtureSha256="a"*64)
                    for phase in ("1x","15x"):
                        for k,v in dict(Fresh=300,LayoutRepeat=0,PendingRepeat=0,Deferred=0,NoImage=0,Unavailable=0,
                                        LongGaps=0,MaxGapNs=40000000,TailNs=20000000,MinHz=60,MaxHz=60).items():
                            r["flow"+k+phase]=str(v)
                return rows
            # Use the real comparison code to verify both shard sets are read.
            with patch("hud_deep_proof.verify"), patch("hud_deep_proof.read_rows", side_effect=screening_rows):
                selection = select(root, "parallel", "source")
            self.assertEqual(12, len(selection["decisions"]))
            self.assertEqual(4, sum(d["status"] == "SHORTLIST_FOR_REPEAT_ONLY" for d in selection["decisions"]))
            self.assertEqual(8, sum(d["status"] == "NO_ACTIVE_SCREENING_CANDIDATE" for d in selection["decisions"]))
            for profile in ("phone31", "tv31-lowram"):
                for fps in (25, 50):
                    jobs = [j for j in selection["include"] if j["profile_id"] == profile and j["source_fps"] == fps]
                    self.assertEqual({"repeat", "thermal", "endurance"}, {j["kind"] for j in jobs})
                    self.assertEqual(f"surface{fps}", next(j for j in jobs if j["kind"] == "endurance")["family"])
                    self.assertEqual(1, next(j for j in jobs if j["kind"] == "endurance")["chosen"])
            self.assertEqual(len(selection["include"]), len({j["id"] for j in selection["include"]}))

    def test_exploratory_screen_still_gets_six_block_repeat_job(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for profile in ("phone31", "tv31-lowram"):
                folder = root / profile
                folder.mkdir()
                (folder / "pitwall-shard-manifest.json").write_text(json.dumps(
                    dict(profile=profile, mode="hud-map50", bundle="bundle")))
            with patch("hud_deep_proof.verify"), patch("hud_deep_proof.read_rows", return_value=[]), \
                    patch("hud_deep_proof.compare", return_value=[comparison(fps=50, speed1=9)]):
                result = select(root, "parallel", "source")
            exploratory = [d for d in result["decisions"] if d["status"] == "EXPLORATORY_REPEAT_NO_SCREENING_GAIN"]
            self.assertEqual(2, len(exploratory))
            self.assertEqual(2, sum(j["kind"] == "repeat" for j in result["include"]))

    def test_six_counterbalanced_blocks_use_matching_atlas_control_at_both_rates(self):
        for fps in (25, 50):
            with self.subTest(fps=fps), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                for block in range(1, 7):
                    (root / f"block-{block}.txt").write_text("OK (1 test)\n")
                    order = (2, 3) if block % 2 else (3, 2)
                    (root / f"block-{block}.log").write_text("".join(trial_line(fps, block, t) for t in order))
                job = dict(kind="repeat", family=f"atlas{fps}", scope="MAP", chosen=3, source_fps=fps)
                self.assertEqual(2, control_trial(job["family"], 3))
                groups = rows_for(root, job)
                self.assertEqual(6, len(groups))
                self.assertIn("NOT_A_WIN", summarize(groups, job)["conclusion"])
                (root / "block-1.log").write_text(trial_line(fps, 1, 2, fixture_fps=50 if fps == 25 else 25) +
                    trial_line(fps, 1, 3))
                with self.assertRaisesRegex(ValueError, "wrong deep fixture"):
                    rows_for(root, job)

    def test_repeat_rejects_wrong_order_and_missing_block(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for block in range(1, 7):
                (root / f"block-{block}.txt").write_text("OK (1 test)\n")
                (root / f"block-{block}.log").write_text(trial_line(25, block, 2) + trial_line(25, block, 3))
            job = dict(kind="repeat", family="atlas25", scope="MAP", chosen=3, source_fps=25)
            with self.assertRaisesRegex(ValueError, "candidate/order"):
                rows_for(root, job)
            (root / "block-6.log").unlink()
            with self.assertRaisesRegex(ValueError, "block inventory"):
                rows_for(root, job)

    def test_combined_engine_control_is_native(self):
        self.assertEqual(4,control_trial("coord25",3))
        self.assertEqual(4,control_trial("coord50",3))
        self.assertEqual(1,control_trial("coord50",2))
        flags=dict(atlasRequested="true",instancingRequested="true",damageRequested="false",coordinatedRequested="true",hints="false",rawRequested="false",swappyRequested="false",fineTower="true",mapBackend="GLES",towerBackend="GLES")
        validate_requested_candidate(flags,"coord50",3)
        with self.assertRaisesRegex(ValueError,"candidate request"):
            validate_requested_candidate(dict(flags,fineTower="false"),"coord50",3)
        native=dict(flags,atlasRequested="false",instancingRequested="false",coordinatedRequested="false",fineTower="false",mapBackend="NATIVE",towerBackend="NATIVE")
        validate_requested_candidate(native,"coord50",4)

    def test_candidate_identity_is_not_inferred_from_positive_counters(self):
        row25 = dict(atlasRequested="true", instancingRequested="false", damageRequested="false",
            coordinatedRequested="false", hints="false", rawRequested="false", swappyRequested="false", fineTower="false")
        validate_requested_candidate(row25, "atlas25", 2)
        with self.assertRaisesRegex(ValueError, "candidate request"):
            validate_requested_candidate(row25, "atlas25", 3)
        with self.assertRaisesRegex(ValueError, "panel request"):
            validate_requested_candidate(dict(panelStrategy="1"), "surface25", 3)
        with self.assertRaisesRegex(ValueError, "raw request"):
            validate_requested_candidate(dict(fullRawRequested="true", combinedRaw="false"), "raw50", 3)
        validate_requested_candidate(dict(fullRawRequested="true", combinedRaw="true"), "raw50", 3)

    def test_repeated_gain_cannot_hide_peak_or_single_block_regression(self):
        def parsed(fps, block, trial):
            import re
            return dict(re.findall(r"(\w+)=([^\s]+)",trial_line(fps,block,trial).splitlines()[0]))
        job=dict(kind="repeat",family="atlas25",scope="MAP",chosen=3,source_fps=25)
        groups=[]
        for block in range(1,7):
            control=parsed(25,block,2)
            candidate=parsed(25,block,3)
            candidate["videoSubmitted1x"]="630"
            candidate["videoSubmitted15x"]="330"
            groups.append([control,candidate])
        summary=summarize(groups,job)
        self.assertTrue(summary["repeated_no_regression_gain"])
        self.assertEqual("NOT_ESTABLISHED",summary["physical_acceptance"])
        groups[0][1]["peakPssKiB"]="130000"
        summary=summarize(groups,job)
        self.assertFalse(summary["repeated_no_regression_gain"])
        self.assertEqual(["peak_pss_kib"],summary["regression_blocks"][0]["metrics"])
        groups[0][1]["peakPssKiB"]="120000"
        groups[1][1]["videoSubmitted15x"]="299"
        summary=summarize(groups,job)
        self.assertFalse(summary["repeated_no_regression_gain"])
        self.assertIn("submitted_15x_per_s",summary["regression_blocks"][0]["metrics"])
        groups[1][1]["videoSubmitted15x"]="330"
        groups[2][1]["displayHz"]="120"
        summary=summarize(groups,job)
        self.assertFalse(summary["display_rate_matched"])
        self.assertFalse(summary["repeated_no_regression_gain"])

    def test_scheduling_runs_long_thermal_first_without_changing_selection(self):
        from hud_deep_proof import schedule
        jobs=[dict(id=k,kind=k,source_fps=50,profile_id="phone31") for k in ("endurance","repeat","thermal")]
        self.assertEqual(["thermal","repeat","endurance"],[j["id"] for j in schedule(jobs)])
        self.assertEqual(["endurance","repeat","thermal"],[j["id"] for j in jobs])

    def test_thermal_execution_plan_splits_only_complete_pairs(self):
        from hud_deep_proof import execution_plan
        jobs=[dict(id=k,kind=k,source_fps=50,profile_id="phone31") for k in ("endurance","repeat","thermal")]
        parts=execution_plan(jobs)
        self.assertEqual(4,len(parts))
        self.assertEqual([("thermal-block1",[1]),("thermal-block2",[2])],[(p["id"],p["blocks"]) for p in parts if p["kind"]=="thermal"])
        self.assertEqual([1,2,3,4,5,6],next(p["blocks"] for p in parts if p["kind"]=="repeat"))
        self.assertEqual([0],next(p["blocks"] for p in parts if p["kind"]=="endurance"))
        self.assertEqual([p["logical_id"] for p in parts[:2]],["thermal","thermal"])

    def test_finish_requires_all_exact_thermal_parts_and_rejects_tampering(self):
        from hud_deep_proof import execution_plan, finish, seal
        job=dict(id="phone31-thermal-map-25",kind="thermal",family="atlas25",scope="MAP",chosen=5,source_fps=25,profile_id="phone31")
        from emulator_shards import digest
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);bundle=root/"bundle";bundle.write_bytes(b"exact")
            selection=dict(source="source",bundle=digest(bundle),include=[job],decisions=[])
            plan=root/"selection.json";plan.write_text(json.dumps(selection))
            output=root/"out.json"
            with patch("hud_deep_proof.select",return_value=selection),patch("hud_deep_proof.rows_for",side_effect=lambda root,job,blocks: [[b] for b in blocks]),patch("hud_deep_proof.validate_guest",return_value=["phone31"]),patch("hud_deep_proof.summarize",side_effect=lambda groups,job:dict(groups=groups)):
                dirs=[]
                for part in execution_plan([job]):
                    folder=root/("hud-deep-"+part["id"]);folder.mkdir();dirs.append(folder)
                    for ext in ("txt","log"):(folder/f"block-{part['blocks'][0]}.{ext}").write_text(ext)
                    seal(folder,plan,part["id"],bundle)
                finish(root,plan,root,"parallel","source",output)
                d=json.loads(output.read_text())["results"][job["id"]]
                self.assertEqual([[1],[2]],d["groups"])
                manifest=dirs[1]/"deep-manifest.json"
                saved=manifest.read_text();manifest.unlink()
                with self.assertRaisesRegex(ValueError,"missing deep proof"):finish(root,plan,root,"parallel","source",output)
                manifest.write_text(saved)
                tampered=json.loads(saved);tampered["part"]["blocks"]=[1];manifest.write_text(json.dumps(tampered))
                with self.assertRaisesRegex(ValueError,"unexpected/duplicate"):finish(root,plan,root,"parallel","source",output)
                manifest.write_text(saved)
                (dirs[1]/"block-2.log").write_text("changed")
                with self.assertRaisesRegex(ValueError,"digest mismatch"):finish(root,plan,root,"parallel","source",output)

    def test_subset_parser_requires_exact_files_and_rejects_failed_footer(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)
            job=dict(kind="thermal")
            (root/"block-1.txt").write_text("OK (1 test)\nFAILURES!!!\n")
            (root/"block-1.log").write_text("")
            with self.assertRaisesRegex(ValueError,"footer"):rows_for(root,job,[1])
            with self.assertRaisesRegex(ValueError,"block inventory"):rows_for(root,job)
            with self.assertRaisesRegex(ValueError,"block selection"):rows_for(root,job,[3])

    def test_early_thermal_inventory_is_fixed_and_disjoint(self):
        from hud_deep_proof import execution_plan, thermal_jobs, thermal_selection
        from emulator_shards import digest
        jobs=thermal_jobs()
        self.assertEqual(4,len(jobs))
        self.assertEqual({(p,f) for p in ("phone31","tv31-lowram") for f in (25,50)},
                         {(j["profile_id"],j["source_fps"]) for j in jobs})
        self.assertTrue(all(j["chosen"]==5 and j["scope"]=="MAP" and j["family"]==f"atlas{j['source_fps']}" for j in jobs))
        parts=execution_plan(jobs)
        self.assertEqual(8,len(parts))
        with tempfile.TemporaryDirectory() as tmp:
            bundle=Path(tmp)/"bundle";bundle.write_bytes(b"exact")
            selection=thermal_selection("source",bundle)
            self.assertEqual(jobs,selection["include"])
            self.assertEqual(digest(bundle),selection["bundle"])
            self.assertEqual("source",selection["source"])
        workflow=(Path(__file__).resolve().parents[1]/".github/workflows/android-debug-apk.yml").read_text()
        self.assertIn("hud_thermal_matrix: ${{ steps.test_matrix.outputs.hud_thermal_matrix }}",workflow)
        early=workflow.split("  hud_thermal:\n",1)[1].split("  hud_select:\n",1)[0]
        self.assertIn("needs: [build, native_kernel_checks]",early)
        self.assertNotIn("needs: [build, hud_select]",early)
        self.assertIn('test "$THERMAL_RESULT" = success',workflow)
