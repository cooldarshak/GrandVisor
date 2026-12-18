import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

from plan_a31_taps import retained_motion, audit, audit_exports, tap, launches, picker_publication, picker_delivery


class ManualActions(unittest.TestCase):
    def test_retained_windows_require_distinct_ids_and_real_advances(self):
        def read(**feeds):
            return retained_motion(dict(retainedEglByFeed=feeds),["main","board"])
        sample=dict(tileId=1,advancingPairs=2,confirmedSegments=1,lastAdvancingMs=180,longestObservedGapMs=130)
        self.assertEqual("UNOBSERVED",read()["state"])
        self.assertEqual(1,read(main=sample)["over100ms"])
        unknown=dict(tileId=2,advancingPairs=0,confirmedSegments=0)
        self.assertEqual("PARTIAL",read(main=sample,board=unknown)["state"])
        self.assertEqual("INVALID",read(main=sample,board=sample)["state"])
        for change in (dict(advancingPairs=True),dict(confirmedSegments=3),dict(lastAdvancingMs=50)):
            self.assertEqual("INVALID",read(main=dict(sample,**change))["state"])

    def test_picker_transfer_needs_matching_owner_group_and_valid_byte_count(self):
        receipt=dict(scope="EXACT_PROMOTED_PICKER_RECEIPT",cacheEpoch=1,receipt=3,fragments=1,preparedFragment=True)
        output=dict(scope="VERIFIED_GROUP_CACHE_PUBLICATION",cacheEpoch=1,receipt=3,bytes=4096,
                    group=4,productionEpoch=0,atlasSession=7,nativeOutput=True,sourceIndex=1)
        trace=dict(warmedMetadataConsumption=receipt,requestedSources=["a","b"],
                   cameraPreparation=[dict(group=4,outcome="READY")])
        self.assertEqual("TRANSFER_WITHOUT_PUBLICATION",picker_publication(trace)["state"])
        for key,value in (("cacheEpoch",True),("bytes",0),("sourceIndex",2),("receipt",4),
                          ("group",3),("nativeOutput","true"),("productionEpoch",-1)):
            row = picker_publication(dict(trace,verifiedPickerOutput=dict(output,**{key:value})))
            self.assertNotIn("inputBytes",row)
        trace["verifiedPickerOutput"]=output
        self.assertEqual(4096,picker_publication(trace)["inputBytes"])
        output["nativeOutput"]=False
        self.assertEqual("VERIFIED_REFERENCE_GROUP",picker_publication(trace)["state"])

    def test_delivery_binds_the_winning_reader_after_contention_and_retry(self):
        publication = dict(receipt=3,cacheEpoch=5,atlasSession=7,productionEpoch=0,group=9,
                           sourceIndex=1,bytes=500,publication=10,outputBytes=2000,action=1,tapMonotonicNs=10)
        read = dict(publication,scope="COMPLETE_LOCAL_MEDIA3_READ",reader=2,deliveryEpoch=1,
                    readBytes=2000,requestNs=100,leaseNs=300000100,completeNs=302000100)
        trace = dict(id=1,tapMonotonicNs=10,actionStages=dict(action=1,startMonotonicNs=10),
                     outputCallbacksAfter=dict(monoNs=400000100),outcome="MOVING_REQUESTED_ATLAS",
                     requestedSources=["a","b"],cameraQueue=dict(group=9),
                     cameraPreparation=[dict(group=8,outcome="BOUNDARY_MOVED"),dict(group=9,outcome="READY")],
                     warmedMetadataConsumption=dict(scope="EXACT_PROMOTED_PICKER_RECEIPT",cacheEpoch=5,
                                                    receipt=3,fragments=1,preparedFragment=True),
                     verifiedPickerOutput=dict(publication,nativeOutput=True,scope="VERIFIED_GROUP_CACHE_PUBLICATION"),
                     pickerDelivery=read)
        report = picker_delivery(trace)
        self.assertEqual((500,2000,300,2,2),tuple(report[k] for k in
            ("warmedInputBytes","composedReadBytes","leaseWaitMs","readMs","reader")))
        for key in publication:
            self.assertNotIn("composedReadBytes",picker_delivery(dict(trace,pickerDelivery=dict(read,**{key:99}))))
        for fault in [dict(reader=0),dict(readBytes=1999),dict(deliveryEpoch=-1),dict(requestNs=0),
                      dict(leaseNs=99),dict(completeNs=500000000),dict(reader=True)]:
            self.assertNotIn("composedReadBytes",picker_delivery(dict(trace,pickerDelivery=dict(read,**fault))))
        for fault in [dict(id=2),dict(pickerDelivery=None),dict(outcome="SUPERSEDED"),dict(outcome="PLAYBACK_STOPPED"),
                      dict(cameraQueue=dict(group=8)),dict(actionStages={})]:
            self.assertNotIn("composedReadBytes",picker_delivery(dict(trace,**fault)))

    def test_superseded_and_stale_never_disappear_or_imply_motion(self):
        row=dict(id=5,tapMonotonicNs=10,outcome="SUPERSEDED",requestedSources=["one","two"],
                 outputCallbacksAfter=dict(monoNs=20000000),
                 actionStages=dict(action=5,startMonotonicNs=10,spans=[
                     dict(stage="CODEC",result="COMPLETE",beginNs=10,endNs=10000000)]),
                 cameraPreparation=[dict(beginFromIntentUs=2000,elapsedUs=1000,outcome="READY")])
        self.assertEqual(7,tap(row)["preparedToCodecMs"])
        row["cameraPreparation"][0]["group"]=42
        row["cameraQueue"]=dict(group=42,armedFromTapNs=4000000,claimFromTapNs=5000000,
                                openedFromTapNs=6000000,submittedFromTapNs=9000000)
        self.assertEqual(3,tap(row)["queueMs"]["openToSubmission"])
        row["cameraQueue"]["openedFromTapNs"]=3000000
        self.assertEqual("BAD_CLOCK",tap(row)["queueIssue"])
        self.assertIsNone(tap(row)["motionMs"])
        self.assertIsNone(tap(dict(row,id=9))["codecMs"])
        self.assertIsNone(tap(dict(row,outputCallbacksAfter=dict(monoNs=9)))["codecMs"])
        duplicate=audit([row,row])
        self.assertEqual((2,0),(duplicate["total"],duplicate["withCodec"]))
        row.update(hasMovingRequestedEglEdge=True,firstMovingRequestedAtlasEglMs=13,
                   firstMovingFrameByFeed={"one":dict(tapToEglMs=11)})
        self.assertIsNone(tap(row)["motionMs"])
        row["firstMovingFrameByFeed"]["two"]=dict(tapToEglMs=14)
        self.assertIsNone(tap(row)["motionMs"])
        row.update(firstMovingCodecEpoch=1,firstMovingAtlasGeneration=8,firstMovingCodecPtsUs=200,
                   qualifiedEglFrames=2,eglMotionEvidence="MATCHED_ATLAS_MOTION")
        for item in row["firstMovingFrameByFeed"].values():
            item.update(atlasGeneration=8,programmePtsUs=200)
        self.assertEqual(14,tap(row)["motionMs"])
        item["atlasGeneration"]=7
        self.assertIsNone(tap(row)["motionMs"])
        report=audit([dict(row,actionStages=42),dict(id=[]),{}])
        self.assertEqual((3,0),(report["total"],report["withMotion"]))

    def test_build_1195_start_without_terminal_and_resume_refusal(self):
        def event(i,phase,ms=10):
            return dict(request=str(i),action="COMPLETE" if i<5 else "REMAINING",
                        tapElapsedMs=10,eventElapsedMs=ms,phase=phase)
        rows = [event(i,"STARTING") for i in range(5)]
        rows += [r for i in (5,6) for r in (event(i,"CHECKING"),event(i,"BLOCKED",1100))]
        self.assertEqual({"NO_TERMINAL_EVENT":5,"BLOCKED":2},launches(rows)["states"])
        rows += [event(0,"RUNNING",12),event(0,"FINISHED",15)]
        self.assertEqual("FINISHED",launches(rows)["attempts"][0]["state"])
        for bad in (event(0,"FINISHED",16),event(1,"RUNNING",9),event(2,"FINISHED"),event(5,"STARTING")):
            self.assertEqual(1,launches(rows+[bad])["states"]["INVALID_SEQUENCE"])

    def test_overlapping_archive_copies_preserve_one_completed_admission_and_tap(self):
        def event(phase, time):
            return "PLAN_A22_ADMISSION " + json.dumps(dict(request="example", action="QUALIFICATION_REMAINING",
                tapElapsedMs=10, eventElapsedMs=time, phase=phase)) + "\n"

        row = dict(id=2, tapMonotonicNs=100, requestedSources=["main"], outcome="PLAYBACK_STOPPED",
                   actionStages=dict(action=2, startMonotonicNs=100), outputCallbacksAfter=dict(monoNs=200))
        rejection = 'A31_PICKER_INPUT {"result":"TOUCH_CANCELLED"}\n'
        first = event("CHECKING", 10) + event("STARTING", 11) + event("RUNNING", 11)
        second = "SELECTION_RESULT " + json.dumps(row) + "\n" + rejection + event("FINISHED", 15)
        with TemporaryDirectory() as directory:
            log = Path(directory) / "capture.log"
            log.write_text(first + second)
            archived = Path(directory) / "capture.zip"
            with ZipFile(archived, "w") as export:
                export.writestr("segment-0.log", first)
                export.writestr("segment-1.log", second)
            for paths in ([log, archived], [archived, log]):
                summary = audit_exports(paths)
                self.assertEqual(1, summary["total"])
                self.assertEqual(6, summary["copiedRecordsRemoved"])
                self.assertEqual({"FINISHED": 1}, summary["launches"]["states"])
                self.assertEqual({"TOUCH_CANCELLED": 1}, summary["pickerRejections"]["counts"])

    def test_overlap_leaves_duplicate_events_in_one_export_and_conflicting_actions(self):
        line = 'SELECTION_RESULT {"id":1,"tapMonotonicNs":10}\n'
        conflict = 'SELECTION_RESULT {"id":1,"tapMonotonicNs":10,"outcome":"SUPERSEDED"}\n'
        with TemporaryDirectory() as directory:
            log = Path(directory) / "repeated.log"
            log.write_text(line * 2)
            archived = Path(directory) / "capture.zip"
            with ZipFile(archived, "w") as export:
                export.writestr("capture.log", line + conflict)
            summary = audit_exports([log, archived])
            self.assertEqual(1, summary["copiedRecordsRemoved"])
            self.assertEqual(["DUPLICATE_ACTION"] * 3, [r["reason"] for r in summary["actions"]])

    def test_direct_codec_observation_keeps_handler_and_physical_evidence_distinct(self):
        row = dict(id=1, tapMonotonicNs=2_000_000, requestedSources=["main"],
                   actionStages=dict(action=1, startMonotonicNs=2_000_000),
                   input=dict(source="NON_POINTER_BUTTON_ACTIVATION", result="ACCEPTED", handlerNs=1_000_000),
                   outputCallbacksAfter=dict(monoNs=50_000_000), scope="DIRECT_CODEC_CALLBACK_NOT_PHYSICAL",
                   outcome="DIRECT_CODEC_FRAME_PIXEL_TIMING_UNVERIFIED",
                   firstRequestedDirectCodecCallbackMs=12.5, firstRequestedDirectCodecRenderElapsedMs=11,
                   directOutputOwner=1, directOutputFrameSerial=2, directOutputSurfaceGeneration=1,
                   directOutputSeekSerial=0)
        result = tap(row)
        self.assertEqual(12.5, result["directCodecFrameMs"])
        self.assertEqual(13.5, result["input"]["handlerToDirectCodecCallbackMs"])
        self.assertIsNone(result["motionMs"])
        self.assertEqual("UNVERIFIED", result["physicalPresentation"])
        for invalid in (dict(directOutputOwner=0), dict(directOutputFrameSerial=False),
                        dict(firstRequestedDirectCodecCallbackMs=60), dict(firstRequestedDirectCodecRenderElapsedMs=-1),
                        dict(scope="UNKNOWN"), dict(outcome="PLAYBACK_STOPPED"), dict(requestedSources=["main", "board"])):
            result = tap(dict(row, **invalid))
            self.assertIsNone(result["directCodecFrameMs"])
            self.assertNotIn("handlerToDirectCodecCallbackMs", result["input"])
