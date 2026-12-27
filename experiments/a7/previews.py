"""Generate ONE closed HEVC group per alternative. No broadcast media or account."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys

DEST = Path('generated/assets')
FPS, GOP = 50, 96
W, H = 480, 270
# Programme, full-resolution upgrade, four 270p preview slots.
SMALL = [(0, 0, 0, 2)] + [(i+1, i, 2, 1) for i in range(4)]


def panel(cam, tick, scale):
    """A moving lane, a 16-cell optical barcode, and native-resolution fine detail."""
    width, height = W*scale, H*scale
    mark = 1 | cam << 1 | tick << 6 | (scale-1) << 13 | 1 << 15
    bars = b''.join(bytes([225 if mark & (1 << i) else 26])*(width//16) for i in range(16))
    road = bytearray([51 + (cam * 19) % 85])*width
    x = (tick*5 + cam*29) % W * scale
    road[x:min(width,x+36*scale)] = bytes([205])*min(width-x, 36*scale)
    detail = (b'\x30\xa0'* (width//2))*(4*scale)
    return (road*(height//3) + bars*(height//3) + road*(height//3-4*scale) + detail)


def image(cols, rows, layout, tick):
    width, height = cols*W, rows*H
    y = bytearray([16]) * (width*height)
    for cam, col, row, size in layout:
        src = panel(cam, tick, size)
        for j in range(H*size):
            pos = (row*H+j)*width + col*W
            y[pos:pos+W*size] = src[j*W*size:(j+1)*W*size]
    return y + bytes([128])*(width*height//2)


def encode(name, cols, rows, layout, interval=GOP):
    width, height = cols*W, rows*H
    filename = DEST / (name+'.mp4')
    with subprocess.Popen(['ffmpeg','-y','-v','error','-f','rawvideo','-pix_fmt','yuv420p',
            '-s',f'{width}x{height}','-r',str(FPS),'-i','pipe:0','-an','-c:v','libx265',
            '-preset','ultrafast','-x265-params',
            f'keyint={interval}:min-keyint={interval}:scenecut=0:bframes=0:open-gop=0:qp=23:pools=none:frame-threads=2:log-level=error',
            '-tag:v','hvc1',str(filename)], stdin=subprocess.PIPE) as enc:
        for i in range(GOP):
            enc.stdin.write(image(cols,rows,layout,i))
        enc.stdin.close()
        if enc.wait():
            raise RuntimeError(name)
    info = json.loads(subprocess.check_output(['ffprobe','-v','error','-show_packets',
        '-show_entries','packet=pts_time,flags','-of','json',str(filename)]))['packets']
    if len(info)!=GOP or any(float(p['pts_time'])!=i/FPS or ('K' in p['flags'])!=(i%interval==0)
                             for i,p in enumerate(info)):
        raise ValueError('Invalid entry cadence')
    with subprocess.Popen(['ffmpeg','-v','error','-i',str(filename),'-pix_fmt','yuv420p',
                           '-f','rawvideo','pipe:1'],stdout=subprocess.PIPE) as dec:
        for i in range(GOP):
            data = dec.stdout.read(width*height*3//2)
            if len(data)!=width*height*3//2:
                raise ValueError('Missing frame')
            for cam, col, row, size in layout:
                offset = (row*H+size*H//2)*width + col*W
                mark = sum((data[offset+(2*j+1)*W*size//32] > 128) << j for j in range(16))
                if mark != (1 | cam << 1 | i << 6 | (size-1) << 13 | 1 << 15):
                    raise ValueError((name, i, cam, mark))
        if dec.wait():
            raise ValueError('decode failed')
    print(name,width,height,len(layout)-1,filename.stat().st_size,
          hashlib.sha256(filename.read_bytes()).hexdigest(),flush=True)


def pool(n, cols):
    slots = [(x,y) for y in range(8) for x in range(cols) if x>=2 or y>=2][:n]
    height = max(y for x,y in slots)+1
    encode(f'pool{n}',cols,height,[(0,0,0,2)]+[(i,x,y,1) for i,(x,y) in enumerate(slots,1)])


if __name__ == '__main__':
    DEST.mkdir(parents=True,exist_ok=True)
    if '--switches' in sys.argv:
        # Same programme stamp in every variant. A choice only changes on a closed entry.
        for interval in (96, 24):
            for mask in (0, 1, 2):
                layout = [SMALL[0]] + [SMALL[i] for i in (1, 2) if mask & (1 << (i - 1))]
                encode(f'entry{interval}m{mask}', 2, 3, layout, interval)
        for mask in range(16):
            layout = [SMALL[0]] + [s for s in SMALL[1:] if mask & (1 << (s[0] - 1))]
            encode(f'roster{mask}', 4, 3, layout)
        for i in range(1, 5):
            encode(f'focus{i}', 4, 3, [SMALL[0], SMALL[i], (i, 2, 0, 2)])
        sys.exit(0)
    if '--compact' in sys.argv:
        encode('pair',2,3,SMALL[:3])
        encode('base',2,3,SMALL[:1])
        for i in (1,2):
            encode(f'compact{i}',2,3,[SMALL[0],SMALL[i]])
            encode(f'likely{i}',2,3,SMALL[:i+1])
        sys.exit(0)
    encode('main',4,3,SMALL[:1])
    for i in (1,2,3,4):
        encode(f'pick{i}',4,3,SMALL[:i+1])
        encode(f'solo{i}',4,3,[SMALL[0],SMALL[i]])
        encode(f'upgrade{i}',4,3,SMALL+[(i,2,0,2)])
    pool(8,4)
    pool(25,6)
