//! Bounded clear AVC batch interface shared with the Android decoder.
use crate::avc_sequence::{Camera, Picture, Writer, MAX_CAMERAS, MAX_GROUP};

// Keep the original four-camera allowance for smaller groups. Count all
// framing bytes, including the input prefix, before parsing camera payloads.
const LANE_BYTES: usize = 2 * 1024 * 1024;
pub(crate) const MAX_INPUT_BYTES: usize = 8 * LANE_BYTES;

fn input_fits(lanes: u32, bytes: usize) -> bool {
    (2..=MAX_CAMERAS as u32).contains(&lanes)
        && bytes <= MAX_INPUT_BYTES.min(lanes.max(4) as usize * LANE_BYTES)
}

#[derive(Clone, Copy)]
enum WireFormat {
    Aligned,
    PhaseLane,
}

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
    let unit = without_annex_padding(units[0]);
    (units.len() == 1 && unit.len() >= 2).then_some(unit)
}

// SPS and PPS RBSPs end with a stop bit. Zero bytes at the end of an
// Annex B parameter NAL are transport padding, outside its payload.
fn without_annex_padding(unit: &[u8]) -> &[u8] {
    let end = unit
        .iter()
        .rposition(|&byte| byte != 0)
        .map_or(0, |last| last + 1);
    &unit[..end]
}

fn repeats_parameter(unit: &[u8], parameter: &[u8]) -> bool {
    unit[0] & 0x80 == 0
        && unit[0] & 0x60 != 0
        && unit[0] & 31 == parameter[0] & 31
        && without_annex_padding(&unit[1..]) == &parameter[1..]
}

fn picture_units<'a>(sample: &'a [u8], sps: &[u8], pps: &[u8]) -> Option<Vec<&'a [u8]>> {
    // Count every unit against the scanner limit. A TS muxer can put SEI
    // between the access-unit delimiter and copies of the parameter sets.
    // The writer installs this lane's SPS and PPS at its IDR. Identical
    // copies can also occur by a later picture or at an extractor boundary.
    // Keep mismatches for validation, and leave all picture bytes intact.
    let mut units = annex_units(sample)?;
    let mut leading = true;
    units.retain(|unit| {
        let kind = unit[0] & 31;
        if matches!(kind, 1 | 5) {
            leading = false;
        }
        let removable = match kind {
            7 => return !repeats_parameter(unit, sps),
            8 => return !repeats_parameter(unit, pps),
            9 => true,
            // Annex B encoders may pad CBR access units anywhere with
            // filler_data_rbsp. Only discard well-formed disposable padding.
            12 if unit[0] == 12 => {
                let end = unit.iter().rposition(|&b| b != 0).unwrap_or(0);
                return !(end > 0 && unit[end] == 0x80 && unit[1..end].iter().all(|&b| b == 0xff));
            }
            _ => false,
        };
        !leading || !removable
    });
    Some(units)
}

