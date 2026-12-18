#!/usr/bin/env bash
# Standalone synthetic diagnostic, never a production GrandVisor APK.
# Packaging is explicit and gated by the isolated Java tests and four ABI links.
set -euo pipefail
cd "$(dirname "$0")"
mode="${1:---verify-only}"
case "$mode" in --verify-only|--package) ;; *) echo "usage: $0 [--verify-only|--package]" >&2; exit 2;; esac
root="$(git rev-parse --show-toplevel)"
# The repository intentionally tracks gradlew as 0644. Invoke it through
# bash so a fresh checkout works without chmod; retain explicit overrides.
if [[ -n "${GRADLE_COMMAND:-}" ]]; then
  gradle_cmd=("$GRADLE_COMMAND")
else
  gradle_cmd=(bash "$root/gradlew")
fi
ndk="${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the installed pinned Android NDK}"
nm="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-nm"
test -x "$nm"
export CARGO_BUILD_JOBS="${CARGO_BUILD_JOBS:-2}"
(
  cd native
  cargo clippy --locked --target aarch64-linux-android -- -D warnings
  cargo ndk --platform 31 -t arm64-v8a -t armeabi-v7a -t x86 -t x86_64 -o out build --locked --release
  for abi in arm64-v8a armeabi-v7a x86 x86_64; do
    test -s "out/$abi/libgrandvisor_player_pilot.so"
    "$nm" -D --defined-only "out/$abi/libgrandvisor_player_pilot.so" |
      grep -E 'Java_app_grandvisor_playerpilot_PilotActivity_nativePlay$'
  done
)
"${gradle_cmd[@]}" --no-daemon --max-workers=1 :app:testDebugUnitTest :app:compileDebugJavaWithJavac :app:lintDebug
if [[ "$mode" == "--package" ]]; then
  "${gradle_cmd[@]}" --no-daemon --max-workers=1 :app:assembleDebug
  apk=app/build/outputs/apk/debug/app-debug.apk
  test -s "$apk"
  python3 - "$apk" "$root" <<'PY'
import hashlib, json, pathlib, subprocess, sys, zipfile
apk=pathlib.Path(sys.argv[1]); root=pathlib.Path(sys.argv[2])
with zipfile.ZipFile(apk) as z:
    for abi in ("arm64-v8a","armeabi-v7a","x86","x86_64"):
        assert z.getinfo(f"lib/{abi}/libgrandvisor_player_pilot.so").file_size>0
    fixtures={}
    for name in ("single-feed-motion.mp4","synthetic-hevc-50fps.mp4"):
        fixtures[name]=hashlib.sha256(z.read("assets/"+name)).hexdigest()
receipt={"scope":"ISOLATED_SYNTHETIC_VIDEO_ONLY_NOT_RELEASE",
         "sourceSha":subprocess.check_output(["git","-C",str(root),"rev-parse","HEAD"],text=True).strip(),
         "apkSha256":hashlib.sha256(apk.read_bytes()).hexdigest(),"fixtures":fixtures,
         "physicalPresentation":"UNVERIFIED","promotion":"NONE"}
apk.with_suffix(".json").write_text(json.dumps(receipt,indent=2)+"\n")
print(json.dumps(receipt,indent=2))
PY
fi
