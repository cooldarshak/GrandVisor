#!/bin/sh
# Synthetic FFmpeg test pattern with a yellow geometry border; no external media.
set -eu
cd "$(dirname "$0")"
ffmpeg -hide_banner -loglevel error -f lavfi \
  -i 'testsrc2=size=288x148:rate=10:duration=4' \
  -vf 'pad=320:180:16:16:color=yellow,format=yuv420p' \
  -c:v libx264 -preset medium -crf 18 -pix_fmt yuv420p \
  -movflags +faststart -an -y assets/single-feed-motion.mp4
