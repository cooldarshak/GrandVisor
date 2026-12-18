//! Clear worker packet. All fields are big-endian and borrow bounded input.
//! GBC1 output is [initialization size, media size, initialization, media].
//! GBC2 retains the header, then length-prefixes each of 2..=4 media fragments.
//! GBC3 uses the same single/window layouts with an explicit filter-enabled
//! request; Rust verifies every output seam and every selected slice.
//! Bit 15 of the window-count field requests a full coded output canvas.
//! Each source block carries a bounded window beginning at random access.
use crate::bmff::{Error, Reader, MAX_ATLAS_BYTES};
use crate::clear_atlas::{Atlas, Cell, FragmentBoundary, FragmentOutput, Grid, MAX_FEEDS};
use crate::hevc_poc::Tracker;

const MAGIC: &[u8; 4] = b"GBC1";
const WINDOW_MAGIC: &[u8; 4] = b"GBC2";
const FILTER_MAGIC: &[u8; 4] = b"GBC3";
const PROGRESSIVE_MAGIC: &[u8;4]=b"GBC4";
const PROGRESSIVE_FILTER_MAGIC: &[u8;4]=b"GBC5";
const MAX_WINDOW: usize = 4;
const OUTPUT_HEADER: usize = 8;

/// Conservative workspace ceiling for this worker command in addition to the
/// worker stack, fixed slots and bridge buffers. Capture from one bounded job.
pub(crate) fn workspace_reserve(input_capacity: usize, output_capacity: usize) -> Option<usize> {
    input_capacity
        .checked_mul(4)?
        .checked_add(output_capacity)?
        .checked_add(8 * 1024 * 1024)
}

enum PacketOutput<'a> { Fixed(&'a mut [u8]), Owned(&'a mut Vec<u8>,usize) }
impl PacketOutput<'_> {
    fn limit(&self)->usize {match self {Self::Fixed(b)=>b.len(),Self::Owned(_,limit)=>*limit}}
    fn bytes(&mut self)->&mut [u8] {match self {Self::Fixed(b)=>b,Self::Owned(b,_)=>b.as_mut_slice()}}
}

#[derive(Default)]
pub(crate) struct Dispatcher {
    cached: Option<Cached>,
    header_slab: Vec<u8>,
    small_header_jobs: u8,
}

struct Cached {
    generation: i64,
    track: u32,
    filter: bool,
    geometry: Vec<u8>,
    inits: PackedInitializations,
    atlas: Atlas,
}

/// Exact per-feed initialization identity, with one backing for distinct
/// byte sequences. No hash-based cache acceptance or change to Atlas parsing.
/// A feed's position and byte extent remain part of the cache key.
struct PackedInitializations {
    bytes: Vec<u8>,
    ranges: Vec<std::ops::Range<usize>>,
}

impl PackedInitializations {
    fn new(inits: &[&[u8]]) -> Result<Self, Error> {
        if !(1..=MAX_FEEDS).contains(&inits.len()) || inits.iter().any(|b| b.is_empty()) {
            return Err(Error::Metadata);
        }
        let mut ranges = Vec::<std::ops::Range<usize>>::new();
        ranges.try_reserve_exact(inits.len()).map_err(|_| Error::Limit)?;
        let mut unique = [false; MAX_FEEDS];
        let mut total = 0usize;
        // Maximum 24 inits, compared byte-for-byte only on cache misses.
        for (index, init) in inits.iter().enumerate() {
            if let Some(previous) = inits[..index].iter().position(|prior| prior == init) {
                ranges.push(ranges[previous].clone());
            } else {
                let end = total.checked_add(init.len()).ok_or(Error::Limit)?;
                if end > MAX_ATLAS_BYTES { return Err(Error::Limit); }
                ranges.push(total..end);
                unique[index] = true;
                total = end;
            }
        }
        let mut bytes = Vec::new();
        bytes.try_reserve_exact(total).map_err(|_| Error::Limit)?;
        for (index, init) in inits.iter().enumerate() {
            if unique[index] { bytes.extend_from_slice(init); }
        }
        Ok(Self { bytes, ranges })
    }

    fn matches(&self, inits: &[&[u8]]) -> bool {
        self.ranges.len() == inits.len() &&
            self.ranges.iter().zip(inits).all(|(range, init)| &self.bytes[range.clone()] == *init)
    }

    fn capacity_bytes(&self) -> usize {
        self.bytes.capacity().saturating_add(
            self.ranges.capacity().saturating_mul(std::mem::size_of::<std::ops::Range<usize>>()))
    }
}

