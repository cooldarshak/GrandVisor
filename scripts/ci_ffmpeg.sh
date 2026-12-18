#!/usr/bin/env bash
# Use the runner's capable FFmpeg or its signed Ubuntu distribution packages.
# Do not depend on rotating third-party autobuild release assets.
set -euo pipefail
ready() {
  command -v ffmpeg >/dev/null &&
    command -v ffprobe >/dev/null &&
    ffmpeg -hide_banner -decoders | grep -w hevc >/dev/null &&
    ffmpeg -hide_banner -encoders | grep -w libx265 >/dev/null &&
    ffmpeg -hide_banner -encoders | grep -w libx264 >/dev/null &&
    ffmpeg -hide_banner -filters | grep -w drawtext >/dev/null
}
if ! ready; then
  # GitHub's ubuntu-24.04 runner supplies sudo and signed apt sources.
  # Bound network retries and leave the workflow's total step timeout intact.
  apt_options=(-o Acquire::Retries=3 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30)
  # Keep configured runner proxies across sudo (also supports cloud testing).
  as_root=(sudo --preserve-env=http_proxy,https_proxy,no_proxy,HTTP_PROXY,HTTPS_PROXY,NO_PROXY)
  "${as_root[@]}" apt-get "${apt_options[@]}" -o APT::Update::Error-Mode=any update
  "${as_root[@]}" env DEBIAN_FRONTEND=noninteractive apt-get "${apt_options[@]}" install -y --no-install-recommends ffmpeg
  hash -r
  if ! ready; then
    # Prefer the installed distribution binaries if another copy shadows them.
    dir="${RUNNER_TEMP:?}/pitwall-ffmpeg-bin"
    mkdir -p "$dir"
    ln -sf /usr/bin/ffmpeg "$dir/ffmpeg"
    ln -sf /usr/bin/ffprobe "$dir/ffprobe"
    export PATH="$dir:$PATH"
    hash -r
    echo "$dir" >> "${GITHUB_PATH:?}"
  fi
fi
if ! ready; then
  echo "FFmpeg prerequisite failed: HEVC decoding, libx265/libx264, drawtext and ffprobe are required." >&2
  exit 1
fi
ffmpeg -version > "${RUNNER_TEMP:?}/ffmpeg-version.txt"
head -n 1 "$RUNNER_TEMP/ffmpeg-version.txt"
ffprobe -version | sed -n '1p'
