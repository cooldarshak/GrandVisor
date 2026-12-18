use crate::media_http as http;
use std::time::{Duration, Instant};

fn request(path: &str) -> Vec<u8> {
    let url = format!("https://127.0.0.1:{}/{}", include_str!("../port"), path);
    let mut packet = (url.len() as u32).to_be_bytes().to_vec();
    packet.extend_from_slice(url.as_bytes());
    packet.extend_from_slice(&0u32.to_be_bytes());
    packet
}

fn socket_id(id: i64) -> Vec<u8> {
    let metadata = http::metadata(id).unwrap();
    let begin = metadata.windows(7).position(|s| s == b"socket-").unwrap();
    let end = metadata[begin..]
        .windows(4)
        .position(|s| s == b"-end")
        .unwrap();
    metadata[begin..begin + end].to_vec()
}

fn read_range(mode: i32) -> Vec<u8> {
    let id = http::open(mode, &request("range"), false, 2, 8, false, || false).unwrap();
    let peer = socket_id(id);
    let mut bytes = Vec::new();
    loop {
        match http::read(
            id,
            3,
            &mut bytes,
            |_| false,
            |out, slice| {
                out.extend_from_slice(slice);
                Ok(())
            },
        ) {
            Ok(1..=3) => (),
            Err(-5) => break,
            other => panic!("range read {other:?}"),
        }
    }
    assert_eq!(bytes, b"23456789");
    assert!(http::close(id));
    peer
}

#[test]
fn tls_reuse_preemption_and_exact_retirement() {
    let certificate = include_bytes!("../test-root.der");
    let mut roots = 1u32.to_be_bytes().to_vec();
    roots.extend_from_slice(&(certificate.len() as u32).to_be_bytes());
    roots.extend_from_slice(certificate);
    for mode in [1, 2] {
        http::prepare(mode, &roots).unwrap();
        // Observe the same server-side TLS socket twice, independently of client counters.
        assert_eq!(read_range(mode), read_range(mode));
        assert_eq!(http::metrics(mode).unwrap()[6], 1);
        assert_eq!(
            http::open(mode, &request("ignored-range"), false, 2, 8, false, || {
                false
            }),
            Err(-1)
        );

        let marker = format!("{}/waiting-{mode}", env!("CARGO_MANIFEST_DIR"));
        let start = Instant::now();
        assert_eq!(
            http::open(mode, &request("wait-headers"), false, 0, -1, true, || {
                std::path::Path::new(&marker).exists()
            }),
            Err(-6)
        );
        assert!(start.elapsed() < Duration::from_secs(4));
        assert_eq!(http::metrics(mode).unwrap()[10], 0);

        let stalled =
            http::open(mode, &request("wait-body"), false, 0, -1, true, || false).unwrap();
        assert_eq!(
            http::read(
                stalled,
                8,
                &mut (),
                |_| false,
                |_, bytes| {
                    assert_eq!(bytes, b"a");
                    Ok(())
                }
            ),
            Ok(1)
        );
        // A selected request must still finish while this picker body is stalled.
        read_range(mode);
        let start = Instant::now();
        assert_eq!(
            http::read(
                stalled,
                8,
                &mut (),
                |_| start.elapsed() >= Duration::from_millis(60),
                |_, _| panic!("unexpected stale bytes")
            ),
            Err(-6)
        );
        assert!(start.elapsed() < Duration::from_secs(2));
        assert!(http::close(stalled));
        assert!(http::close(stalled));

        // A failed JNI destination must leave the whole chunk pending for disposal.
        let partial = http::open(mode, &request("partial"), false, 0, -1, true, || false).unwrap();
        assert_eq!(
            http::read(partial, 3, &mut (), |_| false, |_, _| Err(-42)),
            Err(-42)
        );
        assert!(http::close(partial));
        let stats = http::metrics(mode).unwrap();
        assert_eq!(stats[3], 25);
        assert!(stats[8] > 0);
        assert_eq!(stats[7], stats[3] + stats[8]);
        assert_eq!(stats[9], 5);
        assert_eq!(stats[10], 0);
        assert_eq!(http::active_counts(), Some([1, 0]));
        let pending=http::open(mode,&request("range"),false,2,8,false,||false).unwrap();
        assert_eq!(http::active_counts(),Some([1,1]));
        http::retire();
        assert_eq!(http::active_counts(),Some([0,1]));
        assert!(http::metrics(mode).is_none());
        assert!(http::close(pending));
        assert_eq!(http::active_counts(),Some([0,0]));
    }
}
