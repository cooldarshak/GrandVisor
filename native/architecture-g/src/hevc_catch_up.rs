//! A decode plan for one already composed, clear ArchiveGop. Never infer
//! discardability from an aggregate count, slice type (B/P) or source FPS.
use super::{tile_locations, MAX_SEGMENT_SLICES};
use crate::bmff::{Boxes, Error, MAX_ATLAS_BYTES};
use crate::clear_cmaf::extent_header;
use crate::cmaf_input::{composed_prefix_layout, Initialization};
use crate::hevc_nal::NalUnits;
use crate::hevc_parameters::Parameters;
use crate::hevc_poc::Tracker;

const MAX_PICTURES: usize = 512;

// Only skip complete metadata boxes around the canonical media pair. Rebuild
// the moof and compare below to exclude nested auxiliary/encryption metadata.
fn media_range(fragment: &[u8]) -> Result<std::ops::Range<usize>, Error> {
    if fragment.len() > MAX_ATLAS_BYTES {
        return Err(Error::Limit);
    }
    let mut start = None;
    let mut end = None;
    for entry in Boxes::new(fragment, 0) {
        let entry = entry?;
        match &entry.kind {
            b"moof" if start.is_none() => start = Some(entry.offset),
            b"mdat" if start.is_some() && end.is_none() => {
                end = Some(entry.payload_offset + entry.payload.len());
            }
            b"prft" | b"emsg" | b"sidx" if start.is_none() || end.is_some() => (),
            _ => return Err(Error::Unsupported),
        }
    }
    let range = start.ok_or(Error::Metadata)?..end.ok_or(Error::Metadata)?;
    if fragment.len() - range.len() > 4096 {
        return Err(Error::Limit);
    }
    Ok(range)
}

/// Failures describe only structure and timing, never media or source data.
struct Evidence {
    stage: &'static str,
    sample: i32,
    tile: i32,
    pts: i32,
    nal_type: i32,
    value: i64,
    expected: i64,
    // TRAIL_N pictures by sample_is_depended_on (0 unknown, 1 yes, 2 no, 3 reserved).
    trail_n: [i32; 4],
    skipped_conservative: i32,
}
impl Evidence {
    fn new() -> Self {
        Self {
            stage: "INIT",
            sample: -1,
            tile: -1,
            pts: -1,
            nal_type: -1,
            value: -1,
            expected: -1,
            trail_n: [0; 4],
            skipped_conservative: 0,
        }
    }
    fn at(&mut self, stage: &'static str) {
        self.stage = stage;
        self.value = -1;
        self.expected = -1;
    }
    fn check(&mut self, stage: &'static str, value: i64, expected: i64) {
        self.stage = stage;
        self.value = value;
        self.expected = expected;
    }
    // Fixed-size trailer on the JNI response only. The negative sentinel is
    // distinct from any valid final keep flag, including for a repaired IDR.
    fn success(&self, mut plan: Vec<i32>) -> Vec<i32> {
        plan.extend(self.trail_n);
        plan.extend([self.skipped_conservative, -2]);
        plan
    }
    fn failed(&self, error: Error) -> Vec<i32> {
        let reason = format!(
            "proof={} error={error:?} sample={} tile={} ptsTick={} nal={} value={} expected={}",
            self.stage, self.sample, self.tile, self.pts, self.nal_type, self.value, self.expected
        );
        std::iter::once(-1)
            .chain(reason.bytes().map(i32::from))
            .collect()
    }
}

/// The strict entry point always rejects an IDR that discards prior output.
#[cfg(test)]
pub(crate) fn plan(fragment: &[u8], reveal: usize, init: &[u8]) -> Result<Vec<i32>, Error> {
    verify(fragment, reveal, init, None, &mut Evidence::new())
}

