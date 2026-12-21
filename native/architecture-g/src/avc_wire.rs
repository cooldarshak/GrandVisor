//! Bounded clear AVC batch interface shared with the Android decoder.
use crate::avc_sequence::{Camera, Picture, Writer};

fn number(data: &mut &[u8]) -> Option<u32> {
    Some(u32::from_be_bytes(data.split_off(..4)?.try_into().ok()?))
}
fn nal<'a>(data: &mut &'a [u8]) -> Option<&'a [u8]> {
    let size = number(data)? as usize;
    data.split_off(..size)
}

/// One batch per JNI call, no persistent decoder state. Caller assigns a
/// disjoint timestamp range for each batch and owns output invalidation.
pub fn pack(mut data: &[u8], base_us: u64, race_us: u64, budget: u64) -> Option<Vec<u8>> {
    if data.len() > 8 * 1024 * 1024 || base_us > i64::MAX as u64 - 800 {
        return None;
    }
    let period = u64::from(number(&mut data)?);
    let count = number(&mut data)?;
    let lanes = number(&mut data)?;
    if !(2..=8).contains(&lanes) || !(1..=100).contains(&count) {
        return None;
    }
    let mut cameras = Vec::new();
    for _ in 0..lanes {
        let id = number(&mut data)?;
        let width = number(&mut data)?;
        let height = number(&mut data)?;
        let sps = nal(&mut data)?;
        if crate::avc_interleave::main_dimensions(sps)? != (width, height) {
            return None;
        }
        let pps = nal(&mut data)?;
        let mut pictures = Vec::new();
        for _ in 0..count {
            let display = number(&mut data)?;
            if display >= count {
                return None;
            }
            let pts_us = race_us.checked_add(u64::from(display) * period)?;
            let mut nals = Vec::new();
            let size = number(&mut data)?;
            if !(1..=64).contains(&size) {
                return None;
            }
            for _ in 0..size {
                nals.push(nal(&mut data)?);
            }
            pictures.push(Picture { pts_us, nals });
        }
        cameras.push(Camera {
            id,
            width,
            height,
            sps,
            pps,
            pictures,
        });
    }
    if !data.is_empty() {
        return None;
    }
    let batch = Writer::default().write(1, &cameras, period, budget)?;
    let mut out = Vec::with_capacity(12 + batch.packets.len() * 32 + batch.data.len());
    out.extend_from_slice(&batch.minimum_yuv_bytes.to_be_bytes());
    out.extend_from_slice(&(lanes * count).to_be_bytes());
    for p in batch.packets {
        let s = p.stamp;
        out.extend_from_slice(&(s.decoder_us + base_us).to_be_bytes());
        out.extend_from_slice(&s.race_us.to_be_bytes());
        out.extend_from_slice(&s.camera.to_be_bytes());
        out.extend_from_slice(&s.width.to_be_bytes());
        out.extend_from_slice(&s.height.to_be_bytes());
        out.extend_from_slice(&(p.bytes.len() as u32).to_be_bytes());
        out.extend_from_slice(&batch.data[p.bytes]);
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rejects_truncated_and_unbounded_input() {
        let data = [20000u32, 1, 2, 1, 1280, 720, u32::MAX]
            .iter()
            .flat_map(|n| n.to_be_bytes())
            .collect::<Vec<_>>();
        for n in 0..=data.len() {
            assert!(pack(&data[..n], 0, 0, u64::MAX).is_none());
        }
    }
}
