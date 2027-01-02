import json
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from a11_qualification import summarize


class RouteEvidence(unittest.TestCase):
    def session(self, serial=1, route="PHONE", include_clock=True, bad=False):
        remote = route != "PHONE"
        output = dict(route=route, secure=False, live=False, remote=remote)
        steps = ("COLD", "RANGE", "METADATA", "PREPARED", "INDEXED", "ORDINARY", "GRID", "MANUAL", "DIRECTOR")
        suite = dict(**output, id=serial, surface="MOBILE", state="FINISHED", sampleWarnings=0, interruptions=0,
                     steps=[dict(step=phase, status="OBSERVED") for phase in steps])
        picks = [dict(controller="PICKER", coldCamera=True, missing="MASTER", history="UNSEEN_IN_EPOCH",
                      prepMs=0, category="FRESH_NETWORK", verified=True, steady=True, qualification="VERIFIED",
                      motionMs=699, withPreparationMs=699, motionClock="CHOICE_TO_CONFIRMED_MOTION") for _ in range(10)]
        if bad:
            picks[-1]["motionMs"] = picks[-1]["withPreparationMs"] = 700
        run = dict(**output, run=serial, mode="OBSERVE", picks=picks)
        lines = ["A7_SUITE "+json.dumps(suite), "A7_EXPERIMENT "+json.dumps(run)]
        if include_clock:
            lines.append("A7_SESSION reason=SAMPLE drops=0 outputBreaks=0 underruns=0 audioErrors=0 videoEvents=0 "
                         "audioEvents=0 betweenDrops=0 betweenBreaks=0 betweenUnderruns=0 unknown=0 bufferingSamples=0 "
                         "decoderMismatchSamples=0 notPlayingSamples=0 inaudibleSamples=0 clockMissing=0 clockFaults=0")
        return "\n".join(lines)

    def test_no_sender_pass_and_no_pooling(self):
        with TemporaryDirectory() as work:
            paths = []
            for i in range(4):
                path = Path(work) / str(i)
                path.write_text(self.session(i, "GOOGLE" if i==0 else "PHONE", bad=i==3))
                paths.append(path)
            data = summarize(paths + paths)
            self.assertEqual(4, data["duplicateOrAmbiguous"])
            self.assertEqual(4, len(data["cells"]))
            for cell in data["cells"]:
                self.assertFalse(cell["allObservedColdUnder700"])
                self.assertEqual(cell["route"]=="PHONE" and cell["controller"]=="PICKER",cell["sampleMinimum"])

    def test_missing_continuity_does_not_pass(self):
        with TemporaryDirectory() as work:
            path = Path(work) / "sample"
            path.write_text(self.session(include_clock=False))
            self.assertFalse(any(r["allObservedColdUnder700"] for r in summarize([path])["cells"]))

    def test_numeric_protection_or_live_flags_do_not_enter_a_physical_cell(self):
        with TemporaryDirectory() as work:
            path = Path(work) / "sample"
            suite, experiment, continuity = self.session().splitlines()
            for field in ("secure", "live"):
                record = json.loads(experiment.split(" ", 1)[1])
                record[field] = 0
                path.write_text("\n".join((suite, "A7_EXPERIMENT " + json.dumps(record), continuity)))
                picker = next(row for row in summarize([path])["cells"] if row["controller"] == "PICKER")
                self.assertEqual(0, picker["cold"]["moving"])

    def test_timing_requires_the_clock_for_the_controller(self):
        with TemporaryDirectory() as work:
            path = Path(work) / "sample"
            wrong = self.session().replace("CHOICE_TO_CONFIRMED_MOTION", "DETECTION_TO_CONFIRMED_MOTION")
            path.write_text(wrong)
            picker = next(row for row in summarize([path])["cells"] if row["controller"] == "PICKER")
            self.assertEqual(10, picker["cold"]["attempts"])
            self.assertEqual(0, picker["cold"]["moving"])
            path.write_text(wrong.replace('"PICKER"', '"DIRECTOR"'))
            director = next(row for row in summarize([path])["cells"] if row["controller"] == "DIRECTOR")
            self.assertEqual(10, director["cold"]["moving"])

    def test_owner_probes_cannot_count_as_natural_picker(self):
        with TemporaryDirectory() as work:
            path = Path(work) / "sample"
            for arm in ("COLD", "METADATA", "ORDINARY"):
                path.write_text(self.session().replace('"mode": "OBSERVE"', '"mode": "OBSERVE", "ownerProbe": "'+arm+'"'))
                self.assertTrue(all(row["sessionsWithCold"] == 0 for row in summarize([path])["cells"]))

    def test_missing_cells_and_impossible_owner_remain_open(self):
        ledger = summarize([])["ledger"]
        self.assertEqual(24, len(ledger))
        self.assertTrue(all(r["timingPending"] == ["PICKER", "DIRECTOR"] for r in ledger))
        with TemporaryDirectory() as work:
            path = Path(work) / "sample"
            path.write_text(self.session().replace('"surface": "MOBILE"', '"surface": "TV"'))
            self.assertEqual(1, summarize([path])["duplicateOrAmbiguous"])
