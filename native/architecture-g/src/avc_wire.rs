//! Bounded clear AVC batch interface shared with the Android decoder.
use crate::avc_sequence::{Camera, Picture, Writer};

fn number(data: &mut &[u8]) -> Option<u32> {
    Some(u32::from_be_bytes(data.split_off(..4)?.try_into().ok()?))
}
fn nal<'a>(data: &mut &'a [u8]) -> Option<&'a [u8]> {
    let size = number(data)? as usize;
    data.split_off(..size)
}

// A clear access unit supplied by an extractor. Never split a sample across
// pictures or reconstruct presentation timestamps from decoder order.
fn annex_units(sample: &[u8]) -> Option<Vec<&[u8]>> {
    let mut units = Vec::new();
    let mut start = None;
    let mut zeros = 0;
    for (i, &byte) in sample.iter().enumerate() {
        if byte == 0 {
            zeros += 1;
            continue;
        }
        if byte == 1 && zeros >= 2 {
            if let Some(from) = start {
                let unit = &sample[from..i - zeros];
                if unit.len() < 2 || units.len() >= 63 {
                    return None;
                }
                units.push(unit);
            } else if i != zeros {
                return None;
            }
            start = Some(i + 1);
        } else if start.is_none() {
            return None;
        }
        zeros = 0;
    }
    let tail = &sample[start?..];
    if tail.len() < 2 {
        return None;
    }
    units.push(tail);
    Some(units)
}

fn parameter(data: &[u8]) -> Option<&[u8]> {
    let units = annex_units(data)?;
    (units.len() == 1).then(|| units[0])
}

// GVAS: one clear, independently seekable group per lane. All times have
// already been projected onto the same replay timeline by the source.
fn extracted<'a>(mut data: &'a [u8], race: u64) -> Option<(u64, Vec<Camera<'a>>)> {
    let lanes = number(&mut data)?;
    if !(2..=8).contains(&lanes) {
        return None;
    }
    let mut cameras = Vec::new();
    let mut period = None;
    for _ in 0..lanes {
        let id = number(&mut data)?;
        let width = number(&mut data)?;
        let height = number(&mut data)?;
        let sps = parameter(nal(&mut data)?)?;
        let pps = parameter(nal(&mut data)?)?;
        if crate::avc_interleave::main_dimensions(sps)? != (width, height) {
            return None;
        }
        let count = number(&mut data)?;
        if !(2..=100).contains(&count) {
            return None;
        }
        let mut pictures = Vec::new();
        let mut step = u64::MAX;
        for i in 0..count {
            let pts_us = u64::from_be_bytes(data.split_off(..8)?.try_into().ok()?);
            let delta = pts_us.checked_sub(race)?;
            if i == 0 {
                if delta != 0 {
                    return None;
                }
            } else {
                step = step.min(delta);
            }
            let mut nals = Vec::new();
            for unit in annex_units(nal(&mut data)?)? {
                match unit[0] & 31 {
                    7 if i == 0 && unit == sps && nals.is_empty() => (),
                    8 if i == 0 && unit == pps && nals.is_empty() => (),
                    9 if nals.is_empty() => (),
                    _ => nals.push(unit),
                }
            }
            pictures.push(Picture { pts_us, nals });
        }
        if period
            .replace(step)
            .is_some_and(|previous| previous != step)
        {
            return None;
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
    Some((period?, cameras))
}

/// One batch per JNI call, no persistent decoder state. Caller assigns a
/// disjoint timestamp range for each batch and owns output invalidation.
pub fn pack(mut data: &[u8], base_us: u64, race_us: u64, budget: u64) -> Option<Vec<u8>> {
    if data.len() > 8 * 1024 * 1024 || base_us > i64::MAX as u64 - 800 {
        return None;
    }
    if let Some(samples) = data.strip_prefix(b"GVAS") {
        let (period, cameras) = extracted(samples, race_us)?;
        return serialize(base_us, period, &cameras, budget);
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
    serialize(base_us, period, &cameras, budget)
}

fn serialize(base_us: u64, period: u64, cameras: &[Camera<'_>], budget: u64) -> Option<Vec<u8>> {
    for lane in cameras {
        let id = crate::avc_interleave::sequence_parameter_id(lane.sps, lane.pps)?;
        for picture in &lane.pictures {
            let mut previous = None;
            for nal in &picture.nals {
                if matches!(nal.first()? & 31, 1 | 5) {
                    let address = crate::avc_interleave::sequence_slice(nal, id)?;
                    if previous.map_or(address != 0, |last| address <= last) {
                        return None;
                    }
                    previous = Some(address);
                }
            }
        }
    }
    let batch = Writer::default().write(1, cameras, period, budget)?;
    let mut out = Vec::with_capacity(12 + batch.packets.len() * 32 + batch.data.len());
    out.extend_from_slice(&batch.minimum_yuv_bytes.to_be_bytes());
    out.extend_from_slice(&(batch.packets.len() as u32).to_be_bytes());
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