// GVAS: aligned clear, independently seekable groups.
// GVAP: one such lane, with its exclusive end before the lane descriptor.
// The source has already mapped access units and the next IDR onto the replay clock.
fn extracted<'a>(
    mut data: &'a [u8],
    race: u64,
    format: WireFormat,
    rejection: &mut i32,
) -> Option<(u64, u64, Vec<Camera<'a>>)> {
    let bytes = data.len().checked_add(b"GVAS".len())?;
    let lanes = number(&mut data)?;
    let expected_end = match format {
        WireFormat::Aligned if input_fits(lanes, bytes) => None,
        WireFormat::PhaseLane if lanes == 1 && bytes <= 4 * LANE_BYTES => {
            Some(u64::from_be_bytes(data.split_off(..8)?.try_into().ok()?))
        }
        _ => return None,
    };
    let mut cameras = Vec::new();
    let mut boundary = expected_end;
    for _ in 0..lanes {
        let id = number(&mut data)?;
        let width = number(&mut data)?;
        let height = number(&mut data)?;
        *rejection = -2_000_000;
        let sps = parameter(nal(&mut data)?)?;
        *rejection = -3_000_000;
        let pps = parameter(nal(&mut data)?)?;
        *rejection = -1_000_000;
        let count = number(&mut data)?;
        if !(2..=MAX_GROUP as u32).contains(&count) {
            return None;
        }
        let mut pictures = Vec::new();
        let mut last = 0;
        for i in 0..count {
            let pts_us = u64::from_be_bytes(data.split_off(..8)?.try_into().ok()?);
            let delta = pts_us.checked_sub(race)?;
            if i == 0 {
                if delta != 0 {
                    return None;
                }
            } else {
                last = last.max(delta);
            }
            *rejection = -4_000_000 - (i as i32 + 1) * 100;
            let nals = picture_units(nal(&mut data)?, sps, pps)?;
            *rejection = -7_000_000;
            pictures.push(Picture { pts_us, nals });
        }
        if boundary.is_none() {
            let gaps = (count - 1) as u64;
            let step = last.checked_add(gaps / 2)? / gaps;
            boundary = Some(race.checked_add(last)?.checked_add(step)?);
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
    let end = boundary?;
    let count = cameras[0].pictures.len() as u64;
    let span = end.checked_sub(race)?;
    let period = span.checked_add(count / 2)? / count;
    if matches!(period, 20_000 | 40_000) && span != period * count {
        return None;
    }
    Some((period, end, cameras))
}

/// One batch per JNI call, no persistent decoder state. Caller assigns a
/// disjoint timestamp range for each batch and owns output invalidation.
pub fn pack(data: &[u8], base_us: u64, race_us: u64, budget: u64) -> Option<Vec<u8>> {
    pack_traced(data, base_us, race_us, budget, &mut 0)
}

/// JNI failure code encodes stage, one-based picture index and NAL type.
/// Keep it local to this call because preflight and decode can run concurrently.
pub fn pack_traced(
    mut data: &[u8],
    base_us: u64,
    race_us: u64,
    budget: u64,
    rejection: &mut i32,
) -> Option<Vec<u8>> {
    *rejection = -1_000_000;
    let bytes = data.len();
    if bytes > MAX_INPUT_BYTES || base_us > i64::MAX as u64 - (MAX_GROUP * MAX_CAMERAS) as u64 {
        return None;
    }
    if let Some(samples) = data.strip_prefix(b"GVAS") {
        let (period, end, cameras) = extracted(samples, race_us, WireFormat::Aligned, rejection)?;
        return serialize(
            base_us,
            period,
            &cameras,
            budget,
            WireFormat::Aligned,
            Some(end),
            rejection,
        );
    }
    if let Some(samples) = data.strip_prefix(b"GVAP") {
        let (period, end, cameras) = extracted(samples, race_us, WireFormat::PhaseLane, rejection)?;
        return serialize(
            base_us,
            period,
            &cameras,
            budget,
            WireFormat::PhaseLane,
            Some(end),
            rejection,
        );
    }
    let period = u64::from(number(&mut data)?);
    let count = number(&mut data)?;
    let lanes = number(&mut data)?;
    if !input_fits(lanes, bytes) || !(1..=MAX_GROUP as u32).contains(&count) {
        return None;
    }
    let mut cameras = Vec::new();
    for _ in 0..lanes {
        let id = number(&mut data)?;
        let width = number(&mut data)?;
        let height = number(&mut data)?;
        let sps = nal(&mut data)?;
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
    serialize(
        base_us,
        period,
        &cameras,
        budget,
        WireFormat::Aligned,
        None,
        rejection,
    )
}

fn serialize(
    base_us: u64,
    period: u64,
    cameras: &[Camera<'_>],
    budget: u64,
    format: WireFormat,
    end_us: Option<u64>,
    rejection: &mut i32,
) -> Option<Vec<u8>> {
    for lane in cameras {
        *rejection = -2_000_000;
        let (visible, macroblocks) = crate::avc_interleave::sequence_geometry(lane.sps)?;
        if visible != (lane.width, lane.height) {
            return None;
        }
        *rejection = -3_000_000;
        let id = crate::avc_interleave::sequence_parameter_id(lane.sps, lane.pps)?;
        for (index, picture) in lane.pictures.iter().enumerate() {
            let mut previous = None;
            for nal in &picture.nals {
                let kind = nal.first()? & 31;
                let detail = (index as i32 + 1) * 100 + i32::from(kind);
                *rejection = -6_000_000 - detail;
                match kind {
                    5 if index == 0 && nal[0] & 0x60 != 0 => (),
                    1 if index != 0 => (),
                    6 | 9 if previous.is_none() => continue,
                    _ => return None,
                }
                *rejection = -5_000_000 - detail;
                let address = crate::avc_interleave::sequence_slice(nal, id)?;
                if address >= macroblocks || previous.map_or(address != 0, |last| address <= last) {
                    return None;
                }
                previous = Some(address);
            }
            if previous.is_none() {
                *rejection = -6_000_000 - (index as i32 + 1) * 100;
                return None;
            }
        }
    }
    *rejection = -7_000_000;
    const PREFIX: usize = 32;
    const HEADER: usize = 32;
    let mut writer = Writer::default();
    let (batch, magic) = match (format, cameras) {
        (WireFormat::Aligned, _) => (
            writer.write_with_headers(1, cameras, period, budget, [PREFIX, HEADER], end_us)?,
            b"GVQ1",
        ),
        (WireFormat::PhaseLane, [camera]) => (
            writer.write_independent_gop_with_headers(
                1,
                camera,
                period,
                budget,
                [PREFIX, HEADER],
                end_us,
            )?,
            b"GVP1",
        ),
        (WireFormat::PhaseLane, _) => return None,
    };
    let mut out = batch.data;
    out[..4].copy_from_slice(magic);
    out[4..12].copy_from_slice(&batch.minimum_yuv_bytes.to_be_bytes());
    out[12..16].copy_from_slice(&(batch.packets.len() as u32).to_be_bytes());
    out[16..20].copy_from_slice(&batch.period_us.to_be_bytes());
    out[20..24].copy_from_slice(&batch.frames_per_lane.to_be_bytes());
    out[24..PREFIX].copy_from_slice(&batch.next_race_us.to_be_bytes());
    for p in batch.packets {
        let s = p.stamp;
        let header = &mut out[p.bytes.start - HEADER..p.bytes.start];
        header[..8].copy_from_slice(&(s.decoder_us + base_us).to_be_bytes());
        header[8..16].copy_from_slice(&s.race_us.to_be_bytes());
        header[16..20].copy_from_slice(&s.camera.to_be_bytes());
        header[20..24].copy_from_slice(&s.width.to_be_bytes());
        header[24..28].copy_from_slice(&s.height.to_be_bytes());
        header[28..].copy_from_slice(&(p.bytes.len() as u32).to_be_bytes());
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn scanning_stays_bounded_and_preserves_unknown_parameters_and_picture_units() {
        let aud = &[9, 0xf0][..];
        let sps = &[0x67, 77][..];
        let pps = &[0x68, 0xea][..];
        let sei = &[6, 0x80][..];
        let idr = &[0x65, 0xb8][..];
        let mut sample = Vec::new();
        for unit in [aud, sps, pps, aud, sei, aud, sps, pps, idr, aud, sps] {
            sample.extend_from_slice(&[0, 0, 1]);
            sample.extend_from_slice(unit);
        }
        let tail = [sei, idr, aud];
        assert_eq!(picture_units(&sample, sps, pps).unwrap(), tail);
        let priority = [0, 0, 1, 0x27, 77, 0, 0, 1, 0x48, 0xea, 0, 0, 1, 0x65, 0xb8];
        assert_eq!(picture_units(&priority, sps, pps).unwrap(), [idr]);
        assert_eq!(
            picture_units(&sample, &[0x67, 78], pps).unwrap(),
            [sps, sei, sps, idr, aud, sps]
        );

        let prefix = [0, 0, 1, 9, 0xf0];
        let mut many = prefix.repeat(63);
        many.extend_from_slice(&[0, 0, 1, 0x65, 0xb8]);
        assert_eq!(picture_units(&many, sps, pps).unwrap(), [idr]);
        many.extend_from_slice(&prefix);
        assert!(picture_units(&many, sps, pps).is_none());
    }

    #[test]
    fn compressed_group_limit_includes_framing_at_each_lane_count() {
        for (lanes, mib) in [(2, 8), (3, 8), (4, 8), (5, 10), (6, 12), (7, 14), (8, 16)] {
            let bytes = mib * 1024 * 1024;
            assert!(input_fits(lanes, bytes));
            assert!(!input_fits(lanes, bytes + 1));
        }
        assert_eq!(MAX_INPUT_BYTES, 16 * 1024 * 1024);
        for count in 9..=MAX_CAMERAS as u32 {
            assert!(input_fits(count, MAX_INPUT_BYTES));
            assert!(!input_fits(count, MAX_INPUT_BYTES + 1));
        }
        assert!(!input_fits(MAX_CAMERAS as u32 + 1, 1));
        assert!(!input_fits(1, 1));
        assert!(!input_fits(u32::MAX, 1));
    }

    #[test]
    fn extracted_slices_use_coded_bounds_and_retain_display_crop() {
        // Two coded macroblocks, with the right one cropped out for display.
        let sps = [0, 0, 0, 1, 0x67, 77, 64, 32, 0xf4, 0x5f, 0x13, 0xa0];
        let group = |second_slice: u8, width: u32| {
            let mut data = b"GVAS".to_vec();
            data.extend_from_slice(&2u32.to_be_bytes());
            for id in [11, 22] {
                for value in [id, width, 16] {
                    data.extend_from_slice(&value.to_be_bytes());
                }
                for field in [&sps[..], &[0, 0, 0, 1, 0x68, 0xea][..]] {
                    data.extend_from_slice(&(field.len() as u32).to_be_bytes());
                    data.extend_from_slice(field);
                }
                data.extend_from_slice(&2u32.to_be_bytes());
                let idr = [0, 0, 1, 0x65, 0xb8, 0, 0, 1, 0x65, second_slice];
                let p = [0, 0, 1, 0x41, 0xe0];
                for (time, sample) in [(0u64, &idr[..]), (20000, &p[..])] {
                    data.extend_from_slice(&time.to_be_bytes());
                    data.extend_from_slice(&(sample.len() as u32).to_be_bytes());
                    data.extend_from_slice(sample);
                }
            }
            data
        };
        let good = group(0x4f, 16); // first_mb_in_slice = 1
        let packed = pack(&good, 0, 0, 1536).unwrap();
        assert_eq!(&packed[64..64 + sps.len()], &sps);
        assert!(pack(&good, 0, 0, 1535).is_none());
        assert!(pack(&group(0x4f, 32), 0, 0, u64::MAX).is_none());
        // Duplicate zero or first address past the coded picture.
        for invalid in [0xb8, 0x6f] {
            assert!(pack(&group(invalid, 16), 0, 0, u64::MAX).is_none());
        }
    }

    #[test]
    fn packed_headers_preserve_payload_and_reordered_tokens() {
        let cameras = [11, 22].map(|id| Camera {
            id,
            width: 32,
            height: 16,
            sps: &[0x67, 77, 64, 32, 0xf4, 0x5c, 0x80],
            pps: &[0x68, 0xea],
            pictures: [0, 2, 1]
                .map(|i| Picture {
                    pts_us: 100 + i * 20_000,
                    nals: vec![if i == 0 { &[0x65, 0xb8] } else { &[0x41, 0xe0] }],
                })
                .into(),
        });
        let plain = Writer::default().write(1, &cameras, 20_000, 4608).unwrap();
        let mut expected = b"GVQ1".to_vec();
        expected.extend_from_slice(&4608u64.to_be_bytes());
        expected.extend_from_slice(&6u32.to_be_bytes());
        expected.extend_from_slice(&20000u32.to_be_bytes());
        expected.extend_from_slice(&3u32.to_be_bytes());
        expected.extend_from_slice(&60100u64.to_be_bytes());
        for (packet, token) in plain.packets.iter().zip([10u64, 12, 11, 13, 15, 14]) {
            expected.extend_from_slice(&token.to_be_bytes());
            expected.extend_from_slice(&packet.stamp.race_us.to_be_bytes());
            for value in [packet.stamp.camera, 32, 16, packet.bytes.len() as u32] {
                expected.extend_from_slice(&value.to_be_bytes());
            }
            expected.extend_from_slice(&plain.data[packet.bytes.clone()]);
        }
        assert_eq!(
            serialize(
                10,
                20_000,
                &cameras,
                4608,
                WireFormat::Aligned,
                None,
                &mut 0
            )
            .unwrap(),
            expected
        );
    }

    const PHASE_SPS: &[u8] = &[0, 0, 0, 1, 0x67, 77, 64, 32, 0xf4, 0x5c, 0x80];
    const PHASE_PPS: &[u8] = &[0, 0, 0, 1, 0x68, 0xea];
    const PHASE_IDR: &[u8] = &[0, 0, 0, 1, 0x65, 0xb8];
    const PHASE_INTER: &[u8] = &[0, 0, 0, 1, 0x41, 0xe0];
    const PHASE_START: u64 = 989_000;
    const PHASE_END: u64 = PHASE_START + 60_000;

    fn phase_input(end: u64, samples: &[(u64, &[u8])]) -> Vec<u8> {
        let mut data = b"GVAP".to_vec();
        data.extend_from_slice(&1u32.to_be_bytes());
        data.extend_from_slice(&end.to_be_bytes());
        for value in [42u32, 32, 16] {
            data.extend_from_slice(&value.to_be_bytes());
        }
        for field in [PHASE_SPS, PHASE_PPS] {
            data.extend_from_slice(&(field.len() as u32).to_be_bytes());
            data.extend_from_slice(field);
        }
        data.extend_from_slice(&(samples.len() as u32).to_be_bytes());
        for (stamp, sample) in samples {
            data.extend_from_slice(&stamp.to_be_bytes());
            data.extend_from_slice(&(sample.len() as u32).to_be_bytes());
            data.extend_from_slice(sample);
        }
        data
    }

    fn phase_samples() -> [(u64, &'static [u8]); 3] {
        [
            (PHASE_START, PHASE_IDR),
            (PHASE_START + 40_000, PHASE_INTER),
            (PHASE_START + 20_000, PHASE_INTER),
        ]
    }

    #[test]
    fn pack_all_selectable_lane_counts_without_raising_the_memory_limit() {
        let fixture = phase_input(PHASE_END, &phase_samples());
        let mut aligned = b"GVAS".to_vec();
        aligned.extend_from_slice(&0u32.to_be_bytes());
        for lanes in 1..=MAX_CAMERAS + 1 {
            let count = (lanes as u32).to_be_bytes();
            aligned[4..8].copy_from_slice(&count);
            aligned.extend_from_slice(&count);
            aligned.extend_from_slice(&fixture[20..]);
            let budget = lanes as u64 * 2304;
            let packed = pack(&aligned, 0, PHASE_START, budget);
            if (2..=MAX_CAMERAS).contains(&lanes) {
                let packed = packed.unwrap();
                assert_eq!(&packed[12..16], &(3 * lanes as u32).to_be_bytes());
                assert!(pack(&aligned, 0, PHASE_START, budget - 1).is_none());
            } else {
                assert!(packed.is_none());
            }
        }
    }

    #[test]
    fn transport_filler_and_fractional_pts_survive_phase_packing() {
        let mut padded = PHASE_INTER.to_vec();
        padded.extend_from_slice(&[0, 0, 1, 12, 255, 255, 128]);
        let time = PHASE_START;
        let mut samples = [
            (time, PHASE_IDR),
            (time + 66667, &padded[..]),
            (time + 33333, PHASE_INTER),
        ];
        let packed = pack(&phase_input(time + 100000, &samples), 500, time, 2304).unwrap();
        assert_eq!(&packed[16..20], &33333u32.to_be_bytes());
        assert_eq!(&packed[24..32], &(time + 100000).to_be_bytes());
        samples[1].0 += 400;
        assert!(pack(&phase_input(time + 100000, &samples), 500, time, 2304).is_none());
        let bad = [0, 0, 1, 0x41, 0xe0, 0, 0, 1, 12, 0, 128];
        samples[1] = (time + 66667, &bad);
        let mut rejection = 0;
        assert!(pack_traced(
            &phase_input(time + 100000, &samples),
            500,
            time,
            2304,
            &mut rejection
        )
        .is_none());
        assert_eq!(rejection, -6_000_212);
        assert!(pack(&phase_input(time + 100000, &samples), 500, time, 2304).is_none());
    }

    #[test]
    fn phased_packing_preserves_pictures_with_repeated_in_band_parameters() {
        let original = phase_samples();
        let expected = pack(&phase_input(PHASE_END, &original), 100, PHASE_START, 2304).unwrap();
        // TS may repeat the lane's configuration before a non-IDR picture,
        // or leave the following prefix attached to the previous picture.
        let mut prefix = PHASE_SPS.to_vec();
        prefix[4] = 0x27;
        prefix.extend_from_slice(PHASE_PPS);
        prefix.extend_from_slice(PHASE_INTER);
        let mut suffix = PHASE_INTER.to_vec();
        suffix.extend_from_slice(PHASE_SPS);
        suffix.extend_from_slice(PHASE_PPS);
        suffix.extend_from_slice(&[0, 0, 0]);
        let repeated = [
            original[0],
            (original[1].0, &prefix),
            (original[2].0, &suffix),
        ];
        let input = phase_input(PHASE_END, &repeated);
        assert_eq!(pack(&input, 100, PHASE_START, 2304), Some(expected));

        for (at, value, kind) in [(4, 0x07, 7), (7, 31, 7), (PHASE_SPS.len() + 5, 0xeb, 8)] {
            let mut changed = prefix.clone();
            changed[at] = value;
            let samples = [original[0], (original[1].0, &changed), original[2]];
            let mut rejection = 0;
            assert!(pack_traced(
                &phase_input(PHASE_END, &samples),
                100,
                PHASE_START,
                2304,
                &mut rejection
            )
            .is_none());
            assert_eq!(rejection, -6_000_200 - kind);
        }
    }

    #[test]
    fn phased_packing_preserves_all_legal_parameter_priorities() {
        let bytes = phase_input(PHASE_END, &phase_samples());
        let reference = pack(&bytes, 100, PHASE_START, 2304).unwrap();
        for priority in [0x20, 0x40, 0x60] {
            let mut input = bytes.clone();
            let mut expected = reference.clone();
            for buffer in [&mut input, &mut expected] {
                for (nal, kind) in [(PHASE_SPS, 7), (PHASE_PPS, 8)] {
                    let offset = buffer.windows(nal.len()).position(|w| w == nal).unwrap();
                    buffer[offset + 4] = priority | kind;
                }
            }
            assert_eq!(pack(&input, 100, PHASE_START, 2304).unwrap(), expected);
        }
    }

    #[test]
    fn phase_lane_packs_original_pts_in_decode_order_with_own_header() {
        let samples = phase_samples();
        let bytes = phase_input(PHASE_END, &samples);
        let packed = pack(&bytes, 100, PHASE_START, 2304).unwrap();
        let mut expected = b"GVP1".to_vec();
        expected.extend_from_slice(&2304u64.to_be_bytes());
        for header in [3u32, 20_000, 3] {
            expected.extend_from_slice(&header.to_be_bytes());
        }
        expected.extend_from_slice(&PHASE_END.to_be_bytes());
        for ((time, sample), token) in samples.into_iter().zip([100u64, 102, 101]) {
            expected.extend_from_slice(&token.to_be_bytes());
            expected.extend_from_slice(&time.to_be_bytes());
            let first = time == PHASE_START;
            let parameters = if first {
                PHASE_SPS.len() + PHASE_PPS.len()
            } else {
                0
            };
            for value in [42u32, 32, 16, (sample.len() + parameters) as u32] {
                expected.extend_from_slice(&value.to_be_bytes());
            }
            if first {
                expected.extend_from_slice(PHASE_SPS);
                expected.extend_from_slice(PHASE_PPS);
            }
            expected.extend_from_slice(sample);
        }
        assert_eq!(packed, expected);

        // Independently phased input cannot opt old consumers into the new shape.
        let mut aligned = bytes.clone();
        aligned[..4].copy_from_slice(b"GVAS");
        aligned.drain(8..16);
        assert!(pack(&aligned, 100, PHASE_START, 2304).is_none());
        let mut wrong_count = bytes;
        wrong_count[4..8].copy_from_slice(&2u32.to_be_bytes());
        assert!(pack(&wrong_count, 100, PHASE_START, 2304).is_none());
    }

    #[test]
    fn phase_lane_rejects_bad_boundaries_and_incomplete_or_invalid_gops() {
        let samples = phase_samples();
        let input = phase_input(PHASE_END, &samples);
        for n in 0..input.len() {
            assert!(pack(&input[..n], 0, PHASE_START, 2304).is_none());
        }
        assert!(pack(&input, 0, PHASE_START, 2303).is_none());
        assert!(pack(&input, 0, PHASE_START + 1, 2304).is_none());
        assert!(pack(&phase_input(PHASE_END + 1, &samples), 0, PHASE_START, 2304).is_none());
        let shortened = [samples[0], samples[2]];
        assert!(pack(&phase_input(PHASE_END, &shortened), 0, PHASE_START, 2304).is_none());
        for invalid in [
            [(PHASE_START, PHASE_INTER), samples[1], samples[2]],
            [samples[0], samples[1], samples[1]],
            [samples[0], (samples[1].0, PHASE_IDR), samples[2]],
            [
                samples[0],
                (samples[1].0, &[0, 0, 1, 0x41, 0x50]),
                samples[2],
            ],
        ] {
            assert!(pack(&phase_input(PHASE_END, &invalid), 0, PHASE_START, 2304).is_none());
        }
    }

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
