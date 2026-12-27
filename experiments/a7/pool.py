"""Read-only check of Rust Atlas on 1080p + 4/8/22 independently encoded 270p views."""
import hashlib
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import subprocess
import tempfile
from previews import panel, GOP, FPS

HERE = Path(__file__).resolve().parent


def encode(args, *, driver=None, scale=None):
    root, cam = args
    size = scale or (4 if cam == 0 else 1)
    width, height = 512*size, 320*size
    es = root / f'{cam}.hevc'
    mp4 = root / f'{cam}.mp4'
    cmd = ['kvazaar','--input','-','--input-res',f'{width}x{height}','--input-fps',str(FPS),
           '--input-format','P420','--frames',str(GOP),'--output',str(es),'--preset','ultrafast',
           '--qp','26','--period',str(GOP),'--vps-period','0','--gop','0','--no-open-gop',
           '--no-wpp','--mv-constraint','frametilemargin','--no-tmvp','--threads','1',
           '--no-info','--no-psnr','--hash','none']
    if size>1:
        cmd += ['--tiles',f'{size}x{size}','--slices','tiles']
    with (root/f'{cam}.log').open('wb') as log, subprocess.Popen(cmd,stdin=subprocess.PIPE,stderr=log) as proc:
        for tick in range(GOP):
            p = panel(cam if driver is None else driver,tick,size)
            coded = bytearray([16])*(width*height)
            stride = 480*size
            for y in range(270*size):
                coded[y*width:y*width+stride] = p[y*stride:(y+1)*stride]
            proc.stdin.write(coded)
            proc.stdin.write(bytes([128])*(width*height//2))
        proc.stdin.close()
        if proc.wait():
            raise ValueError((root/f'{cam}.log').read_text()[-300:])
    subprocess.run(['ffmpeg','-y','-v','error','-r','50','-f','hevc','-i',str(es),'-c:v','copy',
        '-tag:v','hvc1','-video_track_timescale','90000','-movflags',
        '+frag_keyframe+empty_moov+default_base_moof+skip_trailer',str(mp4)],check=True)
    data = mp4.read_bytes()
    start = data.index(b'moof')-4
    (root/f'{cam}.init').write_bytes(data[:start])
    (root/f'{cam}.frag').write_bytes(data[start:])


def verify(path,n):
    cols,rows = {4:(5,4),8:(6,4),22:(7,6)}[n]
    origins = [(0,0)] + [(x*512,y*320) for y in range(rows) for x in range(cols)
                         if x>=4 or y>=4][:n]
    w,h = cols*512,rows*320
    with subprocess.Popen(['ffmpeg','-v','error','-xerror','-threads','4','-i',str(path),
            '-pix_fmt','yuv420p','-f','rawvideo','pipe:1'],stdout=subprocess.PIPE) as decode:
        for tick in range(GOP):
            frame = decode.stdout.read(w*h*3//2)
            if len(frame)!=w*h*3//2:
                raise ValueError('missing picture')
            for cam,(x,y) in enumerate(origins):
                scale = 1 if cam else 4
                offset = (y+135*scale)*w+x
                marker = sum((frame[offset+(2*j+1)*15*scale]>128)<<j for j in range(16))
                if marker!=(1 | cam<<1 | tick<<6 | (scale-1)<<13 | 1<<15):
                    raise ValueError((n,cam,tick,marker))
        if decode.stdout.read(1) or decode.wait():
            raise ValueError('decode failure')
    print(f'onboards={n} verified_synchronized_markers={GOP*(n+1)}')


def run(root):
    lib=root/'libpitwall_g0.rlib'
    subprocess.run(['rustc','--edition=2021','-O','--crate-name','pitwall_g0','--crate-type','rlib',
        str(HERE.parents[1]/'native/architecture-g/src/lib.rs'),'-o',str(lib)],check=True)
    subprocess.run(['rustc','--edition=2021','-O',str(HERE/'pool.rs'),'--extern',
                     f'pitwall_g0={lib}','-o',str(root/'pool')],check=True)
    with ThreadPoolExecutor(max_workers=3) as executor:
        list(executor.map(encode,[(root,i) for i in range(26)]))
    subprocess.run([str(root/'pool'),str(root)],check=True)
    for n in (4,8,22):
        verify(root/f'out{n}.mp4',n)
    output = root/'pool22.mp4'
    subprocess.run(['ffmpeg','-v','error','-i',str(root/'out22.mp4'),'-map','0:v','-c','copy',
                    '-movflags','+faststart','-fflags','+bitexact','-y',str(output)],check=True)
    verify(output,22)
    checked_in = HERE/'src/main/assets/pool22.mp4'
    verify(checked_in,22)
    for asset in (output,checked_in):
        print(asset.name,hashlib.sha256(asset.read_bytes()).hexdigest())


if __name__=='__main__':
    with tempfile.TemporaryDirectory() as d:
        run(Path(d))
