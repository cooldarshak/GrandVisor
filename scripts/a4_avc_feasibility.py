"""Legacy AVC controls using only generated, clear, independent sources."""
import math
import hashlib
import json
import subprocess


def ffmpeg(args, data=b''):
    return subprocess.run(['ffmpeg', '-loglevel', 'error', '-nostdin', *args, 'pipe:1'],
                          input=data, stdout=subprocess.PIPE, check=True).stdout


def source(pattern):
    return ffmpeg(['-f', 'lavfi', '-i', pattern + '=size=128x96:rate=25', '-frames:v', '25',
                   '-pix_fmt', 'yuv420p', '-c:v', 'libx264', '-threads', '1', '-g', '25',
                   '-bf', '0', '-crf', '18', '-f', 'h264'])


def raw_frames(data, width=128):
    raw = ffmpeg(['-f', 'h264', '-i', 'pipe:0', '-fps_mode', 'passthrough', '-pix_fmt',
                  'yuv420p', '-f', 'rawvideo'], data)
    size = width * 96 * 3 // 2
    if len(raw) % size:
        raise ValueError('Incomplete decoded frame')
    return [raw[i:i+size] for i in range(0, len(raw), size)]


def decode(data):
    return [hashlib.sha256(frame).digest() for frame in raw_frames(data)]


def composed_control(first, second):
    # Offline ground truth only. Two decodes and a re-encode cannot qualify
    # the mobile single-decoder route. Check every Y, U and V plane per tile.
    left, right = raw_frames(first), raw_frames(second)
    expected = []
    for a, b in zip(left, right, strict=True):
        planes = bytearray()
        offset = 0
        for width, height in ((128, 96), (64, 48), (64, 48)):
            for _ in range(height):
                planes.extend(a[offset:offset+width])
                planes.extend(b[offset:offset+width])
                offset += width
        expected.append(bytes(planes))
    encoded = ffmpeg(["-f","rawvideo","-s","256x96","-pix_fmt","yuv420p","-framerate","25",
                      "-i","pipe:0","-c:v","libx264","-threads","1","-profile:v","high",
                      "-crf","16","-bf","0","-g","25","-f","h264"], b"".join(expected))
    actual = raw_frames(encoded, 256)
    worst = 0
    for ref, frame in zip(expected, actual, strict=True):
        offset = 0
        for width, height in ((128, 96), (64, 48), (64, 48)):
            for side in (0, 1):
                errors = [ref[i]-frame[i] for row in range(height)
                          for i in range(offset+(row*2+side)*width, offset+(row*2+side+1)*width)]
                worst = max(worst, sum(x*x for x in errors)/len(errors))
            offset += 2*width*height
    if len(actual) != 25 or worst > 255**2 / 1000:
        raise ValueError("Missing frame or tile plane below 30 dB")
    return dict(outputFrames=len(actual), size=[256,96], inputDecodes=2, reencodes=1,
                worstPlanePsnrDb=round(10*math.log10(255**2/worst),2) if worst else "LOSSLESS",
                eligibleForPlayback=False, scope="SYNTHETIC_OFFLINE_TRANSCODE")


def run():
    first, second = source('testsrc2'), source('smptebars')
    a, b = decode(first), decode(second)
    actual = decode(first + second)
    if len(a) != 25 or len(b) != 25 or set(a).intersection(b) or actual != a + b:
        raise ValueError('Unexpected fixture or decoder behavior')
    return dict(inputFrames=[len(a), len(b)], outputFrames=len(actual),
                output='SEQUENTIAL_PICTURES', simultaneousComposition=False,
                positiveControl=composed_control(first, second),
                hardwareCompatibility='UNVERIFIED', scope='CLEAR_AVC_CONCATENATION_ONLY')


if __name__ == '__main__':
    print(json.dumps(run()))
