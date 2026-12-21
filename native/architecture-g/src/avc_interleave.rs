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
    if !matches!(lanes, 2 | 4) || lane >= lanes || index >= 25 || nal.len() > 8 * 1024 * 1024 {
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
        if !matches!(lanes, 2 | 4) {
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
                presentation_us: pts + lane as u64 * (20_000 / self.lanes as u64),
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
        assert!(GroupWriter::new(3, 0).is_none());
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