impl Dispatcher {
    pub fn invalidate(&mut self, generation: i64) {
        if self
            .cached
            .as_ref()
            .is_some_and(|cache| cache.generation != generation)
        {
            self.trim_workspace();
        }
    }

    /// Directly owned backing capacities only. Atlas parser structures and
    /// transient per-job allocations are not included; this is a lower bound,
    /// not a resident-memory measurement or a new admission allowance.
    pub(crate) fn known_workspace_capacity(&self) -> usize {
        let mut bytes = self.header_slab.capacity();
        if let Some(cache) = &self.cached {
            bytes = bytes.saturating_add(cache.geometry.capacity());
            bytes = bytes.saturating_add(cache.inits.capacity_bytes());
        }
        bytes
    }

    /// Only the worker owns this scratch. Dropping it at a job boundary
    /// cannot invalidate an immutable fragment or a Media3 read lease.
    pub(crate) fn trim_workspace(&mut self) {
        self.cached = None;
        self.header_slab = Vec::new();
        self.small_header_jobs = 0;
    }

    pub fn run(
        &mut self,
        generation: i64,
        input: &[u8],
        output: &mut [u8],
    ) -> Result<usize, Error> {
        let result=self.run_impl(generation,input,PacketOutput::Fixed(output));
        if result.is_err(){self.trim_workspace();}
        result
    }

    pub(crate) fn run_owned_single(&mut self,generation:i64,input:&[u8],output:&mut Vec<u8>,
                                   ceiling:usize)->Result<usize,Error> {
        let result=self.run_impl(generation,input,PacketOutput::Owned(output,ceiling));
        if result.is_err(){self.trim_workspace();}
        result
    }

