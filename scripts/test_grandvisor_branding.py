"""Keep the GrandVisor launcher and TV resources wired across Android densities."""
import pathlib
import struct
import unittest
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[1]
RES = ROOT / "app/src/main/res"
ANDROID = "{http://schemas.android.com/apk/res/android}"


class GrandVisorBrandingTest(unittest.TestCase):
    def check_png(self, path, side, color_type):
        header = path.read_bytes()[:33]
        self.assertEqual(header[:8], b"\x89PNG\r\n\x1a\n")
        self.assertEqual(header[12:16], b"IHDR")
        width, height, depth, color, *_ = struct.unpack(">IIBBBBB", header[16:29])
        self.assertEqual((width, height), side, str(path))
        self.assertEqual((depth, color), (8, color_type), str(path))

    def test_density_resources(self):
        for density, factor in (("mdpi", 1), ("hdpi", 1.5), ("xhdpi", 2),
                                ("xxhdpi", 3), ("xxxhdpi", 4)):
            folder = RES / f"mipmap-{density}"
            for name, dp in (("ic_launcher", 48), ("ic_launcher_round", 48),
                             ("ic_launcher_foreground", 108), ("ic_launcher_monochrome", 108)):
                size = round(dp * factor)
                with self.subTest(density=density, name=name):
                    self.check_png(folder / f"{name}.png", (size, size), 6)
        self.check_png(RES / "drawable-xhdpi/tv_banner.png", (320, 180), 6)

    def test_shared_wordmark_resource(self):
        for suffix in ("", "_light"):
            self.check_png(RES / f"drawable-nodpi/grandvisor_wordmark{suffix}.png", (960, 174), 6)
            self.check_png(RES / f"drawable-nodpi/grandvisor_logo{suffix}.png", (1104, 281), 6)
        source = (RES.parent / "java/app/grandvisor/GrandVisorWordmark.kt").read_text()
        self.assertIn("R.drawable.grandvisor_wordmark", source)
        self.assertTrue((ROOT / "branding/Montserrat-OFL.txt").is_file())

    def test_launcher_manifest_and_adaptive_layers(self):
        app = ET.parse(RES.parent / "AndroidManifest.xml").getroot().find("application")
        self.assertEqual(app.get(ANDROID+"label"), "GrandVisor Multiview")
        self.assertEqual(app.get(ANDROID+"icon"), "@mipmap/ic_launcher")
        self.assertEqual(app.get(ANDROID+"roundIcon"), "@mipmap/ic_launcher_round")
        self.assertEqual(app.get(ANDROID+"banner"), "@drawable/tv_banner")
        for name in ("ic_launcher", "ic_launcher_round"):
            root = ET.parse(RES / f"mipmap-anydpi-v26/{name}.xml").getroot()
            self.assertEqual(root.tag, "adaptive-icon")
            self.assertEqual(root.find("foreground").get(ANDROID+"drawable"),
                             "@mipmap/ic_launcher_foreground")
            self.assertEqual(root.find("background").get(ANDROID+"drawable"),
                             "@color/ic_launcher_background")
            themed = ET.parse(RES / f"mipmap-anydpi-v33/{name}.xml").getroot()
            self.assertEqual(themed.find("monochrome").get(ANDROID+"drawable"),
                             "@mipmap/ic_launcher_monochrome")
        colors = ET.parse(RES / "values/ic_launcher_background.xml").getroot()
        self.assertEqual(colors.find("color[@name='ic_launcher_background']").text,
                         "#031035")
