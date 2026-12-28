//! Bounded clear fragment packaging, matching HevcClearCmafFragmentWriter.
use crate::bmff::MAX_ATLAS_BYTES;
use crate::clear_slice::{Parts, SlabPart};

const MAX_SAMPLES: usize = 4096;
const MAX_NALS_PER_SAMPLE: usize = 4096;

pub struct Sample<'a> {
    pub data: &'a [u8],
    pub duration: u32,
    pub cto: i32,
    pub flags: u32,
}

pub struct NalSample<'a> {
    pub nals: &'a [Parts<'a>],
    pub duration: u32,
    pub cto: i32,
    pub flags: u32,
}

pub(crate) struct SlabNalSample<'a> {
    pub nals: &'a [SlabPart<'a>],
    pub duration: u32,
    pub cto: i32,
    pub flags: u32,
}

#[derive(Clone, Copy)]
struct Layout {
    size: usize,
    duration: u32,
    cto: i32,
    flags: u32,
}

impl Sample<'_> {
    fn layout(&self) -> Option<Layout> {
        Some(Layout {
            size: self.data.len(),
            duration: self.duration,
            cto: self.cto,
            flags: self.flags,
        })
    }
}

impl NalSample<'_> {
    fn layout(&self, length_size: usize) -> Option<Layout> {
        if self.nals.is_empty() || self.nals.len() > MAX_NALS_PER_SAMPLE {
            return None;
        }
        let size = nal_size_total(self.nals.iter().map(|nal| Some((nal.header.len(), nal.tail.len()))), length_size)?;
        Some(Layout {
            size,
            duration: self.duration,
            cto: self.cto,
            flags: self.flags,
        })
    }
}

impl SlabNalSample<'_> {
    fn layout(&self, slab: &[u8], length_size: usize) -> Option<Layout> {
        if self.nals.is_empty() || self.nals.len() > MAX_NALS_PER_SAMPLE {
            return None;
        }
        let size = nal_size_total(self.nals.iter().map(|nal|
            Some((slab.get(nal.header.clone())?.len(), nal.tail.len()))), length_size)?;
        Some(Layout { size, duration: self.duration, cto: self.cto, flags: self.flags })
    }
}

fn nal_size_total(mut parts: impl Iterator<Item = Option<(usize, usize)>>, length_size: usize) -> Option<usize> {
    parts.try_fold(0usize, |total, part| {
        let (header, tail) = part?;
        let nal_size = header.checked_add(tail)?;
        if length_size < 4 && nal_size >= 1usize << (8 * length_size) {
            return None;
        }
        total.checked_add(length_size)?.checked_add(nal_size)
    })
}

fn total_size(mut layout: impl ExactSizeIterator<Item = Option<Layout>>) -> Option<usize> {
    let count = layout.len();
    if !(1..=MAX_SAMPLES).contains(&count) {
        return None;
    }
    let base = 100 + 16 * count;
    let total = layout.try_fold(base, |total, sample| {
        let sample = sample?;
        if sample.size == 0 || sample.duration == 0 {
            return None;
        }
        total.checked_add(sample.size)
    })?;
    (total <= MAX_ATLAS_BYTES).then_some(total)
}

pub fn size(samples: &[Sample<'_>]) -> Option<usize> {
    total_size(samples.iter().map(Sample::layout))
}

pub fn nal_parts_size(samples: &[NalSample<'_>], length_size: usize) -> Option<usize> {
    if !(1..=4).contains(&length_size) {
        return None;
    }
    total_size(samples.iter().map(|sample| sample.layout(length_size)))
}

struct Writer<'a> {
    dst: &'a mut [u8],
    pos: usize,
}
impl Writer<'_> {
    fn bytes(&mut self, bytes: &[u8]) {
        let end = self.pos + bytes.len();
        self.dst[self.pos..end].copy_from_slice(bytes);
        self.pos = end;
    }

    fn u32(&mut self, v: u32) {
        self.bytes(&v.to_be_bytes());
    }
    fn header(&mut self, size: u32, kind: &[u8; 4]) {
        self.u32(size);
        self.bytes(kind);
    }

    fn full(&mut self, size: u32, kind: &[u8; 4], version_flags: u32) {
        self.header(size, kind);
        self.u32(version_flags);
    }
}

