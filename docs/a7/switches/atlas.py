"""Generate independent clear main, preview and upgrade lanes. No outside media."""
import subprocess as sp
import sys
from pathlib import Path
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
sys.path.insert(0,str(ROOT/'experiments/a7'))
import pool
from source_probe import inspect_mp4


def cadence_controls(folder):
    # Repeat exactly the same 24-picture closed group four times. Only this
    # input compatibility control repeats its barcode at each 480 ms boundary.
    short=folder/'short'
    short.mkdir()
    try:
        pool.GOP=24
        for cam in (0,1,2):
            pool.encode((short,cam))
            output=folder/f'{10+cam}.mp4'
            payload=(short/f'{cam}.hevc').read_bytes()*4
            sp.run(['ffmpeg','-v','error','-r','50','-f','hevc','-i','pipe:0','-c:v','copy',
                    '-tag:v','hvc1','-video_track_timescale','90000','-movflags',
                    '+empty_moov+default_base_moof+skip_trailer','-frag_duration','1920000',
                    output],input=payload,check=True)
            raw=output.read_bytes()
            if raw.count(b'moof')!=1:
                raise ValueError('expected one parent')
            pos=raw.index(b'moof')-4
            (folder/f'{10+cam}.init').write_bytes(raw[:pos])
            (folder/f'{10+cam}.frag').write_bytes(raw[pos:])
            for path,expected in [(folder/f'{cam}.mp4',1),(output,4)]:
                info=inspect_mp4(path)
                if info['samples']!=96 or len(info['idrPtsDtsUs'])!=expected or any(
                        gap!=(480000,480000) for gap in info['idrGapsUs']):
                    raise ValueError('wrong IDR pattern')
    finally:
        pool.GOP=96



def run(folder):
    library=folder/'libpitwall_g0.rlib'
    sp.run(['rustc','--edition=2021','-O','--crate-name','pitwall_g0','--crate-type','rlib',
            ROOT/'native/architecture-g/src/lib.rs','-o',library],check=True)
    sp.run(['rustc','--edition=2021','-O',HERE/'atlas.rs','--extern',f'pitwall_g0={library}',
            '-o',folder/'atlas'],check=True)
    for i in (0,1,2,3):
        pool.encode((folder,i))
    for i,driver in [(5,1),(6,3)]:
        pool.encode((folder,i),driver=driver,scale=2)
    cadence_controls(folder)
    sp.run([folder/'atlas',folder],check=True)
    # Concatenate elementary access units in one uninterrupted software decode.
    stream=b''.join(sp.check_output(['ffmpeg','-v','error','-i',folder/f'group{i}.mp4',
        '-map','0:v','-c','copy','-bsf:v','hevc_mp4toannexb','-f','hevc','-']) for i in range(4))
    raw=folder/'switches.hevc'
    raw.write_bytes(stream)
    w,h=3072,1280
    checks=0
    with sp.Popen(['ffmpeg','-v','error','-xerror','-threads','3','-i',raw,'-pix_fmt','yuv420p',
                   '-f','rawvideo','pipe:1'],stdout=sp.PIPE) as dec:
        for i in range(4*96):
            picture=dec.stdout.read(w*h*3//2)
            driver=1 if i<192 else 3
            slots=[(0,0,0,4),(driver,2048,640,1),(2,2560,640,1)]
            if i//96%2:
                slots.append((driver,2048,0,2))
            for camera,x,y,size in slots:
                start=(y+135*size)*w+x
                mark=sum((picture[start+(2*j+1)*15*size]>128)<<j for j in range(16))
                if mark!=(1|camera<<1|(i%96)<<6|(size-1)<<13|1<<15):
                    raise ValueError(('wrong frame',i,camera,mark))
                checks+=1
        if dec.stdout.read(1) or dec.wait():
            raise ValueError('frame count or decode error')
    print('same_configuration=true frames=384 verified_markers=',checks)


if __name__=='__main__':
    with tempfile.TemporaryDirectory() as directory:
        run(Path(directory))