/// Operates on the JNI-owned scratch copy only. A reset may be normalised
/// solely on a proven closed clear IDR, with identical signalling across all
/// slices. 0x40 is the second RBSP bit following first_slice_segment_in_pic.
/// No change to payload length, CABAC, prediction state or parameter sets.
/// A second strict parse must reproduce the identical decode plan. Return
/// only the positions of the one-bit edits, never a second full-size buffer.
pub(crate) fn inspect(fragment: &mut [u8], reveal: usize, init: &[u8]) -> Vec<i32> {
    let mut proof = Evidence::new();
    let mut patches = Vec::new();
    let original = match verify(fragment, reveal, init, Some(&mut patches), &mut proof) {
        Ok(plan) => plan,
        Err(error) => return proof.failed(error),
    };
    if patches.is_empty() {
        return proof.success(original);
    }
    for &at in &patches {
        fragment[at] &= !0x40;
    }
    let verified = verify(fragment, reveal, init, None, &mut proof);
    for &at in &patches {
        fragment[at] |= 0x40;
    }
    match verified {
        Err(error) => proof.failed(error),
        Ok(mask) if mask == original => {
            let mut result = Vec::with_capacity(2 + patches.len() + mask.len());
            result.extend([0, patches.len() as i32]);
            result.extend(patches.into_iter().map(|at| at as i32));
            result.extend(mask);
            proof.success(result)
        }
        Ok(_) => {
            proof.at("IDR_RECHECK");
            proof.failed(Error::Metadata)
        }
    }
}