fn start_fragment<'a>(
    track: u32,
    sequence: u32,
    decode_time: u64,
    layout: impl ExactSizeIterator<Item = Option<Layout>>,
    total: usize,
    output: &'a mut [u8],
) -> Option<Writer<'a>> {
    if output.len() < total { return None; }
    start_fragment_header(track, sequence, decode_time, layout, total, output)
}

// Header-only form is used by the local progressive DataSource. The
// validated parent retains the actual sample payload; do not copy its tail.
fn start_fragment_header<'a>(
    track: u32, sequence: u32, decode_time: u64,
    layout: impl ExactSizeIterator<Item = Option<Layout>>,
    total: usize, output: &'a mut [u8],
) -> Option<Writer<'a>> {
    let header_size = 100usize.checked_add(16usize.checked_mul(layout.len())?)?;
    if track == 0 || sequence == 0 || decode_time > i64::MAX as u64 ||
        total < header_size || output.len() < header_size { return None; }
    let count = layout.len() as u32;
    let moof = 92 + 16 * count;
    let mut w = Writer {
        dst: output,
        pos: 0,
    };
    w.header(moof, b"moof");
    w.full(16, b"mfhd", 0);
    w.u32(sequence);
    w.header(68 + 16 * count, b"traf");
    w.full(20, b"tfhd", 0x0002_0002);
    w.u32(track);
    w.u32(1);
    w.full(20, b"tfdt", 0x0100_0000);
    w.bytes(&decode_time.to_be_bytes());
    w.full(20 + 16 * count, b"trun", 0x0100_0f01);
    w.u32(count);
    w.u32(moof + 8);
    for sample in layout {
        let sample = sample.expect("layout was checked before writing");
        w.u32(sample.duration);
        w.u32(sample.size as u32);
        w.u32(sample.flags);
        w.bytes(&sample.cto.to_be_bytes());
    }
    w.header((total - moof as usize) as u32, b"mdat");
    Some(w)
}

/// Deterministic sequence numbers for the first sample and the remaining
/// samples of the same parent. Both initial reads and range retries use
/// the same representation, regardless of when the input arrived.
#[cfg(any(target_os="android",test))]
pub(crate) fn split_sequence(parent: u32) -> Option<u32> {
    unit_sequence(parent,0)
}

/// Reserve a deterministic, disjoint mfhd range for each finite parent.
/// The first IDR is its own unit; subsequent units contain up to 8 pictures.
/// Chunk boundaries depend only on the declared sample count, not arrival.
#[cfg(any(target_os="android",test))]
pub(crate) fn unit_sequence(parent:u32,ordinal:usize)->Option<u32>{
    if ordinal>=MAX_SAMPLES{return None;}
    parent.checked_sub(1)?.checked_mul(MAX_SAMPLES as u32)?
        .checked_add(u32::try_from(ordinal).ok()?)?.checked_add(1)
}
#[cfg(any(target_os="android",test))]
pub(crate) fn unit_range(count:usize,ordinal:usize)->Option<std::ops::Range<usize>>{
    if !(1..=MAX_SAMPLES).contains(&count){return None;}
    let start=if ordinal==0{0}else{ordinal.checked_sub(1)?.checked_mul(8)?.checked_add(1)?};
    if start>=count{return None;}
    let end=if ordinal==0{1}else{start.checked_add(8)?.min(count)};
    Some(start..end)
}

#[cfg(any(target_os="android",test))]
pub(crate) fn extent_header(track:u32, sequence:u32, decode_time:i64,
                 extents:&[crate::cmaf_input::SampleExtent])->Option<Vec<u8>> {
    let layouts=extents.iter().map(|s| Some(Layout{
        size:s.range.end.checked_sub(s.range.start)?,
        duration:s.duration,cto:i32::try_from(s.composition_offset).ok()?,flags:s.flags,
    })).collect::<Option<Vec<_>>>()?;
    let total=total_size(layouts.iter().copied().map(Some))?;
    let mut header=vec![0;100+16*layouts.len()];
    let writer=start_fragment_header(track,sequence,u64::try_from(decode_time).ok()?,
        layouts.iter().copied().map(Some),total,&mut header)?;
    if writer.pos!=100+16*layouts.len(){return None;}
    Some(header)
}

