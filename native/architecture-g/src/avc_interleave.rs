//! Clear AVC Main IPB interleave for controlled equal-size inputs.
//! Caller must verify aligned closed 25-frame GOPs, matching SPS/PPS,
//! unweighted CABAC, default L0/L1 2/1, no long-term references, and
//! 4- or 7-bit source frame_num and 4-bit POC. Output uses 7-bit frame_num and 8-bit POC.
//! This is a slice transform, never a stream admission decision.
struct Reader<'a> {
    bytes: &'a [u8],
    pos: usize,
}
impl Reader<'_> {
    fn read(&mut self, n: usize) -> Option<usize> {
        let mut value = 0;
        for _ in 0..n {
            value =
                value * 2 + usize::from((self.bytes.get(self.pos / 8)? >> (7 - self.pos % 8)) & 1);
            self.pos += 1;
        }
        Some(value)
    }
    fn ue(&mut self) -> Option<usize> {
        let mut n = 0;
        while self.read(1)? == 0 {
            n += 1;
            if n > 20 {
                return None;
            }
        }
        Some((1 << n) - 1 + self.read(n)?)
    }
}
#[derive(Default)]
struct Header {
    bytes: Vec<u8>,
    pos: usize,
}
impl Header {
    fn put(&mut self, x: usize, n: usize) {
        for i in (0..n).rev() {
            if self.pos.is_multiple_of(8) {
                self.bytes.push(0)
            }
            self.bytes[self.pos / 8] |= (((x >> i) & 1) as u8) << (7 - self.pos % 8);
            self.pos += 1;
        }
    }
    fn ue(&mut self, x: usize) {
        self.put(x + 1, 2 * (x + 1).ilog2() as usize + 1)
    }
    fn list(&mut self, delta: usize, step: usize, count: usize) {
        self.put(1, 1);
        for i in 0..count {
            self.ue(0);
            self.ue(if i == 0 { delta - 1 } else { step - 1 });
        }
        self.ue(3)
    }
}

/// Transform one unescaped NAL (including header). Decode order per camera
/// is IDR, P2, B1, P4, B3 ... P24, B23. B pictures do not advance frame_num.
pub fn splice(
    nal: &[u8],
    lanes: usize,
    lane: usize,
    index: usize,
    frame_bits: usize,
    bottom_order: bool,
) -> Option<Vec<u8>> {
    if !matches!(frame_bits, 4 | 7) {
        return None;
    }
    if !matches!(lanes, 2..=4) || lane >= lanes || index >= 25 || nal.len() > 8 * 1024 * 1024 {
        return None;
    }
    let idr = index == 0;
    let b = !idr && index.is_multiple_of(2);
    let mut r = Reader { bytes: nal, pos: 0 };
    let kind = if idr {
        7
    } else if b {
        6
    } else {
        5
    };
    if r.read(8)?
        != if idr {
            0x65
        } else if b {
            1
        } else {
            0x41
        }
        || r.ue()? != 0
        || r.ue()? != kind
        || r.ue()? != 0
    {
        return None;
    }
    let frame = if idr { 0 } else { index / 2 + 1 };
    let display = if idr {
        0
    } else if b {
        index - 1
    } else {
        index + 1
    };
    if r.read(frame_bits)? != frame {
        return None;
    }
    let mut h = Header::default();
    h.put(
        if idr && lane > 0 {
            0x61
        } else {
            nal[0] as usize
        },
        8,
    );
    h.ue(0);
    h.ue(kind);
    h.ue(0);
    h.put(frame * lanes + if b { 0 } else { lane }, 7);
    if idr {
        let id = r.ue()?;
        if lane == 0 {
            h.ue(id)
        }
    }
    if r.read(4)? != (display * 2) % 16 {
        return None;
    }
    // Progressive input can still signal a bottom-field order delta.
    // Only a zero delta is representable in our shared output PPS.
    if bottom_order && r.ue()? != 0 {
        return None;
    }
    h.put(2 * (display * lanes + lane), 8);
    if idr {
        if r.read(2)? != 0 {
            return None;
        }
        h.put(0, if lane == 0 { 2 } else { 1 });
    } else {
        if b {
            if r.read(1)? != 1 {
                return None;
            }
            h.put(1, 1);
        }
        let over = r.read(1)?;
        h.put(over, 1);
        let count = if over == 1 {
            let l0 = r.ue()?;
            if l0 > 1 || (b && l0 != 0) {
                return None;
            }
            h.ue(l0);
            if b {
                if r.ue()? != 0 {
                    return None;
                }
                h.ue(0);
            }
            l0 + 1
        } else {
            2
        };
        if count > frame || r.read(1)? != 0 {
            return None;
        }
        if b {
            if count != 1 || r.read(1)? != 0 {
                return None;
            }
            h.list(2 * lanes - lane, lanes, 1);
            h.list(lanes - lane, lanes, 1);
        } else {
            h.list(lanes, lanes, count);
            if r.read(1)? != 0 {
                return None;
            }
            h.put(0, 1)
        }
        let init = r.ue()?;
        if init > 2 {
            return None;
        }
        h.ue(init);
    }
    h.ue(r.ue()?);
    let filter = r.ue()?;
    if filter > 2 {
        return None;
    }
    h.ue(filter);
    if filter != 1 {
        h.ue(r.ue()?);
        h.ue(r.ue()?);
    }
    while !r.pos.is_multiple_of(8) {
        if r.read(1)? != 1 {
            return None;
        }
    }
    while !h.pos.is_multiple_of(8) {
        h.put(1, 1)
    }
    let payload = nal.get(r.pos / 8..)?;
    if payload.is_empty() {
        return None;
    }
    h.bytes.extend_from_slice(payload);
    Some(h.bytes)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rejects_bad_lane_and_damaged_headers() {
        for n in 0..32 {
            assert!(splice(&vec![0; n], 2, 0, 0, 4, false).is_none());
            assert!(splice(&vec![0xff; n], 4, 3, 24, 4, false).is_none());
        }
        assert!(splice(&[0x65], 4, 4, 0, 4, false).is_none());
        assert!(splice(&[0x65], 2, 1, 25, 4, false).is_none());
    }
}

