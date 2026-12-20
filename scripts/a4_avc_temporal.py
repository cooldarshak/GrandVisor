"""Clear test-only AVC temporal multiplex. No provider input or app admission."""
import argparse
import json
from pathlib import Path
import re
import subprocess
from a4_avc_feasibility import ffmpeg
from a4_avc_slices import bits, pack, ue


def generate(pattern, profile, size="128x96"):
    return ffmpeg(["-f","lavfi","-i",pattern+"=size="+size+":rate=50","-frames:v","50",
                   "-pix_fmt","yuv420p","-c:v","libx264","-profile:v",profile,
                   "-colorspace","bt709","-color_primaries","bt709","-color_trc","bt709","-level:v","3.2" if size=="1280x720" else "4.2",
                   "-threads","1","-x264-params",
                   "keyint=25:aud=1:repeat-headers=1:slices=1:bframes=0:ref=1:weightp=0:scenecut=0",
                   "-f","h264"])


def parse(stream):
    result = []
    for nal in re.split(rb"\x00{2,}\x01", stream):
        if not nal or nal[0]&31 == 6:
            continue
        kind = nal[0]&31
        if kind == 9:
            result.append({})
        if not result or kind in result[-1]:
            raise ValueError("Multiple slices or missing delimiter")
        result[-1][kind] = nal
    if len(result)!=50 or any(set(f)!=({9,7,8,5} if i%25==0 else {9,1}) for i,f in enumerate(result)):
        raise ValueError("Expected two aligned 25-picture GOPs")
    return result


def sps(nal, lanes, size):
    data = bits(nal)
    params = ue(0)+ue(0)+ue(2)
    if size=="128x96":
        shape = "0"+ue(7)+ue(5)+"1101"
        level = 42
    elif size=="1280x720":
        # 80 x 45 macroblocks at 100 or 200 fps. Level 4.2 covers
        # 360,000 MB/s, four cameras need level 5.1 for 720,000 MB/s.
        shape = "0"+ue(79)+ue(44)+"1101"
        level = {2:42,4:51}[lanes]
    elif size=="1920x1080":
        # 120 x 68 coded macroblocks and 8 cropped luma lines. 50 fps
        # per lane exceeds level 4.2 at two lanes and 5.1 at four.
        shape = "0"+ue(119)+ue(67)+"111"+ue(0)*3+ue(4)+"1"
        level = {2:51,4:52}[lanes]
    else:
        raise ValueError("Unsupported geometry")
    if int(data[:8],2) not in (66,77) or not data[24:].startswith(params+ue(1)+shape):
        raise ValueError("Unsupported picture parameters")
    # Preserve aspect, color and all other VUI fields. Accept only the
    # timing and reference restriction emitted for our controlled streams.
    old_rate = f"{1:032b}{100:032b}"
    limits = "00011"+ue(0)+ue(0)+ue(11)+ue(11)+ue(0)
    vui = data[24+len(params+ue(1)+shape):]
    if vui.count(old_rate)!=1 or not vui.endswith(limits+ue(1)+"1"):
        raise ValueError("Unexpected timing or reference limits")
    vui = vui.replace(old_rate,f"{1:032b}{100*lanes:032b}")[:-4]+ue(lanes)+"1"
    return pack(nal[0],data[:16]+f"{level:08b}"+params+ue(lanes)+shape+vui)


