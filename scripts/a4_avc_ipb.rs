#[path = "../native/architecture-g/src/avc_interleave.rs"]
mod avc_interleave;
use avc_interleave::{Configuration, GroupWriter};
use std::io::{self, Read, Write};
fn main() -> io::Result<()> {
    let mut input = io::stdin().lock();
    let mut out = io::stdout().lock();
    let mut count = [0u8];
    input.read_exact(&mut count)?;
    let lanes = count[0] as usize;
    for gop in 0..2 {
        let mut sets = Vec::new();
        for _ in 0..lanes * 2 {
            let mut size = [0; 2];
            input.read_exact(&mut size)?;
            let mut bytes = vec![0; usize::from(u16::from_be_bytes(size))];
            input.read_exact(&mut bytes)?;
            sets.push(bytes);
        }
        let pairs = sets
            .chunks_exact(2)
            .map(|v| (v[0].as_slice(), v[1].as_slice()))
            .collect::<Vec<_>>();
        let config = Configuration::inspect(&pairs).expect("incompatible parameters");
        for field in [&config.sps, &config.pps] {
            out.write_all(&(field.len() as u16).to_be_bytes())?;
            out.write_all(field)?;
        }
        let mut writer = GroupWriter::new(lanes, gop * 500_000).expect("unsupported camera count");
        for _ in 0..25 {
            let mut inputs = Vec::new();
            for _ in 0..lanes {
                let mut header = [0; 13];
                input.read_exact(&mut header)?;
                let size = u32::from_be_bytes(header[9..].try_into().unwrap()) as usize;
                assert!(size <= 8 * 1024 * 1024);
                let mut data = vec![0; size];
                input.read_exact(&mut data)?;
                inputs.push((header, data));
            }
            let group = inputs
                .iter()
                .map(|(h, data)| {
                    config
                        .camera(
                            h[0] as usize,
                            u64::from_be_bytes(h[1..9].try_into().unwrap()),
                            data,
                        )
                        .expect("invalid camera")
                })
                .collect::<Vec<_>>();
            for packet in writer.write(&group).expect("invalid IPB group") {
                out.write_all(&packet.presentation_us.to_be_bytes())?;
                out.write_all(&(packet.nal.len() as u32).to_be_bytes())?;
                out.write_all(&packet.nal)?;
            }
        }
    }
    assert_eq!(input.read(&mut count)?, 0);
    Ok(())
}
