import unittest
from collections import Counter
from pathlib import Path
import tempfile
import json
from unittest.mock import patch
import subprocess
import rust_feed_benchmark as b

class RustFeedBenchmarkTest(unittest.TestCase):
    def test_exact_cartesian_screen_inventory(self):
        jobs=b.matrix()["include"]
        self.assertLessEqual(len(jobs),256)
        self.assertEqual(len(jobs),len({j["id"] for j in jobs}))
        screens=[j for j in jobs if j["kind"]=="screen"]
        self.assertEqual(128,len(screens))
        self.assertEqual({(p,f,n,s) for p in b.PROOF_PROFILES for f in (25,50) for n in range(1,9) for s in b.SCOPES},
                         {(j["profile_id"],j["fps"],j["feeds"],j["scope"]) for j in screens})
        for j in screens:
            self.assertEqual({v["id"] for v in b.SPEC["variants"] if j["scope"] in v["scopes"]},{c["variant"] for c in b.cases(j)})
    def test_focused_keeps_every_feed_scope_and_rate(self):
        jobs=b.matrix("focused")["include"]
        screens=[j for j in jobs if j["kind"]=="screen" and not j.get("focused_extra")]
        self.assertEqual(128,len(screens))
        self.assertEqual({(p,f,n,s) for p in b.PROOF_PROFILES for f in (25,50) for n in range(1,9) for s in b.SCOPES},
                         {(j["profile_id"],j["fps"],j["feeds"],j["scope"]) for j in screens})
        self.assertEqual(562,sum(len(b.cases(j)) for j in jobs))
        for j in jobs:
            names={c["variant"] for c in b.cases(j)}
            self.assertIn("off" if j["scope"]=="OFF" else j.get("control_variant","compose"),names)
            if j["kind"]=="screen" and not j.get("focused_extra") and j["scope"]!="OFF" and (j["fps"]==50 or j["feeds"] in (1,4,8)):
                self.assertTrue({"native","engine"}<=names)
            self.assertTrue(all(b.phase_ms(j,t)==10000 for t in b.cases(j)))
        for profile in b.PROOF_PROFILES:
            profile_jobs=[j for j in jobs if j["profile_id"]==profile]
            self.assertEqual(set(b.VARIANTS),{c["variant"] for j in profile_jobs for c in b.cases(j)})
            for count in (4,8):
                heavy=[j for j in profile_jobs if j["fps"]==50 and j["feeds"]==count and j["scope"]=="BOTH" and j["kind"]=="screen"]
                self.assertEqual({v["id"] for v in b.VARIANTS.values() if "BOTH" in v["scopes"] and (count==8 or v.get("map","TRACK")=="TRACK")},
                                 {c["variant"] for j in heavy for c in b.cases(j)})
        for j in jobs:
            if j.get("focused_extra"):
                self.assertLessEqual(len(b.cases(j)),9)
                self.assertEqual(1,len({b.VARIANTS[c["variant"]].get("map","TRACK") for c in b.cases(j)}))

    def test_scope_and_compatible_feature_pairs(self):
        for v in b.VARIANTS.values():
            self.assertFalse(v.get("damage") and v.get("swappy"))
            if v.get("combinedRaw"):self.assertEqual(["BOTH"],v["scopes"])
            if v.get("fullRaw"):self.assertEqual("TRACK",v.get("map","TRACK"))
            if v.get("instancing"):self.assertTrue(v.get("atlas"))
        for prefix in ("engine","engine_raw_markers","engine_raw_full","engine_raw_combined"):
            for suffix in ("","_adpf","_damage","_damage_adpf","_swappy","_swappy_adpf"):
                self.assertIn(prefix+suffix,b.VARIANTS)
        self.assertEqual(6,len([v for v in b.VARIANTS if v.startswith("hybrid_")]))
    def test_counterbalanced_repeats_and_8_feed_soaks(self):
        jobs=b.matrix()["include"]
        repeat=[j for j in jobs if j["kind"]=="repeat"]
        self.assertEqual(36,len(repeat))
        for j in repeat:
            cases=b.cases(j)
            self.assertEqual(12,len(cases))
            for block in range(1,7):
                self.assertEqual(["native","engine"] if block%2 else ["engine","native"],[c["variant"] for c in cases if c["block"]==block])
        soak=[j for j in jobs if j["kind"]=="endurance"]
        self.assertEqual(16,len(soak))
        self.assertTrue(all(j["feeds"]==8 and all(c["runKind"]=="endurance" for c in b.cases(j)) for j in soak))
    def test_no_unsupported_candidate_promotion(self):
        v=b.VARIANTS["engine_swappy"]
        row=dict(overlaySwaps="100",atlasFrames="100",atlasFallbackFrames="0",instancedFrames="100",damagedFrames="0",swappyFrames="50",hintedFrames="0",fineFrames="40",coordinatedTicks="100",sharedTicks="50")
        state,issues=b.activation(row,v,"BOTH")
        self.assertEqual("PARTIAL_OR_UNSUPPORTED",state)
        self.assertIn("SWAPPY_PARTIAL_OR_UNSUPPORTED",issues)
        row["swappyFrames"]="100"
        self.assertEqual("ACTIVE_COMBINATION",b.activation(row,v,"BOTH")[0])
    def test_missing_matrix_is_reported_not_passed(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);out=root/"summary"
            self.assertFalse(b.report(root,"source",out))
            result=json.loads((out/"summary.json").read_text())
            self.assertEqual(result["planned_cases"],result["counts"]["MISSING"])
            self.assertEqual(len(b.matrix()["include"]),result["planned_shards"])
    def test_actual_device_path_and_guard_not_precomposed(self):
        root=b.ROOT
        fixture=(root/"app/src/androidTest/java/app/grandvisor/RustFeedBenchmarkFixture.kt").read_text()
        bench=(root/"app/src/androidTest/java/app/grandvisor/OverlayProductionComparisonAndroidTest.kt").read_text()
        self.assertIn("HevcArchiveVodSession(CmafHttpReader(FileDataSource.Factory()),inputs",fixture)
        self.assertIn("session.enableColdProbe",fixture)
        self.assertIn("session.nativeStitchingDecision.actual==NativeStitchingSelection.Route.RUST",fixture)
        self.assertIn("DashMediaSource.Factory(archive.dataSourceFactory())",fixture)
        self.assertIn("check(!created)",fixture)
        self.assertIn("Parallel decoders forbidden",bench)
        self.assertIn("if(!feedProof||scope!=OverlayScope.OFF)Fixture",bench)
        self.assertIn("if (historyProof && scope.tower)",bench)
        self.assertIn("assertEquals(100,seeks)",bench)
        self.assertIn('"endurance"->300_000L',bench)
        self.assertIn("swappyActivity=swappyActivity", (root/"app/src/main/java/app/grandvisor/OverlayRawMarkerView.kt").read_text())

    def test_valid_raw_evidence_and_reject_fallback(self):
        job=next(j for j in b.matrix()["include"] if j["kind"]=="screen" and j["feeds"]==2 and j["scope"]=="BOTH")
        case=next(c for c in b.cases(job) if c["variant"]=="engine")
        v=b.VARIANTS["engine"];sha="a"*64
        ident=dict(feeds=2,quality=job["quality"],fps=job["fps"])
        mem={k:0 for k in b.REQUIRED_MEM};mem["pssKiB"]=100;mem["nativeEngineOwnedRunning"]=0
        def line(tag,**kw):return tag+" "+" ".join(f"{k}={v}" for k,v in kw.items())
        overlay=dict(proof=f"feeds{job['fps']}",scope="BOTH",sourceFps=job["fps"],map="TRACK",mapBackend=v["mapBackend"],towerBackend=v["towerBackend"],fixtureSha256=sha,fixture="test",correlationOwned="true",flowSchema=1,seeks=0,panelStrategy=0,fineTower="true",overlaySwaps=10,atlasFrames=10,atlasFallbackFrames=0,instancedFrames=10,fineFrames=5,coordinatedTicks=10,sharedTicks=5,damagedFrames=0,swappyFrames=0,hintedFrames=0,pssBeforeKiB=100,pssAfterKiB=100,peakPssKiB=100,cpuMs=100,elapsedMs=60000)
        for k,flag in {"atlasRequested":"atlas","instancingRequested":"instancing","damageRequested":"damage","coordinatedRequested":"coordinated","hints":"hints","rawRequested":"raw","swappyRequested":"swappy","fullRawRequested":"fullRaw","combinedRaw":"combinedRaw"}.items():overlay[k]=b.truth(v.get(flag))
        for phase in ("1x","15x"):
            overlay["videoPhase"+phase+"Ms"]=30000
            for key in ("videoSubmitted","videoCodecCallbacks","flowFresh","latch","flowMaxGapNs","flowLongGaps","flowTailNs"):overlay[key+phase]=10
        rows=[line("FEED_BASELINE",case="engine",**ident,**mem),line("FEED_SOURCE_READY",**ident,distinct=2,fixtureSha256=sha,route="RUST")]
        for phase in ("1x","15x"):
            rows.extend([line("FEED_PHASE_BEGIN",speed=phase),line("ARCHIVE_VOD_SEGMENT",actualStitcher="RUST",archiveStorage="NATIVE_FRAGMENT")])
            rows.extend(line("FEED_SAMPLE",**mem) for _ in range(6))
            rows.append(line("FEED_PHASE_END",speed=phase))
        rows.extend([line("FEED_RESULT",**ident,case="engine",scope="BOTH",kind="screen",fixtureSha256=sha,windows=2,distinctSources=2,players=1,peakDecoders=1,activeDecoders=1,decoderInitializations=1,decoderReleases=0,hardware="false",decoder="c2.android.hevc.decoder",startupMs=100,decoderStartupMs=100,gcCount=0,gcMs=0,bufferingMs=0,bufferEpisodes=0,droppedEvents=0,sourceWidth=1024,sourceHeight=576,atlasWidth=2048,atlasHeight=576),line("PitwallOverlayTrial",**overlay),line("FEED_RETIRED",case="engine",**ident,activeDecoders=0,decoderInitializations=1,decoderReleases=1,**mem)])
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp);(path/(case["id"]+".txt")).write_text("OK (1 test)\n")
            log=path/(case["id"]+".log");valid="\n".join(rows);log.write_text(valid)
            self.assertEqual("ACTIVE_COMBINATION",b.parse_case(path,job,case)["activation"])
            for field in ("nativeEngineOwnedRunning","nativeEngineReservedBytes","nativeFragmentLiveCapacityBytes"):
                prefix,sep,terminal=valid.rpartition("FEED_RETIRED")
                self.assertTrue(sep)
                for value in ("1","UNAVAILABLE"):
                    log.write_text(prefix+sep+terminal.replace(field+"=0",field+"="+value))
                    with self.assertRaises(ValueError):b.parse_case(path,job,case)
            for old,new in (("actualStitcher=RUST","actualStitcher=JVM"),("peakDecoders=1","peakDecoders=2"),("distinctSources=2","distinctSources=1"),("FEED_PHASE_END speed=15x","FEED_PHASE_END speed=1x"),("fixtureSha256="+sha,"fixtureSha256="+"b"*64),("pssKiB=100","missingPss=100")):
                log.write_text(valid.replace(old,new,1))
                with self.assertRaises((ValueError,KeyError)):b.parse_case(path,job,case)

