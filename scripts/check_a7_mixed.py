"""Compare both moving crops from the replay capture test against independent decodes."""
import argparse
from pathlib import Path
import subprocess


FIXTURES = Path(__file__).resolve().parents[1] / "tools/fixtures/a401"


def pictures(source, view="null"):
    # A hash per YUV picture avoids carrying two full raw movies in memory.
    raw = subprocess.check_output([
        "ffmpeg", "-nostdin", "-v", "error", "-xerror", "-threads", "2", "-i", str(source),
        "-map", "0:v:0", "-vf", view, "-pix_fmt", "yuv420p", "-fps_mode", "passthrough",
        "-f", "framehash", "-hash", "sha256", "pipe:1",
    ])
    return [row.rsplit(b",", 1)[-1].strip() for row in raw.splitlines() if row and not row.startswith(b"#")]


def check(composite):
    for source, crop in (("programme", "960:540:0:0"), ("onboard", "480:270:0:640")):
        expected = pictures(FIXTURES / f"feed_aligned_{source}.hevc")
        if len(expected) != 50 or len(set(expected)) != len(expected):
            raise ValueError(f"Expected 50 distinct {source} pictures")
        actual = pictures(composite, f"crop={crop}")
        if expected != actual:
            raise ValueError(f"Missing, changed or reordered {source} pixels in the mixed HEVC stream")
        print(f"A7 verified {len(actual)} moving {source} pictures against the original track")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("composite", type=Path)
    check(parser.parse_args().composite)
