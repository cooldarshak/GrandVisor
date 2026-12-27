#!/usr/bin/env bash
# Recreate two aligned, test-only fMP4 readers. Identical AAC and programme.
# The extra camera exists only in reader B. No F1 assets or endpoints.
set -euo pipefail
dest="${1:-app/src/androidTest/assets}"
for lane in programme onboard; do
  camera=black
  if [[ "$lane" == onboard ]]; then camera=lime; fi
  ffmpeg -nostdin -v error -y -f lavfi -i "color=red:size=160x96:rate=25" \
    -f lavfi -i "color=$camera:size=160x96:rate=25" \
    -f lavfi -i "color=white:size=16x44:rate=25" \
    -f lavfi -i "sine=frequency=660:sample_rate=48000" \
    -filter_complex "[2:v]split=2[w][x];[0:v][w]overlay=x='mod(6*n,144)':y=26[p];[1:v][x]overlay=x='144-mod(4*n,144)':y=26:enable='eq($([[ "$lane" == onboard ]] && echo 1 || echo 0),1)'[c];[p][c]hstack=inputs=2[v]" \
    -map '[v]' -map 3:a -t 94.08 -c:v libx265 -threads 2 -pix_fmt yuv420p -preset ultrafast \
    -x265-params 'lossless=1:keyint=48:min-keyint=48:scenecut=0:bframes=0:log-level=error:pools=none:frame-threads=1' \
    -tag:v hvc1 -c:a aac -b:a 24k -movflags +empty_moov+frag_keyframe+default_base_moof+skip_trailer \
    "$dest/picker-$lane.mp4"
done
