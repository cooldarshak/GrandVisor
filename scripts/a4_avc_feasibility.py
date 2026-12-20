"""Negative control for legacy AVC. Only generated, clear, independent sources."""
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


def decode(data):
    raw = ffmpeg(['-f', 'h264', '-i', 'pipe:0', '-fps_mode', 'passthrough', '-pix_fmt',
                  'yuv420p', '-f', 'rawvideo'], data)
    size = 128 * 96 * 3 // 2
    if len(raw) % size:
        raise ValueError('Incomplete decoded frame')
    return [hashlib.sha256(raw[i:i+size]).digest() for i in range(0, len(raw), size)]


def run():
    first, second = source('testsrc2'), source('smptebars')
    a, b = decode(first), decode(second)
    actual = decode(first + second)
    if len(a) != 25 or len(b) != 25 or set(a).intersection(b) or actual != a + b:
        raise ValueError('Unexpected fixture or decoder behavior')
    return dict(inputFrames=[len(a), len(b)], outputFrames=len(actual),
                output='SEQUENTIAL_PICTURES', simultaneousComposition=False,
                hardwareCompatibility='UNVERIFIED', scope='CLEAR_AVC_CONCATENATION_ONLY')


if __name__ == '__main__':
    print(json.dumps(run()))
