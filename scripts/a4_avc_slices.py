"""Offline clear-fixture experiment. Never accept provider data or enable a player route.

Two or four equal-width, uncropped Baseline or Main IDR pictures become
horizontal bands in one picture. No inter-picture motion in the positive cases, FMO, or
cross-slice deblocking. Input generation is fixed here because a real admission
policy must validate the complete bitstream rather than trust encoder flags.
"""
import hashlib
import json
import re
import subprocess
from a4_avc_feasibility import ffmpeg, raw_frames


def encode(pattern, predictive=False, main=False):
    return ffmpeg(["-f", "lavfi", "-i", pattern + ("=size=128x96:rate=50" if main else "=size=128x96:rate=25"),
                   "-frames:v", "25", "-pix_fmt", "yuv420p", "-c:v", "libx264",
                   "-colorspace","bt709","-color_primaries","bt709","-color_trc","bt709",
                   "-profile:v", "main" if main else "baseline", "-level:v", "4.2" if main else "3.1", "-threads", "1",
                   "-x264-params", ("keyint=25:scenecut=0:" if predictive else "keyint=1:") +
                   "aud=1:repeat-headers=1:no-deblock=1:slices=1",
                   "-f", "h264"])


def bits(nal):
    payload = re.sub(rb"\x00\x00\x03(?=[\x00-\x03])", b"\x00\x00", nal[1:])
    return "".join(f"{v:08b}" for v in payload).rstrip("0")


def pack(header, rbsp):
    rbsp += "0" * (-len(rbsp) % 8)
    out = bytearray([header])
    for i in range(0, len(rbsp), 8):
        v = int(rbsp[i:i+8], 2)
        if out[-2:] == b"\x00\x00" and v <= 3:
            out.append(3)
        out.append(v)
    return bytes(out)


def ue(n):
    code = f"{n+1:b}"
    return "0" * (len(code)-1) + code


def taller_sps(nal, count):
    data = bits(nal)
    if int(data[:8], 2) not in (66, 77):
        raise ValueError("Expected baseline or main")
    p = 24

    def read():
        nonlocal p
        start = p
        p = data.index("1", p) * 2 - start + 1
        return int(data[start:p], 2) - 1

    read()  # sps id
    if read() != 0:
        raise ValueError("Expected four frame number bits")
    if read() != 2:
        raise ValueError("Expected picture order type 2")
    read()  # max_num_ref_frames
    p += 1  # gaps_in_frame_num_value_allowed_flag
    if read() != 7:
        raise ValueError("Unexpected macroblock width")
    start = p
    if read() != 5 or data[p] != "1" or data[p+2] != "0":
        raise ValueError("Expected progressive 96-line picture without crop")
    return pack(nal[0], data[:start] + ue(count*6-1) + data[p:])


def units(encoded, predictive=False):
    frames = []
    for nal in re.split(rb"\x00{2,}\x01", encoded):
        if not nal:
            continue
        kind = nal[0] & 31
        if kind == 9:
            frames.append({})
        if kind == 6:
            continue
        if kind == 1 and predictive:
            kind = 5  # same dictionary slot, original NAL type is preserved
        if kind not in (9, 7, 8, 5) or not frames or kind in frames[-1]:
            raise ValueError("Require one independent IDR per input picture")
        frames[-1][kind] = nal
    if len(frames) != 25 or any(set(f) != ({9,5} if predictive and i else {9,7,8,5})
                                for i, f in enumerate(frames)):
        raise ValueError("Incomplete input")
    return frames


def relocate_idr(data, start):
    # Fixed generated Main profile. IDR I slice, PPS 0, frame_num 0, POC
    # type 2, no redundant picture count, deblocking disabled. CABAC starts
    # on a byte boundary even when first_mb_in_slice changes length.
    prefix = ue(0) + ue(7) + ue(0) + "0000"
    if not data.startswith(prefix):
        raise ValueError("Unexpected IDR header")
    pos = len(prefix)
    pos = data.index("1", pos)*2 - pos + 1  # idr_pic_id
    pos += 2  # reference marking flags
    pos = data.index("1", pos)*2 - pos + 1  # signed slice_qp_delta
    if not data.startswith(ue(1), pos):
        raise ValueError("Require disabled deblocking")
    pos += len(ue(1))
    boundary = pos + (-pos % 8)
    if data[pos:boundary] != "1" * (boundary-pos):
        raise ValueError("Invalid CABAC alignment")
    header = ue(start) + data[1:pos]
    return header + "1" * (-len(header) % 8) + data[boundary:]


