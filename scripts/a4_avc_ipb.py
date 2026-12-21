"""Independent pixel check for Rust IPB slice weaving on generated clear video."""
import argparse
import struct
import subprocess
import tempfile
from pathlib import Path
from a4_avc_temporal import ffmpeg, parse, bits, pack, ue, hashes


def source(pattern, size):
    return ffmpeg(["-f","lavfi","-i",pattern+"=size="+size+":rate=50","-frames:v","50",
                   "-colorspace","bt709","-color_primaries","bt709","-color_trc","bt709",
                   "-pix_fmt","yuv420p","-c:v","libx264","-profile:v","main","-threads","1",
                   "-x264-params","keyint=25:aud=1:repeat-headers=1:slices=1:bframes=1:"
                   "b-adapt=0:ref=2:weightp=0:weightb=0:scenecut=0","-f","h264"])


def header(nal, lanes):
    old = bits(nal)
    prefix = ue(0)*4 + ue(2)
    tail = ue(1)+ue(2)+"1"
    clock = f"{1:032b}{100:032b}"
    if not old[24:].startswith(prefix) or not old.endswith(tail) or old.count(clock)!=1:
        raise ValueError("Unexpected source SPS")
    body = old[24+len(prefix):-len(tail)].replace(clock, f"{1:032b}{100*lanes:032b}")
    # Avoid requiring a UHD decoder for the 128x96 instrumentation control.
    # Level 4.2 accommodates 720p at 100 fps (360,000 MB/s), while
    # 200 fps needs 5.1. Use the fixture geometry, not the source level.
    geometry=old[24+len(prefix):]
    levels={(8,6):(42,42,42),(60,34):(42,42,42),(80,45):(42,51,51),(120,68):(51,52,52)}
    level=next(pair[lanes-2] for (w,h),pair in levels.items()
               if geometry.startswith("0"+ue(w-1)+ue(h-1)))
    return pack(103,old[:16]+f"{level:08b}"+ue(0)+ue(3)+ue(0)+ue(4)+ue(2*lanes)
                +body+ue(lanes)+ue(2*lanes)+"1")


def wide_headers(stream, bottom, wide_poc=False):
    """Make an independent seven-bit source fixture, preserving CABAC bytes."""
    output = bytearray()
    for index, frame in enumerate(parse(stream)):
        for kind,nal in frame.items():
            if kind==7:
                raw=bits(nal)
                assert raw[24:28]=="1111"
                nal=pack(nal[0], raw[:25]+ue(3)+raw[26:27]+(ue(3) if wide_poc else raw[27])+raw[28:])
            elif kind==8:
                assert nal==bytes.fromhex("68ea83cb20")
                if bottom:
                    raw=bits(nal)
                    nal=pack(nal[0],raw[:3]+"1"+raw[4:])
            elif kind in (1,5):
                raw=bits(nal)
                pos=0
                def take(n):
                    nonlocal pos
                    pos+=n
                    return int(raw[pos-n:pos],2)
                def code():
                    return take(2*(raw.index("1",pos)-pos)+1)-1
                first_mb=code()
                assert first_mb==0
                t=code()
                pps=code()
                assert t in (5,6,7) and pps==0
                start=pos
                take(4)
                if kind==5: code()
                take(4)
                delta=pos
                if kind==5: take(2)
                else:
                    if t==6: take(1)
                    if take(1):
                        code()
                        if t==6: code()
                    flags=take(2)
                    assert flags==0
                    code()
                code()
                if code()!=1:
                    code()
                    code()
                poc = raw[delta-4:delta]
                if wide_poc:
                    # Restore the MSBs that wrapped at the old 4-bit boundary.
                    i = index % 25
                    value = 2 * (0 if i == 0 else i + (1 if i % 2 else -1))
                    assert value % 16 == int(poc, 2)
                    poc = f"{value:07b}"
                new = raw[:start]+"000"+raw[start:delta-4]+poc+("1" if bottom else "")+raw[delta:pos]
                nal=pack(nal[0],new+"1"*(-len(new)%8)+raw[pos+(-pos%8):])
            output.extend(b"\0\0\0\1"+nal)
    return bytes(output)


