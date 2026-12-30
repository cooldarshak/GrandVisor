#!/usr/bin/env python3
"""Host-only clear synthetic media. No Android, DRM, or compressed-domain proof."""
if not __debug__:
    raise RuntimeError("Verification requires Python assertions. Run without -O or PYTHONOPTIMIZE.")

import json, os, pathlib, subprocess, sys, tempfile, time, statistics, hashlib, mmap
import numpy as np
N=24
FPS=50
SM=(960,544); BIG=(1920,1088)
CASES={"uniform_old":(1920,1088,[(1,0,0),(2,960,0),(3,0,544),(3,960,544)]),"uniform_min":(960,1632,[(1,0,0),(2,0,544),(3,0,1088)]),"four":(1920,2176,[(0,0,0),(1,0,1088),(2,960,1088),(3,0,1632),(3,960,1632)]),"eight_old":(3840,2176,[(0,0,0),(1,1920,0),(2,2880,0),(3,1920,544),(4,2880,544),(5,0,1088),(6,960,1088),(7,1920,1088),(7,2880,1088),(7,0,1632),(7,960,1632),(7,1920,1632),(7,2880,1632)]),"eight_candidate":(2880,2176,[(0,0,0),(1,1920,0),(2,1920,544),(3,0,1088),(4,960,1088),(5,1920,1088),(6,0,1632),(7,960,1632),(7,1920,1632)])}
def run(a): return subprocess.run(a,check=True,stdout=subprocess.PIPE,stderr=subprocess.PIPE)
def ff(*a): return ['ffmpeg','-nostdin','-hide_banner','-loglevel','error','-y',*map(str,a)]
def pattern(i,t,w,h):
    x=np.arange(w,dtype=np.uint16)[None,:];y=np.arange(h,dtype=np.uint16)[:,None]
    return ((x//16*7+y//16*11+i*23+t*3+((x-t*17-i*29)%w<96)*45)%220+16).astype(np.uint8)
def planes(i,t):
    w,h=BIG if i==0 else SM
    return pattern(i,t,w,h),np.full((h//2,w//2),40+i*20,dtype=np.uint8),np.full((h//2,w//2),200-i*15,dtype=np.uint8)
def write_raw(path,w,h,placements):
    with path.open('wb') as f:
        for t in range(N):
            a=[np.full((h,w),16,dtype=np.uint8),np.full((h//2,w//2),128,dtype=np.uint8),np.full((h//2,w//2),128,dtype=np.uint8)]
            for i,x,y in placements:
                for k,p in enumerate(planes(i,t)):
                    d=1 if k==0 else 2; a[k][y//d:y//d+p.shape[0],x//d:x//d+p.shape[1]]=p
            for p in a: f.write(p.tobytes())
def encode(raw,out,w,h):
    run(ff('-f','rawvideo','-pixel_format','yuv420p','-video_size',f'{w}x{h}','-framerate',FPS,'-i',raw,'-an','-c:v','libx265','-preset','ultrafast','-x265-params','lossless=1:pools=2:frame-threads=1:wpp=0:keyint=12:min-keyint=12:scenecut=0:bframes=0:log-level=error','-tag:v','hvc1',out))
def decode(src,out): run(ff('-threads',2,'-i',src,'-pix_fmt','yuv420p','-f','rawvideo',out))
def frame_hashes(path,w,h,placements,source_hashes):
    # Compare each decoded source crop plane byte-for-byte, not whole-layout hash.
    size=w*h*3//2; checked=0
    with path.open('rb') as f:
        for t in range(N):
            buf=f.read(size); assert len(buf)==size
            frame=np.frombuffer(buf,dtype=np.uint8); p=[frame[:w*h].reshape(h,w),frame[w*h:w*h*5//4].reshape(h//2,w//2),frame[w*h*5//4:].reshape(h//2,w//2)]
            for i,x,y in placements:
                sw,sh=BIG if i==0 else SM; parts=[]
                for k,a in enumerate(p):
                    d=1 if k==0 else 2; parts.append(a[y//d:(y+sh)//d,x//d:(x+sw)//d].tobytes())
                assert hashlib.sha256(b''.join(parts)).hexdigest()==source_hashes[i][t],(i,t); checked+=1
        assert not f.read(1)
    return checked
def pss(pid):
    try:
        for line in pathlib.Path(f'/proc/{pid}/smaps_rollup').read_text().splitlines():
            if line.startswith('Pss:'):return int(line.split()[1])/1024
    except (OSError,ProcessLookupError):pass
    return None
def measure(commands):
    # Synchronized sample sums only while every participant is alive; per-device host only.
    start=time.monotonic(); procs=[]; prev=None; err=[]; samples=[]
    for j,cmd in enumerate(commands):
        e=tempfile.TemporaryFile();err.append(e);p=subprocess.Popen(cmd,stdin=prev,stdout=subprocess.PIPE if j<len(commands)-1 else subprocess.DEVNULL,stderr=e)
        if prev is not None:prev.close()
        prev=p.stdout;procs.append(p)
    while any(p.poll() is None for p in procs):
        values=[pss(p.pid) for p in procs]
        if all(x is not None for x in values):samples.append(sum(values))
        time.sleep(.01)
    for p,e in zip(procs,err):
        e.seek(0);msg=e.read();e.close();assert p.returncode==0,msg
    assert samples
    return {'peak_sampled_pss_mib':round(max(samples),2),'samples':len(samples),'wall_s':round(time.monotonic()-start,3)}
def graphics_model():
    # Page-touched anonymous CPU buffers: proof of ownership accounting, NOT graphics memory.
    import gc
    result={};base=pss(os.getpid()); size=1920*1080*4
    def alloc():
        b=mmap.mmap(-1,size);b[:]=b'\x01'*size;return b
    a=[alloc() for _ in range(3)]; first=pss(os.getpid()); aliases=list(a); shared=pss(os.getpid()); b=[alloc() for _ in range(3)];dup=pss(os.getpid());
    for v in b:v.close()
    del b,aliases;gc.collect();retired=pss(os.getpid());
    for v in a:v.close()
    del a;gc.collect(); end=pss(os.getpid())
    return dict(base=base,three=first,aliased=shared,six=dup,after_duplicate_retire=retired,after_all_retire=end,one_buffer_mib=size/1048576)
def main(out):
    result={'scope':'CPU software FFmpeg libx265/libx264 and anonymous mmap; NOT production stitching, GPU or Android','frames':N,'fps':FPS,'ffmpeg':run(['ffmpeg','-version']).stdout.decode().splitlines()[0],'cases':{},'pipeline':{},'ownership':graphics_model()}
    with tempfile.TemporaryDirectory() as td:
        d=pathlib.Path(td);raw=d/'raw.yuv';decoded=d/'decoded.yuv'; sources={}
        for i in range(8):
            w,h=BIG if i==0 else SM;src=d/f'source{i}.mp4';write_raw(raw,w,h,[(i,0,0)]);encode(raw,src,w,h);decode(src,decoded);data=decoded.read_bytes();step=w*h*3//2;assert len(data)==step*N;sources[i]=[hashlib.sha256(data[j*step:(j+1)*step]).hexdigest() for j in range(N)]
        for name,(w,h,places) in CASES.items():
            src=d/f'{name}.mp4';write_raw(raw,w,h,places);encode(raw,src,w,h);decode(src,decoded);checked=frame_hashes(decoded,w,h,places,sources);probe=json.loads(run(['ffprobe','-v','error','-select_streams','v:0','-show_entries','stream=width,height,avg_frame_rate:packet=pts,dts,flags','-of','json',str(src)]).stdout);packets=probe['packets'];assert len(packets)==N and sum('K' in p['flags'] for p in packets)==2
            result['cases'][name]={'width':w,'height':h,'pixels':w*h,'bytes':src.stat().st_size,'crop_frames_checked':checked,'keyframes':2,'fps':probe['streams'][0]['avg_frame_rate']}
            if name in ('four','eight_old','eight_candidate'):
                base=ff('-threads',2,'-i',src,'-an');scale='scale=1920:1080:force_original_aspect_ratio=decrease,pad=1920:1080:(ow-iw)/2:(oh-ih)/2';direct=base+['-f','null','-'];scaled=base+['-filter_threads','2','-vf',scale,'-f','null','-'];enc=base+['-filter_threads','2','-vf',scale,'-c:v','libx264','-threads','2','-preset','ultrafast','-crf','20','-f','mpegts','-'];receiver=ff('-threads',2,'-f','mpegts','-i','pipe:0','-f','null','-'); tests={'decode': [direct], 'scale_only':[scaled],'transcode_and_receive':[enc,receiver]};res={k:[] for k in tests}
                for rep in range(3):
                    for k in (list(tests) if rep%2==0 else list(reversed(tests))):res[k].append(measure(tests[k]))
                result['pipeline'][name]=res
                encfile=d/'1080.mp4';run(base+['-filter_threads','2','-vf',scale,'-c:v','libx264','-threads','2','-preset','ultrafast','-crf','20',str(encfile)]);v=json.loads(run(['ffprobe','-v','error','-count_frames','-select_streams','v:0','-show_entries','stream=width,height,nb_read_frames,avg_frame_rate','-of','json',str(encfile)]).stdout)['streams'][0];assert v['width']==1920 and v['height']==1080 and int(v['nb_read_frames'])==N;result['cases'][name]['transcoded_1080_bytes']=encfile.stat().st_size
            print(name,result['cases'][name],flush=True)
    pathlib.Path(out).write_text(json.dumps(result,indent=2)+'\n');print(json.dumps(result['ownership']),flush=True)
if __name__=='__main__':main(sys.argv[1])