class EmulatorRecoveryTests(unittest.TestCase):
    def test_recovery_disabled_for_physical_and_non_ci(self):
        with patch.dict(b.os.environ,{"GITHUB_ACTIONS":"true","PITWALL_CI_EMULATOR_RECOVERY":"1"},clear=True):
            self.assertTrue(b.ci_recovery_enabled())
            self.assertFalse(b.ci_recovery_enabled(True))
        with patch.dict(b.os.environ,{},clear=True):
            self.assertFalse(b.ci_recovery_enabled())

    def test_console_alive_or_adb_alive_is_not_confirmed_loss(self):
        with patch.object(b.socket,"create_connection"),patch.object(b,"adb") as adb:
            self.assertFalse(b.emulator_gone())
            adb.assert_not_called()
        with patch.object(b.socket,"create_connection",side_effect=ConnectionRefusedError),patch.object(b,"adb",return_value="device"):
            self.assertFalse(b.emulator_gone())
        with patch.object(b.socket,"create_connection",side_effect=ConnectionRefusedError),patch.object(b,"adb",side_effect=subprocess.TimeoutExpired("adb",5)),patch.object(b.time,"sleep"):
            self.assertTrue(b.emulator_gone())

    def test_confirmed_loss_reruns_entire_group_and_archives_raw(self):
        with tempfile.TemporaryDirectory() as tmp,patch.object(b,"ci_recovery_enabled",return_value=True),patch.object(b,"emulator_gone",side_effect=[False,True,False]),patch.object(b,"restart_ci_emulator") as restart:
            out=Path(tmp)
            attempts=[]
            def execute(job,path,source,bundle,physical,hz,prepared,reset):
                attempts.append((prepared,reset))
                if len(attempts)==1:
                    (path/"case.txt").write_text("partial")
                    (path/"shard.json").write_text(json.dumps({"records":[{"status":"PASS"},{"status":"FAIL","infrastructure":"EMULATOR_TRANSPORT_LOST"}]}))
                    raise b.EmulatorTransportLost("gone")
                self.assertFalse((path/"shard.json").exists())
                return True
            with patch.object(b,"_run_job",side_effect=execute):
                self.assertTrue(b.run_job({"id":"case"},out,"source","bundle",prepared=True,reset_packages=True))
            self.assertEqual([(True,True),(False,True)],attempts)
            self.assertEqual(["partial"],[p.read_text() for p in out.glob("previous-attempts/*/case.txt")])
            restart.assert_called_once()

    def test_real_failure_not_retried_after_transport_loss(self):
        with tempfile.TemporaryDirectory() as tmp,patch.object(b,"ci_recovery_enabled",return_value=True),patch.object(b,"emulator_gone",side_effect=[False,True]),patch.object(b,"restart_ci_emulator") as restart:
            out=Path(tmp)
            (out/"shard.json").write_text(json.dumps({"records":[{"status":"FAIL","error":"assertion"}]}))
            with patch.object(b,"_run_job",side_effect=b.EmulatorTransportLost("gone")) as execute:
                self.assertFalse(b.run_job({"id":"case"},out,"source","bundle"))
                execute.assert_called_once()
            self.assertEqual("FAIL",json.loads((out/"shard.json").read_text())["records"][0]["status"])
            restart.assert_called_once()

    def test_repeated_loss_stops_worker(self):
        with tempfile.TemporaryDirectory() as tmp,patch.object(b,"ci_recovery_enabled",return_value=True),patch.object(b,"emulator_gone",return_value=True),patch.object(b,"restart_ci_emulator") as restart:
            with self.assertRaises(b.EmulatorRecoveryExhausted):
                b.run_job({"id":"case"},tmp,"source","bundle")
            restart.assert_called_once()

    def test_online_failure_is_not_retried(self):
        with tempfile.TemporaryDirectory() as tmp,patch.object(b,"ci_recovery_enabled",return_value=True),patch.object(b,"emulator_gone",return_value=False),patch.object(b,"restart_ci_emulator") as restart,patch.object(b,"_run_job",return_value=False):
            self.assertFalse(b.run_job({"id":"case"},tmp,"source","bundle"))
            restart.assert_not_called()

