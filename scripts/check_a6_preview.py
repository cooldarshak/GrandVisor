"""Independent HEVC pixel oracle. Synthetic clear media only, no account or network."""
import subprocess


def check():
    # Piecewise camera crops. A static coded canvas keeps the programme unchanged.
    width, height = 1920, 544
    pictures = bytearray()
    rectangles = []
    for frame in range(48):
        w, h = ((480, 270), (640, 360), (960, 540))[frame // 16]
        y = bytearray([16]) * (width*height)
        for row in range(540):
            pos = row * width
            y[pos:pos+960] = bytes([64]) * 960
            x = pos + 10 * frame
            y[x:x+12] = bytes([235]) * 12
            if row < h:
                y[pos+960:pos+960+w] = bytes([141]) * w
                x = pos + 960 + w - 16 - frame*4
                y[x:x+16] = bytes([215]) * 16
        pictures.extend(y)
        pictures.extend(bytes([128]) * (width*height//2))
        rectangles.append((w,h))
    def transcode(data, *args):
        return subprocess.run(["ffmpeg", "-xerror", "-nostdin", "-v", "error", *args, "pipe:1"],
                              input=data, capture_output=True, check=True).stdout
    encoded = transcode(pictures, "-f", "rawvideo", "-pix_fmt", "yuv420p", "-s", f"{width}x{height}",
                        "-r", "50", "-i", "pipe:0", "-c:v", "libx265", "-preset", "ultrafast",
                        "-x265-params", "lossless=1:keyint=16:min-keyint=16:scenecut=0:bframes=0:pools=none:frame-threads=1:log-level=error",
                        "-f", "hevc")
    decoded = transcode(encoded, "-f", "hevc", "-i", "pipe:0", "-pix_fmt", "yuv420p", "-f", "rawvideo")
    if decoded != pictures:
        raise ValueError("Cropped preview, programme or padding changed across a quality boundary")
    print(f"Verified {len(rectangles)} moving clear HEVC frames across 270p, 360p and 540p crops")


if __name__ == "__main__":
    check()
