import hashlib
import tempfile
import unittest
import zipfile
from pathlib import Path

from validate_pitwall_memory_release import metadata, extract_bundle, require_matrix, verify_capture_binding, require_capture_bindings, evaluate_atlas_trial
from pitwall_memory_gate import FIELDS


class PhysicalMemoryReleaseTest(unittest.TestCase):
    def test_pinned_evidence_metadata_and_duplicate_rejection(self):
        body = ("Memory baseline debug run: 913\nMemory baseline commit: " + "a"*40 +
                "\nMemory evidence asset ID: 123\nMemory evidence SHA256: " + "b"*64)
        self.assertEqual("913", metadata(body)["baseline_run"])
        for invalid in (body + "\nMemory evidence asset ID: 456", body.replace("123", "https://example.com")):
            with self.assertRaises(ValueError):
                metadata(invalid)

    def test_archive_traversal_rejected(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            bundle = root / "evidence.zip"
            with zipfile.ZipFile(bundle, "w") as archive:
                archive.writestr("../outside", "not allowed")
            with self.assertRaises(ValueError):
                extract_bundle(bundle, root / "safe")


    def test_raw_capture_binding_rejects_identity_clock_and_profile_mismatch(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            digest = "a"*64
            def write(name, contents):
                data = contents.encode()
                (root/name).write_bytes(data)
                return {"path": name, "sha256": hashlib.sha256(data).hexdigest()}
            capture = ("label=case1\nmode=memory\npackage=app.grandvisor\npid=42\n"
                "key=pitwall-case1-42\nstart_epoch=100\nstart_uptime_ms=1000\n"
                "start_status=UNPROFILED\nstop_status=UNPROFILED\nend_pid=42\n"
                "end_epoch=1000\nend_uptime_ms=900000\nexport_status=0\n")
            binding = dict(version=1, shell_manifest=write("shell.txt", capture),
                uptime_start=write("up-start.txt","1.00 1.00\n"),
                uptime_end=write("up-end.txt","900.00 1.00\n"),
                firmware=write("firmware.txt","firmware\n"),device_model=write("model.txt","SM-S908E\n"),
                apk_start=write("apk-start.txt",digest+"  /data/app/base.apk\n"),
                apk_end=write("apk-end.txt",digest+"  /data/app/base.apk\n"))
            rows = "\n".join("GC_PROCESS_MEMORY uptimeMs=%d pid=42 %s" %
                (ms," ".join(k+"=0" for k in FIELDS)) for ms in (1000, 40000, 640000, 800000))
            run = dict(pid=42, apk_sha256=digest, scenario=dict(firmware="firmware",device="SM-S908E"),
                idle_ms=[1000,31000],active_ms=[40000,640000],terminal_stop_ms=650000,
                memory_log=write("app.log",rows),capture_binding=binding)
            self.assertEqual(verify_capture_binding(run,root),binding["shell_manifest"]["sha256"])
            with self.assertRaisesRegex(ValueError,"Reused raw capture"):
                require_capture_bindings({"pairs":[{"baseline":run,"candidate":run}]},root)
            for bad in (dict(run,apk_sha256="b"*64),dict(run,pid=43),dict(run,terminal_stop_ms=800000),
                        dict(run,scenario=dict(firmware="other",device="SM-S908E")),
                        dict(run,capture_binding=None)):
                with self.assertRaises(ValueError):
                    verify_capture_binding(bad,root)
            for replacement in ("mode=native","end_pid=43","end_uptime_ms=899000","start_status=DETACHED"):
                key=replacement.split("=")[0]
                altered="\n".join(replacement if row.startswith(key+"=") else row for row in capture.splitlines())+"\n"
                binding["shell_manifest"]=write("shell.txt",altered)
                with self.assertRaises(ValueError):
                    verify_capture_binding(run,root)

    def test_geometry_trial_requires_raw_matched_source_and_codec_and_never_releases(self):
        # Synthetic unit data only; the production comparator requires actual
        # Android files and never promotes a geometry trial as a release.
        from test_pitwall_memory_gate import MemoryGateTest
        helper=MemoryGateTest()
        helper.setUp()
        self.addCleanup(helper.doCleanups)
        root=helper.root
        helper.scenario.update(selected_feed_ids=["main","a","b","c"],
                               selected_qualities=["1080p","540p","540p","540p"])
        manifest=helper.manifest()
        manifest.update(evidence_scope="PHYSICAL_ANDROID",
                        atlas_experiment={"variable":"coded_geometry","scope":"CLEAR_LOCAL_ONLY"})
        for i,pair in enumerate(manifest["pairs"]):
            for side,run in pair.items():
                candidate=side=="candidate"
                name=side+str(i)
                pid=run["pid"]
                h=run["apk_sha256"]
                write=lambda suffix,body: helper.evidence(name+suffix,body)
                capture=(f"label={name}\nmode=memory\npackage=app.grandvisor\npid={pid}\n"
                         f"key=pitwall-{name}-{pid}\nstart_epoch=100\nstart_uptime_ms=0\n"
                         f"start_status=UNPROFILED\nstop_status=UNPROFILED\nend_pid={pid}\n"
                         "end_epoch=1000\nend_uptime_ms=900000\nexport_status=0\n")
                run["capture_binding"]=dict(version=1,shell_manifest=write("-shell",capture),
                    uptime_start=write("-start","0.00 0.00\n"),uptime_end=write("-end","900.00 0.00\n"),
                    firmware=write("-firmware","firmware\n"),device_model=write("-model","SM-S908E\n"),
                    apk_start=write("-apk-start",h+"  /data/app/base.apk\n"),
                    apk_end=write("-apk-end",h+"  /data/app/base.apk\n"))
                geometry="128x128" if candidate else "256x128"
                area=16384 if candidate else 32768
                output=("a" if candidate else "b")*64
                source_sets=",".join("c"*64 for _ in range(4))
                source_geometry=",".join(f"{j}:64x64:64x64:64:1x1" for j in range(4))
                source_coding=",".join(f"{j}:1:120:8:8:1" for j in range(4))
                log=(f"=== PITWALL_CAPTURE id={pid}-123 segment=1 utc=2026-11-29T00:00:00Z uptimeMs=0 ===\n"
                     f"11-29 00:00:01.000 {pid} 43 I GrandVisorSingleDecoder: ARCHIVE_VOD_ATLAS "
                     f"feeds=4 cells=2x2 mixed=false decodedPixels={area} uniqueSourcePixels=16384 atlasExtraPixels={area-16384} "
                     f"atlasSession=1 atlasEpoch=0 atlasPublicationElapsedMs=31000 atlasCoded={geometry} atlasDisplay={geometry} "
                     f"atlasRate=50/1 sourceGeometry={source_geometry} sourceCoding={source_coding} "
                     f"atlasParameterSets={output} sourceParameterSets={source_sets}\n"
                     f"11-29 00:00:02.000 {pid} 43 I PitwallGraphics: CODEC_ATLAS_CONFIGURED atlasSession=1 "
                     f"atlasParameterSets={output} elapsedMs=35000 codec=codec canonical=codec hardware=true "
                     f"coded={geometry} configured={geometry} formatRate=50.0 surfaceId=123 protected=false "
                     "scope=ACTUAL_CREATED_CODEC_NOT_PRESENTATION\n")
                run.update(atlas_logs=[write("-atlas.log",log)],atlas_session=1,coded_geometry=geometry)
        report=evaluate_atlas_trial(manifest,root)
        self.assertEqual("DISTINCT_APK",report["trial_mode"])
        self.assertEqual("NOT_ELIGIBLE",report["physical_release"])
        self.assertEqual(0,report["issues"])
        self.assertEqual(3,report["routes"][0]["pairs"])
        first=manifest["pairs"][0]["candidate"]
        prior=first["coded_geometry"]
        first["coded_geometry"]="64x256"
        with self.assertRaisesRegex(ValueError,"actual selected hardware"):
            evaluate_atlas_trial(manifest,root)
        first["coded_geometry"]=prior
        logref=first["atlas_logs"][0]
        log=(root/logref["path"]).read_text()
        first["atlas_logs"]=[helper.evidence(logref["path"],log.replace("elapsedMs=35000","elapsedMs=30001").replace("atlasPublicationElapsedMs=31000","atlasPublicationElapsedMs=30001"))]
        # Equal timestamps at the beginning of a startup are legal; a
        # candidate from before the idle interval is not.
        first["atlas_logs"]=[helper.evidence(logref["path"],log.replace("elapsedMs=35000","elapsedMs=29000").replace("atlasPublicationElapsedMs=31000","atlasPublicationElapsedMs=28000"))]
        with self.assertRaisesRegex(ValueError,"startup interval"):
            evaluate_atlas_trial(manifest,root)

        # Same APK, warm ordinary playback on BOTH sides, then actual A/B
        # replacement. Keep separate capture/measurement evidence identities.
        first["atlas_logs"]=[helper.evidence(logref["path"],log)]
        import copy
        same=copy.deepcopy(manifest)
        same["candidate_commit"]=same["baseline_commit"]
        same["candidate_apk_sha256"]=same["baseline_apk_sha256"]
        for i,pair in enumerate(same["pairs"]):
            for side,run in pair.items():
                candidate=side=="candidate"
                run["commit"]=same["baseline_commit"]
                run["apk_sha256"]=same["baseline_apk_sha256"]
                for field in ("apk_start","apk_end"):
                    key=run["capture_binding"][field]["path"]
                    run["capture_binding"][field]=helper.evidence(key,run["apk_sha256"]+"  /data/app/base.apk\n")
                name=run["atlas_logs"][0]["path"]
                original=(root/name).read_text()
                lines=original.splitlines()
                warm_pub=lines[1].replace("mixed=false","mixed=false compactTrial=false")
                warm_codec=lines[2]
                if candidate:
                    warm_pub=(warm_pub.replace("128x128","256x128")
                              .replace("decodedPixels=16384","decodedPixels=32768")
                              .replace("atlasExtraPixels=0","atlasExtraPixels=16384")
                              .replace("atlasParameterSets="+"a"*64,"atlasParameterSets="+"b"*64))
                    warm_codec=(warm_codec.replace("128x128","256x128")
                                .replace("atlasParameterSets="+"a"*64,"atlasParameterSets="+"b"*64))
                # Fit two ordered startups inside the existing fixture's
                # idle-to-active interval. These are synthetic unit records.
                warm_pub=warm_pub.replace("atlasPublicationElapsedMs=31000","atlasPublicationElapsedMs=30500")
                warm_codec=warm_codec.replace("elapsedMs=35000","elapsedMs=31000")
                final_pub=lines[1].replace("atlasSession=1","atlasSession=2").replace(
                    "atlasPublicationElapsedMs=31000","atlasPublicationElapsedMs=32000").replace(
                    "mixed=false","mixed=false compactTrial="+str(candidate).lower())
                final_codec=lines[2].replace("atlasSession=1","atlasSession=2")
                run["atlas_session"]=2
                run["atlas_logs"]=[helper.evidence(name,"\n".join([lines[0],warm_pub,warm_codec,final_pub,final_codec])+"\n")]
        report=evaluate_atlas_trial(same,root)
        self.assertEqual("SAME_APK_AB",report["trial_mode"])
        self.assertEqual(0,report["issues"])
        self.assertEqual("NOT_ELIGIBLE",report["physical_release"])
        bad=same["pairs"][0]["candidate"]
        path=bad["atlas_logs"][0]["path"]
        body=(root/path).read_text()
        bad["atlas_logs"]=[helper.evidence(path,body.replace("compactTrial=true","compactTrial=false"))]
        with self.assertRaisesRegex(ValueError,"Actual compact A/B"):
            evaluate_atlas_trial(same,root)

    def test_incomplete_matrix_rejected(self):
        with self.assertRaisesRegex(ValueError, "Missing paired route"):
            require_matrix({"routes": []})

    def test_generic_multifeed_does_not_replace_eight_feed(self):
        routes = []
        for delivery in ("PHONE", "ANDROID_TV"):
            for mode in ("SINGLE", "MULTIPLE"):
                for protection in ("CLEAR_HEVC", "WIDEVINE_HEVC"):
                    routes.append({"delivery": delivery, "decoder_mode": mode,
                        "protection": protection, "device": "SM-S908E" if delivery == "PHONE" else "TCL",
                        "feed_count": 4, "overlay": "BOTH", "speed": 1})
        for delivery in ("GOOGLE_CAST", "PITWALL_CAST"):
            for screen in ("ON", "OFF"):
                for count in (1, 4):
                    routes.append({"delivery": delivery, "screen_state": screen,
                        "feed_count": count, "overlay": "BOTH", "protection": "CLEAR_HEVC",
                        "speed": 1})
        with self.assertRaisesRegex(ValueError, "Missing S22 separate paired 8-feed workload"):
            require_matrix({"routes": [{"scenario": r} for r in routes]})
