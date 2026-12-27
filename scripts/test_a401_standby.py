import tempfile
import unittest
from pathlib import Path

from scripts.a401_standby import analyze


class StandbyTest(unittest.TestCase):
    def analyze(self, rows):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "sample.txt"
            path.write_text("".join("HEVC_ARCHIVE_V1 event=" + row + "\n" for row in rows))
            return analyze([path])

    def example(self):
        rows = ["HLS_MASTER feed=10 formats=480x270/50/660000/700000/hvc1.1|640x360/50/2/2/avc1.1"]
        for atlas in (1, 2):
            key = f"atlas={atlas} epoch=1 group=4 "
            for lane in range(atlas):
                rows.append("SOURCE_FRAGMENT " + key + f"lane={lane} feed={10+lane} timingComplete=true "
                            "protected=false startUs=700 durationUs=320000 scale=1000 baseDts=1 "
                            "ticks=320 samples=8 syncIndexes=0,4 bytes=40000")
            rows.append("TILE_MAP " + key +
                        "coded=1920x544 cols=30,30 rows=17 ctb=32 gridMatches=true cells=0:0:0:0|" +
                        ("0:0:1:0" if atlas == 1 else "1:0:1:0"))
            rows.append("TILE_PAYLOAD " + key + "samples=8 perCellBytes=100,80 fillerIndexes=" +
                        ("1" if atlas == 1 else ""))
        return rows

    def test_reports_only_validated_geometry_and_aggregates(self):
        rows = self.example()
        summary = self.analyze(rows + rows)
        self.assertEqual("OFFLINE_GEOMETRY_ONLY", summary["scope"])
        self.assertEqual({"960x544":1}, summary["paddingShapes"])
        self.assertEqual(80, summary["paddingBytes"])
        self.assertEqual(1.0, summary["medianSecondaryMbps"])
        self.assertEqual(1, len(summary["sameGroupAlternatives"]))
        self.assertEqual({"480x270":1}, summary["advertisedHevcFeedCounts"])

    def test_advertised_variants_are_distinct_from_observed_clear_initializations(self):
        init = "HLS_INIT feed=10 entry=hvc1 size=960x540 errors=0 protected=false hvcC=1,0"
        rows = self.example() + [init, init, init.replace("errors=0", "errors=1").replace("10", "12"),
                                 init.replace("false", "true").replace("10", "13")]
        report = self.analyze(rows)
        self.assertEqual({"480x270": 1}, report["advertisedHevcFeedCounts"])
        self.assertEqual({"960x540": 1}, report["observedClearInitFeedCounts"])

    def test_never_match_unsafe_or_unverified_replacements(self):
        for old,new in (("group=4","group=5"), ("protected=false","protected=true"),
                        ("baseDts=1","baseDts=2"), ("gridMatches=true","gridMatches=false"),
                        ("100,80","99,80"), ("syncIndexes=0,4","syncIndexes=0"),
                        ("feed=10","feed=12"), ("1:0:1:0","1:0:0:0")):
            with self.subTest(old=old):
                rows = [row.replace(old,new) if "atlas=2" in row else row for row in self.example()]
                self.assertEqual([], self.analyze(rows)["sameGroupAlternatives"])

    def test_rejects_bad_indices_conflicts_and_incomplete_rows(self):
        rows = self.example()
        self.assertEqual([], self.analyze([r.replace("fillerIndexes=1","fillerIndexes=9") for r in rows])["sameGroupAlternatives"])
        self.assertEqual([], self.analyze(rows[:-1])["sameGroupAlternatives"])
        rows.append(rows[-1].replace("100,80","10,8"))
        self.assertEqual(1, self.analyze(rows)["conflictingGroups"])
        self.assertEqual([], self.analyze(rows)["sameGroupAlternatives"])
