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

from tools.generate_hevc_fixtures import encode_feed, probe, run


def compatible_pair(temp: Path):
    # Full 64-pixel CTBs. Eight 256 x 320 cells in the programme share
    # their boundaries with two independent onboard cells. Preserve
    # the actual display extents with ordinary SPS conformance cropping.
    for name, w, h, displayed_w, displayed_h, grid, color in (
        ("programme", 1024, 640, 960, 540, "4x2", "navy"),
        ("onboard", 512, 320, 480, 270, "2x1", "teal"),
    ):
        coded = temp / f"{name}.hevc"
        output = Path(__file__).parent / f"feed_aligned_{name}.hevc"
        encode_feed(f"color={color}:size={displayed_w}x{displayed_h}:rate=25[bg];"
                    f"color=white:size=32x32:rate=25[box];[bg][box]overlay=x=440-8*n:y=100,pad={w}:{h}",
                    temp / f"{name}.yuv", coded, width=w, height=h, frames=50, tiles=grid)
        run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i", str(coded), "-c:v", "copy",
             "-bsf:v", f"hevc_metadata=crop_right={w-displayed_w}:crop_bottom={h-displayed_h}", str(output)])
        metadata = probe(output)
        if (metadata["width"], metadata["height"], int(metadata["nb_read_frames"])) != (displayed_w, displayed_h, 50):
            raise ValueError(f"Incorrect visible geometry for {name}")


def preview_fixture(temp: Path):
    output = Path(__file__).parent / "feed_preview.hevc"
    encode_feed("color=teal:size=480x270:rate=25[bg];"
                "color=white:size=32x32:rate=25[box];[bg][box]overlay=x=440-8*n:y=100",
                temp / "preview.yuv", output, width=480, height=270, frames=50)
    meta = probe(output)
    if (meta["width"], meta["height"], int(meta["nb_read_frames"])) != (480, 270, 50):
        raise ValueError("Incomplete onboard preview fixture")


def main():
    with TemporaryDirectory() as temp:
        compatible_pair(Path(temp))
        preview_fixture(Path(temp))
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
