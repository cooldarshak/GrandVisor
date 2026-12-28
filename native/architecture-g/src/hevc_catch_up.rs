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

/// Width of the NAL length field followed by (offset, length, presentation
/// tick, keep) in decode order. Offsets refer to the original fragment, never
/// to a rewritten payload. A failure declines the entire optional fast path.
pub(crate) fn plan(fragment: &[u8], reveal: usize, init: &[u8]) -> Result<Vec<i32>, Error> {
    let init = Initialization::parse(init)?;
    let range = media_range(fragment)?;
    let offset = range.start;
    let bytes = &fragment[range];
    let layout = composed_prefix_layout(bytes, bytes.len(), init.fragment_context())?
        .ok_or(Error::Extent)?;
    let n = layout.samples.len();
    if !(2..=MAX_PICTURES).contains(&n) || reveal >= n || !layout.terminal_mdat {
        return Err(Error::Limit);
    }
    let sequence = u32::from_be_bytes(bytes.get(20..24).ok_or(Error::Extent)?.try_into().unwrap());
    let header = extent_header(init.track_id, sequence, layout.decode_time, &layout.samples)
        .ok_or(Error::Metadata)?;
    if !bytes.starts_with(&header) || layout.samples[0].range.start != header.len() {
        return Err(Error::Metadata);
    }
    let cfg = init.configuration;
    let width = cfg.nal_length_size();
    if !(3..=4).contains(&width) {
        return Err(Error::Unsupported);
    }
    let params = Parameters::parse(cfg.parameter_sets())?;
    let tiles = tile_locations(&params)?;
    if tiles.is_empty() || tiles.len() * n > MAX_SEGMENT_SLICES || params.prefix.dependent_slices {
        return Err(Error::Limit);
    }
    let mut tracker = Tracker::default();
    let mut seen = [false; MAX_PICTURES];
    let mut reference = [false; MAX_PICTURES];
    let mut result = Vec::with_capacity(1 + 4 * n);
    result.push(width as i32);
    for (index, sample) in layout.samples.iter().enumerate() {
        let elapsed = sample
            .presentation_time
            .checked_sub(layout.decode_time)
            .ok_or(Error::Timing)?;
        let step = i64::from(sample.duration);
        if step * 50 != i64::from(init.timescale) || elapsed < 0 || elapsed % step != 0 {
            return Err(Error::Timing);
        }
        let tick = usize::try_from(elapsed / step).map_err(|_| Error::Timing)?;
        let first = index == 0;
        if tick >= n || seen[tick] || first != (tick == 0) || first != (sample.flags & 0x10000 == 0)
        {
            return Err(Error::Timing);
        }
        seen[tick] = true;
        let mut units = NalUnits::new(&bytes[sample.range.clone()], width)?;
        let mut anchor: Option<crate::hevc_slice::Slice<'_>> = None;
        for (position, tile) in tiles.iter().enumerate() {
            let (nal, hdr) = units.next().ok_or(Error::Nal)??;
            if hdr.layer_id != 0
                || hdr.temporal_id_plus_one != 1
                || !(if first {
                    matches!(hdr.unit_type, 19 | 20)
                } else {
                    matches!(hdr.unit_type, 0 | 1)
                })
            {
                return Err(Error::Unsupported);
            }
            let slice = params.read_slice(nal)?;
            // A reset that discards prior output could destroy the incumbent
            // programme reserve even if the replacement GOP is self-contained.
            if slice.prefix.no_output_of_prior
                || slice.prefix.first != (position == 0)
                || slice.prefix.address != tile.address
                || slice.entry_points != 0
            {
                return Err(Error::Nal);
            }
            if let Some(head) = &anchor {
                if head.prefix.picture != slice.prefix.picture
                    || head.references != slice.references
                    || head.prediction != slice.prediction
                {
                    return Err(Error::Metadata);
                }
            } else {
                anchor = Some(slice);
            }
        }
        if units.next().is_some() {
            return Err(Error::Nal);
        }
        let slice = anchor.ok_or(Error::Nal)?;
        let picture = slice.prefix.picture.ok_or(Error::Metadata)?;
        let order = tracker.advance(picture, params.prefix.poc_lsb_bits, first)?;
        if order.poc != tick as i64
            || picture.output_flag == Some(false)
            || (first && picture.slice_type != 2)
            || slice.references.long_term_trace().next().is_some()
        {
            return Err(Error::Unsupported);
        }
        // Prove every signalled short-term predecessor, including any
        // references with a later display time, has already been decoded.
        for (delta, _) in slice.references.short_term_trace() {
            let id = usize::try_from(order.poc + i64::from(delta)).map_err(|_| Error::Metadata)?;
            if id >= n || !reference[id] {
                return Err(Error::Metadata);
            }
        }
        let disposable = picture.nal_type == 0;
        if disposable && ((sample.flags >> 22) & 3) == 1 {
            return Err(Error::Metadata);
        }
        reference[tick] = !disposable;
        result.extend([
            (offset + sample.range.start) as i32,
            sample.range.len() as i32,
            tick as i32,
            i32::from(!disposable || tick >= reveal),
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
}
