import unittest
from analyze_pitwall_queue_ownership import analyze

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

    def test_missing_not_zero(self):
        data = analyze([])
        self.assertIsNone(data["peak_graphics_kb"])
        self.assertIsNone(data["peak_graphics_with_no_scene_kb"])
        self.assertEqual(data["queues"], [])
