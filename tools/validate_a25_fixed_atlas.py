#!/usr/bin/env python3
"""Independently decode fixed-atlas Rust HEVC replay switches."""
import argparse
from pathlib import Path
from tempfile import TemporaryDirectory

from synthetic_memory.m75_native_fixture import FRAMES, FPS, TILE, generate, hashes, packet_timeline, require, run


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("probe", type=Path, help="compiled m75_atlas_probe executable")
    options = cli.parse_args()
    with TemporaryDirectory(prefix="grandvisor-fixed-atlas-") as directory:
        root = Path(directory)
        inputs = root / "inputs"
        inputs.mkdir()
        output = root / "native"
        sources = inputs / "uniform"
        generate(sources, 8, False)
        decoded_sources = [hashes(sources / f"feed-{slot}.mp4") for slot in range(8)]
        require(all(len(frames) == FRAMES for frames in decoded_sources) and
                len({tuple(frames) for frames in decoded_sources}) == 8, "distinct aligned source frames required")
        programme_clock = packet_timeline(sources / "feed-0.mp4", FPS)[1]
        for columns, rows in ((2, 1), (2, 2), (4, 2)):
            verify_switch(options.probe.resolve(), inputs, output, decoded_sources,
                          programme_clock, columns, rows)


def verify_switch(probe, inputs, output, decoded_sources, programme_clock, columns, rows):
    slots = columns * rows
    start = f"reserved-{slots}-1"
    end = f"reserved-{slots}-{slots}"
    for state in (start, end):
        run([probe, inputs, output, state])
    initial = (output / f"{start}-init.mp4").read_bytes()
    require(initial == (output / f"{end}-init.mp4").read_bytes(), "decoder initialization changed")
    stream = output / f"switch-{slots}.mp4"
    stream.write_bytes(initial + (output / f"{start}-fragment-0.m4s").read_bytes()
                       + (output / f"{end}-fragment-1.m4s").read_bytes())
    width, height = TILE
    dims, clock = packet_timeline(stream, FPS)
    require(dims == (columns * width, rows * height), "fixed coded geometry changed")
    require(clock == programme_clock, "programme clock changed")
    half = FRAMES // 2
    for slot in range(slots):
        crop = ((slot % columns) * width, (slot // columns) * height, width, height)
        expected = decoded_sources[0][:half] + decoded_sources[slot][half:]
        require(hashes(stream, crop) == expected, f"slot {slot} did not deliver exact in-sync video")
    print(f"A25_FIXED_ATLAS_PASS frames={FRAMES} slots={slots} continuous_programme=true "
          f"first_camera_frame={half} unchanged_init=true scope=HOST_SOFTWARE_DECODE")


if __name__ == "__main__":
    main()