/// Canonical full-parent header to deterministic local unit layout.
/// Descriptor: u32 unit count, u32 parent payload offset, then for each
/// unit u32 header length, u32 payload length, and header bytes. The
/// native parent remains the owner of the payload; no full media copy.
#[cfg(any(target_os="android",test))]
pub(crate) fn split_parent_headers(init:&[u8], header:&[u8], total:usize,
                                   parent_sequence:u32)->Option<Vec<u8>> {
    if header.len()>100+16*MAX_SAMPLES || total>MAX_ATLAS_BYTES {return None;}
    let init=crate::cmaf_input::Initialization::parse(init).ok()?;
    let layout=crate::cmaf_input::composed_prefix_layout(header,total,init.fragment_context()).ok()??;
    if !layout.terminal_mdat || layout.samples.is_empty() {return None;}
    let mut next=header.len();
    for s in &layout.samples {
        if s.range.start!=next || s.range.end<=next || s.duration==0{return None;}
        next=s.range.end;
    }
    if next!=total{return None;}
    let count=layout.samples.len();
    let units=1+(count-1).div_ceil(8);
    let mut result=Vec::new();
    result.try_reserve_exact(8+108*units+16*count).ok()?;
    result.extend_from_slice(&u32::try_from(units).ok()?.to_be_bytes());
    result.extend_from_slice(&u32::try_from(header.len()).ok()?.to_be_bytes());
    for ordinal in 0..units{
        let range=unit_range(count,ordinal)?;
        let extents=&layout.samples[range];
        let clock=extents.first()?.decode_time;
        let h=extent_header(init.track_id,unit_sequence(parent_sequence,ordinal)?,clock,extents)?;
        let payload=extents.last()?.range.end.checked_sub(extents.first()?.range.start)?;
        result.extend_from_slice(&u32::try_from(h.len()).ok()?.to_be_bytes());
        result.extend_from_slice(&u32::try_from(payload).ok()?.to_be_bytes());
        result.extend_from_slice(&h);
    }
    Some(result)
}

pub fn write(
    track: u32,
    sequence: u32,
    decode_time: u64,
    samples: &[Sample<'_>],
    output: &mut [u8],
) -> Option<usize> {
    let total = size(samples)?;
    let mut w = start_fragment(
        track,
        sequence,
        decode_time,
        samples.iter().map(Sample::layout),
        total,
        output,
    )?;
    for sample in samples {
        w.bytes(sample.data);
    }
    debug_assert_eq!(w.pos, total);
    Some(total)
}

/// Copies each escaped header and borrowed tail straight to the final mdat.
/// No intermediate sample or full rewritten VCL buffer is needed.
pub fn write_nal_parts(
    track: u32,
    sequence: u32,
    decode_time: u64,
    samples: &[NalSample<'_>],
    length_size: usize,
    output: &mut [u8],
) -> Option<usize> {
    let total = nal_parts_size(samples, length_size)?;
    let layout = samples.iter().map(|sample| sample.layout(length_size));
    let mut w = start_fragment(track, sequence, decode_time, layout, total, output)?;
    for sample in samples {
        for nal in sample.nals {
            let size = (nal.header.len() + nal.tail.len()) as u32;
            w.bytes(&size.to_be_bytes()[4 - length_size..]);
            w.bytes(&nal.header);
            w.bytes(nal.tail);
        }
    }
    debug_assert_eq!(w.pos, total);
    Some(total)
}

/// One validated packaging plan borrows the exact immutable descriptors and
/// slab that it inspected. A caller cannot substitute another sample, slab,
/// NAL prefix width or extent between sizing and writing. Each sample's
/// layout is the result of the complete range/length checks performed once.
pub(crate) struct PreparedSlabFragment<'a, 'b> {
    samples: &'a [SlabNalSample<'b>],
    slab: &'a [u8],
    length_size: usize,
    layouts: Vec<Layout>,
    total: usize,
}

impl<'a,'b> PreparedSlabFragment<'a,'b> {
    pub(crate) fn new(samples: &'a [SlabNalSample<'b>], slab: &'a [u8],
                      length_size: usize) -> Option<Self> {
        if !(1..=4).contains(&length_size) || !(1..=MAX_SAMPLES).contains(&samples.len()) {
            return None;
        }
        let mut layouts = Vec::new();
        layouts.try_reserve_exact(samples.len()).ok()?;
        for sample in samples {
            layouts.push(sample.layout(slab,length_size)?);
        }
        let total = total_size(layouts.iter().copied().map(Some))?;
        Some(Self { samples, slab, length_size, layouts, total })
    }

    pub(crate) fn size(&self) -> usize { self.total }

    pub(crate) fn write(&self, track: u32, sequence: u32, decode_time: u64,
                        output: &mut [u8]) -> Option<usize> {
        let mut w = start_fragment(track,sequence,decode_time,
            self.layouts.iter().copied().map(Some),self.total,output)?;
        for sample in self.samples {
            for nal in sample.nals {
                let header = &self.slab[nal.header.clone()]; // exact immutable checked ranges
                let size = (header.len() + nal.tail.len()) as u32;
                w.bytes(&size.to_be_bytes()[4-self.length_size..]);
                w.bytes(header);
                w.bytes(nal.tail);
            }
        }
        debug_assert_eq!(w.pos,self.total);
        Some(self.total)
    }
}

