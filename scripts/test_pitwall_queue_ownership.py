import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
import zipfile
from analyze_pitwall_queue_ownership import analyze, capture_lines

class QueueOwnershipTest(unittest.TestCase):
    def test_classified_repeats_count_only_events_after_first_raw_line(self):
        queue = ("12-20 08:01:22.250 123 9 E BufferQueueProducer: [SurfaceTexture](id:a,api:3,p:1,c:2) "
                 "dequeueBuffer: waitForFreeSlotThenRelock: timeout. dequeuedCount: 2, acquiredCount: 1, ")
        poll = queue + "mDequeueTimeout: 0"
        timed = queue + "mDequeueTimeout=1000000"
        report = analyze([
            poll, "BUFFER_QUEUE_TIMEOUT repeats=4 kind=NONBLOCKING_REFUSAL physicalPresentation=NOT_MEASURED last=" + poll,
            timed, "BUFFER_QUEUE_TIMEOUT repeats=2 kind=TIMED_DEQUEUE physicalPresentation=NOT_MEASURED last=" + timed,
        ], active_seconds=10)
        row, = report["queues"]
        self.assertEqual(123, row["pid"])
        self.assertEqual(8, row["events"])
        self.assertEqual(5, row["nonblocking"])
        self.assertEqual(3, row["configured_wait_events"])
        self.assertEqual(0.8, row["events_per_active_second"])
        self.assertEqual(0.5, row["nonblocking_per_active_second"])

    def test_pid_and_producer_boundaries(self):
        def line(pid, text):
            return f"12-20 08:01:22.250 {pid} 9 I {text}"
        q = "BufferQueueProducer: [SurfaceTexture](id:a,api:3,p:1,c:1) waitForFreeSlotThenRelock dequeuedCount: 2, acquiredCount: 1, mDequeueTimeout: 0"
        report = analyze([line(3,q),line(4,q),line(4,q.replace("p:1","p:2")),
                          line(3,"GRAPHICS_OWNER_EVENT owner=7 event=CREATE"),
                          line(4,"GRAPHICS_OWNER_EVENT owner=7 event=RELEASE"),
                          line(4,"codecEpoch=3 codecBackwardPts=1 codecReorderedMatches=2")])
        self.assertEqual(3,len(report["queues"]))
        self.assertEqual(1,report["owners_at_end"])
        self.assertEqual(1,report["unmatched_releases"])
        self.assertEqual(4,report["timestamp_windows"][0]["pid"])

    def test_nonblocking_refusals_and_owner_retirement(self):
        q = "BufferQueueProducer: [SurfaceTexture-1](id:a,api:3,p:1,c:1) dequeueBuffer: waitForFreeSlotThenRelock: timeout. dequeuedCount: 21, acquiredCount: 1, mDequeueTimeout: 0"
        data = analyze([q, "BUFFER_QUEUE_TIMEOUT repeats=3 last=" + q,
            "GRAPHICS_OWNER_EVENT owner=1 event=CREATE contexts=2 decoderTextures=1",
            "platformGraphicsKiB=310000 sceneGraphicsOwners=1",
            "SCENE_ASYNC_FENCE_WAIT waits=4 maxNs=8000000",
            "SCENE_DECODER_INGRESS notifications=250 coalesced=0",
            "GRAPHICS_OWNER_EVENT owner=1 event=RELEASE contexts=0 decoderTextures=0",
            "platformGraphicsKiB=0 sceneGraphicsOwners=0"])
        self.assertEqual(data["queues"][0]["events"], 4)
        self.assertEqual(data["queues"][0]["nonblocking"], 4)
        self.assertEqual(data["queues"][0]["max_dequeued"], 21)
        self.assertEqual(data["owners_at_end"], 0)
        self.assertEqual(data["egl_context_peak"], 2)
        self.assertEqual(data["peak_graphics_kb"], 310000)
        self.assertEqual(data["peak_graphics_with_no_scene_kb"], 0)
        self.assertEqual(data["vendor_allocation_bytes"], "NOT_MEASURED")
    def test_normalized_events_are_not_measured_stall_time(self):
        q = "BufferQueueProducer: [SurfaceTexture-1](id:a,api:3,p:1,c:1) waitForFreeSlotThenRelock dequeuedCount: 21, acquiredCount: 1, mDequeueTimeout: "
        row = analyze([q + "0", q + "1000000"], 10)["queues"][0]
        self.assertEqual(0.2, row["events_per_active_second"])
        self.assertEqual(0.1, row["nonblocking_per_active_second"])
        self.assertEqual(1, row["configured_wait_events"])
        self.assertEqual("NOT_MEASURED", row["actual_stall_duration_ns"])
        self.assertIsNone(analyze([q + "0"])["queues"][0]["events_per_active_second"])
        with self.assertRaises(ValueError):
            analyze([], 0)

    def test_rotated_capture_keeps_nested_names_and_balances_owners(self):
        prefix = "12-22 09:43:30.948 2846 3604 E "
        label = "2afae01 SurfaceView[example/MainActivity]@0#1(BLAST Consumer)1"
        queue = prefix + f"BufferQueueProducer: [{label}](id:abc,api:3,p:2846,c:2846) "
        poll = queue + ("dequeueBuffer: waitForFreeSlotThenRelock: timeout. "
                        "dequeuedCount: 21, acquiredCount: 2, mDequeueTimeout: 0")
        create = prefix + "App: GRAPHICS_OWNER_EVENT owner=7 event=CREATE contexts=1"
        release = prefix + "App: GRAPHICS_OWNER_EVENT owner=7 event=RELEASE"
        first = "\n".join([create, poll, poll, queue + "detachBuffer: slot 3 is not owned by the producer"])
        second = "\n".join([poll, queue + "cancelBuffer: slot 2 is not owned by the producer", release])
        with TemporaryDirectory() as directory:
            path = Path(directory) / "benchmark.zip"
            with zipfile.ZipFile(path, "w") as arc:
                arc.writestr("pitwall-02.log.txt", second)
                arc.writestr("logs/pitwall-01.log.txt", first)
                arc.writestr("unrelated.json", release)
            result = analyze(capture_lines([path]))
            paths = [Path(directory) / name for name in ("first.log", "second.log")]
            for part, content in zip(paths, (first, second)):
                part.write_text(content)
            self.assertEqual(result, analyze(capture_lines(paths)))
        row, = result["queues"]
        self.assertEqual(label, row["name"])
        self.assertEqual(2, row["nonblocking"])
        self.assertEqual(0, row["configured_wait_events"])
        slot, = result["slot_ownership_messages"]
        self.assertEqual(1, slot["detachBuffer"])
        self.assertEqual(1, slot["cancelBuffer"])
        self.assertEqual(1, result["owner_creates"])
        self.assertEqual(1, result["owner_releases"])
        self.assertEqual(0, result["owners_at_end"])
        self.assertEqual(0, result["unmatched_releases"])

    def test_dead_vsync_warning_and_exception_are_one_post(self):
        handler = "Handler (android.view.Choreographer$FrameHandler) {cafe} sending message to a Handler on a dead thread"
        with TemporaryDirectory() as directory:
            path = Path(directory) / "fixture.log"
            path.write_text("\n".join([
                "12-22 23:13:26.145 31591 32542 I PitwallPlayback: CODEC_OWNER_RETIRED generation=6 role=audio",
                f"12-22 23:13:26.162 31591 32542 W LegacyMessageQueue: {handler}",
                f"12-22 23:13:26.162 31591 32542 W LegacyMessageQueue: java.lang.IllegalStateException: {handler}",
                f"12-22 23:13:26.162 31591 32577 W LegacyMessageQueue: {handler}",
            ]))
            same, other = analyze(capture_lines([path]))["dead_handler_posts"]
        self.assertEqual(2, same["lines"])
        self.assertEqual("android.view.Choreographer$FrameHandler", same["handler_class"])
        self.assertEqual({"generation": "6", "role": "audio", "elapsed_ms": 17},
                         same["nearby_retirement_on_posting_thread"])
        self.assertIsNone(other["nearby_retirement_on_posting_thread"])

    def test_native_overlap_keeps_raw_ownership_messages_separate(self):
        frame = ("SCENE_NATIVE_QUEUE scope=PROCESS_LOG_ORDER terminalOverlap=3 playbackOverlap=1 "
                 "unclassified=0 releasePlaceholder=2 nativeFree=4 nativeAcquired=0 "
                 "nativeStale=0 terminalStale=0 clientInvalidReturns=0")
        with TemporaryDirectory() as directory:
            path = Path(directory) / "fixture.log"
            path.write_text("\n".join([frame, frame, frame.replace("nativeFree=4", "nativeFree=unknown")]))
            result = analyze(capture_lines([path]))
        evidence = result["native_queue_log_overlap"]
        self.assertEqual(2, evidence["valid_windows"])
        self.assertEqual(1, evidence["invalid_windows"])
        self.assertEqual(6, evidence["counts"]["terminalOverlap"])
        self.assertEqual(2, evidence["counts"]["playbackOverlap"])
        self.assertEqual("UNKNOWN", evidence["native_slot_to_client_index"])
        self.assertFalse(result["slot_ownership_messages"])
        self.assertIsNone(analyze([])["native_queue_log_overlap"]["counts"])

    def test_empty_zip_is_not_clean_evidence(self):
        with TemporaryDirectory() as directory:
            path = Path(directory) / "empty.zip"
            with zipfile.ZipFile(path, "w") as arc:
                arc.writestr("summary.json", "{}")
            with self.assertRaisesRegex(ValueError, "No device logs"):
                analyze(capture_lines([path]))

    def test_missing_not_zero(self):
        data = analyze([])
        self.assertIsNone(data["peak_graphics_kb"])
        self.assertIsNone(data["peak_graphics_with_no_scene_kb"])
        self.assertEqual(data["queues"], [])
