#!/usr/bin/env bash
# Isolated host Kotlin/Rust scalar model parity + JNI cost. No app changes,
# credentials, network or Android UI/renderer migration.
set -euo pipefail
cd "$(dirname "$0")/.."
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
rustc +1.91.1 --edition=2021 -C opt-level=3 --crate-type cdylib experiments/plan-a2-ui-model/card_width.rs -o "$work/libcardwidth.so"
kotlinc app/src/main/java/app/grandvisor/BrowseLayoutPolicy.kt experiments/plan-a2-ui-model/A2CardProbe.kt -include-runtime -d "$work/probe.jar"
java -cp "$work/probe.jar" app.grandvisor.A2CardProbe "$work/libcardwidth.so"
