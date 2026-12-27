import json
from unittest import TestCase
from a6_report import analyze


class ReportTest(TestCase):
    def test_failures_cannot_improve_the_instant_rate(self):
        def row(outcome="MOVING_REQUESTED_ATLAS", decoders=1, fresh=True):
            return "SELECTION_RESULT " + json.dumps(dict(
                outcome=outcome, eglMotionEvidence="MATCHED_ATLAS_MOTION", hasMovingRequestedEglEdge=True,
                a6=dict(device="TV", controller="PICKER", fresh=fresh, decoders=decoders, speed=1,
                        applyToMotionMs=48, choiceToMotionMs=114)))
        results = analyze([row(),row("CANCELLED"),row(decoders=2),row(fresh=False),
                           "SELECTION_RESULT_SUMMARY {}", "SELECTION_RESULT {bad",
                           "A6_CAST_MOTION route=GOOGLE_BAKED revision=1 elapsedMs=610"])
        first, second = results["selections"]
        self.assertEqual((3,1),(first["attempts"],second["attempts"]))
        self.assertEqual(1,first["apply"]["within100Ms"])
        self.assertEqual(0,first["choice"]["within100Ms"])
        self.assertIsNone(first["apply"]["allAttemptsP95Ms"])
        self.assertEqual(48,first["apply"]["completedP95Ms"])
        self.assertEqual(1,results["excluded"]["malformed"])
        self.assertEqual(610,results["receivedOnly"]["GOOGLE_BAKED"]["completedMedianMs"])

    def test_camera_receipts_require_matching_epoch_event_and_driver_across_files(self):
        def entry(ms, text):
            return f"12-27 13:52:17.{ms:03} GrandVisorDirector: {text}"
        rows = [
            entry(90, "DIRECTOR_CAMERA_SUBMITTED view=BATTLE_PAIR driver=77 epoch=1 eventUtc=10"),
            entry(55, "DIRECTOR_VIEW_SUBMITTED view=BATTLE_PAIR drivers=43,77 epoch=2 eventUtc=10"),
            entry(45, "DIRECTOR_CAMERA_SUBMITTED view=BATTLE_PAIR driver=1 epoch=1 eventUtc=10"),
            entry(43, "DIRECTOR_CAMERA_SUBMITTED view=BATTLE_PAIR driver=43 epoch=1 eventUtc=11"),
            entry(44, "DIRECTOR_PIT_SUBMITTED driver=10 epoch=1 enteredUtc=7"),
            entry(30, "DIRECTOR_VIEW_DETECTED view=BATTLE_PAIR drivers=43,77 epoch=1 eventUtc=10"),
            entry(20, "DIRECTOR_VIEW_DETECTED view=BATTLE_PAIR drivers=43,77 epoch=2 eventUtc=10"),
            entry(10, "DIRECTOR_VIEW_DETECTED view=BATTLE_PAIR drivers=12,14 epoch=1 eventUtc=5"),
            entry(4, "DIRECTOR_PIT_REQUEST driver=10 epoch=1 enteredUtc=7"),
            entry(3, "CAMERA_PARALLEL driver=12 result=FINISHED resident=true"),
        ]
        result = analyze(rows + rows)["director"]
        self.assertEqual(3, result["detections"])
        self.assertEqual(dict(full=1, cameraOnly=1, noMatchingSubmission=1), result["receipts"])
        self.assertEqual(60, result["detectionToFirstSubmission"]["completedWorstMs"])
        self.assertEqual(2, result["detectionToFullSubmission"]["missing"])
        self.assertEqual(40, result["pitRequestToSubmission"]["completedMedianMs"])
        self.assertEqual(2, result["parallelPreparation"]["exactResidentAtFinish"])
