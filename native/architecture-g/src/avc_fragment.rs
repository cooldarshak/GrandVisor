//! Clear AVC fragment timing and per-group GVAS sample costs.
//! All input times are track ticks. Round each boundary independently from source ticks.

const HEADER: usize = 4;
const ROW: usize = 6;
const MAX_SAMPLES: usize = 100_000; // CmafBoxInspector.MAX_FRAGMENT_SAMPLES
const MAX_GROUP: usize = 240; // AvcArchiveSamples.read
const NON_SYNC: i64 = 0x10000;
const UNKNOWN: i64 = -1;

pub(crate) fn valid_length(words: usize) -> bool {
    (HEADER + 2 * ROW..=HEADER + MAX_SAMPLES * ROW).contains(&words)
        && (words - HEADER).is_multiple_of(ROW)
}

/// The scene shader converts limited-range BT.709 SDR. Only infer missing
/// colour fields for HD and half-HD archive inputs. Never override explicit
/// incompatible signalling (including full range, HDR or a 601 matrix).
/// A failed colour check is distinct from a missing timing plan.
pub(crate) fn plan_transport(table: &[i64], csd: &[u8]) -> Option<Vec<i64>> {
    let Some([width, height, full, primaries, transfer, matrix]) =
        crate::avc_interleave::transport_colour(csd)
    else {
        return Some(vec![-1]);
    };
    let unspecified = [primaries, transfer, matrix].contains(&2);
    if full != 0
        || !matches!(primaries, 1 | 2)
        || !matches!(transfer, 1 | 2 | 6)
        || !matches!(matrix, 1 | 2)
        || (unspecified && (width < 960 || height < 540))
    {
        return Some(vec![-2, width, height, full, primaries, transfer, matrix]);
    }
    let mut receipt = plan(table)?;
    receipt.push(i64::from(unspecified));
    Some(receipt)
}