class RepairInventoryTests(unittest.TestCase):
    def test_repair_is_exact_focused_subset_not_full_research(self):
        full=b.matrix("focused")["include"]
        repair=b.matrix("repair")["include"]
        self.assertEqual(list(b.REPAIR_IDS),[j["id"] for j in repair])
        self.assertEqual(15,len(repair))
        self.assertTrue(all(j in full for j in repair))
        self.assertEqual(562,sum(len(b.cases(j)) for j in full))
        self.assertIn("tv31-lowram-sd576-50fps-7feed-map-screen",b.REPAIR_IDS)
        self.assertTrue(all(j["tier"]=="focused" for j in repair))
    def test_empty_repair_report_stays_failed_and_explicit(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)
            self.assertFalse(b.report(root,"source",root/"summary","repair"))
            report=json.loads((root/"summary"/"summary.json").read_text())
            self.assertEqual("TARGETED_CI_REPAIR_ONLY_NOT_DECISION_EVIDENCE",report["qualification"])
            self.assertEqual(report["planned_cases"],report["counts"]["MISSING"])


class BufferedPlaybackTests(unittest.TestCase):
    def proof(self):
        prefix=[dict(actualStitcher="RUST",archiveStorage="NATIVE_FRAGMENT",epoch="0",
                     atlasSession="1",number=str(i),durationMs="1000") for i in range(35)]
        seek=[dict(targetMs="0",segment="0",epoch="1")]
        end=dict(case="native",speed="1x",positionMs="11412",bufferedMs="23588")
        job=dict(feeds=7);case=dict(variant="native",runKind="screen")
        return prefix,seek,end,job,case,10000,True

    def test_buffered_playback_is_not_live_publication(self):
        result=b.buffered_1x_evidence(*self.proof())
        self.assertEqual(b.BUFFERED_1X,result["qualification"])
        self.assertEqual(35000,result["published_prefix_ms"])
        self.assertEqual(23588,result["remaining_buffer_ms"])
        self.assertEqual(b.BUFFERED_1X,b.publication_label({},{"publication_qualification":b.BUFFERED_1X}))

    def test_reject_missing_prefix_wrong_route_seek_stall_or_endurance(self):
        mutations=[
            lambda x:x[0].pop(5),
            lambda x:x[0][5].update(actualStitcher="JVM"),
            lambda x:x[0][5].update(archiveStorage="HEAP"),
            lambda x:x[0][5].update(atlasSession="2"),
            lambda x:x[1][0].update(targetMs="1"),
            lambda x:x[2].update(bufferedMs="0"),
            lambda x:x[2].update(positionMs="500"),
            lambda x:x[2].update(bufferedMs="23589"),
            lambda x:x[4].update(runKind="endurance"),
            lambda x:x[3].update(feeds=1),
        ]
        for change in mutations:
            args=list(self.proof());change(args)
            with self.assertRaises(ValueError):b.buffered_1x_evidence(*args)
        args=list(self.proof());args[-1]=False
        with self.assertRaises(ValueError):b.buffered_1x_evidence(*args)
