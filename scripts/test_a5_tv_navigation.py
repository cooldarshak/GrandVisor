from unittest import TestCase

from a5_tv_navigation import summarize, timing


def trace(message):
    return f"12-24 00:00:00.000 42 42 I GrandVisorTvInput: {message}"


class TvNavigationReportTest(TestCase):
    def test_tail_percentiles_keep_an_uncommon_stall_visible(self):
        self.assertEqual(timing([2] * 98 + [640, 710]), {
            "samples": 100, "p50": 2, "p95": 2, "p99": 640,
        })
        self.assertEqual(timing([]), {"samples": 0, "p50": None, "p95": None, "p99": None})

    def test_dispatch_includes_input_queue_and_reports_missing_focus(self):
        initial = trace("TV_KEY id=1 route=picker code=20 queuedMs=24 dispatchUs=28000 handled=true repeat=0")
        report = summarize([
            initial,
            trace("TV_FOCUS owner=Picker camera nearbyKey=1 sinceKeyUs=22000"),
            trace("TV_KEY id=2 route=picker code=20 queuedMs=2 dispatchUs=2000 handled=false repeat=0"),
            trace("TV_KEY id=3 route=picker code=20 queuedMs=32 dispatchUs=18000 handled=true repeat=4"),
            initial,
        ])
        first, repeat = report["keys"]
        self.assertEqual(report["physicalPresentation"], "UNVERIFIED")
        self.assertEqual(first["input"], "INITIAL_PRESS")
        self.assertEqual(first["keyEventToDispatchReturnMs"], {"samples": 2, "p50": 28, "p95": 52, "p99": 52})
        self.assertEqual(first["keyEventToNearbyFocusMs"]["p99"], 46)
        self.assertEqual(first["keysWithoutNearbyFocus"], 1)
        self.assertEqual(repeat["input"], "SAMPLED_HELD_REPEAT")
        self.assertEqual(repeat["keyEventToDispatchReturnMs"]["p99"], 50)
        self.assertEqual(repeat["keysWithoutNearbyFocus"], 1)