/// See NativeAvcSequence.planFragment for the table layout. Caller checks
/// container completeness and represents absent flags or sizes with -1.
pub(crate) fn plan(table: &[i64]) -> Option<Vec<i64>> {
    if !valid_length(table.len()) {
        return None;
    }
    let (&[scale, mut decode, duration, count], data) = table.split_first_chunk::<HEADER>()?;
    let (samples, _) = data.as_chunks::<ROW>();
    let first = samples[0][1];
    let step = samples[0][2];
    if count != samples.len() as i64
        || !(1..=i64::from(u32::MAX)).contains(&scale)
        || !(1..=i64::from(u32::MAX)).contains(&step)
        || decode < 0
        || first < 0
        || step.checked_mul(count)? != duration
    {
        return None;
    }
    first.checked_add(duration)?;
    let micros = step.checked_mul(1_000_000)?;
    let cadence = (micros + scale / 2) / scale;
    if !(8_333..=1_000_000).contains(&cadence) {
        return None;
    }

    // A missing flag anywhere prevents proving an independent split.
    let complete = samples.iter().all(|row| row[4] != UNKNOWN);
    let mut out = vec![cadence, 0];
    let mut start = 0;
    while start < samples.len() {
        let mut end = if complete { start + 1 } else { samples.len() };
        while end < samples.len() && samples[end][4] & NON_SYNC != 0 {
            end += 1;
        }
        let frames = end - start;
        if !(2..=MAX_GROUP).contains(&frames) {
            return None;
        }
        let mut seen = [false; MAX_GROUP];
        let mut bytes = 0i64;
        let mut sizes_known = true;
        for (i, &[dts, pts, ticks, offset, flags, size]) in samples[start..end].iter().enumerate() {
            if flags != UNKNOWN
                && (!(0..=0x0fff_ffff).contains(&flags) || (i == 0 && flags & NON_SYNC != 0))
            {
                return None;
            }
            if dts != decode || ticks != step || pts < first || pts != decode.checked_add(offset)? {
                return None;
            }
            decode = decode.checked_add(step)?;
            // A reordered frame must occupy exactly one slot in this group.
            let delta = pts - first;
            let slot = usize::try_from(delta / step).ok()?.checked_sub(start)?;
            if delta % step != 0 || slot >= frames || (i == 0 && slot != 0) || seen[slot] {
                return None;
            }
            seen[slot] = true;
            match size {
                UNKNOWN => sizes_known = false,
                1.. => bytes = bytes.checked_add(12)?.checked_add(size)?,
                _ => return None,
            }
        }
        out[1] = out[1].max(frames as i64);
        out.extend_from_slice(&[
            i64::try_from((start as i128 * micros as i128 + scale as i128 / 2) / scale as i128)
                .ok()?,
            frames as i64,
            if sizes_known { bytes } else { UNKNOWN },
        ]);
        start = end;
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn table(count: usize, step: i64, sync: &[usize], order: &[i64]) -> Vec<i64> {
        let mut input = vec![90_000, 90_000, step * count as i64, count as i64];
        for i in 0..count {
            let decode = 90_000 + i as i64 * step;
            let pts = 90_000 + order.get(i).copied().unwrap_or(i as i64) * step;
            let flags = if sync.contains(&i) {
                0x0200_0000
            } else {
                0x0101_0000
            };
            input.extend_from_slice(&[decode, pts, step, pts - decode, flags, 10 + i as i64]);
        }
        input
    }

    // Main-profile headers from synthetic 50 Hz libx264 colour bars.
    #[test]
    fn transport_infers_only_missing_hd_sdr_fields() {
        let input = table(2, 1800, &[0], &[]);
        let untagged = [
            0x00, 0x00, 0x00, 0x01, 0x67, 0x4d, 0x40, 0x1f, 0xf6, 0x07, 0x80, 0x8b, 0xf7, 0x80,
            0x88, 0x00, 0x00, 0x03, 0x00, 0x08, 0x00, 0x00, 0x03, 0x03, 0x20, 0x78, 0xc1, 0x89,
            0xc0,
        ];
        let full_hd = [
            0x00, 0x00, 0x00, 0x01, 0x67, 0x4d, 0x40, 0x2a, 0xf6, 0x03, 0xc0, 0x11, 0x3f, 0x2e,
            0x02, 0x20, 0x00, 0x00, 0x03, 0x00, 0x20, 0x00, 0x00, 0x0c, 0x81, 0xe3, 0x06, 0x27,
        ];
        let sd = [
            0x00, 0x00, 0x00, 0x01, 0x67, 0x4d, 0x40, 0x15, 0xf6, 0x0b, 0x04, 0xb6, 0x02, 0x20,
            0x00, 0x00, 0x03, 0x00, 0x20, 0x00, 0x00, 0x0c, 0x81, 0xe2, 0xc5, 0xa7,
        ];
        let tagged = [
            0x00, 0x00, 0x00, 0x01, 0x67, 0x4d, 0x40, 0x1f, 0xf6, 0x07, 0x80, 0x8b, 0xf7, 0x80,
            0xb5, 0x01, 0x01, 0x01, 0x40, 0x00, 0x00, 0x03, 0x00, 0x40, 0x00, 0x00, 0x19, 0x03,
            0xc6, 0x0c, 0x4e,
        ];
        let full_range = [
            0x00, 0x00, 0x00, 0x01, 0x67, 0x4d, 0x40, 0x1f, 0xf6, 0x07, 0x80, 0x8b, 0xf7, 0x80,
            0xb6, 0x40, 0x00, 0x00, 0x03, 0x00, 0x40, 0x00, 0x00, 0x19, 0x03, 0xc6, 0x0c, 0x4e,
        ];
        for header in 0..=u8::MAX {
            let mut candidate = untagged;
            candidate[4] = header;
            for sps in [&candidate[..], &candidate[1..]] {
                let receipt = plan_transport(&input, sps).unwrap();
                if matches!(header, 0x27 | 0x47 | 0x67) {
                    assert_eq!(receipt, [20_000, 2, 0, 2, 45, 1]);
                } else {
                    assert_eq!(receipt, [-1], "header {header:#x}");
                }
            }
        }
        let explicit = plan_transport(&input, &tagged).unwrap();
        assert_eq!(explicit, [20_000, 2, 0, 2, 45, 0]);
        let mut partial = tagged;
        partial[17] = 2;
        for sps in [&untagged[..], &full_hd, &partial, &untagged[1..]] {
            assert_eq!(
                plan_transport(&input, sps).unwrap(),
                [20_000, 2, 0, 2, 45, 1]
            );
        }
        for sps in [&full_range[..], &sd] {
            assert_eq!(plan_transport(&input, sps).unwrap()[0], -2);
        }
        for (index, code) in [(15, 9), (16, 16), (16, 18), (16, 255), (17, 6), (17, 9)] {
            let mut incompatible = tagged;
            incompatible[index] = code;
            assert_eq!(plan_transport(&input, &incompatible).unwrap()[0], -2);
        }
        assert_eq!(plan_transport(&input, &tagged[..16]).unwrap(), [-1]);
        assert!(plan_transport(&input[..8], &untagged).is_none());
    }

    #[test]
    fn reordered_groups_include_exact_ticks_and_gvas_costs() {
        let mut input = table(6, 1800, &[0, 2], &[0, 1, 2, 5, 3, 4]);
        assert_eq!(plan(&input).unwrap(), [20_000, 4, 0, 2, 45, 40_000, 4, 102]);
        input[HEADER + 2 * ROW + 5] = UNKNOWN;
        assert_eq!(plan(&input).unwrap(), [20_000, 4, 0, 2, 45, 40_000, 4, -1]);
        let long = table(102, 3600, &[0, 100], &[]);
        assert_eq!(
            plan(&long).unwrap(),
            [40_000, 100, 0, 100, 7150, 4_000_000, 2, 245]
        );
    }

    #[test]
    fn fractional_boundaries_come_from_original_ticks() {
        for (ticks, period, boundary) in [
            (3000, 33333, 333333),
            (3003, 33367, 333667),
            (1500, 16667, 166667),
            (3750, 41667, 416667),
        ] {
            let input = table(20, ticks, &[0, 10], &[]);
            let plan = plan(&input).unwrap();
            assert_eq!((plan[0], plan[5]), (period, boundary));
        }
        assert_eq!(plan(&table(120, 1500, &[0], &[])).unwrap()[1], 120);
    }

    #[test]
    fn incomplete_flags_reserve_the_entire_fragment() {
        let mut input = table(6, 1800, &[0, 3], &[]);
        input[HEADER + 2 * ROW + 4] = UNKNOWN;
        assert_eq!(plan(&input).unwrap(), [20_000, 6, 0, 6, 147]);
        for row in input[HEADER..].chunks_exact_mut(ROW) {
            row[4] = UNKNOWN;
        }
        assert_eq!(plan(&input).unwrap(), [20_000, 6, 0, 6, 147]);
        let mut large = table(MAX_GROUP + 1, 1800, &[0, 50], &[]);
        large[HEADER + ROW + 4] = UNKNOWN;
        assert!(plan(&large).is_none());
    }

    #[test]
    fn rejects_incomplete_or_misaligned_groups() {
        for input in [
            table(6, 1800, &[1], &[]),
            table(6, 1800, &[0, 5], &[]),
            table(MAX_GROUP + 1, 1800, &[0], &[]),
            table(6, 1800, &[0], &[0, 2, 2]),
            table(6, 1800, &[0, 3], &[0, 1, 4, 3, 2, 5]),
            table(6, 1800, &[0, 3], &[0, 1, 2, 4, 3, 5]),
            table(6, 0, &[0], &[]),
        ] {
            assert!(plan(&input).is_none());
        }
    }

    #[test]
    fn rejects_invalid_tables_arithmetic_and_flags() {
        let input = table(6, 1800, &[0], &[]);
        for n in 0..input.len() {
            assert!(plan(&input[..n]).is_none());
        }
        assert!(valid_length(HEADER + ROW * 100_000));
        assert!(!valid_length(HEADER + ROW * 100_001));
        for (index, invalid) in [
            (0, 0),
            (0, 1),
            (1, -1),
            (2, 10_799),
            (3, 5),
            (HEADER, 90_001),
            (HEADER + 1, i64::MAX),
            (HEADER + 2, 0),
            (HEADER + 3, 1),
            (HEADER + 3, i64::MAX),
            (HEADER + 4, -2),
            (HEADER + 4, 0x1000_0000),
            (HEADER + 5, 0),
            (HEADER + 5, -2),
            (HEADER + 5, i64::MAX),
        ] {
            let mut broken = input.clone();
            broken[index] = invalid;
            assert!(plan(&broken).is_none(), "accepted {invalid} at {index}");
        }
    }
}
