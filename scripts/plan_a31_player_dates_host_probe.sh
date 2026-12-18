#!/usr/bin/env bash
# Run after plan_a2_session_shadow_host_probe.sh with a shared CARGO_TARGET_DIR.
# Requires the synthetic clear HEVC fixture, JDK, rustc and FFmpeg.
set -euo pipefail
repo="$(cd "$(dirname "$0")/.." && pwd)"
fixture="$(realpath "${GRANDVISOR_HEVC_TILE_FIXTURE_DIR:?Set the synthetic HEVC fixture directory}/reassembled.mp4")"
native="$repo/native/architecture-g"
deps="$(realpath "${CARGO_TARGET_DIR:-$native/target}/debug/deps")"
jars=("$deps"/libjni-*.rlib)
if [[ ! -f "${jars[0]}" || ${#jars[@]} != 1 ]]; then
    echo "Use one shared JNI dependency build in CARGO_TARGET_DIR" >&2
    exit 2
fi
work=$(mktemp -d /tmp/a31dates-jni.XXXX)
trap 'rm -rf "$work"' EXIT
cd "$work"
cp "$native"/src/{bmff,probe_dates}.rs .
cat > lib.rs <<'RS'
#![allow(dead_code)]
mod bmff;
mod probe_dates;
mod player_probe {
 mod android {
 use jni::{objects::JClass, sys::jint, JNIEnv};
RS
sed -n '/pub extern "system" fn Java_app_grandvisor_PlanA23ReplayProbeActivity_nativeStabilizeDates/,/^    }$/p' "$native/src/player_probe.rs" | sed '1i #[no_mangle]' >>lib.rs
echo '} }' >>lib.rs
rustc --edition=2021 --crate-type cdylib -L dependency="$deps" --extern jni="${jars[0]}" lib.rs -o libdates.so
cat > PlanA23ReplayProbeActivity.java <<'JAVA'
package app.grandvisor;
import java.io.*;
import java.lang.reflect.*;
public class PlanA23ReplayProbeActivity {
    private static native int nativeStabilizeDates(int fd);
    public static void main(String[] files)throws Exception {
        System.loadLibrary("dates");
        if (nativeStabilizeDates(-1)!=-1) throw new AssertionError();
        Field raw=FileDescriptor.class.getDeclaredField("fd");
        raw.setAccessible(true);
        for (String path:files) try(RandomAccessFile f=new RandomAccessFile(path,"rw")){
            long size=f.length();
            if(nativeStabilizeDates(raw.getInt(f.getFD()))!=1 || !f.getFD().valid() || f.length()!=size)
                throw new AssertionError();
        }
    }
}
JAVA
javac -d . PlanA23ReplayProbeActivity.java
for year in 2025 2026; do
ffmpeg -v error -i "$fixture" -map 0:v:0 -c copy -metadata creation_time=${year}-01-01T00:00:00Z "$year.mp4"
done
if cmp -s 2025.mp4 2026.mp4; then exit 1;fi
ffmpeg -v error -threads 1 -i 2025.mp4 -f framemd5 before.txt
java --add-opens java.base/java.io=ALL-UNNAMED -Djava.library.path=. app.grandvisor.PlanA23ReplayProbeActivity 2025.mp4 2026.mp4
cmp 2025.mp4 2026.mp4
ffmpeg -v error -threads 1 -i 2026.mp4 -f framemd5 after.txt
cmp before.txt after.txt
frames=$(grep -c '^0,' after.txt)
test "$frames" -eq 50
echo "PASS clear JNI date stabilization, $frames frames, identical timing and pixels"
