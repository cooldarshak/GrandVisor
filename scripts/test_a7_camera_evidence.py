import json
import unittest
from a7_camera_evidence import report


class CameraEvidenceTest(unittest.TestCase):
    def test_ambiguous_and_unconfirmed_stay_in_denominator(self):
        def row(known, category, ms, steady):
            return "SELECTION_RESULT " + json.dumps({
                "outcome": "MOVING_REQUESTED_ATLAS" if ms is not None else "CANCELLED",
                "switchTiming": {"atIntent":{"incomingCount":1,"incomingAlreadyInstalled":known},
                                 "boundaries":[{"stage":"INTENT","minimumWaitMs":700}]},
                "a7":{"category":category,"confirmedMs":ms,"continuityObserved":steady}})
        out = report([row(1,"MOVING",55,True), row(0,"UNVERIFIED",70,True),
                      row(0,"FRESH_NETWORK",700,True),row(0,"FRESH_NETWORK",250,False),
                      row(0,"UNVERIFIED",None,True)])
        self.assertEqual(out["groups"]["absent"]["attempts"],4)
        self.assertEqual(out["groups"]["absent"]["unconfirmed"],1)
        self.assertEqual(out["groups"]["verifiedNetwork"]["under700Continuous"],0)
        self.assertEqual(out["groups"]["verifiedNetwork"]["under1000Continuous"],1)
        self.assertEqual(out["groups"]["verifiedNetwork"]["firstUnreadAtOrAfter700"],2)
        self.assertIsNone(out["observedSessionFlags"])

    def test_session_counters_are_cumulative_and_keep_unknowns(self):
        out = report(["A7_SESSION reason=SAMPLE betweenDrops=1"]*2 +
                     ["A7_TRIALS planned=4 attempted=3 confirmed=2 fresh=1 under700Continuous=0 under1000Continuous=1"])
        self.assertEqual(out["observedSessionFlags"],["betweenDrops","missingFields"])
        self.assertEqual(out["phoneCheck"]["attempted"],3)
