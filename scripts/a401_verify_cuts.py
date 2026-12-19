"""Decode and compare the local HEVC fixture output from F1HlsFeedCaptureTest."""
import argparse
from pathlib import Path
import subprocess


def frames(path):
    if not path.is_file():
        raise FileNotFoundError(path)
    result = subprocess.run(
        ["ffmpeg", "-nostdin", "-v", "error", "-xerror", "-threads", "1",
         "-protocol_whitelist", "file", "-i", str(path.resolve()), "-map", "0:v:0",
         "-vsync", "0", "-f", "framehash", "-hash", "sha256", "-"],
        check=True, text=True, stdout=subprocess.PIPE)
    # Local fragments can reset timestamps. The Kotlin fixture verifies the
    # media clock, while this check compares the decoded pictures in order.
    return [line.rsplit(",", 1)[-1].strip() for line in result.stdout.splitlines()
            if line and not line.startswith("#")]


def verify(folder):
    for lane in range(2):
        reference = frames(folder / f"source-{lane}.mp4")
        if len(reference) != 144:
            raise ValueError(f"Unexpected reference frame count on lane {lane}")
        for version in range(2):
            for index in range(3):
                piece = folder / f"indexed-{version}-{lane}-{index}.mp4"
                if frames(piece) != reference[index*48:(index+1)*48]:
                    raise ValueError(f"Decoded pictures differ in {piece.name}")
            print(f"Lane {lane}, index v{version}, 144 matching pictures")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path, help="GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR")
    verify(parser.parse_args().folder)
