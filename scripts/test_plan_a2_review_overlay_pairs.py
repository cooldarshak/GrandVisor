import copy
import json
from pathlib import Path
import tempfile
import unittest
from plan_a2_qualification import digest
from plan_a2_review_overlay_pairs import review

class ReviewTests(unittest.TestCase):
    def test_actual_export_binding_and_unknown(self):
        report=dict(kind="A2_OBSERVER_AA",sourceSha="a"*40,apkSha256="b"*64,device="test",
                    run=9,orderSeed=9,networkRouteStable=True,restoredOriginalSelectionAndVisualMode=True,
                    result="COMPLETE",cells=[],observerEffects={"pairs":[dict(pair=i,status="MATCHED_INTERNAL_ONLY") for i in range(3)]})
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);witnesses=[]
            for i in range(6):
                detail=i%2==1;start=1_000_000_000+i*2_000_000_000;end=start+1_000_000_000
                row=dict(cell=f"cell-{i}",block=i//2,detailedObserver=detail,cpuMs=1210 if detail else 1200,
                         durationMs=1000,qualification="QUALIFIED_INTERNAL",feeds=4,map=True,tower=True,routeEvidence="local",displayEvidence="60",
                         thermal=1,playbackSpeed=1.0,targetMeasurementStartMs=3000,requestedWindowMs=1000)
                report["cells"].append(row)
                raw=dict(row,windowStartMonoNs=start,windowEndMonoNs=end,a2Summary=row)
                file=root/f"raw-{i}.json"
                file.write_text(json.dumps(dict(kind="OVERLAY_CPU_WINDOW",window=raw,
                    **{k:report[k] for k in ("sourceSha","apkSha256","device","run","orderSeed")})))
                video=root/f"video-{i}.test";video.write_text(f"synth fixture {i}")
                witnesses.append(dict(cell=row["cell"],windowArtifact=file.name,windowSha256=digest(file),
                    videoArtifact=video.name,videoSha256=digest(video),scopeSha256="c"*64,physicalDeviceTag="same",
                    windowStartMonoNs=start,windowEndMonoNs=end,pictureVerdict="CORRECT_MOVING"))
            from plan_a31_confirmation import calibrate
            for w in witnesses:
                w["bootEpochTag"]="session-1"
            source=root/"aa.json"
            source.write_text(json.dumps(report))
            metrics={"samples":[{"thermalStatus":1}],"observerCalibration":{
                "report":source.name,"reportSha256":digest(source),"witnesses":witnesses}}
            arm=dict(appSourceSha="a"*40,apkSha256="b"*64,scopeSha256="c"*64,physicalDeviceTag="same",
                     bootEpochTag="session-1",startMonotonicNs=20_000_000_000)
            cell=dict(feeds=4,speed=1.0,overlays="BOTH")
            result=calibrate(metrics,arm,cell,root)
            self.assertAlmostEqual(1.0,result["maxPoints"])
            self.assertEqual(3,len(result["signedPoints"]))
            for change in (dict(physicalDeviceTag="different"),dict(startMonotonicNs=0),
                           dict(bootEpochTag="other"),dict(appSourceSha="0"*40)):
                with self.assertRaises(ValueError):
                    calibrate(metrics,dict(arm,**change),cell,root)
            with self.assertRaises(ValueError):
                calibrate(metrics,arm,dict(cell,overlays="OFF"),root)
            value=review(report,witnesses,root)
            self.assertAlmostEqual(1.0,value["reviewedObserverMaxAbsCpuPercentagePoints"])
            self.assertEqual("OWNER_REVIEW_REQUIRED",value["physicalAcceptance"])
            self.assertEqual("MATCHED",value["externalCampaignScope"])
            self.assertIsNone(review(report,witnesses[:-1],root)["reviewedObserverMaxAbsCpuPercentagePoints"])
            altered=copy.deepcopy(witnesses);altered[0]["pictureVerdict"]="UNKNOWN"
            self.assertIsNone(review(report,altered,root)["reviewedObserverMaxAbsCpuPercentagePoints"])
            altered=copy.deepcopy(witnesses);altered[0]["windowEndMonoNs"]+=1
            with self.assertRaises(ValueError):review(report,altered,root)
            altered=copy.deepcopy(witnesses);altered[0]["videoArtifact"]=altered[1]["videoArtifact"];altered[0]["videoSha256"]=altered[1]["videoSha256"]
            with self.assertRaises(ValueError):review(report,altered,root)
            # A raw window must not also appear as another arm's video, in
            # either receipt order. The role names cannot bypass deduplication.
            for raw_index,video_index in ((0,1),(1,0)):
                altered=copy.deepcopy(witnesses)
                altered[video_index]["videoArtifact"]=altered[raw_index]["windowArtifact"]
                altered[video_index]["videoSha256"]=altered[raw_index]["windowSha256"]
                with self.assertRaisesRegex(ValueError,"capture reused"):
                    review(report,altered,root)
            # Both arms match each other, but an entire later block has been
            # captured on a different physical workload/device. No aggregate.
            for key,value in (("scopeSha256","d"*64),("physicalDeviceTag","different")):
                altered=copy.deepcopy(witnesses)
                for witness in altered[2:4]:witness[key]=value
                cross_block=review(report,altered,root)
                self.assertEqual("MISMATCH",cross_block["externalCampaignScope"])
                self.assertIsNone(cross_block["reviewedObserverMaxAbsCpuPercentagePoints"])
                self.assertTrue(all(pair["status"]=="EXTERNAL_CAMPAIGN_SCOPE_MISMATCH" for pair in cross_block["pairs"]))
                self.assertTrue(all("cpuDeltaPercentagePoints" not in pair for pair in cross_block["pairs"]))
            changed=copy.deepcopy(report);changed["networkRouteStable"]=False
            self.assertIsNone(review(changed,witnesses,root)["reviewedObserverMaxAbsCpuPercentagePoints"])
            changed=copy.deepcopy(report);changed["cells"][0]["cpuMs"]+=1
            with self.assertRaises(ValueError):review(changed,witnesses,root)