def stack(inputs, predictive=False):
    if len(inputs) not in (2, 4):
        raise ValueError("Unexpected fixture count")
    out = []
    cabac = False
    for group in zip(*(units(x, predictive) for x in inputs), strict=True):
        first = group[0]
        if any(f[k] != first[k] for k in first if k != 5 for f in group):
            raise ValueError("Incompatible parameter sets")
        out.append(first[9])
        if 7 in first:
            cabac = bits(first[8])[2] == "1"
            if cabac and predictive:
                raise ValueError("Unsupported predictive CABAC")
            out.extend([taller_sps(first[7], len(group)), first[8]])
        for i, f in enumerate(group):
            # CAVLC has no byte-alignment padding following the slice header.
            data = bits(f[5])
            if not data.startswith("1"):
                raise ValueError("Slice did not start at zero")
            relocated = relocate_idr(data, i*48) if cabac else ue(i*48) + data[1:]
            out.append(pack(f[5][0], relocated))
    return b"".join(b"\x00\x00\x00\x01" + n for n in out)


def verify(inputs, predictive=False, fps=25):
    stream = stack(inputs, predictive)
    # Reference decodes are only for the oracle. The combined stream is
    # submitted to a single decoder once and must match every Y/U/V byte.
    oracle = [raw_frames(x) for x in inputs]
    expected = b"".join(frame[a:b] for group in zip(*oracle, strict=True)
                        for a,b in ((0,12288),(12288,15360),(15360,18432))
                        for frame in group)
    # Check the synthetic CFR timeline after muxing, independently of pixel
    # equality. This cannot establish timestamp alignment of provider inputs.
    mp4 = ffmpeg(["-f","h264","-i","pipe:0","-c:v","copy",
                  "-movflags","frag_keyframe+empty_moov","-f","mp4"],stream)
    probe = json.loads(subprocess.check_output(
        ["ffprobe","-v","error","-show_entries","stream=width,height:packet=pts_time",
         "-of","json","pipe:0"], input=mp4))
    if probe["streams"] != [{"width":128,"height":96*len(inputs)}]:
        raise ValueError("Unexpected composite dimensions")
    if [x["pts_time"] for x in probe["packets"]] != [f"{i/fps:.6f}" for i in range(25)]:
        raise ValueError("Synthetic presentation timeline changed")
    actual = ffmpeg(["-xerror","-threads","1","-i","pipe:0",
                     "-fps_mode","passthrough","-pix_fmt","yuv420p","-f","rawvideo"],mp4)
    if predictive:
        frame = 18432*len(inputs)
        if len(actual) != 25*frame or actual[:frame] != expected[:frame]:
            raise ValueError("Predictive control failed on independent frame")
        return dict(scope="NEGATIVE_CONTROL", differentBytes=sum(a != b for a,b in zip(actual,expected,strict=True)),
                    eligibleForPlayback=False)
    if len(expected) != 25*18432*len(inputs) or expected != actual:
        raise ValueError("Missing or different decoded tile pixels")
    return dict(inputs=len(inputs), frames=25, size=[128,96*len(inputs)],
                pixelSha256=hashlib.sha256(actual).hexdigest(), reencodes=0,
                scope="GENERATED_IDR_ONLY", fps=fps, eligibleForPlayback=False)


if __name__ == "__main__":
    inputs = [encode(x) for x in ("testsrc2","smptebars","testsrc","smptehdbars")]
    motion = [encode(x, True) for x in ("testsrc2","testsrc")]
    try:
        stack(motion)
    except ValueError:
        pass
    else:
        raise ValueError("IDR-only route admitted predictive input")
    main = [encode(x, main=True) for x in ("testsrc2","smptebars","testsrc","smptehdbars")]
    print(json.dumps([verify(inputs[:2]), verify(inputs), verify(motion, True),
                      verify(main[:2], fps=50), verify(main, fps=50)]))
