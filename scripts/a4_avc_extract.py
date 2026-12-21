"""Check real MP4 sample timestamps against the Rust clear AVC ingest path."""
import argparse
from hashlib import sha256
import json
from pathlib import Path
from struct import pack, unpack_from
from subprocess import run
from tempfile import TemporaryDirectory
from a4_avc_sequence import field, pixels


def fixture(path, size, pattern, rate):
    run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i",
         f"{pattern}=size={size}:rate={rate}", "-frames:v", str(rate), "-pix_fmt", "yuv420p",
         "-c:v", "libx264", "-profile:v", "main", "-threads", "1",
         "-x264-params", f"keyint={rate}:scenecut=0:bframes=2:b-adapt=0:open-gop=0",
         "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709",
         "-bsf:v", "h264_metadata=colour_primaries=1:transfer_characteristics=1:matrix_coefficients=1:video_full_range_flag=0",
         "-color_range", "tv", "-video_track_timescale", "1000000", str(path)], check=True)
    packets = json.loads(run(["ffprobe", "-v", "error", "-show_packets", "-of", "json", str(path)],
                             capture_output=True, check=True).stdout)["packets"]
    mp4 = path.read_bytes()
    offset = mp4.index(b"avcC") + 4
    assert mp4[offset+4] & 3 == 3 and mp4[offset+5] & 31 == 1
    offset += 6
    config = []
    for i in range(2):
        length, = unpack_from(">H", mp4, offset)
        offset += 2
        config.append(b"\0\0\0\1" + mp4[offset:offset+length])
        offset += length + 1
    units = []
    for p in packets:
        pos = int(p["pos"])
        end = pos + int(p["size"])
        annex = bytearray()
        while pos < end:
            n, = unpack_from(">I", mp4, pos)
            pos += 4
            annex.extend(b"\0\0\0\1" + mp4[pos:pos+n])
            pos += n
        assert pos == end
        units.append((int(p["pts"]), annex))
    assert units[0][0] == 0 and units != sorted(units)
    raw = run(["ffmpeg", "-v", "error", "-i", str(path), "-f", "rawvideo",
               "-pix_fmt", "yuv420p", "-"], check=True, capture_output=True).stdout
    return config, units, raw


def exercise(tool, root, rate):
    expected, hashes = [], []
    stream = bytearray()
    sizes = [(352, 288), (640, 360)]
    for group in range(2):
        wire = bytearray(b"GVAS" + pack(">I", len(sizes)))
        for index, (width, height) in enumerate(sizes):
            config, samples, raw = fixture(root/f"extract-{rate}-{group}-{index}.mp4",
                f"{width}x{height}", ("testsrc2", "smptebars")[index], rate)
            wire.extend(pack(">III", index, width, height) + field(config[0]) + field(config[1]))
            wire.extend(pack(">I", len(samples)))
            size = width*height*3//2
            assert len(samples) == rate and len(raw) == size*rate
            for i, (timestamp, data) in enumerate(samples):
                wire.extend(pack(">Q", group*1000000 + timestamp) + field(data))
                digest = sha256(raw[i*size:(i+1)*size]).hexdigest()
                stamp = group*1000000 + i*1000000//rate
                expected.append((index, width, height, stamp, size, digest))
                hashes.append(f"{index} {width} {height} {stamp} {digest}")
        args = [tool, str(group*len(sizes)*rate), str(group*1000000)]
        result = run(args, input=wire, check=True, capture_output=True).stdout
        for invalid in (wire[:-1], wire + b"!", wire[:12] + pack(">I", 10) + wire[16:]):
            failed = run(args, input=invalid, capture_output=True)
            assert failed.returncode == 2 and not failed.stdout
        pos = 12
        for _ in range(len(sizes)*rate):
            token, race, camera, w, h, n = unpack_from(">QQIIII", result, pos)
            assert expected[token][:4] == (camera, w, h, race)
            pos += 32
            stream.extend(result[pos:pos+n])
            pos += n
        assert pos == len(result)
        sizes.reverse()
    decoded = pixels(stream)
    pos = 0
    for *_, length, digest in expected:
        assert sha256(decoded[pos:pos+length]).hexdigest() == digest
        pos += length
    assert pos == len(decoded)
    (root / f"extract-{rate}.sha256").write_text("\n".join(hashes)+"\n")
    print(f"{rate} fps: {len(expected)} MP4 pictures and timestamps matched after size change")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--android-assets", type=Path)
    with TemporaryDirectory() as directory:
        folder = Path(directory)
        assets = parser.parse_args().android_assets or folder
        assets.mkdir(exist_ok=True, parents=True)
        tool = folder/"extract"
        run(["rustc", "--edition=2021", "-O", Path(__file__).with_name("a4_avc_sequence.rs"),
             "-o", tool], check=True)
        for fps in (25, 50):
            exercise(tool, assets, fps)