/// One complete source access unit, in stable camera order. Time is media
/// time relative to the same independently verified closed GOP on every lane.
pub struct CameraSlice<'a> {
    pub lane: usize,
    pub frame_bits: usize,
    pub bottom_order: bool,
    pub presentation_us: u64,
    pub nal: &'a [u8],
}

pub struct OutputSlice {
    pub presentation_us: u64,
    pub nal: Vec<u8>,
}

fn unescape(bytes: &[u8]) -> Option<Vec<u8>> {
    let mut raw = Vec::with_capacity(bytes.len());
    let mut zeros = 0;
    for (i, &b) in bytes.iter().enumerate() {
        if zeros == 2 {
            if b < 3 {
                return None;
            }
            if b == 3 {
                if *bytes.get(i + 1)? > 3 {
                    return None;
                }
                zeros = 0;
                continue;
            }
        }
        zeros = if b == 0 { zeros + 1 } else { 0 };
        raw.push(b);
    }
    Some(raw)
}

fn escape(bytes: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(bytes.len());
    let mut zeros = 0;
    for &b in bytes {
        if zeros == 2 && b <= 3 {
            out.push(3);
            zeros = 0;
        }
        zeros = if b == 0 { zeros + 1 } else { 0 };
        out.push(b);
    }
    out
}

/// Validated AVC Main configuration for the controlled temporal route.
/// Device capacity and the per-picture reference contract are checked separately.
#[derive(Debug, PartialEq, Eq)]
pub struct Configuration {
    pub sps: Vec<u8>,
    pub pps: Vec<u8>,
    pub width: usize,
    pub height: usize,
    pub frame_rate: usize,
    frame_bits: Vec<usize>,
    bottom_order: Vec<bool>,
}

