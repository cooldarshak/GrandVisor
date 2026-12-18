#!/usr/bin/env python3
"""Generate distinct, motion-constrained clear HEVC camera assets for device Rust composition.

Encode four independent one-second GOPs per source. Android retimes only the
CMAF mfhd/tfdt to make a 120-second finite HLS timeline; no pre-composed atlas.
"""
import argparse
import hashlib
import json
import struct
import subprocess
import tempfile
from concurrent.futures import ThreadPoolExecutor
from fractions import Fraction
from pathlib import Path

SECONDS=4
TIERS={"sd576":(1024,576,8,(25,50)), "hd704":(1280,704,8,(25,50)), "fhd1088":(1920,1088,4,(25,50))}

def run(args):
    subprocess.run(args,check=True,stdout=subprocess.DEVNULL,stderr=subprocess.PIPE)

def box_names(raw):
    at=0; names=[]
    while at<len(raw):
        if len(raw)-at<8: raise ValueError("truncated MP4 box")
        size,kind=struct.unpack_from(">I4s",raw,at)
        if size<8 or size>len(raw)-at: raise ValueError("invalid MP4 box")
        names.append(kind);at+=size
    return names

def verify(path,width,height,fps):
    result=json.loads(subprocess.check_output(["ffprobe","-v","error","-select_streams","v:0","-show_streams","-show_packets","-show_entries","stream=width,height,codec_name,codec_tag_string,avg_frame_rate,time_base:packet=pts,dts,duration,flags","-of","json",str(path)]))
    stream,=result["streams"]
    if (stream["width"],stream["height"],stream["codec_name"],stream["codec_tag_string"])!=(width,height,"hevc","hvc1"): raise ValueError("unexpected camera format")
    if Fraction(stream["avg_frame_rate"])!=fps: raise ValueError("wrong camera cadence")
    packets=result["packets"]; step=Fraction(1,fps)/Fraction(stream["time_base"])
    if step.denominator!=1 or len(packets)!=SECONDS*fps: raise ValueError("wrong camera sample count")
    for index,p in enumerate(packets):
        if int(p["pts"])!=index*step or int(p["dts"])!=index*step or int(p["duration"])!=step: raise ValueError("noncontiguous camera timing")
        if ("K" in p["flags"])!=(index%fps==0): raise ValueError("non-independent camera GOP")
    raw=path.read_bytes()
    if box_names(raw)!=[b"ftyp",b"moov"]+[b"moof",b"mdat"]*SECONDS: raise ValueError("unexpected CMAF shape")
    return hashlib.sha256(raw).hexdigest()

def generate(root,quality,width,height,fps,index):
    path=root/"rust-feed"/quality/str(fps)/f"feed-{index}.mp4"
    path.parent.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="rust-camera-") as temp:
        yuv=Path(temp)/"source.yuv"; hevc=Path(temp)/"source.hevc"
        # Every source differs in its actual encoded pixels, not just its label.
        run(["ffmpeg","-hide_banner","-loglevel","error","-nostdin","-y","-f","lavfi","-i",f"testsrc2=size={width}x{height}:rate={fps}","-vf",f"hue=h={index*41},drawbox=x={16+index*36}:y=16:w=32:h=32:color=white:t=fill","-frames:v",str(SECONDS*fps),"-pix_fmt","yuv420p","-f","rawvideo",str(yuv)])
        run(["kvazaar","--input",str(yuv),"--input-res",f"{width}x{height}","--input-fps",str(fps),"--input-format","P420","--frames",str(SECONDS*fps),"--output",str(hevc),"--preset","ultrafast","--qp","34","--period",str(fps),"--vps-period","0","--gop","0","--no-open-gop","--tiles","2x2","--slices","tiles","--no-wpp","--mv-constraint","frametilemargin","--no-tmvp","--threads","1","--no-info","--no-psnr","--hash","none"])
        run(["ffmpeg","-hide_banner","-loglevel","error","-nostdin","-y","-r",str(fps),"-f","hevc","-i",str(hevc),"-c:v","copy","-tag:v","hvc1","-video_track_timescale","90000","-movflags","+frag_keyframe+empty_moov+default_base_moof+skip_trailer",str(path)])
    digest=verify(path,width,height,fps)
    return dict(asset=str(path.relative_to(root)),quality=quality,width=width,height=height,fps=fps,camera=index,seconds=SECONDS,sha256=digest,bytes=path.stat().st_size)

