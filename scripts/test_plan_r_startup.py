import unittest
from analyze_plan_r_startup import analyze
from summarize_plan_r_transport import summarize, SIZE, SHA

class StartupEvidenceTest(unittest.TestCase):
    def test_exact_composition_and_codec_sample_never_physical(self):
        prefix=lambda stamp,tag,body:f"12-06 09:03:{stamp} 123 123 I {tag}: {body}"
        lines=[
            prefix("18.000","GrandVisorSingleDecoder","F1_STARTUP_STAGE path=CLEAR content=1 generation=7 stage=PREFLIGHT elapsedMs=0"),
            prefix("20.000","GrandVisorSingleDecoder","F1_STARTUP_STAGE path=CLEAR content=1 generation=7 stage=SOURCES_RELEASED elapsedMs=2000"),
            prefix("20.010","GrandVisorSingleDecoder","ARCHIVE_STARTUP_STAGE atlasSession=9 epoch=0 stage=HOST_MEDIA_SOURCE_INSTALL elapsedMs=1500"),
            prefix("20.015","PitwallPlayback","feed=23 uptimeMs=1000 event=archive-startup-begin generation=1"),
            prefix("20.500","GrandVisorSingleDecoder","ARCHIVE_STARTUP_STAGE atlasSession=9 epoch=0 stage=DECODER_FIRST_FRAME elapsedMs=1990"),
            prefix("20.500","PitwallPlayback","feed=23 uptimeMs=1485 event=archive-startup-rendered generation=1 elapsedMs=485"),
        ]
        result=analyze(lines)
        self.assertEqual([2500,485],[x["elapsedMs"] for x in result["samples"]])
        self.assertTrue(all(x["physicalPresentation"]=="NOT_MEASURED" for x in result["samples"]))
        self.assertFalse(result["statistics"]["archive-host-install-to-codec"]["p99Qualified"])

    def test_direct_and_seek_callbacks_are_not_physical_evidence(self):
        lines=[
            "12-06 09:03:18.000 1 1 I PitwallPlayback: feed=5 uptimeMs=100 event=startup-created createdMs=100",
            "12-06 09:03:18.900 1 1 I PitwallPlayback: feed=5 uptimeMs=1000 event=startup-rendered elapsedMs=900",
            "12-06 09:03:19.000 1 1 I PitwallPlayback: feed=5 event=discontinuity reason=1 seek=1",
            "12-06 09:03:19.300 1 1 I PitwallPlayback: feed=5 event=seek-rendered seek=1 elapsedMs=300",
        ]
        result=analyze(lines)
        self.assertEqual(["player-created-to-codec","committed-seek-to-codec"],
                         [x["kind"] for x in result["samples"]])
        self.assertEqual([900,300],[x["elapsedMs"] for x in result["samples"]])

    def test_superseded_generation_cannot_claim_new_frame(self):
        lines=[
            "12-06 09:03:18.000 1 1 I GrandVisorSingleDecoder: F1_STARTUP_STAGE path=CLEAR content=1 generation=1 stage=PREFLIGHT elapsedMs=0",
            "12-06 09:03:18.100 1 1 I GrandVisorSingleDecoder: F1_STARTUP_STAGE path=CLEAR content=2 generation=2 stage=PREFLIGHT elapsedMs=0",
            "12-06 09:03:18.200 1 1 I GrandVisorSingleDecoder: ARCHIVE_STARTUP_STAGE atlasSession=8 epoch=0 stage=DECODER_FIRST_FRAME elapsedMs=100",
        ]
        result=analyze(lines)
        self.assertEqual([],result["samples"])
        self.assertEqual(2,len(result["incomplete"]))

class TransportEvidenceTest(unittest.TestCase):
    def rows(self):
        return [{"engine":"rust-reqwest","protocol":p,"condition":c,"mode":m,"ranges":r,
                 "trial":0,"wallMs":100,"firstByteMinMs":1,"firstByteMaxMs":2,"bytes":SIZE,"sha256":SHA}
                for p in ("1.1","2","3") for c in ("shared","per-stream")
                for m in ("cold","warm") for r in (1,2,4)]
    def test_full_matrix_and_missing_or_duplicate_rejected(self):
        rows=self.rows()
        self.assertEqual(36,len(summarize(rows,1)["cells"]))
        with self.assertRaises(ValueError): summarize(rows[:-1],1)
        with self.assertRaises(ValueError): summarize(rows+[rows[0]],1)
    def test_wrong_payload_never_counts(self):
        rows=self.rows()
        rows[0]["sha256"]="wrong"
        with self.assertRaises(ValueError): summarize(rows,1)

if __name__=="__main__":
    unittest.main()
