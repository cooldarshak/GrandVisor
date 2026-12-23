#[allow(dead_code)]
#[path = "../native/architecture-g/src/avc_interleave.rs"]
mod avc_interleave;
#[allow(dead_code)]
#[path = "../native/architecture-g/src/avc_sequence.rs"]
mod avc_sequence;
#[path = "../native/architecture-g/src/avc_wire.rs"]
mod avc_wire;
use std::io::{Read, Write};

fn main() {
    let mut input = vec![];
    std::io::stdin().read_to_end(&mut input).unwrap();
    let mut args = std::env::args().skip(1).map(|v| v.parse::<u64>().unwrap());
    let Some(batch) = avc_wire::pack(
        &input,
        args.next().unwrap(),
        args.next().unwrap(),
        args.next().unwrap_or(256 * 1024 * 1024),
    ) else { std::process::exit(2) };
    std::io::stdout().write_all(&batch).unwrap();
}
