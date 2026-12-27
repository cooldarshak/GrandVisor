"""Check the decoded programme and AAC across all the reader changes in the Android fixture."""
import hashlib
from pathlib import Path
import struct
import subprocess


ASSETS = Path(__file__).resolve().parents[1] / "app/src/androidTest/assets"


def split_track(name):
    data = (ASSETS / f"picker-{name}.mp4").read_bytes()
    pos = 0
    boundaries = [0]
    while pos < len(data):
        size, tag = struct.unpack_from(">I4s", data, pos)
        if not 8 <= size <= len(data) - pos:
            raise ValueError(f"invalid fixture box at {pos}")
        if tag == b"moof":
            boundaries.append(pos)
        pos += size
    boundaries.append(pos)
    return [data[a:b] for a, b in zip(boundaries, boundaries[1:])]


def digest(payload, *output):
    cmd = ["ffmpeg", "-xerror", "-nostdin", "-v", "error", "-i", "pipe:0", *output, "pipe:1"]
    decoded = subprocess.run(cmd, input=payload, capture_output=True, check=True)
    if decoded.stderr or not decoded.stdout:
        raise ValueError("fixture decode failure")
    return len(decoded.stdout), hashlib.sha256(decoded.stdout).hexdigest()


def verify():
    primary = split_track("programme")
    secondary = split_track("onboard")
    if len(primary) != 50 or len(secondary) != len(primary) or primary[0] != secondary[0]:
        raise ValueError("expected identical initialization and 49 aligned fragments")
    reference = b"".join(primary)
    switched = primary[0] + b"".join((secondary if i % 2 else primary)[i + 1] for i in range(49))
    for part, output, same in [
        ("programme", ["-map", "0:v", "-vf", "crop=160:96:0:0", "-fps_mode", "passthrough", "-f", "rawvideo"], True),
        ("audio", ["-map", "0:a", "-f", "s16le"], True),
        ("onboard", ["-map", "0:v", "-vf", "crop=160:96:160:0", "-fps_mode", "passthrough", "-f", "rawvideo"], False),
    ]:
        length, baseline = digest(reference, *output)
        other_length, mixed = digest(switched, *output)
        if length != other_length or (baseline == mixed) != same:
            raise ValueError(f"unexpected {part} after alternating readers")
        print(f"{part} decodedBytes={length} identical={baseline == mixed} scope=LOCAL_FRAGMENT_CONTENT")


if __name__ == "__main__":
    verify()
