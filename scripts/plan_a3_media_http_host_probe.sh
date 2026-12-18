#!/usr/bin/env bash
# Exercise the exact Android-only authorized transport's pure host tests.
# No remote server, login, DRM, credential material or Android claim.
set -euo pipefail
cd "$(dirname "$0")/.."
native="$PWD/native/architecture-g"
work="$(mktemp -d)"
cleanup() {
    if [[ -n "${server:-}" ]]; then
        kill "$server" 2>/dev/null || true
        wait "$server" 2>/dev/null || true
    fi
    rm -rf "$work"
}
trap cleanup EXIT
mkdir "$work/src"
cp "$native"/src/{media_http,media_delivery,bmff}.rs "$work/src/"
cp "$native/Cargo.lock" "$work/"
sed 's/\[target\.\x27cfg(target_os = "android")\x27\.dependencies\]/[dependencies]/' "$native/Cargo.toml" >"$work/Cargo.toml"
printf 'mod bmff;\nmod media_delivery;\nmod media_http;\n' >"$work/src/lib.rs"
# Generate an ephemeral test-only public trust root. No remote requests:
# a closed loopback TCP port exercises the real request/error/lease path.
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj '/CN=GrandVisor host probe' \
    -addext 'subjectAltName=IP:127.0.0.1' -addext 'basicConstraints=critical,CA:FALSE' \
    -keyout "$work/test-key.pem" -out "$work/test-cert.pem" 2>/dev/null
openssl x509 -in "$work/test-cert.pem" -outform DER -out "$work/test-root.der"
node scripts/fixtures/a31_media_loopback.cjs "$work" &
server=$!
for _ in {1..100}; do
    if [[ -s "$work/port" ]]; then break; fi
    sleep 0.05
done
test -s "$work/port"
cp scripts/fixtures/a31_media_loopback.rs "$work/src/"
cat >> "$work/src/lib.rs" <<'RS'
#[cfg(test)]
mod a31_media_loopback;
#[cfg(test)]
mod closed_loopback_transport {
    use super::media_http;
    #[test]
    fn repeated_confirmed_connection_failures_release_every_slot() {
        let certificate=include_bytes!("../test-root.der");
        let mut roots=1u32.to_be_bytes().to_vec();
        roots.extend_from_slice(&(certificate.len() as u32).to_be_bytes());
        roots.extend_from_slice(certificate);
        let port=std::net::TcpListener::bind(("127.0.0.1",0)).unwrap().local_addr().unwrap().port();
        let url=format!("https://127.0.0.1:{port}/");
        let mut packet=(url.len() as u32).to_be_bytes().to_vec();
        packet.extend_from_slice(url.as_bytes());
        packet.extend_from_slice(&0u32.to_be_bytes());
        for mode in [1,2] {
            media_http::prepare(mode,&roots).unwrap();
            for _ in 0..13 {
                assert_eq!(media_http::open(mode,&packet,false,0,-1,false,||false),Err(-10));
            }
            let metrics=media_http::metrics(mode).unwrap();
            assert_eq!(metrics[0],13);
            assert_eq!(metrics[1],1);
            assert_eq!(metrics[2],0);
            assert_eq!(metrics[3],0);
            assert_eq!(&metrics[7..11],&[0,0,0,0]);
            assert!(metrics[6]>0);
            media_http::retire();
            assert!(media_http::metrics(mode).is_none());
            assert_eq!(media_http::open(mode,&packet,false,0,-1,false,||false),Err(-7));
        }
        media_http::prepare(3,&roots).unwrap();
        let started=std::time::Instant::now();
        let quic=media_http::open(3,&packet,false,0,-1,false,
            ||started.elapsed()>=std::time::Duration::from_millis(150));
        assert!(matches!(quic,Err(-6|-10|-3|-2)), "unexpected QUIC exit {quic:?}");
        let metrics=media_http::metrics(3).unwrap();
        assert_eq!(metrics[0],1);
        assert_eq!(metrics[1],1);
        assert_eq!(metrics[2],0);
        assert_eq!(metrics[3],0);
        assert_eq!(metrics[6],-1);
        assert_eq!(&metrics[7..11],&[0,0,0,0]);
        media_http::retire();
        assert_eq!(media_http::open(3,&packet,false,0,-1,false,||false),Err(-7));
        media_http::prepare(1,&roots).unwrap();
        assert_eq!(media_http::open(1,&packet,false,0,-1,false,||false),Err(-10));
        media_http::retire();
    }
}
RS
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$work/target}"
export RUSTFLAGS="--cfg reqwest_unstable"
cargo +1.91.1 test --locked --lib --manifest-path "$work/Cargo.toml" -- --test-threads=1
