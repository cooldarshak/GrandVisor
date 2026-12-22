"""Verify one AVC decoder across mixed resolutions and mid-replay quality changes."""
from hashlib import sha256
from pathlib import Path
from struct import pack, unpack_from
import argparse
from subprocess import run
from tempfile import TemporaryDirectory
from a4_avc_ipb import source, parse, ffmpeg, wide_headers


def pixels(data):
    # Never let an automatic scaler conceal a resolution transition.
    return ffmpeg(["-f", "h264", "-threads", "1", "-i", "pipe:0", "-fps_mode",
                   "passthrough", "-noautoscale", "-pix_fmt", "yuv420p", "-f", "rawvideo"], data)


def field(data):
    return pack(">I", len(data)) + data


def exercise(binary, sizes, assets=None, wide=False, next_sizes=None, prefix="avc-sequence"):
    combined = bytearray()
    receipts = []
    minimum = []
    expected = []
    next_sizes = next_sizes or sizes[1:] + sizes[:1]
    if len(next_sizes) != len(sizes):
        raise ValueError("Quality changes must retain camera identity")
    for gop, group in enumerate((sizes, next_sizes)):
        wire = bytearray(pack(">III", 20000, 25, len(group)))
        for index, (width, height) in enumerate(group):
            stream = source(("testsrc2", "smptebars", "testsrc", "smptehdbars")[index % 4],
                            f"{width}x{height}")
            if wide:
                original = sha256(pixels(stream)).digest()
                stream = wide_headers(stream, True, wide_poc=True)
            frames = parse(stream)[gop * 25:(gop + 1) * 25]
            wire.extend(pack(">III", index, width, height) + field(frames[0][7]) + field(frames[0][8]))
            size = width * height * 3 // 2
            raw = pixels(stream)
            if wide and sha256(raw).digest() != original:
                raise RuntimeError("Changing slice header widths changed decoded pixels")
            if len(raw) != 50 * size:
                raise RuntimeError("Independent decode had unexpected size")
            for i, frame in enumerate(frames):
                display = 0 if i == 0 else i + (1 if i % 2 else -1)
                wire.extend(pack(">II", display, 1) + field(frame[1 if i else 5]))
                offset = (gop * 25 + i) * size
                digest = sha256(raw[offset:offset + size]).digest()
                expected.append((size, digest))
                receipts.append(f"{index} {width} {height} {(25*gop+i)*20000} {digest.hex()}")
            del raw
        if assets:
            (assets / f"{prefix}-{gop}.bin").write_bytes(wire)
        base = len(group) * 25 * gop
        output = run([binary, str(base), str(gop * 500000)], input=wire, capture_output=True, check=True).stdout
        wrong = bytearray(wire)
        wrong[16:20] = pack(">I", group[0][0] - 2)
        rejected = run([binary, str(base), str(gop * 500000)], input=wrong, capture_output=True)
        if rejected.returncode != 2 or rejected.stdout:
            raise RuntimeError("Declared dimensions must match the actual SPS before decode")
        magic, needed, count, period, frames, end = unpack_from(">4sQIIIQ", output)
        if (magic, count, period, frames, end) != (b"GVQ1", 25 * len(group), 20000, 25, (gop + 1) * 500000):
            raise RuntimeError("Queue timing disagrees with source GOP")
        if needed != sum(w*h*3//2 for w, h in group)*25:
            raise RuntimeError("Memory accounting disagrees with selected dimensions")
        minimum.append(needed)
        pos = 32
        observed = set()
        for _ in range(count):
            pts, race, camera, w, h, n = unpack_from(">QQIIII", output, pos)
            pos += 32
            if not base <= pts < base + 25 * len(group) or pts in observed:
                raise RuntimeError("Duplicate or invalid output timestamp")
            if receipts[pts].split()[:4] != list(map(str, (camera, w, h, race))):
                raise RuntimeError("Camera or timeline mismatch")
            observed.add(pts)
            combined.extend(output[pos:pos+n])
            pos += n
        if pos != len(output) or len(observed) != 25 * len(group):
            raise RuntimeError("Incomplete packet sequence")
    decoded = pixels(bytes(combined))
    offset = 0
    for i, (length, digest) in enumerate(expected):
        if sha256(decoded[offset:offset + length]).digest() != digest:
            raise RuntimeError(f"AVC picture {i} differs")
        offset += length
    if len(decoded) != offset:
        raise RuntimeError("Extra pictures")
    if assets:
        (assets / f"{prefix}.sha256").write_text("\n".join(receipts)+"\n")
    print(sizes, "to", next_sizes, len(expected), "pictures matched. YUV bytes per group", minimum)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--android-assets", type=Path)
    assets = parser.parse_args().android_assets
    if assets:
        assets.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory() as directory:
        tool = Path(directory) / "sequence"
        run(["rustc", "--edition=2021", "-O", Path(__file__).with_suffix(".rs"), "-o", tool], check=True)
        exercise(tool, [(128, 96), (320, 180)] * 4, assets)
        if assets is None:
            # Exercise the full selectable grid without adding it to device APK assets.
            exercise(tool, [(128, 96), (320, 180)] * 12)
        exercise(tool, [(1920, 1080), (1280, 720), (960, 540), (1280, 720)], assets,
                 wide=True, prefix="avc-sequence-mixed-hd")
        exercise(tool, [(1280, 720)] * 2, wide=True, next_sizes=[(1920, 1080)] * 2)