def verify_manifest(root):
    manifest=json.loads((root/"rust-feed/manifest.json").read_text())
    if manifest.get("schema")!=1 or manifest.get("logicalSeconds")!=120 or manifest.get("encoder")!="Kvazaar" or manifest.get("motionConstraint")!="frametilemargin":
        raise ValueError("wrong cached fixture protocol")
    expected={(q,fps,i):(w,h) for q,(w,h,n,rates) in TIERS.items() for fps in rates for i in range(n)}
    seen=set();digests={}
    for r in manifest["sources"]:
        k=(r["quality"],r["fps"],r["camera"])
        if k not in expected or k in seen:raise ValueError("wrong cached camera inventory")
        q,fps,i=k;w,h=expected[k]
        rel=f"rust-feed/{q}/{fps}/feed-{i}.mp4"
        path=root/rel
        if r["asset"]!=rel or (r["width"],r["height"],r["seconds"])!=(w,h,SECONDS) or path.stat().st_size!=r["bytes"]:
            raise ValueError("wrong cached camera metadata")
        digest=verify(path,w,h,fps)
        if digest!=r["sha256"]:raise ValueError("cached camera hash mismatch")
        seen.add(k);digests.setdefault((q,fps),set()).add(digest)
    if seen!=set(expected) or any(len(v)!=sum(1 for q,fps,i in expected if (q,fps)==k) for k,v in digests.items()):
        raise ValueError("missing or duplicate cached camera")
    print(json.dumps(dict(sources=len(seen),bytes=sum(r["bytes"] for r in manifest["sources"]),verified=True,cache_revalidated=True)))

def reusable_sources(root):
    try:
        manifest=json.loads((root/"rust-feed/manifest.json").read_text())
        if not isinstance(manifest,dict) or not isinstance(manifest.get("sources"),list) or (manifest.get("schema"),manifest.get("logicalSeconds"),manifest.get("encoder"),manifest.get("motionConstraint"))!=(1,120,"Kvazaar","frametilemargin"):
            return {}
    except (ValueError,OSError,TypeError):
        return {}
    expected={(q,f,i):(w,h) for q,(w,h,n,rates) in TIERS.items() for f in rates for i in range(n)}
    rows={};duplicates=set();seen=set()
    for r in manifest.get("sources",[]):
        try:
            k=(r["quality"],r["fps"],r["camera"])
            if k in seen:
                duplicates.add(k);continue
            seen.add(k)
            if k not in expected:continue
            q,f,i=k;w,h=expected[k]
            rel=f"rust-feed/{q}/{f}/feed-{i}.mp4";path=root/rel
            if (r["asset"]!=rel or (r["width"],r["height"],r["seconds"])!=(w,h,SECONDS)
                or path.stat().st_size!=r["bytes"] or verify(path,w,h,f)!=r["sha256"]):continue
            rows[k]=r
        except (ValueError,KeyError,OSError,TypeError,subprocess.SubprocessError):continue
    for k in duplicates:rows.pop(k,None)
    by_digest={}
    for k,r in rows.items():
        by_digest.setdefault((k[0],k[1],r["sha256"]),[]).append(k)
    for keys in by_digest.values():
        if len(keys)>1:
            for k in keys:rows.pop(k,None)
    return rows

def main(argv=None):
    p=argparse.ArgumentParser();p.add_argument("output",type=Path);p.add_argument("--jobs",type=int,default=2);p.add_argument("--verify-only",action="store_true");p.add_argument("--extend",action="store_true");a=p.parse_args(argv)
    if a.verify_only:return verify_manifest(a.output)
    tasks=[(a.output,q,w,h,fps,i) for q,(w,h,n,rates) in TIERS.items() for fps in rates for i in range(n)]
    cached=reusable_sources(a.output) if a.extend else {}
    missing=[t for t in tasks if (t[1],t[4],t[5]) not in cached]
    with ThreadPoolExecutor(max_workers=max(1,min(4,a.jobs))) as pool:
        fresh=list(pool.map(lambda t:generate(*t),missing))
    combined=dict(cached)
    for r in fresh:combined[(r["quality"],r["fps"],r["camera"])]=r
    rows=[combined[(t[1],t[4],t[5])] for t in tasks]
    print(json.dumps(dict(reused=len(cached),generated=len(fresh))),flush=True)
    for q,(_,_,n,rates) in TIERS.items():
        for fps in rates:
            digests=[r["sha256"] for r in rows if r["quality"]==q and r["fps"]==fps]
            if len(digests)!=n or len(set(digests))!=n: raise ValueError("duplicate or missing camera assets")
    manifest=dict(schema=1,encoder="Kvazaar",logicalSeconds=120,motionConstraint="frametilemargin",sources=rows)
    manifest_path=a.output/"rust-feed/manifest.json"
    # Publish only after all required files and identities were verified.
    with tempfile.NamedTemporaryFile(mode="w",dir=manifest_path.parent,prefix=".manifest-",delete=False) as out:
        pending=Path(out.name)
        out.write(json.dumps(manifest,indent=2)+"\n")
    try:
        pending.replace(manifest_path)
    finally:
        pending.unlink(missing_ok=True)
    print(json.dumps(dict(sources=len(rows),bytes=sum(r["bytes"] for r in rows),verified=True)))
if __name__=="__main__":main()