def weave(tool, inputs, assets=None, wide=False):
    lanes=len(inputs)
    if lanes not in (2,3,4):
        raise ValueError("Unsupported lane count")
    if wide:
        originals=inputs
        originals_sps=parse(inputs[0])[0][7]
        inputs=[wide_headers(x,i==0) for i,x in enumerate(inputs)]
        for old,new in zip(originals,inputs,strict=True):
            if hashes(old)!=hashes(new):
                raise ValueError("Changed independent source pixels")
    slices=bytearray([lanes])
    prefix=[]
    for index, group in enumerate(zip(*(parse(x) for x in inputs), strict=True)):
        intra=index%25==0
        if intra and any(f[7]!=group[0][7] or f[8]!=bytes.fromhex("68fa83cb20" if wide and i==0 else "68ea83cb20")
                         for i,f in enumerate(group)):
            raise ValueError("Unexpected or mixed configuration")
        if intra:
            for f in group:
                for unit in (f[7],f[8]):
                    slices.extend(struct.pack(">H",len(unit))+unit)
        for lane,f in enumerate(group):
            prefix.append([f[9]]+([header(originals_sps if wide else f[7],lanes),bytes.fromhex("68ea83cb20")] if intra and not lane else []))
            nal=f[5 if intra else 1]
            display=index if intra else index+(1 if index%25%2 else -1)
            slices.extend(struct.pack(">BQI",lane,display*20000,len(nal))+nal)
    data=subprocess.check_output([tool],input=slices)
    out=bytearray()
    pos=0
    packets=bytearray()
    timestamps=[]
    for packet_index,units in enumerate(prefix):
        if len(units)==3:
            for k in (1,2):
                size=struct.unpack_from(">H",data,pos)[0]
                pos+=2
                if data[pos:pos+size]!=units[k]:
                    raise ValueError("Rust parameter mismatch")
                units[k]=data[pos:pos+size]
                pos+=size
        begin=len(out)
        pts,length=struct.unpack_from(">QI",data,pos)
        frame,lane=divmod(packet_index,lanes)
        # Independent decode-to-display mapping for each closed 25-frame GOP.
        order=[0]+[v for pair in range(2,25,2) for v in (pair,pair-1)]
        expected_us=(frame//25*25+order[frame%25])*20000+lane*20000//lanes
        if pts!=expected_us:
            raise ValueError("Unexpected camera or picture presentation time")
        timestamps.append(pts)
        pos+=12
        unit=data[pos:pos+length]
        pos+=length
        for nal in units+[unit]:
            out.extend(b"\0\0\0\1"+nal)
        if assets:
            packets.extend(struct.pack(">QI",pts,len(out)-begin)+out[begin:])
    if sorted(timestamps)!=[i*20_000//lanes for i in range(50*lanes)]:
        raise ValueError("Incorrect presentation times")
    if assets:
        csd=prefix[0][1:]
        assets.mkdir(exist_ok=True,parents=True)
        (assets/f"avc-ipb-{lanes}.bin").write_bytes(
            b"".join(struct.pack(">I",len(nal)+4)+b"\0\0\0\1"+nal for nal in csd)+packets)
    assert pos==len(data)
    return out


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--android-assets",type=Path)
    assets=parser.parse_args().android_assets
    with tempfile.TemporaryDirectory() as tmp:
        tool=Path(tmp)/"weave"
        subprocess.run(["rustc","--edition=2021",str(Path(__file__).with_suffix(".rs")),"-o",tool],check=True)
        for size in ("128x96","960x540","1280x720","1920x1080"):
            if assets and size!="128x96": continue
            inputs=[source(p,size) for p in ("testsrc2","testsrc","smptebars","smptehdbars")]
            expected=[hashes(x) for x in inputs]
            for n in (2,3,4):
                actual=hashes(weave(tool,inputs[:n],assets))
                reference=[x for group in zip(*expected[:n],strict=True) for x in group]
                if len(actual)!=50*n or actual!=reference:
                    raise ValueError((size,n,len(actual),[i for i,x in enumerate(actual) if x!=reference[i]][:8]))
                if hashes(weave(tool,inputs[:n],assets,wide=True))!=reference:
                    raise ValueError("Wide-header reorder mismatch")
                if assets:
                    (assets/f"avc-ipb-{n}.sha256").write_bytes(b"".join(x+b"\n" for x in reference))
                print(size,n,len(actual),"IPB pictures matched per input header width (4 and 7 bits)",flush=True)
