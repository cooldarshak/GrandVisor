#!/usr/bin/env bash
# Host-only compiler comparison of the unchanged production feasibility kernel.
# Separate training/evaluation fixtures; no APK, no change to shipping profile.
set -euo pipefail
cd "$(dirname "$0")/.."
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
python3 scripts/test_architecture_g0_kernel_vectors.py --generate "$work/all.txt"
awk 'NR%2==1' "$work/all.txt" >"$work/train.txt"
awk 'NR%2==0' "$work/all.txt" >"$work/evaluate.txt"
test -s "$work/train.txt"; test -s "$work/evaluate.txt"
sha256sum "$work/train.txt" "$work/evaluate.txt"
bins=(--bin feasibility_bench)
if [[ ${1:-} == --media ]]; then
  cmaf=$(realpath "${PITWALL_G0_CMAF_DIR:?}")
  slices=$(realpath "${PITWALL_G0_SLICE_DIR:?}")
  bins+=(--bin cmaf_bench --bin slice_bench)
  find "$cmaf" "$slices" -type f -print0 | sort -z | xargs -0 sha256sum | sha256sum
elif (( $# )); then
  echo 'usage: plan_a2_native_profile_probe.sh [--media]' >&2
  exit 2
fi
cd native/architecture-g
rustc +1.91.1 -vV
sha256sum Cargo.lock
# Independent target directories and fixed options prevent stale profile reuse.
unset CARGO_PROFILE_RELEASE_OPT_LEVEL CARGO_PROFILE_RELEASE_LTO CARGO_ENCODED_RUSTFLAGS RUSTFLAGS
export CARGO_INCREMENTAL=0 CARGO_PROFILE_RELEASE_OPT_LEVEL=3 CARGO_PROFILE_RELEASE_LTO=false
tool="$(rustc +1.91.1 --print sysroot)/lib/rustlib/$(rustc +1.91.1 -vV | sed -n 's/^host: //p')/bin/llvm-profdata"
test -x "$tool"
mkdir "$work/profiles"
# Build independent arms and exclude train-time instrumentation from scoring.
build() {
  local name="$1"; shift
  env CARGO_TARGET_DIR="$work/$name" "$@" cargo +1.91.1 build --locked --release "${bins[@]}"
  for exe in "$work/$name/release/"*bench; do
    strip --strip-debug -o "$work/stripped" "$exe"
    echo "A2_PROFILE arm=$name binary=$(basename "$exe") bytes=$(stat -c%s "$exe") stripped=$(stat -c%s "$work/stripped") sha256=$(sha256sum "$exe" | cut -d' ' -f1)"
  done
}
run_vectors() {
  local dir="$work/$1/release"
  "$dir/feasibility_bench" "$work/$2.txt"
  if [[ -n ${cmaf:-} ]]; then
    "$dir/cmaf_bench" "$cmaf" "$3"
    "$dir/slice_bench" "$slices" "$3"
  fi
}
build baseline
build size CARGO_PROFILE_RELEASE_OPT_LEVEL=z
build thin CARGO_PROFILE_RELEASE_LTO=thin
build train RUSTFLAGS="-Cprofile-generate=$work/profiles"
run_vectors train train --train >"$work/training.log"
"$tool" merge -o "$work/profile.profdata" "$work/profiles"
build pgo RUSTFLAGS="-Cprofile-use=$work/profile.profdata"
# Balanced orders cover every position and every direct predecessor once.
for order in 'baseline size pgo thin' 'size thin baseline pgo' 'thin pgo size baseline' 'pgo baseline thin size'; do
  echo "A2_PROFILE order=$order"
  for arm in $order; do
    run_vectors "$arm" evaluate --holdout | sed "s/^/arm=$arm /"
  done
done
if [[ -n ${cmaf:-} ]]; then
  echo 'A2_PROFILE_SCOPE=HOST_ENCODED_AND_SYNTHETIC_ANDROID_PHYSICAL_PENDING'
else
  echo 'A2_PROFILE_SCOPE=HOST_SYNTHETIC_ONLY_ANDROID_PHYSICAL_PENDING'
fi