impl Configuration {
    pub fn inspect(sets: &[(&[u8], &[u8])]) -> Option<Self> {
        let lanes = sets.len();
        if !matches!(lanes, 2..=4) {
            return None;
        }
        let mut common = None;
        let mut frames = Vec::with_capacity(lanes);
        let mut bottom = Vec::with_capacity(lanes);
        for &(sps, pps) in sets {
            let (output, width, height, bits) = normalize_sps(sps, lanes)?;
            // CABAC, one slice group, two forward references, one backward,
            // no weighted prediction. Reject extensions and unknown PPS values.
            bottom.push(match pps {
                [0x68, 0xea, 0x83, 0xcb, 0x20] => false,
                [0x68, 0xfa, 0x83, 0xcb, 0x20] => true,
                _ => return None,
            });
            let next = (output, width, height);
            if common.as_ref().is_some_and(|prior| prior != &next) {
                return None;
            }
            common = Some(next);
            frames.push(bits);
        }
        let (sps, width, height) = common?;
        Some(Self {
            sps,
            pps: vec![0x68, 0xea, 0x83, 0xcb, 0x20],
            width,
            height,
            frame_rate: 50 * lanes,
            frame_bits: frames,
            bottom_order: bottom,
        })
    }

    pub fn camera<'a>(
        &self,
        lane: usize,
        presentation_us: u64,
        nal: &'a [u8],
    ) -> Option<CameraSlice<'a>> {
        Some(CameraSlice {
            lane,
            presentation_us,
            nal,
            frame_bits: *self.frame_bits.get(lane)?,
            bottom_order: *self.bottom_order.get(lane)?,
        })
    }
}

// Parse individual fields instead of searching for a timing byte pattern.
// Do not copy an input's decoder level or buffer limits to the faster output.
// Progressive 4:2:0. Crop units are two luma samples. Keep coded and
// visible extents distinct for the DPB and pixel budget, respectively.
fn picture_geometry(
    r: &mut Reader<'_>,
    allow_right_crop: bool,
) -> Option<(usize, usize, usize, usize)> {
    let cols = r.ue()? + 1;
    let rows = r.ue()? + 1;
    if cols > 120 || rows > 68 || r.read(2)? != 3 {
        return None;
    }
    let mut right = 0;
    let mut bottom = 0;
    if r.read(1)? != 0 {
        if r.ue()? != 0 {
            return None;
        }
        right = r.ue()? * 2;
        if (!allow_right_crop && right != 0) || r.ue()? != 0 {
            return None;
        }
        bottom = r.ue()? * 2;
    }
    let width = (cols * 16).checked_sub(right)?;
    let height = (rows * 16).checked_sub(bottom)?;
    if width == 0 || height == 0 || height > 1080 {
        return None;
    }
    Some((width, height, cols, rows))
}

/// The sequence decoder survives camera changes. A stale PPS in the
/// codec must never resolve an incoming slice's missing parameter set.
pub fn sequence_parameter_id(sps: &[u8], pps: &[u8]) -> Option<usize> {
    if sps.len() > 4096 || pps.len() > 4096 || pps.first()? & 0x9f != 8 || pps[0] & 0x60 == 0 {
        return None;
    }
    let seq = unescape(sps)?;
    let picture = unescape(pps)?;
    let seq_id = Reader {
        bytes: &seq,
        pos: 32,
    }
    .ue()?;
    let mut r = Reader {
        bytes: &picture,
        pos: 8,
    };
    let id = r.ue()?;
    if id > 255 || seq_id > 31 || r.ue()? != seq_id {
        return None;
    }
    r.read(2)?;
    // No flexible macroblock order for the progressive Main path.
    (r.ue()? == 0).then_some(id)
}

/// Only the first three Exp-Golomb fields are needed. Bound the prefix
/// independently of compressed picture size, including emulation prevention.
pub fn sequence_slice(nal: &[u8], expected_id: usize) -> Option<usize> {
    let mut prefix = [0u8; 16];
    let mut count = 0;
    let mut zeros = 0;
    for &b in nal {
        if zeros == 2 && b == 3 {
            zeros = 0;
            continue;
        }
        zeros = if b == 0 { zeros + 1 } else { 0 };
        prefix[count] = b;
        count += 1;
        if count == prefix.len() {
            break;
        }
    }
    let mut r = Reader {
        bytes: &prefix[..count],
        pos: 8,
    };
    let start = r.ue()?;
    let kind = r.ue()?;
    if !matches!(kind, 0..=2 | 5..=7)
        || (nal[0] & 31 == 5 && kind % 5 != 2)
        || r.ue()? != expected_id
    {
        return None;
    }
    Some(start)
}

