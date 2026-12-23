"""Regenerate the small, independent synthetic inputs for the picker CI tests.

Run from the repository root with FFmpeg and Kvazaar on PATH using
python3 -m tools.fixtures.a401.generate

The two source_vod files for the queue and IDR tests are the synthetic
256x128 tiled outputs of tools/generate_hevc_tile_2x2_fixtures.py.
Generate in a temporary directory with --output-dir and copy just the
two source_vod*.hevc files here.
"""
from pathlib import Path
from tempfile import TemporaryDirectory

from tools.generate_hevc_fixtures import encode_feed, probe


def main():
    with TemporaryDirectory() as temp:
        aligned = Path(__file__).parent / "feed_aligned.hevc"
        encode_feed("testsrc2=size=256x128:rate=25", Path(temp) / "aligned.yuv", aligned,
                    width=256, height=128, frames=2)
        meta = probe(aligned)
        if (meta["width"], meta["height"], int(meta["nb_read_frames"])) != (256, 128, 2):
            raise ValueError("Incomplete aligned eight-feed fixture")
        for label, color, x in (("a", "navy", "16*n"), ("b", "teal", "880-16*n")):
            source = (f"color={color}:size=960x540:rate=25[bg];"
                      f"color=white:size=64x64:rate=25[box];[bg][box]overlay=x={x}:y=200")
            output = Path(__file__).parent / f"feed_{label}.hevc"
            encode_feed(source, Path(temp) / "input.yuv", output)
            if int(probe(output)["nb_read_frames"]) != 50:
                raise ValueError(f"Incomplete test stream {label}")


if __name__ == "__main__":
    main()
