"""Verify the clear Rust compositor with generated video. Requires FFmpeg, Kvazaar and Cargo.

Each independently encoded onboard is 480x270 cropped from 640x384. The
programme is 1280x720 cropped from 1280x768. This test measures content
correctness only. It cannot measure Android capacity or the F1 service.
"""
from concurrent.futures import ThreadPoolExecutor
from hashlib import sha256
from pathlib import Path
from subprocess import DEVNULL, PIPE, Popen, run
from tempfile import TemporaryDirectory

ROOT = Path(__file__).resolve().parents[1]
FF = ["ffmpeg", "-nostdin", "-v", "error", "-xerror", "-y"]
GROUP_FRAMES = 96
GROUPS = 5
FRAMES = GROUPS * GROUP_FRAMES


def encode(directory, number):
    n = 2 if number == 0 else 1
    w, h = 640*n, 384*n
    display = (1280, 720) if number == 0 else (480, 270)
    color = "%02x%02x%02x" % ((20+number*13) % 230, (40+number*23) % 229, (40+number*19) % 226)
    stream, media = directory/f"{number}.hevc", directory/f"{number}.mp4"
    pattern = (f"color=0x{color}:size={w}x{h}:rate=50[bg];color=white:size=32x32:rate=50[box];"
               f"[bg][box]overlay=x='20+mod(6*n,400)':y={40+number*6}")
    with Popen([*FF, "-f", "lavfi", "-i", pattern, "-frames:v", str(FRAMES), "-pix_fmt", "yuv420p",
                "-f", "rawvideo", "-"], stdout=PIPE) as raw:
        run(["kvazaar", "--input", "-", "--input-res", f"{w}x{h}", "--input-fps", "50",
             "--input-format", "P420", "--frames", str(FRAMES), "--output", str(stream),
             "--period", str(GROUP_FRAMES), "--vps-period", "0", "--qp", "26", "--gop", "0",
             "--no-open-gop", "--tiles", f"{n}x{n}", "--slices", "tiles", "--no-wpp",
             "--mv-constraint", "frametilemargin", "--no-tmvp", "--threads", "1",
             "--no-info", "--no-psnr", "--hash", "none"], stdin=raw.stdout, stderr=DEVNULL, check=True)
        if raw.wait():
            raise ValueError("Pattern generation failed")
    run([*FF, "-r", "50", "-i", stream, "-c", "copy", "-bsf:v",
         f"hevc_metadata=crop_right={w-display[0]}:crop_bottom={h-display[1]}", "-tag:v", "hvc1",
         "-video_track_timescale", "90000", "-movflags", "empty_moov+frag_keyframe+default_base_moof+skip_trailer",
         media], check=True)
    data = media.read_bytes()
    cuts = []
    pos = 0
    while pos < len(data):
        size = int.from_bytes(data[pos:pos+4], "big")
        if size < 8 or pos+size > len(data):
            raise ValueError("Invalid generated MP4 box")
        if data[pos+4:pos+8] == b"moof":
            cuts.append(pos)
        pos += size
    if len(cuts) != GROUPS:
        raise ValueError(f"Expected {GROUPS} fragments, got {len(cuts)}")
    (directory/f"feed-{number}-init.mp4").write_bytes(data[:cuts[0]])
    for index, (start, end) in enumerate(zip(cuts, cuts[1:]+[len(data)])):
        (directory/f"feed-{number}-{index}.m4s").write_bytes(data[start:end])


def frames(path, w, h):
    size = w*h*3//2
    with Popen([*FF, "-threads", "2", "-i", path, "-map", "0:v:0", "-pix_fmt", "yuv420p",
                "-fps_mode", "passthrough", "-f", "rawvideo", "-"], stdout=PIPE) as proc:
        for i in range(FRAMES):
            frame = proc.stdout.read(size)
            if len(frame) != size:
                raise ValueError(f"{path.name}: incomplete picture {i}")
            yield frame
        if proc.stdout.read(1) or proc.wait():
            raise ValueError(f"{path.name}: wrong frame count or decoder failure")