#[cfg(test)]
pub(crate) fn write_slab_nal_parts(
    track: u32, sequence: u32, decode_time: u64, samples: &[SlabNalSample<'_>],
    slab: &[u8], length_size: usize, output: &mut [u8],
) -> Option<usize> {
    PreparedSlabFragment::new(samples,slab,length_size)?.write(track,sequence,decode_time,output)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exact_offsets_and_atomic_rejection() {
        let samples = [Sample {
            data: &[1, 2, 3],
            duration: 3600,
            cto: -1,
            flags: 0x0200_0000,
        }];
        let mut out = [0x55; 128];
        assert_eq!(write(1, 2, 3, &samples, &mut out), Some(119));
        assert_eq!(&out[..8], &[0, 0, 0, 108, b'm', b'o', b'o', b'f']);
        assert_eq!(
            &out[108..119],
            &[0, 0, 0, 11, b'm', b'd', b'a', b't', 1, 2, 3]
        );
        assert_eq!(&out[119..], &[0x55; 9]);
        let before = out;
        assert_eq!(write(0, 2, 3, &samples, &mut out), None);
        assert_eq!(write(1, 2, 3, &samples, &mut out[..118]), None);
        assert_eq!(write(1, 2, 3, &[], &mut out), None);
        assert_eq!(out, before);
    }

    #[test]
    fn slab_parts_match_owned_parts_and_reject_invalid_ranges_atomically() {
        let slab = [2, 1, 0xcc, 2, 1, 0x11];
        let parts = [
            SlabPart { header: 0..3, tail: &[0xab, 0xce] },
            SlabPart { header: 3..6, tail: &[0xdd] },
        ];
        let owned = [
            Parts { header: slab[..3].to_vec(), tail: &[0xab, 0xce] },
            Parts { header: slab[3..].to_vec(), tail: &[0xdd] },
        ];
        let samples = [SlabNalSample { nals: &parts, duration: 17, cto: -5, flags: 3 }];
        let reference = [NalSample { nals: &owned, duration: 17, cto: -5, flags: 3 }];
        for width in 1..=4 {
            let mut expected = [0x77; 150];
            let mut actual = expected;
            assert_eq!(write_slab_nal_parts(9, 2, 40, &samples, &slab, width, &mut actual),
                write_nal_parts(9, 2, 40, &reference, width, &mut expected));
            assert_eq!(actual, expected);
        }
        let invalid = [SlabPart { header: 0..7, tail: &[1] }];
        let samples = [SlabNalSample { nals: &invalid, duration: 17, cto: -5, flags: 3 }];
        let mut out = [0x77; 150];
        assert_eq!(write_slab_nal_parts(9, 2, 40, &samples, &slab, 4, &mut out), None);
        assert_eq!(out, [0x77; 150]);
    }

    #[test]
    fn prepared_slab_sizes_and_multi_sample_output_are_exact_and_atomic() {
        let slab=[2,1,0xcc,2,1,0xdd];
        let first=[SlabPart{header:0..3,tail:&[0x11,0x22]}];
        let second=[SlabPart{header:3..6,tail:&[0x33]}];
        let samples=[
            SlabNalSample{nals:&first,duration:3600,cto:-120,flags:0x02000000},
            SlabNalSample{nals:&second,duration:7200,cto:240,flags:0x01010000},
        ];
        for prefix in 1..=4 {
            let a=[&5u32.to_be_bytes()[4-prefix..],&[2,1,0xcc,0x11,0x22][..]].concat();
            let b=[&4u32.to_be_bytes()[4-prefix..],&[2,1,0xdd,0x33][..]].concat();
            let reference=[
                Sample{data:&a,duration:3600,cto:-120,flags:0x02000000},
                Sample{data:&b,duration:7200,cto:240,flags:0x01010000},
            ];
            let prepared=PreparedSlabFragment::new(&samples,&slab,prefix).unwrap();
            assert_eq!(prepared.size(),size(&reference).unwrap());
            let mut expected=vec![0x55;prepared.size()+1];
            let mut actual=expected.clone();
            assert_eq!(write(9,19,90_000,&reference,&mut expected),Some(prepared.size()));
            assert_eq!(prepared.write(9,19,90_000,&mut actual),Some(prepared.size()));
            assert_eq!(actual,expected);
            let before=actual.clone();
            let short=prepared.size()-1;
            assert_eq!(prepared.write(9,19,90_000,&mut actual[..short]),None);
            assert_eq!(prepared.write(0,19,90_000,&mut actual),None);
            assert_eq!(prepared.write(9,0,90_000,&mut actual),None);
            assert_eq!(prepared.write(9,19,u64::MAX,&mut actual),None);
            assert_eq!(actual,before);
        }
        let invalid=[SlabNalSample{nals:&first,duration:0,cto:0,flags:0}];
        assert!(PreparedSlabFragment::new(&invalid,&slab,4).is_none());
        assert!(PreparedSlabFragment::new(&samples,&slab,5).is_none());
        let oversized=[SlabPart{header:0..3,tail:&[0;253]}];
        let invalid=[SlabNalSample{nals:&oversized,duration:1,cto:0,flags:0}];
        assert!(PreparedSlabFragment::new(&invalid,&slab,1).is_none());
    }

    #[test]
    fn borrowed_parts_match_contiguous_samples_for_all_prefix_widths() {
        let nals = [
            Parts {
                header: vec![2, 1, 0xcc],
                tail: &[0xab, 0xce],
            },
            Parts {
                header: vec![2, 1, 0x11],
                tail: &[0xdd],
            },
        ];
        let samples = [NalSample {
            nals: &nals,
            duration: 17,
            cto: -5,
            flags: 3,
        }];
        for width in 1..=4 {
            let bytes = [
                &5u32.to_be_bytes()[4 - width..],
                &[2, 1, 0xcc, 0xab, 0xce],
                &4u32.to_be_bytes()[4 - width..],
                &[2, 1, 0x11, 0xdd],
            ]
            .concat();
            let contiguous = [Sample {
                data: &bytes,
                duration: 17,
                cto: -5,
                flags: 3,
            }];
            let mut expected = [0; 150];
            let mut direct = [0; 150];
            assert_eq!(
                write_nal_parts(9, 2, 40, &samples, width, &mut direct),
                write(9, 2, 40, &contiguous, &mut expected)
            );
            assert_eq!(direct, expected);
        }
        let mut short = [0x77; 100];
        assert_eq!(write_nal_parts(9, 2, 40, &samples, 4, &mut short), None);
        assert_eq!(short, [0x77; 100]);
        let large = [Parts {
            header: vec![2, 1],
            tail: &[0; 254],
        }];
        let large_samples = [NalSample {
            nals: &large,
            duration: 17,
            cto: 0,
            flags: 3,
        }];
        assert_eq!(nal_parts_size(&large_samples, 1), None);
        assert!(nal_parts_size(&large_samples, 2).is_some());
    }
}