def rewrite(nal, number, lanes, cabac):
    data = bits(nal)
    p = 0

    def read(n):
        nonlocal p
        p += n
        if p>len(data):
            raise ValueError("Truncated slice")
        return int(data[p-n:p],2)

    def code():
        zeros = data.index("1",p)-p
        return read(2*zeros+1)-1

    intra = (nal[0]&31)==5
    if not nal[0]&96 or code()!=0 or code()!=(7 if intra else 5) or code()!=0:
        raise ValueError("Expected one reference I/P slice")
    if read(4)!=(number//lanes)%16:
        raise ValueError("Source discontinuity")
    prefix = data[:p-4]+f"{number%16:04b}"
    if intra:
        code()
        if read(2) or number>=lanes:
            raise ValueError("Unexpected IDR marking")
        if number==0:
            return nal
        # Only lane zero resets the shared decoded picture buffer.
        prefix += "0"
    else:
        if read(3):
            raise ValueError("Unexpected active reference override, list or marking")
        # Reorder L0 so index zero points to the previous picture of this
        # camera, including across a four-bit frame_num wrap.
        prefix += "01"+ue(0)+ue(lanes-1)+ue(3)+"0"
    start = p
    if not intra and cabac:
        code()
    code()  # slice_qp_delta
    if code()!=1:
        code()
        code()
    header = prefix + data[start:p]
    if cabac:
        while p%8:
            if read(1)!=1:
                raise ValueError("Expected CABAC alignment")
        header += "1"*(-len(header)%8)
    return pack((nal[0]&96)|1,header+data[p:])


def weave(inputs, size="128x96"):
    lanes = len(inputs)
    if lanes not in (2,4):
        raise ValueError("Fixture expects two or four cameras")
    result = []
    for i,group in enumerate(zip(*(parse(x) for x in inputs),strict=True)):
        if i%25==0:
            if any(f[k]!=group[0][k] for f in group for k in (7,8)):
                raise ValueError("Parameter mismatch")
            params = group[0][8]
            cabac = bits(params)[2]=="1"
        for lane,f in enumerate(group):
            result.append(f[9])
            if not i%25 and not lane:
                result.extend([sps(f[7],lanes,size),params])
            result.append(rewrite(f[1 if i%25 else 5],(i%25)*lanes+lane,lanes,cabac))
    return b"".join(b"\x00\x00\x00\x01"+n for n in result)


def hashes(stream):
    out = ffmpeg(["-xerror","-threads","1","-i","pipe:0","-fps_mode","passthrough",
                  "-pix_fmt","yuv420p","-f","framehash"],stream)
    return [line.rsplit(b",",1)[1].strip() for line in out.splitlines() if not line.startswith(b"#")]


def verify(inputs, size="128x96", assets=None):
    mux = weave(inputs,size)
    mp4 = ffmpeg(["-f","h264","-i","pipe:0","-c:v","copy","-movflags","frag_keyframe+empty_moov","-f","mp4"],mux)
    pts = json.loads(subprocess.check_output(["ffprobe","-v","error","-show_entries","packet=pts_time",
                                              "-of","json","pipe:0"],input=mp4))["packets"]
    lanes = len(inputs)
    if [x["pts_time"] for x in pts]!=[f"{i/(50*lanes):.6f}" for i in range(50*lanes)]:
        raise ValueError("Timing mismatch")
    actual = hashes(mp4)
    expected = [x for group in zip(*(hashes(s) for s in inputs),strict=True) for x in group]
    if len(actual)!=50*lanes or actual!=expected:
        raise ValueError("Decoded picture mismatch")
    if assets is not None:
        assets.mkdir(exist_ok=True, parents=True)
        (assets/f"avc-temporal-{lanes}.mp4").write_bytes(mp4)
        (assets/f"avc-temporal-{lanes}.sha256").write_bytes(b"".join(x+b"\n" for x in expected))
    return dict(size=size,cameras=lanes, matchedPictures=len(pts), outputFps=50*lanes,
                scope="GENERATED_SINGLE_REFERENCE_IP",eligibleForPlayback=False)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--android-assets", type=Path)
    args = parser.parse_args()
    for profile in ("baseline","main"):
        samples = [generate(x, profile) for x in ("testsrc2","testsrc","smptebars","smptehdbars")]
        for n in (2,4):
            print(json.dumps(dict(profile=profile,**verify(samples[:n],assets=args.android_assets if profile=="main" else None))))
    for size in ("1280x720","1920x1080"):
        hd = [generate(x,"main",size) for x in ("testsrc2","testsrc","smptebars","smptehdbars")]
        for n in (2,4):
            print(json.dumps(dict(profile="main",**verify(hd[:n],size))))
