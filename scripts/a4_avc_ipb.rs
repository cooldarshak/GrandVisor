#[path = "../native/architecture-g/src/avc_interleave.rs"]
mod avc_interleave;
use avc_interleave::{CameraSlice, GroupWriter};
use std::io::{self, Read, Write};
fn main() -> io::Result<()> {
    let mut input = io::stdin().lock();
    let mut out = io::stdout().lock();
    let mut count = [0u8];
    input.read_exact(&mut count)?;
    let lanes = count[0] as usize;
    for gop in 0..2 {
        let mut writer = GroupWriter::new(lanes, gop * 500_000).expect("unsupported camera count");
        for _ in 0..25 {
            let mut inputs = Vec::new();
            for _ in 0..lanes {
                let mut header = [0; 15];
                input.read_exact(&mut header)?;
                let size = u32::from_be_bytes(header[11..].try_into().unwrap()) as usize;
                assert!(size <= 8 * 1024 * 1024);
                let mut data = vec![0; size];
                input.read_exact(&mut data)?;
                inputs.push((header, data));
            }
            let group = inputs
                .iter()
                .map(|(h, data)| CameraSlice {
                    lane: h[0] as usize,
                    frame_bits: h[1] as usize,
                    bottom_order: h[2] != 0,
                    presentation_us: u64::from_be_bytes(h[3..11].try_into().unwrap()),
                    nal: data,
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
