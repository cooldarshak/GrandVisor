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
