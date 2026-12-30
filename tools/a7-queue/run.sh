#!/usr/bin/env bash
set -euo pipefail
lab="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$lab/../.." && pwd)"
run="$(mktemp -d)"
echo "Results in $run"
cd "$run"
for n in {0..8}; do
    ffmpeg -nostdin -v error -f lavfi \
      -i "testsrc2=s=128x64:r=50,hue=h=$((40*n)),pad=256:128:64:32:black" \
      -frames:v 96 -c:v libx265 -pix_fmt yuv420p -preset ultrafast \
      -x265-params 'log-level=error:pools=none:frame-threads=1:wpp=0:scenecut=0:bframes=2:b-adapt=0:b-pyramid=0:open-gop=0:keyint=96:min-keyint=96:temporal-layers=0:crf=29:weightp=0:weightb=0:temporal-mvp=0:info=0:ref=1:merange=16' \
      -tag:v hvc1 -movflags empty_moov+frag_keyframe+default_base_moof+skip_trailer \
      -video_track_timescale 50000 "clip$n.mp4"
done
mkdir -p native/architecture-g
cp -R "$repo/native/architecture-g/src" native/architecture-g/
ln -s "$repo/app" app
printf '\n' >> native/architecture-g/src/lib.rs
cat "$lab/fixture.rs" >> native/architecture-g/src/lib.rs
rustc --edition=2021 --test native/architecture-g/src/lib.rs -o generate
./generate --exact camera_replacement_inputs
app="$repo/app/src/main/java/app/grandvisor"
kotlinc -J-XX:TieredStopAtLevel=1 -jvm-target 17 -nowarn "$app"/{CameraDeliveryPolicy,ArchiveCameraReadAhead,CatchUpCodecAdapter,PreviousKeyframe,tiled/HevcCatchUpProof}.kt "$lab"/*.kt -d test.jar
for size in 2 3 9; do
    (cd "$size" && kotlin -cp ../test.jar app.grandvisor.QueueCheckKt "$size" && python3 "$lab/verify.py")
done