    fn run_impl(&mut self,generation:i64,input:&[u8],mut output:PacketOutput<'_>)->Result<usize,Error> {
        if input.len() > MAX_ATLAS_BYTES || output.limit() > MAX_ATLAS_BYTES {
            return Err(Error::Limit);
        }
        if output.limit() <= OUTPUT_HEADER { return Err(Error::Capacity); }
        let mut reader = Reader::new(input);
        let magic = reader.take(4)?;
        let progressive=magic==PROGRESSIVE_MAGIC||magic==PROGRESSIVE_FILTER_MAGIC;
        let filter = magic == FILTER_MAGIC||magic==PROGRESSIVE_FILTER_MAGIC;
        if magic != MAGIC && magic != WINDOW_MAGIC && !filter && !progressive {
            return Err(Error::Unsupported);
        }
        let track = reader.u32()?;
        let sequence = reader.u32()?;
        if track == 0 || sequence == 0 {
            return Err(Error::Metadata);
        }
        let width = reader.u32()?;
        let height = reader.u32()?;
        let rate = (reader.u32()?, reader.u32()?);
        let feeds = usize::from(reader.u16()?);
        let column_count = usize::from(reader.u16()?);
        let row_count = usize::from(reader.u16()?);
        let field = reader.u16()?;
        let full_coded_canvas = field & 0x8000 != 0;
        let field = usize::from(field & 0x7fff);
        let window = !progressive && (magic == WINDOW_MAGIC || filter && field > 1);
        let count = if window { field } else { 1 };
        if count!=1 && matches!(&output,PacketOutput::Owned(..)) {return Err(Error::Unsupported);}
        if !(1..=MAX_FEEDS).contains(&feeds)
            || !(1..=20).contains(&column_count)
            || !(1..=22).contains(&row_count)
            || (window && !(2..=MAX_WINDOW).contains(&count))
            || (!window && field != if filter { 1 } else { 0 })
        {
            return Err(Error::Limit);
        }
        let mut columns = [0; 20];
        let mut rows = [0; 22];
        for item in &mut columns[..column_count] {
            *item = reader.u32()?;
        }
        for item in &mut rows[..row_count] {
            *item = reader.u32()?;
        }
        let mut cells = [Cell { feed: 0, tile: 0 }; 440];
        let cells = &mut cells[..column_count * row_count];
        for cell in &mut *cells {
            cell.feed = usize::from(reader.u16()?);
            cell.tile = usize::from(reader.u16()?);
        }
        // The packet's changing sequence is excluded. Assembly-relevant header,
        // layout and init byte identities are included without a hash collision.
        let geometry = &input[12..input.len() - reader.rest().len()];
        let mut inits = [&[][..]; MAX_FEEDS];
        let mut media = [[&[][..]; MAX_FEEDS]; MAX_WINDOW];
        for (feed, init) in inits[..feeds].iter_mut().enumerate() {
            let init_size = reader.u32()? as usize;
            let media_size = reader.u32()? as usize;
            *init = reader.take(init_size)?;
            let block = reader.take(media_size)?;
            if window {
                let mut parts = Reader::new(block);
                for row in &mut media[..count] {
                    let size = parts.u32()? as usize;
                    row[feed] = parts.take(size)?;
                }
                parts.finish()?;
            } else {
                media[0][feed] = block;
            }
        }
        reader.finish()?;
        self.invalidate(generation);
        let reusable = self.cached.as_ref().is_some_and(|cache| {
            cache.track == track && cache.filter == filter
                && cache.geometry == geometry
                && cache.inits.matches(&inits[..feeds])
        });
        if !reusable {
            self.cached = None;
            let atlas = Atlas::new_with_picture_options(
                &inits[..feeds],
                Grid {
                    width,
                    height,
                    columns: &columns[..column_count],
                    rows: &rows[..row_count],
                    cells,
                    frame_rate: rate,
                },
                track,
                filter,
                full_coded_canvas,
            )?;
            let copies = PackedInitializations::new(&inits[..feeds])?;
            self.cached = Some(Cached {
                generation,
                track,
                filter,
                geometry: copy_bytes(geometry)?,
                inits: copies,
                atlas,
            });
        }
        let atlas = &self.cached.as_ref().ok_or(Error::Metadata)?.atlas;
        let init = atlas.initialization();
        let media_offset = OUTPUT_HEADER + init.len();
        if media_offset > output.limit() { return Err(Error::Capacity); }
        let mut cursor = media_offset;
        let mut max_headers = 0;
        let mut trackers = [Tracker::default(); MAX_FEEDS];
        let mut previous_end = None;
        let mut can_gate_filter = true;
        if progressive {
            let row=&media[0][..feeds];
            let lengths=row.iter().map(|b|b.len()).collect::<Vec<_>>();
            let limit=output.limit().checked_sub(media_offset).ok_or(Error::Capacity)?;
            let mut staged=atlas.progressive_bounded(&lengths,sequence,limit)?;
            let mut offsets=vec![0usize;feeds];
            while offsets.iter().zip(&lengths).any(|(a,b)|a<b) {
                for (feed,bytes) in row.iter().enumerate() {
                    let start=offsets[feed];
                    let end=start.saturating_add(64*1024).min(bytes.len());
                    if start<end {staged.push(feed,&bytes[start..end])?;offsets[feed]=end;}
                }
            }
            let destination=match &mut output {
                PacketOutput::Fixed(b)=>FragmentOutput::Fixed(b.get_mut(media_offset..).ok_or(Error::Capacity)?),
                PacketOutput::Owned(b,limit)=>FragmentOutput::Owned{packet:b,start:media_offset,ceiling:*limit},
            };
            let size=staged.finish_to(destination)?;
            cursor=media_offset.checked_add(size).ok_or(Error::Limit)?;
            can_gate_filter=filter;
        } else {
        for (index, row) in media[..count].iter().enumerate() {
            let number = sequence.checked_add(index as u32).ok_or(Error::Limit)?;
            let start = cursor.checked_add(if window { 4 } else { 0 }).ok_or(Error::Limit)?;
            let destination=match &mut output {
                PacketOutput::Fixed(b)=>FragmentOutput::Fixed(b.get_mut(start..).ok_or(Error::Capacity)?),
                PacketOutput::Owned(b,limit)=>FragmentOutput::Owned{packet:b,start,ceiling:*limit},
            };
            let (size, end, gate) = atlas.write_window_fragment_to(
                &row[..feeds], number, destination, &mut trackers,
                FragmentBoundary { previous_end, standalone: count == 1 }, &mut self.header_slab,
            )?;
            max_headers = max_headers.max(self.header_slab.len());
            can_gate_filter &= gate;
            if window {
                output.bytes()[cursor..start].copy_from_slice(&(size as u32).to_be_bytes());
            }
            cursor = start.checked_add(size).ok_or(Error::Limit)?;
            previous_end = Some(end);
        }
        }
        if filter != can_gate_filter { return Err(Error::Metadata); }
        let size = cursor - media_offset;
        let bytes=output.bytes();
        bytes[..4].copy_from_slice(&(init.len() as u32).to_be_bytes());
        bytes[4..OUTPUT_HEADER].copy_from_slice(&(size as u32).to_be_bytes());
        bytes[OUTPUT_HEADER..media_offset].copy_from_slice(init);
        // No header descriptor survives the validated job boundary.
        self.header_slab.clear();
        if self.header_slab.capacity() > 64 * 1024 && max_headers <= self.header_slab.capacity() / 4 {
            self.small_header_jobs = self.small_header_jobs.saturating_add(1);
            if self.small_header_jobs >= 8 {
                self.header_slab.shrink_to(max_headers.saturating_mul(2));
                self.small_header_jobs = 0;
            }
        } else { self.small_header_jobs = 0; }
        Ok(cursor)
    }
}

