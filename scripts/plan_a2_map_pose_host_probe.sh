#!/usr/bin/env bash
# Exact production JNI function, native packet, Kotlin adapter and reference
# damping compiled for host. No Android display or performance claim.
set -euo pipefail
cd "$(dirname "$0")/.."
root="$PWD"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/src" "$work/classes"
native="$root/native/architecture-g"
cp "$native/src/map_pose.rs" "$work/src/"
cp "$native/src/hud_jni.rs" "$native/src/a3_boundary_metrics.rs" "$work/src/"
cp "$native/src/jni_buffers.rs" "$work/src/"
cp "$native/src/compact_timing.rs" "$native/src/hot_path.rs" "$native/src/overlay_geometry.rs" "$work/src/"
cp "$native/Cargo.lock" "$work/"
sed 's/\[target\.\x27cfg(target_os = "android")\x27\.dependencies\]/[dependencies]/' "$native/Cargo.toml" > "$work/Cargo.toml"
cat > "$work/src/lib.rs" <<'RS'
mod map_pose;
mod hud_jni;
mod a3_boundary_metrics;
mod jni_buffers;
mod compact_timing;
mod hot_path;
mod overlay_geometry;
use std::sync::{Mutex,OnceLock};
use jni::sys::jobject;
use jni::{objects::{JClass,JByteBuffer},sys::{jlong,jint},JNIEnv};
use std::{panic::{catch_unwind,AssertUnwindSafe},slice};
RS
grep -E '^const (INVALID|PANIC): jint' "$native/src/jni_bridge.rs" >> "$work/src/lib.rs"
printf '#[no_mangle]\n' >> "$work/src/lib.rs"
sed -n '/^pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeMapPoseFrame(/,/^}/p' "$native/src/jni_bridge.rs" >> "$work/src/lib.rs"
sed -n '/^use jni::objects::{JFloatArray,JIntArray,JLongArray,JObjectArray,JByteArray,JShortArray};/,/^pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeFloorIndices(/p' "$native/src/jni_bridge.rs" | head -n -2 | sed 's/use crate::hot_path::{self,/use crate::hot_path::{/' >> "$work/src/lib.rs"
printf '#[no_mangle]\n' >> "$work/src/lib.rs"
sed -n '/^pub extern .* fn Java_app_grandvisor_tiled_NativeHotPath_nativeCircuitOwnerOpen(/,/^pub extern .* fn Java_app_grandvisor_tiled_NativeHotPath_nativePrepareGeometry(/p' "$native/src/jni_bridge.rs" | head -n -2 >> "$work/src/lib.rs"
for symbol in nativeRowOrder nativePrepareGeometry nativeProjectGeometry nativeProjectCircuitOutline; do
    printf '#[no_mangle]\n' >> "$work/src/lib.rs"
    sed -n "/^pub extern .* fn Java_app_grandvisor_tiled_NativeHotPath_$symbol(/,/^}/p" "$native/src/jni_bridge.rs" >> "$work/src/lib.rs"
done
sed -n '/^\/\/ A native generation owns the rank cache;/,/^pub extern .* fn Java_app_grandvisor_tiled_NativeHotPath_nativeAvcAnnexB(/p' "$native/src/jni_bridge.rs" | head -n -2 >> "$work/src/lib.rs"
# Optional current compiled app runtime: exercise the actual live timing
# reducer and compact history against extracted production JNI, not stand-ins.
if [[ -n "${A3_LIVE_TIMING_APP_CLASSES:-}" ]]; then
    cp "$native/src/replay_positions.rs" "$work/src/"
    printf 'mod replay_positions;\nuse jni::sys::jboolean;\n' >> "$work/src/lib.rs"
    for symbol in nativeReplayPositions nativeReplayTowerSimple nativeMiniSectorDelta nativeTowerLifecycle nativeLapStateTransition nativeReplayComplexFields nativeRetirementState; do
        printf '#[no_mangle]\n' >> "$work/src/lib.rs"
        sed -n "/^pub extern .* fn Java_app_grandvisor_tiled_NativeHotPath_$symbol(/,/^}/p" "$native/src/jni_bridge.rs" >> "$work/src/lib.rs"
    done
fi
sed '/^import androidx.annotation.Keep;/d; /^@Keep$/d' "$root/app/src/main/java/app/grandvisor/tiled/NativeHotPath.java" > "$work/NativeHotPath.java"
cat > "$work/NativeStitchingEngine.java" <<'JAVA'
package app.grandvisor.tiled;
final class NativeStitchingEngine {
    static void ensureLibraryLoaded(){System.loadLibrary("pitwall_g0");}
    static boolean isLibraryReady(){return true;}
}
JAVA
cat > "$work/Log.java" <<'JAVA'
package android.util;
public final class Log {
    public static int i(String tag,String text){return 0;}
    public static int w(String tag,String text){return 0;}
}
JAVA
cat > "$work/Process.java" <<'JAVA'
package android.os;
public final class Process { public static int myTid(){return -1;} }
JAVA
# The host JVM needs the signature only. Android device tests exercise bitmap locking.
printf 'package android.graphics; public final class Bitmap {}\n' > "$work/Bitmap.java"
javac -d "$work/classes" "$root"/experiments/android-host-stubs/android/os/*.java "$work/Bitmap.java" "$work/NativeHotPath.java" "$work/NativeStitchingEngine.java" "$work/Log.java" "$work/Process.java"
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$work/target}"
export RUSTFLAGS="--cfg reqwest_unstable"
cargo +1.91.1 build --locked --lib --manifest-path "$work/Cargo.toml"
kotlinc -cp "$work/classes" "$root/app/src/main/java/app/grandvisor/PlanA2ActivationEvidence.kt" "$root/app/src/main/java/app/grandvisor/NativeMapPoseCandidate.kt" "$root/app/src/main/java/app/grandvisor/NativeCircuitProjection.kt" "$root/app/src/main/java/app/grandvisor/MapDotMotion.kt" "$root/app/src/main/java/app/grandvisor/MapPoseDispatch.kt" "$root/app/src/main/java/app/grandvisor/TowerRankPacket.kt" "$root/experiments/plan-a2-map-pose/Probe.kt" -include-runtime -d "$work/probe.jar"
java -Djava.library.path="$CARGO_TARGET_DIR/debug" -cp "$work/classes:$work/probe.jar" app.grandvisor.ProbeKt

if [[ -n "${A3_LIVE_TIMING_APP_CLASSES:-}" ]]; then
    test -f "$A3_LIVE_TIMING_APP_CLASSES"
    test -f "${A3_LIVE_TIMING_JSON_JAR:?Set exact host JSON jar path}"
    cp="$work/classes:$A3_LIVE_TIMING_APP_CLASSES:$A3_LIVE_TIMING_JSON_JAR"
    kotlinc -Xfriend-paths="$A3_LIVE_TIMING_APP_CLASSES" -cp "$cp" "$root/experiments/plan-a3-live-timing/Probe.kt" -include-runtime -d "$work/live-probe.jar"
    java -Djava.library.path="$CARGO_TARGET_DIR/debug" -cp "$cp:$work/live-probe.jar" app.grandvisor.ProbeKt
fi
