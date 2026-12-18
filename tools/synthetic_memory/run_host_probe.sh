#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
out=$(mkdir -p "${1:?Usage: run_host_probe.sh OUTPUT_DIRECTORY}" && cd "$1" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
src="$repo/app/src/main/java/app/grandvisor"
files=("$src/tiled/HevcArchiveAtlasPlan.kt" "$src/ArchiveForwardBufferPolicy.kt" "$src/ArchiveBufferHold.kt" "$src/SteadyArchiveFreeTrimPolicy.kt")
expected=(59ce75749a2618d31845b6c0e4839762b5b3da67 31072de555ab8f94b54bb07b7467194cf1b42f6d 9d41e82e3bcc93c96ac1a482cad2c759b732938f 9bd52dac0bbde03d824b823c280853db25fd1303)
for i in "${!files[@]}"; do
    test "$(git hash-object "${files[$i]}")" = "${expected[$i]}" || { echo "Source changed: ${files[$i]}; rebaseline explicitly" >&2; exit 1; }
done
kotlinc "${files[@]}" "$here/SyntheticPolicyProbe.kt" -include-runtime -d "$work/policy.jar"
java -jar "$work/policy.jar" > "$out/policy.txt"
python3 - "$here/SyntheticPolicyProbe.kt" "$work/CandidateTmp.kt" <<'PY'
import sys
s=open(sys.argv[1]).read()
s=s.replace('budget:Int,speed:Float){','budget:Int,speed:Float,minLowMs:Long){')
s=s.replace('val target=if(budget==0||rebuffer||now-lastRebuffer<120000)null else p.target(now,speed)','val original=if(budget==0||rebuffer||now-lastRebuffer<120000)null else p.target(now,speed)\n        val target=original?.let { val low=max(it.lowUs,minLowMs*1000); val high=max(it.highUs,low+5760000); if(high>=50000000)null else it.copy(lowUs=low,highUs=high) }')
s=s.replace('budget=$budget meanMiB','budget=$budget minLowMs=$minLowMs meanMiB')
s=s.replace('fun main(){atlas();safety();for(n in listOf(4,8))for(s in listOf("fast","variable","outage"))for(speed in listOf(1f,1.5f))for(b in listOf(0,36,48,55))sim(n,s,b,speed);trim()}','fun main(){for(n in listOf(4,8))for(s in listOf("fast","variable","outage"))for(speed in listOf(1f,1.5f))for(low in listOf(25000L,30000L,35000L,40000L))sim(n,s,55,speed,low)}')
open(sys.argv[2],'w').write(s)
PY
test "$(git hash-object "$work/CandidateTmp.kt")" = 45f83fa3015463b5b1f0246ba11ba42a0dc92767
kotlinc "${files[@]}" "$work/CandidateTmp.kt" -include-runtime -d "$work/candidate.jar"
java -jar "$work/candidate.jar" > "$out/candidate.txt"
# Run sequentially for clean measurements. Python needs numpy and opencv-python;
# FFmpeg needs libx265/libx264, and Linux /proc/PID/smaps_rollup must be readable.
OPENBLAS_NUM_THREADS=1 python3 "$here/synthetic_media_probe.py" "$out/media.json"
OPENBLAS_NUM_THREADS=1 python3 "$here/synthetic_layout_probe.py" "$out/layout.json"
sha256sum "$out/policy.txt" "$out/candidate.txt" "$out/media.json" "$out/layout.json"
