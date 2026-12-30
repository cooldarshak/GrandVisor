#!/usr/bin/env bash
# Production JNI and reducer, real Kotlin coordinator/observer, synthetic
# reorder/cancel/seek or replay of one process's recorded safe scalar trace.
set -euo pipefail
cd "$(dirname "$0")/.."
root="$PWD"; work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/src" "$work/classes"
native="$root/native/architecture-g"
for module in session_core session_channel control_policy demand_scheduler camera_coordinator metadata_index lane_candidate; do cp "$native/src/$module.rs" "$work/src/"; done
cp "$native/Cargo.lock" "$work/"
# Keep Android transport dependencies target-specific. Only the JNI
# dependency is needed by this host library. Preserve the production lock.
{
    cat "$native/Cargo.toml"
    printf '\n[dependencies]\n'
    grep '^jni =' "$native/Cargo.toml"
    printf '\n[profile.dev]\ndebug = 0\nincremental = false\n'
} > "$work/Cargo.toml"
cat > "$work/src/lib.rs" <<'RS'
mod session_core;
mod session_channel;
mod control_policy;
mod demand_scheduler;
mod camera_coordinator;
mod metadata_index;
mod lane_candidate;
use jni::{objects::{JClass,JLongArray},sys::{jlong,jint,jboolean},JNIEnv};
use std::panic::{catch_unwind,AssertUnwindSafe};
RS
sed -n '/^fn a2_session_channel()/,/^\/\/ Keep the JNI export/p; /^\/\/ A12: caller owns/,/^}/p' "$native/src/jni_bridge.rs" >> "$work/src/lib.rs"
java="$root/app/src/main/java/app/grandvisor"
cat > "$work/Clock.java.tmp" <<'JAVA'
package android.os;
public final class SystemClock { public static long elapsedRealtime(){ return System.nanoTime()/1000000L; } }
JAVA
mv "$work/Clock.java.tmp" "$work/SystemClock.java"
cat > "$work/Log.java" <<'JAVA'
package android.util;
public final class Log { public static final java.util.List<String> events=new java.util.ArrayList<>(); public static int i(String tag,String text){events.add(text);return 0;} }
JAVA
cat > "$work/DiagnosticLogs.kt" <<'KT'
package app.grandvisor
internal object DiagnosticLogs { var recording=true }
internal object PlanA22Launch { val processSession="host-session" }
KT
# Compile the exact production lane owner, without dragging in Android's
# unrelated media holders in the same source file. Fail closed if extraction
# stops finding the class or its exception type.
{
    printf '%s\n' 'package app.grandvisor.tiled' 'import java.io.IOException'
    sed -n '/^internal data class ArchiveTimelineBarrier(/p; /^internal class ArchiveVodMediaException(/,/IOException(reason, cause)$/p' "$java/tiled/HevcArchiveVodSession.kt"
    awk '/^internal class ArchiveWorkAdmission\(/{capture=1} capture{print} capture && /^}/{exit}' "$java/tiled/ArchiveBufferPolicy.kt"
} > "$work/ArchiveWorkAdmission.kt"
grep -q '^internal class ArchiveWorkAdmission(' "$work/ArchiveWorkAdmission.kt"
grep -q '^}$' "$work/ArchiveWorkAdmission.kt"
# Extract the actual demand policy and native-first wrapper, not a second implementation.
{
    printf '%s\n' 'package app.grandvisor.tiled' 'internal object ArchiveBufferPolicy {'
    sed -n '/^    data class NativeDemand(/,/^    \/\*\* Restrict speculative groups/p' "$java/tiled/ArchiveBufferPolicy.kt" | head -n -1
    printf '%s\n' '}'
} > "$work/ArchiveDemandPolicy.kt"
grep -q 'fun demandWarmLimit' "$work/ArchiveDemandPolicy.kt"
cat > "$work/Process.java" <<'JAVA'
package android.os;
public final class Process { public static int myTid(){return -1;} }
JAVA
javac -d "$work/classes" "$root"/experiments/android-host-stubs/android/os/*.java "$java/NativeSessionShadow.java" "$work/SystemClock.java" "$work/Log.java" "$work/Process.java"
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$work/target}"
export RUSTFLAGS="--cfg reqwest_unstable"
cargo +1.91.1 build --locked --lib --manifest-path "$work/Cargo.toml"
# The coordinator ABI can be verified without the unrelated legacy Kotlin
# control harness. Exercise the same production Java declarations and exports.
if [[ ${1:-} == --camera-only ]]; then
    javac -cp "$work/classes" -d "$work/classes" "$root/experiments/plan-a2-session-shadow/CameraProbe.java"
    java -Djava.library.path="$CARGO_TARGET_DIR/debug" -cp "$work/classes" app.grandvisor.CameraProbe
    exit 0
fi
# Use the app's pinned JVM JSON dependency and the Kotlin distribution's
# coroutine runtime. android.jar only supplies throwing org.json stubs.
gradle_home="${GRADLE_USER_HOME:-$HOME/.gradle}"
json=( "$gradle_home"/caches/modules-2/files-2.1/org.json/json/20240303/*/json-20240303.jar )
kotlin_lib="$(dirname "$(realpath "$(command -v kotlinc)")")/../lib"
coroutines="$kotlin_lib/kotlinx-coroutines-core-jvm.jar"
[[ -r "${json[0]}" ]] || { echo "Missing org.json:json:20240303 in Gradle cache. Resolve app unit test dependencies first." >&2; exit 1; }
[[ -r "$coroutines" ]] || { echo "Missing kotlinx-coroutines-core-jvm.jar in Kotlin distribution." >&2; exit 1; }
host_cp="$work/classes:${json[0]}:$coroutines"
kotlinc -cp "$host_cp" "$java/PlanA2ActivationEvidence.kt" "$java/PlanA31OwnerTrace.kt" "$java/NativeSelectionShadowObserver.kt" "$java/SelectionTransitionCoordinator.kt" "$java/OriginRecoveryGate.kt" "$java/ControlSeekBatch.kt" "$java/PlaybackControlEffectPolicy.kt" "$java/PlaybackControlRouter.kt" "$java/tiled/ArchiveModelTrace.kt" "$java/tiled/ArchiveSchedulerShadow.kt" "$java/tiled/ArchiveMetadataSchedulerShadow.kt" "$java/tiled/MetadataIndexShadow.kt" "$java/tiled/ArchiveLaneCandidate.kt" "$java/tiled/ArchiveForegroundWorkerPolicy.kt" "$work/ArchiveWorkAdmission.kt" "$work/ArchiveDemandPolicy.kt" "$work/DiagnosticLogs.kt" "$root/experiments/plan-a2-session-shadow/Probe.kt" -include-runtime -d "$work/probe.jar"
java -Djava.library.path="$CARGO_TARGET_DIR/debug" -cp "$host_cp:$work/probe.jar" app.grandvisor.ProbeKt "$@"

# Start a new JVM and JNI registry. Never reuse the previous process' owners.
if [[ $# == 0 ]]; then
    java -Djava.library.path="$CARGO_TARGET_DIR/debug" -cp "$host_cp:$work/probe.jar" app.grandvisor.ProbeKt --control-restart
fi
