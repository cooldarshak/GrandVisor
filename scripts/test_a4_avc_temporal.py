"""Safety checks for the isolated AVC camera experiment."""
import unittest

from a4_avc_temporal import generate, parse, rewrite, weave


class TemporalMuxTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.main = generate("testsrc2", "main")
        cls.other = generate("testsrc", "baseline")

    def test_ipb_rejects_mixed_geometry_before_interleave(self):
        import a4_avc_ipb as ipb
        onboard=ipb.source("testsrc2","960x540")
        second=ipb.source("testsrc2","1280x720")
        for wide in (True,False):
            with self.subTest(wide=wide), self.assertRaisesRegex(ValueError,"mixed configuration"):
                ipb.weave(None,[onboard,second],wide=wide)

    def test_no_silent_lane_loss(self):
        for streams in ([self.main], [self.main]*3, [self.main, self.main[:100]],
                        [self.main, self.other]):
            with self.subTest(cameras=len(streams)), self.assertRaises(ValueError):
                weave(streams)

    def test_wrong_geometry_and_reference_epoch(self):
        with self.assertRaises(ValueError):
            weave([self.main, self.main], "1920x1080")
        pictures = parse(self.main)
        with self.assertRaises(ValueError):
            rewrite(pictures[1][1], 4, 2, True)
        with self.assertRaises(ValueError):
            rewrite(pictures[0][5], 32, 2, True)

    def test_legacy_main_profiles_require_equal_geometry_and_aggregate_level(self):
        onboard = generate("testsrc2","main","1280x720")
        programme = generate("testsrc","main","1920x1080")
        self.assertEqual(32,parse(onboard)[0][7][3])
        self.assertEqual(42,parse(programme)[0][7][3])
        with self.assertRaisesRegex(ValueError,"Parameter mismatch"):
            weave([programme,onboard],"1920x1080")
        import re
        for n,level in ((2,42),(4,51)):
            result = weave([onboard]*n,"1280x720")
            sets = [nal for nal in re.split(rb"\x00{2,}\x01",result) if nal and nal[0]&31 == 7]
            self.assertEqual([level,level],[nal[3] for nal in sets])

    def test_reference_wrap_does_not_reset_another_camera(self):
        data = weave([self.main]*4)
        import re
        types = [nal[0]&31 for nal in re.split(rb"\x00{2,}\x01", data) if nal]
        self.assertEqual(2, types.count(5))
        self.assertEqual(198, types.count(1))
        self.assertEqual(200, types.count(9))