/// Width of the NAL length field followed by (offset, length, presentation
/// tick, keep) in decode order. All offsets refer to the original fragment.
fn verify(
    fragment: &[u8],
    reveal: usize,
    init: &[u8],
    mut patches: Option<&mut Vec<usize>>,
    proof: &mut Evidence,
) -> Result<Vec<i32>, Error> {
    *proof = Evidence::new();
    let init = Initialization::parse(init)?;
    proof.at("BOXES");
    let range = media_range(fragment)?;
    let offset = range.start;
    let bytes = &fragment[range];
    proof.at("TRUN");
    let layout = composed_prefix_layout(bytes, bytes.len(), init.fragment_context())?
        .ok_or(Error::Extent)?;
    let n = layout.samples.len();
    proof.check("GOP_LENGTH", n as i64, reveal as i64 + 1);
    if !(2..=MAX_PICTURES).contains(&n) || reveal >= n || !layout.terminal_mdat {
        return Err(Error::Limit);
    }
    proof.at("ARCHIVE_GOP_HEADER");
    let sequence = u32::from_be_bytes(bytes.get(20..24).ok_or(Error::Extent)?.try_into().unwrap());
    let header = extent_header(init.track_id, sequence, layout.decode_time, &layout.samples)
        .ok_or(Error::Metadata)?;
    if !bytes.starts_with(&header) || layout.samples[0].range.start != header.len() {
        return Err(Error::Metadata);
    }
    let cfg = init.configuration;
    let width = cfg.nal_length_size();
    proof.check("LENGTH_WIDTH", width as i64, 4);
    if !(3..=4).contains(&width) {
        return Err(Error::Unsupported);
    }
    proof.at("PARAMETER_SETS");
    let params = Parameters::parse(cfg.parameter_sets())?;
    proof.at("TILE_GRID");
    let tiles = tile_locations(&params)?;
    if tiles.is_empty() || tiles.len() * n > MAX_SEGMENT_SLICES || params.prefix.dependent_slices {
        return Err(Error::Limit);
    }
    let mut tracker = Tracker::default();
    let mut seen = [false; MAX_PICTURES];
    // Track both the original and the projected short-term reference sets.
    // The output plan is withheld until the last picture of the closed GOP.
    let mut live = [false; MAX_PICTURES];
    let mut retained = [false; MAX_PICTURES];
    let mut result = Vec::with_capacity(1 + 4 * n);
    result.push(width as i32);
    for (index, sample) in layout.samples.iter().enumerate() {
        proof.sample = index as i32;
        proof.tile = -1;
        proof.nal_type = -1;
        proof.pts = -1;
        let step = i64::from(sample.duration);
        proof.check("FRAME_DURATION", step, i64::from(init.timescale) / 50);
        if step * 50 != i64::from(init.timescale) {
            return Err(Error::Timing);
        }
        proof.at("PRESENTATION_GRID");
        let elapsed = sample
            .presentation_time
            .checked_sub(layout.decode_time)
            .ok_or(Error::Timing)?;
        if elapsed < 0 || elapsed % step != 0 {
            return Err(Error::Timing);
        }
        let tick = usize::try_from(elapsed / step).map_err(|_| Error::Timing)?;
        let first = index == 0;
        if tick >= n || seen[tick] || first != (tick == 0) {
            return Err(Error::Timing);
        }
        proof.pts = tick as i32;
        proof.check(
            "SYNC_FLAG",
            i64::from(sample.flags & 0x10000 == 0),
            i64::from(first),
        );
        if first != (sample.flags & 0x10000 == 0) {
            return Err(Error::Timing);
        }
        seen[tick] = true;
        proof.at("NAL_EXTENT");
        let mut units = NalUnits::new(&bytes[sample.range.clone()], width)?;
        let mut anchor: Option<crate::hevc_slice::Slice<'_>> = None;
        let mut cursor = offset + sample.range.start;
        for (position, tile) in tiles.iter().enumerate() {
            proof.tile = position as i32;
            proof.nal_type = -1;
            proof.check("TILE_NAL", position as i64, tiles.len() as i64);
            let (nal, hdr) = units.next().ok_or(Error::Nal)??;
            proof.nal_type = hdr.unit_type as i32;
            proof.check("LAYER", hdr.layer_id as i64, 0);
            if hdr.layer_id != 0 {
                return Err(Error::Unsupported);
            }
            proof.check("TEMPORAL_ID", hdr.temporal_id_plus_one as i64 - 1, 0);
            if hdr.temporal_id_plus_one != 1 {
                return Err(Error::Unsupported);
            }
            proof.at("NAL_TYPE");
            if !(if first {
                matches!(hdr.unit_type, 19 | 20)
            } else {
                matches!(hdr.unit_type, 0 | 1)
            }) {
                return Err(Error::Unsupported);
            }
            proof.at("SLICE_HEADER");
            let slice = params.read_slice(nal)?;
            proof.check(
                "TILE_ADDRESS",
                slice.prefix.address as i64,
                tile.address as i64,
            );
            if slice.prefix.first != (position == 0) || slice.prefix.address != tile.address {
                return Err(Error::Nal);
            }
            proof.check("ENTRY_POINTS", slice.entry_points as i64, 0);
            if slice.entry_points != 0 {
                return Err(Error::Unsupported);
            }
            if let Some(head) = &anchor {
                proof.at("TILE_PICTURE");
                if head.prefix.picture != slice.prefix.picture {
                    return Err(Error::Metadata);
                }
                proof.at("TILE_IDR_PRIOR");
                if head.prefix.no_output_of_prior != slice.prefix.no_output_of_prior {
                    return Err(Error::Metadata);
                }
                proof.at("TILE_RPS");
                if head.references != slice.references {
                    return Err(Error::Metadata);
                }
                proof.at("TILE_PREDICTION");
                if head.prediction != slice.prediction {
                    return Err(Error::Metadata);
                }
            }
            if slice.prefix.no_output_of_prior {
                proof.at("IDR_PRIOR_OUTPUT");
                let edits = patches.as_deref_mut().ok_or(Error::Nal)?;
                // Do not introduce a zero RBSP byte that could change emulation
                // prevention. No CRA/BLA, dependent slices or mixed-layer IDRs.
                if !first || nal.len() < 3 || nal[2] & 0x40 == 0 || nal[2] & !0x40 == 0 {
                    return Err(Error::Nal);
                }
                edits.push(cursor + width + 2);
            }
            cursor += width + nal.len();
            if anchor.is_none() {
                anchor = Some(slice);
            }
        }
        proof.at("EXTRA_NAL");
        if units.next().is_some() {
            return Err(Error::Nal);
        }
        proof.tile = -1;
        proof.at("PICTURE_HEADER");
        let slice = anchor.ok_or(Error::Nal)?;
        let picture = slice.prefix.picture.ok_or(Error::Metadata)?;
        if picture.output_flag == Some(false) || (first && picture.slice_type != 2) {
            return Err(Error::Unsupported);
        }
        proof.at("POC");
        let before = tracker;
        let order = tracker.advance(picture, params.prefix.poc_lsb_bits, first)?;
        proof.check("POC_PTS", order.poc, tick as i64);
        if order.poc != tick as i64 {
            return Err(Error::Timing);
        }
        proof.at("LONG_TERM_RPS");
        if slice.references.long_term_trace().next().is_some() {
            return Err(Error::Unsupported);
        }
        // A signalled short-term predecessor, including any reference with
        // a later display time, must already have been decoded as a reference.
        let mut next = [false; MAX_PICTURES];
        for (delta, used) in slice.references.short_term_trace() {
            let poc = order.poc + i64::from(delta);
            proof.check(
                if used { "RPS_CURRENT" } else { "RPS_FOLLOWING" },
                poc,
                order.poc,
            );
            let id = usize::try_from(poc).map_err(|_| Error::Metadata)?;
            if id >= n || !live[id] || !retained[id] || next[id] {
                return Err(Error::Metadata);
            }
            next[id] = true;
        }
        // P/B pictures require at least one used reference. An empty current
        // set is valid only for intra pictures in this single-layer profile.
        if picture.slice_type != 2 && slice.references.used_count() == 0 {
            proof.at("RPS_EMPTY");
            return Err(Error::Metadata);
        }
        // In this single-layer stream a TRAIL_N cannot be a reference or
        // advance prevTid0Pic. Some muxers conservatively mark every sample
        // depended-on. Override that hint only with consistent tile headers,
        // unchanged POC state and a complete, valid downstream RPS walk.
        // Never discard TRAIL_R, IDR, reserved dependency values or visible
        // pictures. A later use, even as a following reference, rejects all.
        let dependency = ((sample.flags >> 22) & 3) as usize;
        let non_reference = picture.nal_type == 0;
        if non_reference {
            proof.trail_n[dependency] += 1;
        }
        let skip = non_reference && dependency != 3 && tick < reveal;
        next[tick] = !non_reference;
        live = next;
        if skip {
            proof.at("POC_ANCHOR");
            if tracker != before {
                return Err(Error::Metadata);
            }
            proof.skipped_conservative += i32::from(dependency == 1);
        } else {
            retained = next;
        }
        result.extend([
            (offset + sample.range.start) as i32,
            sample.range.len() as i32,
            tick as i32,
            i32::from(!skip),
        ]);
    }
    Ok(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::clear_cmaf::{self, Sample};
    use crate::cmaf_init::Request;
    use crate::cmaf_input::HevcConfiguration;

    fn hex(value: &str) -> Vec<u8> {
        (0..value.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&value[i..i + 2], 16).unwrap())
            .collect()
    }

    // Generated from 12 black 128x128 frames at 50 Hz using x265 ultrafast,
    // closed GOP, bframes=2, b-adapt=0, b-pyramid=0, wpp=0, temporal-mvp=0.
    // The PTS grid is re-anchored at the IDR as in ArchiveGop.split.
    const TICKS: [i32; 12] = [0, 3, 1, 2, 6, 4, 5, 9, 7, 8, 11, 10];
    fn fixture(width: usize) -> (Vec<u8>, Vec<u8>) {
        let mut cfg = hex("0101600000009000000000003cf000fcfdf8f800000f03a00001001840010c01ffff01600000030090000003000003003c911009a10001002a42010101600000030090000003000003003ca01020205964444a4c270168080000030008000003019040a2000100064401c073c089");
        cfg[21] = (cfg[21] & !3) | (width - 1) as u8;
        let request = Request {
            track_id: 1,
            timescale: 50_000,
            width: 128,
            height: 128,
            handler_name: "test",
            configuration: HevcConfiguration::parse(&cfg).unwrap(),
        };
        let mut init = vec![0; request.size().unwrap()];
        request.write(&mut init).unwrap();
        let data = [
            "2801ac2d80062fff98b965cbc66d7822914d",
            "0201d0195c40b283d4c0",
            "0001e024b5081ac07cda40",
            "0001e04497081a407cda40",
            "0201d031ddc40b6083d4c0",
            "0001e086b75081ac7cda40",
            "0001e0a695f081a47cda40",
            "0201d0489777102d8083d4c0",
            "0001e0e6b75081a47cda40",
            "0001e10695f081a47cda40",
            "0201d0589577102d8083d4c0",
            "0001e146b7c206907cda40",
        ]
        .map(|v| {
            let n = hex(v);
            [&(n.len() as u32).to_be_bytes()[4 - width..], n.as_slice()].concat()
        });
        let samples: Vec<_> = data
            .iter()
            .enumerate()
            .map(|(i, n)| Sample {
                data: n,
                duration: 1000,
                flags: if i == 0 { 0x02000000 } else { 0x01010000 },
                cto: (TICKS[i] - i as i32) * 1000,
            })
            .collect();
        let mut fragment = vec![0; clear_cmaf::size(&samples).unwrap()];
        clear_cmaf::write(1, 2, 509_000, &samples, &mut fragment).unwrap();
        (init, fragment)
    }

    #[test]
    fn reveal_uses_presentation_order_and_never_drops_reference_pictures() {
        for width in [3, 4] {
            let (init, fragment) = fixture(width);
            for reveal in 0..12 {
                let words = plan(&fragment, reveal, &init).unwrap();
                assert_eq!(words[0], width as i32);
                let mut at = 100 + 16 * 12;
                for (i, s) in words[1..].chunks_exact(4).enumerate() {
                    assert_eq!(s[0] as usize, at);
                    assert_eq!(s[2], TICKS[i]);
                    assert_eq!(
                        s[3],
                        i32::from(matches!(i, 0 | 1 | 4 | 7 | 10) || TICKS[i] >= reveal as i32)
                    );
                    at += s[1] as usize;
                }
                assert_eq!(at, fragment.len());
            }
            let wrapped = [
                b"\0\0\0\x0csidx1234".as_slice(),
                &fragment,
                b"\0\0\0\x0cprft1234",
            ]
            .concat();
            assert_eq!(plan(&wrapped, 3, &init).unwrap()[1], 100 + 16 * 12 + 12);
        }
    }

    #[test]
    fn bad_clock_wrong_references_encryption_or_mixed_layer_decline_entire_plan() {
        let (init, fragment) = fixture(4);
        let w = plan(&fragment, 5, &init).unwrap();
        for x in 0..fragment.len() {
            assert!(plan(&fragment[..x], 4, &init).is_err());
        }
        assert!(plan(&fragment, 12, &init).is_err());
        for (pos, change) in [
            (92 + 12, 1),           // changed timestamp
            (92 + 3, 1),            // duration disagrees with 50 Hz
            (w[1] as usize + 4, 2), // CRA rather than IDR
            (w[5] as usize + 4, 2), // TRAIL_R referenced by B pictures mislabeled as TRAIL_N
            (w[9] as usize + 5, 3), // different temporal layer
            (w[9] as usize + 5, 8), // different layer id
        ] {
            let mut bad = fragment.clone();
            bad[pos] ^= change;
            assert!(plan(&bad, 5, &init).is_err(), "pos {pos}");
        }
        let mut bad = fragment.clone();
        bad[76..80].copy_from_slice(b"senc");
        assert!(plan(&bad, 5, &init).is_err());
        let mut protected = init.clone();
        let pos = protected.windows(4).rposition(|v| v == b"hvc1").unwrap();
        protected[pos..pos + 4].copy_from_slice(b"encv");
        assert!(plan(&fragment, 5, &protected).is_err());
    }

    #[test]
    fn idr_must_preserve_prior_programme_output() {
        for width in [3, 4] {
            let (init, mut fragment) = fixture(width);
            let idr = plan(&fragment, 5, &init).unwrap()[1] as usize + width;
            // no_output_of_prior_pics_flag follows first_slice_segment_in_pic_flag.
            assert_eq!(fragment[idr + 2] & 0xc0, 0x80);
            fragment[idr + 2] |= 0x40;
            assert_eq!(plan(&fragment, 5, &init), Err(Error::Nal));
        }
    }

    #[test]
    fn composed_two_tile_atlas_requires_every_tile_to_match() {
        use crate::clear_atlas::{Atlas, Cell, Grid};
        let (input, fragment) = fixture(4);
        let config = Initialization::parse(&input).unwrap().configuration;
        let prefix = Parameters::parse(config.parameter_sets()).unwrap().prefix;
        let grid = Grid {
            width: 256,
            height: 128,
            columns: &[prefix.width_in_ctbs; 2],
            rows: &[prefix.height_in_ctbs],
            cells: &[Cell { feed: 0, tile: 0 }, Cell { feed: 1, tile: 0 }],
            frame_rate: (50, 1),
        };
        let atlas =
            Atlas::new_with_picture_options(&[&input, &input], grid, 9, false, true).unwrap();
        let mut bad = vec![0u8; 4096];
        let size = atlas
            .write_fragment(&[&fragment, &fragment], 1, &mut bad)
            .unwrap();
        bad.truncate(size);
        let init = atlas.initialization();
        let words = plan(&bad, 6, init).unwrap();
        assert_eq!(words.len(), 1 + 4 * 12);
        assert_eq!(words[1..].chunks_exact(4).filter(|s| s[3] == 0).count(), 4);
        let first = words[1] as usize;
        let second =
            first + 4 + u32::from_be_bytes(bad[first..first + 4].try_into().unwrap()) as usize;
        assert!(second < first + words[2] as usize);
        bad[second + 5] ^= 3;
        assert!(plan(&bad, 6, init).is_err());
    }

    fn rejection(reason: &[i32]) -> String {
        assert_eq!(reason[0], -1);
        String::from_utf8(reason[1..].iter().map(|v| *v as u8).collect()).unwrap()
    }

    #[test]
    fn conflicting_dependency_evidence_cannot_drop_real_references() {
        let (init, mut fragment) = fixture(4);
        let original = plan(&fragment, 5, &init).unwrap();
        // PTS 1 precedes the reveal, but the container asks to retain it.
        assert_eq!(original[12], 0);
        fragment[92 + 2 * 16 + 9] |= 0x40;
        let verified = inspect(&mut fragment, 5, &init);
        assert_eq!(verified[..original.len()], original);
        assert_eq!(verified[original.len()..], [6, 1, 0, 0, 1, -2]);
        // Corrupting the TRAIL_R used by that picture must still decline.
        fragment[original[5] as usize + 4] ^= 2;
        let failure = rejection(&inspect(&mut fragment, 5, &init));
        assert!(failure.contains("proof=RPS_CURRENT"), "{failure}");
        assert!(failure.contains("sample=2"), "{failure}");
    }

    #[test]
    fn hidden_omissions_require_valid_rps_through_the_last_visible_sample() {
        for width in [3, 4] {
            let (init, mut fragment) = fixture(width);
            for i in 1..12 {
                fragment[92 + 16 * i + 9] |= 0x40;
            }
            let control = plan(&fragment, 8, &init).unwrap();
            assert_eq!(control[8 * 4 + 3], 7); // POC 7, hidden TRAIL_N
            assert_eq!(control[8 * 4 + 4], 0);
            for (index, byte, mask, stage) in [
                (1, 4, 4, "RPS_EMPTY"),     // P picture with no used reference
                (9, 3, 1, "RPS_FOLLOWING"), // POC 8 signals POC 7 for later
                (11, 3, 4, "RPS_CURRENT"),  // last picture tries to use POC 7
            ] {
                let mut bad = fragment.clone();
                bad[control[4 * index + 1] as usize + width + byte] ^= mask;
                let error = rejection(&inspect(&mut bad, 8, &init));
                assert!(error.contains(&format!("proof={stage} ")), "{error}");
                assert!(error.contains(&format!("sample={index} ")), "{error}");
            }
        }
    }

    #[test]
    fn uniform_dependency_flags_never_override_bitstream_references_or_reveal() {
        for width in [3, 4] {
            let (init, fragment) = fixture(width);
            for dep in 0..=3 {
                let mut marked = fragment.clone();
                for i in 1..12 {
                    marked[92 + 16 * i + 9] |= dep << 6;
                }
                for reveal in 0..12 {
                    let output = inspect(&mut marked, reveal, &init);
                    let mut expected = plan(&fragment, reveal, &init).unwrap();
                    if dep == 3 {
                        for s in expected[1..].chunks_exact_mut(4) {
                            s[3] = 1;
                        }
                    }
                    let skipped = expected[1..].chunks_exact(4).filter(|s| s[3] == 0).count();
                    let mut stats = [0, 0, 0, 0, 0, -2];
                    stats[dep as usize] = 7;
                    stats[4] = if dep == 1 { skipped as i32 } else { 0 };
                    expected.extend(stats);
                    assert_eq!(output, expected);
                }
            }
        }
    }

    #[test]
    fn repair_only_the_private_copy_of_a_complete_indexed_eight_tile_gop() {
        use crate::clear_atlas::{Atlas, Cell, Grid};
        for width in [3, 4] {
            let (input, fragment) = fixture(width);
            let config = Initialization::parse(&input).unwrap().configuration;
            let prefix = Parameters::parse(config.parameter_sets()).unwrap().prefix;
            let grid = Grid {
                width: 256,
                height: 512,
                columns: &[prefix.width_in_ctbs; 2],
                rows: &[prefix.height_in_ctbs; 4],
                cells: &[0, 0, 0, 0, 1, 2, 3, 3].map(|feed| Cell { feed, tile: 0 }),
                frame_rate: (50, 1),
            };
            let atlas =
                Atlas::new_with_picture_options(&[input.as_slice(); 4], grid, 1, false, true)
                    .unwrap();
            let init = atlas.initialization();
            let mut part = vec![0u8; 8192];
            let size = atlas
                .write_fragment(&[fragment.as_slice(); 4], 369, &mut part)
                .unwrap();
            part.truncate(size);
            let mut media = [
                b"\0\0\0\x0csidx1234".as_slice(),
                &part,
                b"\0\0\0\x0cprft1234",
            ]
            .concat();
            let original = media.clone();
            let control = plan(&original, 7, init).unwrap();
            let mut offset = control[1] as usize;
            for i in 0..8 {
                let length = media[offset..offset + width]
                    .iter()
                    .fold(0usize, |v, &b| v * 256 + usize::from(b));
                media[offset + width + 2] |= 0x40;
                if i == 0 {
                    let mixed = rejection(&inspect(&mut media, 7, init));
                    assert!(
                        mixed.contains("proof=TILE_IDR_PRIOR") && mixed.contains("tile=1"),
                        "{mixed}"
                    );
                }
                offset += width + length;
            }
            let incoming = media.clone();
            assert_eq!(plan(&media, 7, init), Err(Error::Nal));
            let repair = inspect(&mut media, 7, init);
            assert_eq!(media, incoming);
            assert_eq!(&repair[..2], &[0, 8]);
            assert_eq!(&repair[10..10 + control.len()], &control);
            assert_eq!(repair[10 + control.len()..], [7, 0, 0, 0, 0, -2]);
            let mut copy = media.clone();
            for &position in &repair[2..10] {
                copy[position as usize] &= !0x40;
            }
            assert_eq!(copy, original);
            assert_eq!(plan(&copy, 7, init).unwrap(), control);
            // Fail even after finding a patchable first IDR if later input
            // is malformed. No partial patch may escape the native proof.
            media[control[9] as usize + width + 1] ^= 3;
            let before = media.clone();
            let bad = rejection(&inspect(&mut media, 7, init));
            assert!(
                bad.contains("proof=TEMPORAL_ID") && bad.contains("sample=2"),
                "{bad}"
            );
            assert_eq!(media, before);
        }
    }
}