fn copy_bytes(bytes: &[u8]) -> Result<Vec<u8>, Error> {
    let mut copy = Vec::new();
    copy.try_reserve_exact(bytes.len())
        .map_err(|_| Error::Limit)?;
    copy.extend_from_slice(bytes);
    Ok(copy)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn packed_init_cache_keeps_exact_order_and_deduplicates_only_identical_bytes() {
        let a = [0x12; 1024];
        let b = [0x13; 1024];
        let c = [0x12; 1023];
        let source: [&[u8]; 8] = [&a, &b, &a, &c, &a, &b, &c, &a];
        let cache = PackedInitializations::new(&source).unwrap();
        assert_eq!(cache.bytes.len(), a.len() + b.len() + c.len());
        assert_eq!(cache.ranges[0], cache.ranges[7]);
        assert_ne!(cache.ranges[0], cache.ranges[3]);
        assert!(cache.matches(&source));
        let mut changed = source;
        changed.swap(0, 1);
        assert!(!cache.matches(&changed));
        changed = source;
        changed[2] = &b;
        assert!(!cache.matches(&changed));
        assert!(!cache.matches(&source[..7]));
        let before = source.iter().map(|x| x.len()).sum::<usize>()
            + source.len() * std::mem::size_of::<Vec<u8>>();
        assert!(cache.capacity_bytes() < before);
        let distinct: [&[u8]; 3] = [&a, &b, &c];
        let unique = PackedInitializations::new(&distinct).unwrap();
        assert!(unique.matches(&distinct));
        assert_eq!(unique.bytes.len(), distinct.iter().map(|x| x.len()).sum::<usize>());
        assert!(PackedInitializations::new(&[&a, &[]]).is_err());
        let single = PackedInitializations::new(&[&a]).unwrap();
        assert!(single.matches(&[&a]));
        assert!(!single.matches(&[&b]));
        assert!(PackedInitializations::new(&[]).is_err());
    }

    #[test]
    fn pressure_trim_releases_header_backing_even_without_a_cached_atlas() {
        let mut worker = Dispatcher {
            header_slab: Vec::with_capacity(128 * 1024),
            small_header_jobs: 7,
            ..Dispatcher::default()
        };
        worker.header_slab.extend_from_slice(b"scratch");
        assert_eq!(worker.known_workspace_capacity(), worker.header_slab.capacity());
        worker.trim_workspace();
        assert_eq!(worker.known_workspace_capacity(), 0);
        assert_eq!(worker.header_slab.capacity(), 0);
        assert_eq!(worker.small_header_jobs, 0);
        assert!(worker.cached.is_none());
        worker.header_slab.extend_from_slice(b"new job");
        assert_eq!(worker.header_slab.as_slice(), b"new job");
    }

    #[test]
    fn rejected_packet_retires_parser_workspace_for_next_exact_job() {
        let mut worker=Dispatcher{header_slab:Vec::with_capacity(128*1024),small_header_jobs:7,..Dispatcher::default()};
        worker.header_slab.extend_from_slice(b"old scratch");
        let mut fixed=[0x77;32];
        assert!(worker.run(1,b"GBC1",&mut fixed).is_err());
        assert_eq!(fixed,[0x77;32]);
        assert_eq!(worker.known_workspace_capacity(),0);
        assert_eq!(worker.small_header_jobs,0);
        worker.header_slab.reserve(64*1024);
        let mut owned=Vec::new();
        assert!(worker.run_owned_single(1,b"GBC4",&mut owned,4096).is_err());
        assert_eq!(worker.known_workspace_capacity(),0);
        assert!(owned.is_empty());
    }

    #[test]
    fn truncated_and_foreign_packets_cannot_mutate_output() {
        let mut worker = Dispatcher::default();
        let mut output = [0x77; 32];
        for source in [b"GBC1".as_slice(), b"GBE1", b"GBC1\0\0\0\x01"] {
            assert!(worker.run(1, source, &mut output).is_err());
            assert_eq!(output, [0x77; 32]);
        }
        assert_eq!(workspace_reserve(usize::MAX, 1), None);
    }
}
