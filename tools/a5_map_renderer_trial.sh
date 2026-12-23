#!/usr/bin/env bash
# Optional host experiment. The Android build does not consume these dependencies.
set -euo pipefail
tool_dir=$(cd "$(dirname "$0")" && pwd)
nanovg_revision=ce3bf745eb2d2dbc14a50bf2446783f691ac4353
gles_headers=${GLES_INCLUDE:-/usr/include}
if [[ ! -r "$gles_headers/GLES2/gl2.h" || ! -r "$gles_headers/EGL/egl.h" ]]; then
    echo 'Set GLES_INCLUDE to the EGL and GLES2 header directory.' >&2
    exit 2
fi
gles_headers=$(cd "$gles_headers" && pwd)
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
git init -q "$scratch/nanovg"
git -C "$scratch/nanovg" fetch -q --depth=1 https://github.com/memononen/nanovg.git "$nanovg_revision"
git -C "$scratch/nanovg" checkout -q --detach FETCH_HEAD
test "$(git -C "$scratch/nanovg" rev-parse HEAD)" = "$nanovg_revision"
mkdir "$scratch/include"
for directory in EGL GLES2 KHR; do
    ln -s "$gles_headers/$directory" "$scratch/include/$directory"
done
cc -O2 -isystem "$scratch/include" -I "$scratch/nanovg/src" \
    -c "$tool_dir/a5_map_renderer_trial.c" -o "$scratch/bridge.o"
cc -O2 -c "$scratch/nanovg/src/nanovg.c" -o "$scratch/nanovg.o"
ar rcs "$scratch/libgv_map_trial.a" "$scratch/bridge.o" "$scratch/nanovg.o"
cp "$tool_dir/a5_map_renderer_trial.rs" "$scratch/main.rs"
cat > "$scratch/Cargo.toml" <<'TOML'
[package]
name = "gv-map-renderer-trial"
version = "0.1.0"
edition = "2021"

[[bin]]
name = "gv-map-renderer-trial"
path = "main.rs"

[dependencies]
femtovg = { version = "=0.28.0", default-features = false }
TOML
export EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 MESA_SHADER_CACHE_DISABLE=true
export RUSTFLAGS="-L native=$scratch"
cargo build --release --quiet --manifest-path "$scratch/Cargo.toml" --target-dir "$scratch/target"
printf 'femtovg=0.28.0 nanovg=%s cargo_lock_sha256=%s\n' \
    "$nanovg_revision" "$(sha256sum "$scratch/Cargo.lock" | cut -d ' ' -f 1)"
"$scratch/target/release/gv-map-renderer-trial" "$@"
