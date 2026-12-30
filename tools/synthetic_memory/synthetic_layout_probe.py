#!/usr/bin/env python3
"""Separate layout/packing experiment; no HEVC tile legality or device claim."""
if not __debug__:
    raise RuntimeError("Verification requires Python assertions. Run without -O or PYTHONOPTIMIZE.")

import json, pathlib, tempfile, math, sys
import numpy as np
import cv2
from synthetic_media_probe import N,FPS,planes,encode,decode,run,ff

def grid(n,unit,maxw=4096,maxh=2176):
    # Explicit assumption: primary 2x2 independent equally sized tiles; each onboard one tile.
    w,h=unit; required=4+n-1
    candidates=[(c*r*w*h,c,r) for c in range(2,min(8,maxw//w)+1) for r in range(2,min(8,maxh//h)+1) if c*r>=required]
    return min(candidates) if candidates else None

def resize(p,w,h):return cv2.resize(p,(w,h),interpolation=cv2.INTER_AREA)
def compose(t,n,lower):
    out=[np.full((1080,1920),16,np.uint8),np.full((540,960),128,np.uint8),np.full((540,960),128,np.uint8)]
    layout=[(0,0,180,1280,720)] if n==4 else [(0,0,270,960,540)]
    layout.extend([(i,1280,360*(i-1),640,360) for i in range(1,n)] if n==4 else [(i,960+480*((i-1)%2),270*((i-1)//2),480,270) for i in range(1,n)])
    for i,x,y,w,h in layout:
        for k,p in enumerate(planes(i,t)):
            d=1 if k==0 else 2
            if lower and i: p=resize(p,480//d,272//d)
            out[k][y//d:(y+h)//d,x//d:(x+w)//d]=resize(p,w//d,h//d)
    return b''.join(a.tobytes() for a in out)
def psnr(a,b):
    d=np.frombuffer(a,np.uint8).astype(np.float32)-np.frombuffer(b,np.uint8).astype(np.float32)
    mse=float(np.mean(d*d));return None if mse==0 else 10*math.log10(255**2/mse)
def main(path):
    result={'scope':'synthetic 8-bit software downsample/composition; no authorized ABR rendition, no overlay, no DRM','packing':{},'layouts':{}}
    for n in (4,8):
        area,c,r=grid(n,(960,544));result['packing'][str(n)]={'equal_32_ctb_tiles_assumed':True,'minimum_rectangular_geometry':[c*960,r*544],'area':area,'unique_area':(4+n-1)*960*544,'filler_area':area-(4+n-1)*960*544,'one_large_unsplit_tile_plus_small_tiles':'incompatible in this simple grid (missing crossing tile sizes)'}
    with tempfile.TemporaryDirectory() as td:
        d=pathlib.Path(td); size=1920*1080*3//2
        for n in (4,8):
            ref=d/'ref.yuv'; lower=d/'lower.yuv'; enc=d/'avc.mp4'; dec=d/'decoded.yuv'
            with ref.open('wb') as r,lower.open('wb') as l:
                for t in range(N):r.write(compose(t,n,False));l.write(compose(t,n,True))
            run(ff('-f','rawvideo','-pixel_format','yuv420p','-video_size','1920x1080','-framerate',FPS,'-i',ref,'-c:v','libx264','-threads','2','-preset','ultrafast','-crf','20',enc));decode(enc,dec)
            scores=[];quality=[]
            with ref.open('rb') as r,lower.open('rb') as l,dec.open('rb') as q:
                for t in range(N):
                    a=r.read(size);b=l.read(size);c=q.read(size);assert len(a)==len(b)==len(c)==size;scores.append(psnr(a,b));quality.append(psnr(a,c))
                assert not q.read(1)
            # Compare enlarged original source against 480x272 then upscaled; lost detail is observable.
            p=planes(1,0)[0]; enlargement=psnr(p.tobytes(),cv2.resize(resize(p,480,272),(960,544),interpolation=cv2.INTER_LINEAR).tobytes())
            result['layouts'][str(n)]={'frames':N,'canvas':[1920,1080],'lower_onboard_display_psnr_db':round(sum(scores)/len(scores),2),'avc_encoded_display_psnr_db':round(sum(quality)/len(quality),2),'enlarged_onboard_luma_psnr_db':round(enlargement,2),'avc_bytes':enc.stat().st_size,'unique_original_source_pixels':1920*1088+(n-1)*960*544,'unique_lower_source_pixels':1920*1088+(n-1)*480*272}
    pathlib.Path(path).write_text(json.dumps(result,indent=2)+'\n');print(json.dumps(result,indent=2))
if __name__=='__main__':main(sys.argv[1])
