"""Self-identifying HEVC pictures. Each half carries its own 9-bit frame counter."""
import hashlib
import pathlib
import subprocess

def pictures(camera):
    for tick in range(480):
        bars = b''.join(bytes([235 if tick & (1 << bit) else 16]) * 16 for bit in range(9))
        left = bytes([235])*16 + bars
        right = bytes([16])*160 if not camera else bytes([90*camera])*16 + bars
        yield (left + right)*96 + bytes([128])*(320*48)

def build(dest):
    dest.mkdir(parents=True, exist_ok=True)
    for cam in range(3):
        raw = b''.join(pictures(cam))
        for gop in (96, 48, 24, 10, 4):
            fn = dest / f'{gop}-{cam}.mp4'
            subprocess.run(['ffmpeg','-y','-v','error','-f','rawvideo','-pix_fmt','yuv420p',
                '-s','320x96','-r','50','-i','pipe:0','-an','-c:v','libx265','-preset','ultrafast',
                '-x265-params',f'lossless=1:keyint={gop}:min-keyint={gop}:scenecut=0:bframes=0:open-gop=0:pools=none:frame-threads=1:log-level=error',
                '-tag:v','hvc1',str(fn)],input=raw,check=True)
            decoded = subprocess.check_output(['ffmpeg','-v','error','-i',str(fn),
                '-pix_fmt','yuv420p','-f','rawvideo','pipe:1'])
            if decoded != raw:
                raise ValueError(f'Counter mismatch {fn}')
            print(fn.name, hashlib.sha256(fn.read_bytes()).hexdigest())

if __name__ == '__main__':
    build(pathlib.Path('generated/assets'))