/// Verify the clear sequence transport's dimensions before budgeting the
/// decoded pictures. No SPS rewriting here. Reject unrecognized syntax.
pub fn sequence_dimensions(nal: &[u8]) -> Option<(u32, u32)> {
    Some(sequence_geometry(nal)?.0)
}

/// Display crop controls the I420 allocation. Slice addresses still refer
/// to the complete coded picture, including cropped macroblocks.
pub(crate) fn sequence_geometry(nal: &[u8]) -> Option<((u32, u32), usize)> {
    sequence_header(nal, |size, blocks, _| Some((size, blocks)))
}

fn sequence_header<T>(
    nal: &[u8],
    finish: impl FnOnce((u32, u32), usize, &mut Reader<'_>) -> Option<T>,
) -> Option<T> {
    // H.264 7.4.1: an SPS must have nonzero nal_ref_idc. The priority
    // need not be 3. Keep forbidden_zero_bit clear and require type 7.
    if nal.len() > 4096
        || !matches!(nal.first(), Some(0x27 | 0x47 | 0x67))
        || !matches!(*nal.get(1)?, 66 | 77 | 100)
    {
        return None;
    }
    let bytes = unescape(nal)?;
    let mut r = Reader {
        bytes: &bytes,
        pos: 32,
    };
    if r.ue()? > 31 {
        return None;
    }
    if nal[1] == 100 {
        // High profile adds chroma, depth and optional scaling matrices.
        // The renderer accepts only 8-bit 4:2:0. Leave SPS bytes intact.
        if r.ue()? != 1 || r.ue()? != 0 || r.ue()? != 0 || r.read(1)? != 0 {
            return None;
        }
        if r.read(1)? != 0 {
            for index in 0..8 {
                if r.read(1)? == 0 {
                    continue;
                }
                let mut scale = 8_i32;
                for _ in 0..if index < 6 { 16 } else { 64 } {
                    if scale == 0 {
                        break;
                    }
                    let code = r.ue()?;
                    if code > 256 || code == 255 {
                        return None;
                    }
                    let delta = if code.is_multiple_of(2) {
                        -(code as i32 / 2)
                    } else {
                        (code as i32 + 1) / 2
                    };
                    scale = (scale + delta).rem_euclid(256);
                }
            }
        }
    }
    if r.ue()? > 12 {
        return None;
    }
    match r.ue()? {
        0 if r.ue()? <= 12 => (),
        2 => (),
        _ => return None,
    }
    if r.ue()? > 16 {
        return None;
    }
    r.read(1)?;
    let (width, height, cols, rows) = picture_geometry(&mut r, true)?;
    finish((width as u32, height as u32), cols * rows, &mut r)
}

/// Read H.264 VUI codes before Media3 maps unknown and unsupported values
/// to the same sentinel. Absent video_signal_type implies limited range,
/// with code 2 (unspecified) for primaries, transfer and matrix.
pub fn transport_colour(csd: &[u8]) -> Option<[i64; 6]> {
    let nal = csd
        .strip_prefix(&[0, 0, 0, 1])
        .or_else(|| csd.strip_prefix(&[0, 0, 1]))?;
    sequence_header(nal, |(w, h), _, r| {
        let mut fields = [i64::from(w), i64::from(h), 0, 2, 2, 2];
        if r.read(1)? == 0 {
            // The end of the SPS must have a trailing stop bit.
            return (r.read(1)? == 1).then_some(fields);
        }
        if r.read(1)? == 1 && r.read(8)? == 255 {
            r.read(16)?;
            r.read(16)?;
        }
        if r.read(1)? == 1 {
            r.read(1)?;
        }
        if r.read(1)? == 1 {
            r.read(3)?;
            fields[2] = r.read(1)? as i64;
            if r.read(1)? == 1 {
                for field in &mut fields[3..] {
                    *field = r.read(8)? as i64;
                }
            }
        }
        // Require space for the six remaining VUI flags and rbsp stop bit.
        if r.bytes.len() * 8 < r.pos + 7 {
            return None;
        }
        Some(fields)
    })
}

fn normalize_sps(nal: &[u8], lanes: usize) -> Option<(Vec<u8>, usize, usize, usize)> {
    if nal.len() > 4096 || !nal.starts_with(&[0x67, 77, 0x40]) {
        return None;
    }
    let bytes = unescape(nal)?;
    let mut r = Reader {
        bytes: &bytes,
        pos: 24,
    };
    let level = r.read(8)?;
    if !(10..=52).contains(&level) || r.ue()? != 0 {
        return None;
    }
    let frame_bits = r.ue()? + 4;
    if !matches!(frame_bits, 4 | 7) || r.ue()? != 0 || r.ue()? != 0 || r.ue()? != 2 {
        return None;
    }
    let geometry = r.pos;
    if r.read(1)? != 0 {
        return None;
    }
    let (width, height, cols, rows) = picture_geometry(&mut r, false)?;
    // VUI, square pixels, no overscan signalling.
    if r.read(2)? != 3 || r.read(8)? != 1 || r.read(1)? != 0 {
        return None;
    }
    if r.read(1)? != 0 {
        if r.read(3)? != 5 || r.read(1)? != 0 {
            return None;
        }
        if r.read(1)? != 0 {
            r.read(24)?;
        }
    }
    if r.read(2)? != 1 || r.read(32)? != 1 {
        return None;
    }
    let rate = r.pos;
    if r.read(32)? != 100 {
        return None;
    }
    let rest = r.pos;
    r.read(1)?;
    // No HRD or alternate picture structures, required bitstream restrictions.
    if r.read(5)? != 3 || r.ue()? != 0 || r.ue()? != 0 || r.ue()? > 11 || r.ue()? > 11 {
        return None;
    }
    let limits = r.pos;
    if r.ue()? != 1 || r.ue()? != 2 || r.read(1)? != 1 {
        return None;
    }
    if r.bytes.len() * 8 - r.pos >= 8 || r.read(r.bytes.len() * 8 - r.pos)? != 0 {
        return None;
    }
    let blocks = rows * cols;
    let work = blocks * 50 * lanes;
    let dpb = blocks * 2 * lanes;
    let level = if work <= 522240 && dpb <= 34816 {
        42
    } else if work <= 983040 && dpb <= 110400 {
        51
    } else if work <= 2073600 && dpb <= 184320 {
        52
    } else {
        return None;
    };
    let mut h = Header::default();
    h.put(0x674d40, 24);
    h.put(level, 8);
    for v in [0, 3, 0, 4, 2 * lanes] {
        h.ue(v);
    }
    r.pos = geometry;
    while r.pos < rate {
        h.put(r.read(1)?, 1);
    }
    h.put(100 * lanes, 32);
    r.pos = rest;
    while r.pos < limits {
        h.put(r.read(1)?, 1);
    }
    h.ue(lanes);
    h.ue(2 * lanes);
    h.put(1, 1);
    Some((escape(&h.bytes), width, height, frame_bits))
}

/// Treat a group as one transaction. A late, reordered or malformed lane
/// cannot publish a partial picture group or advance the next decode index.
/// SPS/PPS, authorization, device and epoch checks remain caller obligations.
pub struct GroupWriter {
    lanes: usize,
    start_us: u64,
    index: usize,
}

impl GroupWriter {
    pub fn new(lanes: usize, start_us: u64) -> Option<Self> {
        if !matches!(lanes, 2..=4) {
            return None;
        }
        start_us.checked_add(500_000)?;
        Some(Self {
            lanes,
            start_us,
            index: 0,
        })
    }

    pub fn write(&mut self, group: &[CameraSlice<'_>]) -> Option<Vec<OutputSlice>> {
        if group.len() != self.lanes || self.index >= 25 {
            return None;
        }
        let display = match self.index {
            0 => 0,
            n if n % 2 == 1 => n + 1,
            n => n - 1,
        };
        let pts = self.start_us + display as u64 * 20_000;
        let mut output = Vec::with_capacity(self.lanes);
        for (lane, camera) in group.iter().enumerate() {
            if camera.lane != lane
                || camera.presentation_us != pts
                || camera.nal.len() > 8 * 1024 * 1024
            {
                return None;
            }
            let raw = unescape(camera.nal)?;
            let rewritten = splice(
                &raw,
                self.lanes,
                lane,
                self.index,
                camera.frame_bits,
                camera.bottom_order,
            )?;
            output.push(OutputSlice {
                presentation_us: pts + lane as u64 * 20_000 / self.lanes as u64,
                nal: escape(&rewritten),
            });
        }
        self.index += 1;
        Some(output)
    }
}

#[cfg(test)]
mod group_tests {
    use super::*;
    #[test]
    fn reject_partial_duplicate_and_skewed_inputs_without_consuming_the_cut() {
        assert!(GroupWriter::new(5, 0).is_none());
        assert!(GroupWriter::new(4, u64::MAX).is_none());
        let mut writer = GroupWriter::new(2, 100).unwrap();
        let lane = |lane, presentation_us| CameraSlice {
            lane,
            presentation_us,
            frame_bits: 4,
            bottom_order: false,
            nal: &[0x65, 0x88, 0x84, 0x00, 0xbf, 0xfe, 0xf6],
        };
        assert!(writer.write(&[lane(0, 100)]).is_none());
        assert!(writer.write(&[lane(1, 100), lane(1, 100)]).is_none());
        assert!(writer.write(&[lane(0, 99), lane(1, 100)]).is_none());
        let broken = CameraSlice {
            nal: &[0x65],
            ..lane(1, 100)
        };
        assert!(writer.write(&[lane(0, 100), broken]).is_none());
        assert_eq!(writer.index, 0);
        let valid = writer.write(&[lane(0, 100), lane(1, 100)]).unwrap();
        assert_eq!(valid[0].presentation_us, 100);
        assert_eq!(valid[1].presentation_us, 10100);
        assert_eq!(writer.index, 1);
    }
    #[test]
    fn strict_prevention_bytes_round_trip() {
        for last in 0..=255 {
            let nal = [65, 0, 0, 0, 0, last, 0, 0, 3, 2];
            assert_eq!(unescape(&escape(&nal)).unwrap(), nal);
        }
        for invalid in [&[0, 0, 3][..], &[0, 0, 3, 4], &[0, 0, 1]] {
            assert!(unescape(invalid).is_none());
        }
    }
}

#[cfg(test)]
mod config_tests {
    use super::*;
    const HD: &[u8] = &[
        0x67, 0x4d, 0x40, 0x20, 0xf6, 0x02, 0x80, 0x2d, 0xd8, 0x0b, 0x50, 0x20, 0x20, 0x14, 0x00,
        0x00, 0x03, 0x00, 0x04, 0x00, 0x00, 0x03, 0x01, 0x90, 0x3c, 0x60, 0xc4, 0xe0,
    ];
    const FULL: &[u8] = &[
        0x67, 0x4d, 0x40, 0x2a, 0xf6, 0x03, 0xc0, 0x11, 0x3f, 0x2e, 0x02, 0xd4, 0x08, 0x08, 0x05,
        0x00, 0x00, 0x03, 0x00, 0x01, 0x00, 0x00, 0x03, 0x00, 0x64, 0x0f, 0x18, 0x31, 0x38,
    ];
    const PPS: &[u8] = &[0x68, 0xea, 0x83, 0xcb, 0x20];
    #[test]
    fn sequence_accepts_right_and_bottom_padding_only() {
        let sps = |cols: usize, rows: usize, crop: [usize; 4]| {
            let mut h = Header::default();
            for byte in [0x67, 77, 64, 32, 0xf4] {
                h.put(byte, 8);
            }
            h.ue(cols - 1);
            h.ue(rows - 1);
            h.put(7, 3); // progressive, direct 8x8 inference, crop present
            for offset in crop {
                h.ue(offset);
            }
            h.put(1, 2); // no VUI, trailing stop bit
            escape(&h.bytes)
        };
        let sd = sps(54, 30, [0, 5, 0, 0]);
        assert_eq!(sequence_geometry(&sd), Some(((854, 480), 54 * 30)));
        let mut strict = Reader {
            bytes: &sd,
            pos: 40,
        };
        assert!(picture_geometry(&mut strict, false).is_none());
        assert_eq!(
            sequence_dimensions(&sps(27, 16, [0, 3, 0, 8])),
            Some((426, 240))
        );
        for crop in [
            [1, 0, 0, 0],
            [0, 0, 1, 0],
            [0, 432, 0, 0],
            [0, 433, 0, 0],
            [0, 0, 0, 240],
            [0, 0, 0, 241],
        ] {
            assert!(sequence_geometry(&sps(54, 30, crop)).is_none());
        }
        for (cols, rows, right, bottom) in [(121, 68, 8, 4), (120, 69, 0, 12), (120, 68, 0, 3)] {
            assert!(sequence_geometry(&sps(cols, rows, [0, right, 0, bottom])).is_none());
        }
    }

    #[test]
    fn sequence_requires_local_parameter_sets() {
        assert_eq!(sequence_parameter_id(FULL, PPS), Some(0));
        assert_eq!(sequence_parameter_id(FULL, &[0x68, 0xa2]), None);
        assert_eq!(sequence_slice(&[0x65, 0xb8], 0), Some(0));
        assert_eq!(sequence_slice(&[0x65, 0xb8], 1), None);
        assert_eq!(sequence_slice(&[0x65, 0xe0], 0), None);
        assert_eq!(sequence_slice(&[], 0), None);
    }
    #[test]
    fn sequence_profiles_preserve_cropped_geometry_and_reject_unsupported_depth() {
        let mut baseline = HD.to_vec();
        baseline[1] = 66;
        assert_eq!(sequence_dimensions(&baseline), Some((1280, 720)));
        // libx264 High 4.2, 1920x1080p50 yuv420p. The High fields after
        // SPS id zero occupy seven bits, so inserting a byte into FULL
        // would duplicate the id bit and shift the coded dimensions.
        let mut high = [
            0x67, 0x64, 0x00, 0x2a, 0xac, 0xd9, 0x40, 0x78, 0x02, 0x27, 0xe5, 0xc0, 0x44, 0x00,
            0x00, 0x03, 0x00, 0x04, 0x00, 0x00, 0x03, 0x01, 0x90, 0x3c, 0x60, 0xc6, 0x58,
        ];
        assert_eq!(sequence_dimensions(&high), Some((1920, 1080)));
        assert_eq!(sequence_geometry(&high), Some(((1920, 1080), 120 * 68)));
        high[4] = 0xa4;
        assert_eq!(sequence_dimensions(&high), None);
        high[4] = 0xac;
        high[1] = 110;
        assert_eq!(sequence_dimensions(&high), None);
    }
    #[test]
    fn dimensions_follow_sps_including_display_crop() {
        assert_eq!(sequence_dimensions(HD), Some((1280, 720)));
        assert_eq!(sequence_dimensions(FULL), Some((1920, 1080)));
        assert_eq!(sequence_dimensions(PPS), None);
        assert_eq!(sequence_dimensions(&FULL[..8]), None);
    }
    #[test]
    fn limits_follow_the_aggregate_not_the_source() {
        for (source, width, height, two, four) in
            [(HD, 1280, 720, 42, 51), (FULL, 1920, 1080, 51, 52)]
        {
            for (count, level) in [(2, two), (4, four)] {
                let set = Configuration::inspect(&vec![(source, PPS); count]).unwrap();
                assert_eq!(
                    (set.width, set.height, set.frame_rate, set.sps[3]),
                    (width, height, 50 * count, level)
                );
                assert!(set.camera(count, 0, &[]).is_none());
            }
        }
    }
    #[test]
    fn no_silent_geometry_changes_or_partial_parameter_sets() {
        assert!(Configuration::inspect(&[(FULL, PPS), (HD, PPS)]).is_none());
        for end in 0..HD.len() {
            assert!(Configuration::inspect(&[(&HD[..end], PPS); 2]).is_none());
        }
        for end in 0..PPS.len() {
            assert!(Configuration::inspect(&[(HD, &PPS[..end]); 2]).is_none());
        }
        let mut corrupted = HD.to_vec();
        corrupted.push(0);
        assert!(Configuration::inspect(&[(corrupted.as_slice(), PPS); 2]).is_none());
    }
}
