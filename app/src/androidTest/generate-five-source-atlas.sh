#!/bin/sh
# Synthetic FFmpeg moving test pattern with five distinct source markers.
set -eu
cd "$(dirname "$0")"
ffmpeg -hide_banner -loglevel error -f lavfi \
  -i 'testsrc2=size=1600x180:rate=10:duration=6' \
  -vf 'drawbox=x=20:y=20:w=100:h=35:color=red:t=fill,drawbox=x=340:y=20:w=100:h=35:color=lime:t=fill,drawbox=x=660:y=20:w=100:h=35:color=blue:t=fill,drawbox=x=980:y=20:w=100:h=35:color=yellow:t=fill,drawbox=x=1300:y=20:w=100:h=35:color=magenta:t=fill,format=yuv420p' \
  -c:v libx264 -preset medium -crf 20 -pix_fmt yuv420p \
  -movflags +faststart -an -y assets/five-source-atlas.mp4