def crop_hash(frame, x, y, w, h):
    digest = sha256()
    offset = 0
    for scale in (1, 2, 2):
        stride = 3840//scale
        for row in range(y//scale, (y+h)//scale):
            start = offset + row*stride + x//scale
            digest.update(frame[start:start+w//scale])
        offset += stride*(1920//scale)
    return digest.digest()


def check(directory):
    # Decode each reference independently. Then open the single Rust output
    # once and check every visible Y, U and V sample against those references.
    # The Kotlin planner covers each new row/column first, then fills
    # remaining space in raster order. Never count duplicate padding cells.
    slots = [(col, row) for row in range(5) for col in range(6) if col >= 2 or row >= 2]
    first = [(2, 2), (3, 3), (4, 4), (5, 0)]
    order = first + [slot for slot in slots if slot not in first]
    rects = [(0, 0, 1280, 720)] + [(x*640, y*384, 480, 270) for x, y in order[:22]]
    refs = [[sha256(f).digest() for f in frames(directory/f"{i}.mp4", w, h)]
            for i, (_, _, w, h) in enumerate(rects)]
    if len({r[0] for r in refs}) != 23 or any(a == b for r in refs for a, b in zip(r, r[1:])):
        raise ValueError("Duplicate or frozen fixture")
    for index, frame in enumerate(frames(directory/"grid-22.mp4", 3840, 1920)):
        for camera, rect in enumerate(rects):
            if crop_hash(frame, *rect) != refs[camera][index]:
                raise ValueError(f"Wrong decoded pixels at frame {index}, source {camera}")
    print(f"PASS: 1 programme + 22 moving 270p sources at 50 fps, {FRAMES} frames, {FRAMES*23} matching crops")


def check_ramp(directory):
    """Exercise all resolution changes through a single FFmpeg video decoder.

    Each stage repeats the same programme clip. HEVC elementary streams
    carry no container timestamps. The test supplies a continuous 50 Hz
    timeline and lossless audio, independent of any Android player or CDN.
    """
    stream = directory/"growing.h265"
    with stream.open("wb") as dest:
        for count in range(1, 23):
            run([*FF, "-i", directory/f"grid-{count}.mp4", "-c", "copy", "-bsf:v",
                 "hevc_mp4toannexb", "-f", "hevc", "-"], stdout=dest, check=True)
    sample_count = 960 * FRAMES * 22
    pcm, ramp = directory/"main.pcm", directory/"ramp.mkv"
    run([*FF, "-f", "lavfi", "-i", f"sine=frequency=443:sample_rate=48000:duration={sample_count/48000}",
         "-f", "s16le", pcm], check=True)
    run([*FF, "-r", "50", "-f", "hevc", "-i", stream, "-f", "s16le", "-ar", "48000",
         "-ac", "1", "-i", pcm, "-map", "0:v", "-map", "1:a", "-c:v", "copy", "-bsf:v",
         "setts=pts=N*20:dts=N*20:duration=20:time_base=1/1000", "-c:a", "flac", ramp], check=True)
    run([*FF, "-threads", "2", "-i", ramp, "-map", "0:v:0", "-vf", "crop=1280:720:0:0",
         "-fps_mode", "passthrough", "-f", "framehash", directory/"main.hash",
         "-map", "0:a:0", "-f", "hash", directory/"audio.hash"], check=True)
    run([*FF, "-threads", "2", "-i", directory/"0.mp4", "-fps_mode", "passthrough", "-f",
         "framehash", directory/"reference.hash"], check=True)

    def hashes(name):
        return [line.split(",") for line in (directory/name).read_text().splitlines()
                if not line.startswith("#")]

    main, reference = hashes("main.hash"), hashes("reference.hash")
    if len(reference) != FRAMES or [a[-1] for a in main] != [a[-1] for a in reference]*22:
        raise ValueError("Programme changed during the ramp")
    if [int(a[2]) for a in main] != list(range(FRAMES*22)):
        raise ValueError("Programme timestamps skipped or repeated")
    if pcm.stat().st_size != 2*sample_count or (directory/"audio.hash").read_text().strip() != (
            "SHA256="+sha256(pcm.read_bytes()).hexdigest()):
        raise ValueError("Decoded audio differs from the reference")
    print(f"PASS: 1–22 onboards, {len(main)} successive programme frames and {sample_count} PCM samples")


if __name__ == "__main__":
    with TemporaryDirectory() as work:
        directory = Path(work)
        with ThreadPoolExecutor(2) as pool:
            list(pool.map(lambda number: encode(directory, number), range(23)))
        run(["cargo", "run", "--locked", "--offline", "--example", "full_grid", "--", directory],
            cwd=ROOT/"native/architecture-g", check=True)
        check(directory)
        check_ramp(directory)
