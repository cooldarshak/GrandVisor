#!/usr/bin/env bash
# Host-only actual JNI + reqwest delivery proof. Requires JDK, cargo 1.91.1,
# openssl, curl, and hypercorn[h3]==0.17.3. Never opens an F1 session or external
# media URL. The crate is the exact production module subset and Cargo.lock.
set -euo pipefail
cd "$(dirname "$0")/.."
root="$PWD"
port="${A2_FIXTURE_PORT:-8443}"
[[ "$port" =~ ^[0-9]+$ ]] && (( port >= 1024 && port <= 65535 ))
work="$(mktemp -d)"
trap 'if [[ -n "${server:-}" ]]; then kill "$server" 2>/dev/null || true; wait "$server" 2>/dev/null || true; fi; rm -rf "$work"' EXIT
mkdir -p "$work/src" "$work/classes" "$work/tls"
native="$root/native/architecture-g"
cp "$native"/src/{bmff.rs,media_http.rs,media_delivery.rs} "$work/src/"
cp "$native/Cargo.lock" "$work/"
# The same Android transport dependencies, compiled for the Linux host.
sed 's/\[target\.\x27cfg(target_os = "android")\x27\.dependencies\]/[dependencies]/' "$native/Cargo.toml" > "$work/Cargo.toml"
cat > "$work/src/lib.rs" <<'RS'
mod bmff;
mod media_http;
mod media_delivery;
use jni::{objects::{JClass,JLongArray},sys::{jlong,jint,jboolean},JNIEnv};
use std::{panic::{catch_unwind,AssertUnwindSafe},slice};
RS
grep '^const PANIC: jint' "$native/src/jni_bridge.rs" >> "$work/src/lib.rs"
sed -n '/^fn guarded(/,/^}/p' "$native/src/jni_bridge.rs" >> "$work/src/lib.rs"
sed -n '/^\/\/ Rust reqwest transport is restricted/,/^\/\/ A2 shadow-only channel/p' "$native/src/jni_bridge.rs" | sed '$d' >> "$work/src/lib.rs"
# @Keep is Android packaging metadata, not the JNI method contract.
# Compile the production Java declaration with only that annotation removed.
sed '/^import androidx.annotation.Keep;/d; /^@Keep$/d' "$root/app/src/main/java/app/grandvisor/NativePlanRHttp.java" > "$work/NativePlanRHttp.java"
javac -d "$work/classes" "$work/NativePlanRHttp.java" "$root/experiments/plan-a2-http-delivery/HttpProbe.java"
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$work/target}"
export RUSTFLAGS="--cfg reqwest_unstable"
cargo +1.91.1 build --locked --lib --manifest-path "$work/Cargo.toml"
tls="$work/tls"
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj '/CN=GrandVisor A2 Test CA' -addext 'basicConstraints=critical,CA:TRUE' -keyout "$tls/ca.key" -out "$tls/ca.pem" 2>/dev/null
openssl req -new -newkey rsa:2048 -nodes -subj '/CN=localhost' -keyout "$tls/server.key" -out "$tls/server.csr" 2>/dev/null
printf 'subjectAltName=DNS:localhost,IP:127.0.0.1\nbasicConstraints=critical,CA:FALSE\nextendedKeyUsage=serverAuth\n' > "$tls/extensions"
openssl x509 -req -in "$tls/server.csr" -CA "$tls/ca.pem" -CAkey "$tls/ca.key" -CAcreateserial -days 1 -extfile "$tls/extensions" -out "$tls/server.pem" 2>/dev/null
openssl x509 -in "$tls/ca.pem" -outform DER -out "$tls/ca.der"
export A31_STALL_FIXTURE="$work"
python -m hypercorn --bind "127.0.0.1:$port" --quic-bind "127.0.0.1:$port" --certfile "$tls/server.pem" --keyfile "$tls/server.key" scripts.plan_r_transport_fixture:app > "$work/server.log" 2>&1 &
server=$!
for _ in $(seq 1 30); do
    if curl --noproxy '*' --silent --fail --cacert "$tls/ca.pem" "https://127.0.0.1:$port/health" >/dev/null; then break; fi
    sleep .2
done
curl --noproxy '*' --silent --fail --cacert "$tls/ca.pem" "https://127.0.0.1:$port/health" >/dev/null
java -Djava.library.path="$CARGO_TARGET_DIR/debug" -cp "$work/classes" app.grandvisor.HttpProbe "$tls/ca.der" "$port"
