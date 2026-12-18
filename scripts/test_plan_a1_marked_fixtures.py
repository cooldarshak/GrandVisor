"""Validate actual committed marker fixtures, distinct from device presentation."""
from pathlib import Path
import subprocess
import unittest


ASSETS = Path(__file__).resolve().parents[1] / "app/src/androidTest/assets"


def frame(path, seconds, width, height):
    result = subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-xerror", "-ss", str(seconds),
                             "-i", str(path), "-frames:v", "1", "-threads", "1",
                             "-f", "rawvideo", "-pix_fmt", "rgb24", "-"],
                            check=True, stdout=subprocess.PIPE, timeout=20).stdout
    if len(result) != width * height * 3:
        raise ValueError("wrong decoded frame extent")
    return result


def pixel(data, width, x, y):
    start = (y * width + x) * 3
    return tuple(data[start:start+3])


def marker_matches(rgb, index):
    expected = [(True,False,False),(False,True,False),(False,False,True),
                (True,True,False),(True,False,True)][index]
    return all(channel > 180 if high else channel < 80
               for channel, high in zip(rgb, expected))


def motion(a, b, width, left=0, tile_width=320):
    # Sample outside the fixed marker; equality of one frame is not motion.
    differences = []
    for y in range(70, 155, 10):
        for x in range(left + 20, left + tile_width - 20, 15):
            differences.extend(abs(p-q) for p,q in zip(pixel(a,width,x,y), pixel(b,width,x,y)))
    return sum(differences)/len(differences)


class PlanA1MarkedFixturesTest(unittest.TestCase):
    def test_actual_atlas_distinct_markers_and_independent_motion(self):
        path = ASSETS / "five-source-atlas.mp4"
        a = frame(path, .2, 1600, 180)
        b = frame(path, 2.2, 1600, 180)
        for index in range(5):
            self.assertTrue(marker_matches(pixel(a,1600,70+320*index,37), index))
            self.assertTrue(marker_matches(pixel(b,1600,70+320*index,37), index))
            self.assertFalse(marker_matches(pixel(a,1600,70+320*index,37), (index+1)%5))
            self.assertGreater(motion(a,b,1600,320*index), 4)
            self.assertEqual(motion(a,a,1600,320*index), 0)

    def test_actual_direct_fixture_geometry_and_motion(self):
        path = ASSETS / "single-feed-motion.mp4"
        a = frame(path, .2, 320, 180)
        b = frame(path, 2.2, 320, 180)
        for data in (a,b):
            for x,y in ((8,90),(312,90),(160,8),(160,172)):
                self.assertTrue(marker_matches(pixel(data,320,x,y),3))
        self.assertGreater(motion(a,b,320),4)
        self.assertEqual(motion(a,a,320),0)
