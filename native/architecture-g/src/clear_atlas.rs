//! The clear CMAF compositor for an explicit, checked tile placement.
//! A session owns the validated configuration. Frame data borrows only
//! the corresponding media fragment and is written into the caller's output.
use crate::bmff::{Error, MAX_ATLAS_BYTES};
use crate::clear_cmaf::{self, SlabNalSample};
use crate::clear_slice::SlabPart;
use crate::cmaf_init;
use crate::cmaf_input::{Fragment, FragmentLayout, HevcConfiguration, Initialization, Sample, TrackContext, prefix_layout};
use crate::hevc_nal::NalUnits;
use crate::hevc_output;
use crate::hevc_parameters::Parameters;
use crate::hevc_poc::{Identity, Tracker};
use crate::hevc_slice::Slice;

#[cfg(any(target_os = "android", test))]
#[path = "hevc_catch_up.rs"]
pub(crate) mod catch_up;

pub(crate) const MAX_FEEDS: usize = 24;
const MAX_COLUMNS: usize = 20;
const MAX_ROWS: usize = 22;
const MAX_SEGMENT_SLICES: usize = 16_384;

/// Input slice scratch is cleared for each picture. Only output parts are
/// retained for the fragment. Keep the original aggregate work limit except
/// for the bounded 32-cell mixed-grid plan over at most 3 x 96 pictures.
/// Even there, the live descriptor ceiling is unchanged and the combined
/// parse + rewrite work is at most 18,432 operations per fragment.
fn check_slice_budget(pictures: usize, inputs: usize, outputs: usize) -> Result<(), Error> {
    const MIXED_CELLS: usize = 32;
    const MIXED_PICTURES: usize = 3 * 96;
    if pictures == 0 || inputs == 0 || outputs == 0 {
        return Err(Error::Limit);
    }
    let retained = outputs.checked_mul(pictures).ok_or(Error::Limit)?;
    if retained.saturating_add(inputs) > MAX_SEGMENT_SLICES {
        return Err(Error::Limit);
    }
    let mixed = pictures <= MIXED_PICTURES && inputs <= MIXED_CELLS && outputs <= MIXED_CELLS;
    if !mixed && retained.saturating_add(inputs.saturating_mul(pictures)) > MAX_SEGMENT_SLICES {
        return Err(Error::Limit);
    }
    Ok(())
}

/// More precise diagnostic outcomes for the optional clear first-unit gate.
/// These outcomes map to the same decline behavior as `Error::Timing`.
#[cfg(any(target_os="android",test))]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum DeliveryError {
    General(Error),
    InvalidRequestTiming,
    ReferenceClockMismatch,
    SampleStepMismatch,
    WindowDurationMismatch,
    SourceLayoutMismatch,
    SourceTimingMismatch,
    SourceSuffixPending,
}
#[cfg(any(target_os="android",test))]
impl From<Error> for DeliveryError {
    fn from(error: Error) -> Self { Self::General(error) }
}
#[cfg(any(target_os="android",test))]
impl DeliveryError {
    pub(crate) fn diagnostic_code(self)->u8 {
        match self {
            Self::General(Error::Extent)=>1,
            Self::General(Error::Unsupported)=>2,
            Self::General(Error::Protected)=>3,
            Self::General(Error::Metadata)=>4,
            Self::General(Error::Limit)=>5,
            Self::General(Error::Capacity)=>6,
            Self::General(Error::Timing)=>7,
            Self::General(Error::Nal)=>8,
            Self::InvalidRequestTiming=>9,
            Self::ReferenceClockMismatch=>10,
            Self::SampleStepMismatch=>11,
            Self::WindowDurationMismatch=>12,
            Self::SourceLayoutMismatch=>13,
            Self::SourceTimingMismatch=>14,
            Self::SourceSuffixPending=>15,
        }
    }
}
#[cfg(any(target_os="android",test))]
fn validate_delivery_request(start:i64,duration:i64,step:i64)->Result<(),DeliveryError>{
    if start < -1 || duration<=0 || step<=0 { Err(DeliveryError::InvalidRequestTiming) } else { Ok(()) }
}
#[cfg(any(target_os="android",test))]
fn validate_reference_clock(clock:i64,start:i64)->Result<(),DeliveryError>{
    if clock<0 || (start>=0 && clock!=start) { Err(DeliveryError::ReferenceClockMismatch) } else { Ok(()) }
}
#[cfg(any(target_os="android",test))]
fn validate_sample_step(durations:impl IntoIterator<Item=u32>,step:i64)->Result<(),DeliveryError>{
    if durations.into_iter().any(|duration|i64::from(duration)!=step) { Err(DeliveryError::SampleStepMismatch) } else { Ok(()) }
}
#[cfg(any(target_os="android",test))]
fn validate_window_duration(start:i64,last_clock:i64,last_duration:u32,duration:i64)->Result<(),DeliveryError>{
    if last_clock.checked_add(i64::from(last_duration)).and_then(|end|end.checked_sub(start))!=Some(duration) {
        Err(DeliveryError::WindowDurationMismatch)
    } else { Ok(()) }
}

#[derive(Clone, Copy)]
pub struct Cell {
    pub feed: usize,
    pub tile: usize,
}

pub struct Grid<'a> {
    pub width: u32,
    pub height: u32,
    pub columns: &'a [u32],
    pub rows: &'a [u32],
    /// One cell for each output tile in raster order.
    pub cells: &'a [Cell],
    pub frame_rate: (u32, u32),
}

struct Source {
    context: TrackContext,
    timescale: u32,
    nal_prefix: usize,
    parameter_sets: [Vec<u8>; 3],
    parameter_identity: hevc_output::ParameterIdentity,
    parameters: Parameters,
    tiles: Vec<Tile>,
}

#[derive(Clone, Copy)]
struct Tile {
    address: u32,
    width: u32,
    height: u32,
}

struct Placement {
    cell: Cell,
    address: u32,
}

/// Temporal boundary for a validated fragment within the caller's window.
pub(crate) struct FragmentBoundary {
    pub previous_end: Option<i64>,
    pub standalone: bool,
}

pub struct Atlas {
    sources: Vec<Source>,
    output: Parameters,
    placements: Vec<Placement>,
    track: u32,
    own_seams: bool,
    output_nal_prefix: usize,
    initialization: Vec<u8>,
    input_slices_per_picture: usize,
}

pub(crate) enum FragmentOutput<'a> {
    Fixed(&'a mut [u8]),
    Owned { packet: &'a mut Vec<u8>, start: usize, ceiling: usize },
}
impl FragmentOutput<'_> {
    fn len(&self)->usize {
        match self {Self::Fixed(b)=>b.len(),Self::Owned{start,ceiling,..}=>ceiling.saturating_sub(*start)}
    }
    fn prepare(&mut self,required:usize)->Result<&mut [u8],Error> {
        if required>self.len(){return Err(Error::Capacity);}
        match self {
            Self::Fixed(b)=>Ok(&mut b[..required]),
            Self::Owned{packet,start,ceiling}=>{
                let total=start.checked_add(required).ok_or(Error::Limit)?;
                // Drop the previous unsuitable capacity before allocating.
                if packet.capacity()>*ceiling || !crate::fragment_storage::reusable_capacity(total,packet.capacity()) {
                    **packet=Vec::new();
                    **packet=crate::fragment_storage::output_buffer(total,*ceiling).ok_or(Error::Capacity)?;
                } else {packet.resize(total,0);}
                if packet.capacity()>*ceiling {
                    **packet=Vec::new();
                    return Err(Error::Capacity);
                }
                Ok(&mut packet[*start..total])
            }
        }
    }
}

impl Atlas {
    /// Use conservative normalized parameter-set equality so different coding
    /// profiles never enter the compositor on the strength of geometry alone.
    pub fn new(inputs: &[&[u8]], grid: Grid<'_>, track: u32) -> Result<Self, Error> {
        Self::new_with_filter(inputs, grid, track, false)
    }

    pub fn new_with_filter(inputs: &[&[u8]], grid: Grid<'_>, track: u32,
                           loop_across_tiles: bool) -> Result<Self, Error> {
        Self::new_with_picture_options(inputs, grid, track, loop_across_tiles, false)
    }

    pub fn new_with_picture_options(inputs: &[&[u8]], grid: Grid<'_>, track: u32,
        loop_across_tiles: bool, full_coded_canvas: bool) -> Result<Self, Error> {
        if !(1..=MAX_FEEDS).contains(&inputs.len())
            || !(1..=MAX_COLUMNS).contains(&grid.columns.len())
            || !(1..=MAX_ROWS).contains(&grid.rows.len())
            || grid.columns.len() * grid.rows.len() != grid.cells.len()
        {
            return Err(Error::Limit);
        }
        require_bounded_bytes(inputs)?;
        let mut sources = Vec::new();
        sources
            .try_reserve_exact(inputs.len())
            .map_err(|_| Error::Limit)?;
        for input in inputs {
            let init = Initialization::parse(input)?;
            let sets = init.configuration.parameter_sets();
            let parameters = Parameters::parse(sets)?;
            // Match the JVM's F1/Tizen profile. Cross-feed temporal motion
            // prediction has not been proven safe for lossless stitching.
            if parameters.sps.temporal_mvp {
                return Err(Error::Unsupported);
            }
            let mut parameter_sets = [Vec::new(), Vec::new(), Vec::new()];
            for (owned, source) in parameter_sets.iter_mut().zip(sets) {
                let source = trim_terminal_zeros(source)?;
                owned.try_reserve_exact(source.len()).map_err(|_| Error::Limit)?;
                owned.extend_from_slice(source);
            }
            let tiles = tile_locations(&parameters)?;
            sources.push((
                init,
                Source {
                    context: init.fragment_context(),
                    timescale: init.timescale,
                    nal_prefix: init.configuration.nal_length_size(),
                    parameter_identity: hevc_output::parameter_identity(
                        parameter_sets.each_ref().map(Vec::as_slice), &parameters, false,
                    )?,
                    parameter_sets,
                    parameters,
                    tiles,
                },
            ));
        }
        let output_nal_prefix = sources[0].1.nal_prefix;
        let template_index = grid.cells.first().ok_or(Error::Metadata)?.feed;
        let (template_init, template) = sources.get(template_index).ok_or(Error::Metadata)?;
        let timescale = sources[0].0.timescale;
        let prefix = template.parameters.prefix;
        if sources.iter().any(|(_, source)| {
            source.parameters.prefix.log2_ctb != prefix.log2_ctb
        }) {
            return Err(Error::Unsupported);
        }
        let uncropped = full_coded_canvas || sources.iter().any(|(_, source)| {
            let candidate = source.parameters.prefix;
            candidate.coded_width != prefix.coded_width
                || candidate.coded_height != prefix.coded_height
                || candidate.display_width != prefix.display_width
                || candidate.display_height != prefix.display_height
                || candidate.crop != prefix.crop
        });
        let request = hevc_output::Request {
            ids: [0; 3],
            width: grid.width,
            height: grid.height,
            columns: grid.columns,
            rows: grid.rows,
            frame_rate: grid.frame_rate,
            loop_across_tiles,
            uncropped,
        };
        let generated = request.generate(template_init.configuration.parameter_sets())?;
        let key = generated.coding_key()?;
        for (index, (init, source)) in sources.iter().enumerate() {
            if source.parameters.prefix.dependent_slices || source.parameters.pps.weighted_p
                || source.parameters.pps.weighted_b || source.parameters.pps.lists_modification
            {
                return Err(Error::Unsupported);
            }
            if index != template_index
                && request.generate(init.configuration.parameter_sets())?.coding_key()? != key
            {
                return Err(Error::Unsupported);
            }
        }
        let output_tiles = tile_locations(&generated.parameters)?;
        // zip must not silently discard unmatched cells or tiles.
        if output_tiles.len()!=grid.cells.len(){return Err(Error::Metadata);}
        let mut placements = Vec::new();
        placements
            .try_reserve_exact(grid.cells.len())
            .map_err(|_| Error::Limit)?;
        let mut own_seams = true;
        for (index, (&cell, tile)) in grid.cells.iter().zip(output_tiles).enumerate() {
            let source_tile = sources
                .get(cell.feed)
                .and_then(|(_, source)| source.tiles.get(cell.tile))
                .ok_or(Error::Metadata)?;
            if source_tile.width != tile.width || source_tile.height != tile.height {
                return Err(Error::Unsupported);
            }
            let source = &sources[cell.feed].1;
            let source_columns = source.parameters.tile_columns.len();
            let column = index % grid.columns.len();
            let row = index / grid.columns.len();
            if column != 0 {
                let left = grid.cells[index - 1];
                own_seams &= !cell.tile.is_multiple_of(source_columns) &&
                    left.feed == cell.feed && left.tile.checked_add(1) == Some(cell.tile);
            }
            if row != 0 {
                let top = grid.cells[index - grid.columns.len()];
                own_seams &= cell.tile >= source_columns &&
                    top.feed == cell.feed && top.tile.checked_add(source_columns) == Some(cell.tile);
            }
            placements.push(Placement {
                cell,
                address: tile.address,
            });
        }
        if loop_across_tiles && !own_seams {
            return Err(Error::Metadata);
        }
        let mut hvcc = generated.hvcc()?;
        hvcc[21] = (hvcc[21] & !3) | (output_nal_prefix as u8 - 1);
        let init_request = cmaf_init::Request {
            track_id: track,
            timescale,
            width: u16::try_from(generated.parameters.prefix.display_width)
                .map_err(|_| Error::Limit)?,
            height: u16::try_from(generated.parameters.prefix.display_height)
                .map_err(|_| Error::Limit)?,
            handler_name: "GrandVisor HEVC",
            configuration: HevcConfiguration::parse(&hvcc)?,
        };
        let mut initialization = Vec::new();
        let size = init_request.size()?;
        initialization
            .try_reserve_exact(size)
            .map_err(|_| Error::Limit)?;
        initialization.resize(size, 0);
        init_request.write(&mut initialization)?;
        let input_slices_per_picture = sources.iter().map(|(_, source)| source.tiles.len()).sum();
        Ok(Self {
            sources: sources.into_iter().map(|(_, source)| source).collect(),
            output: generated.parameters,
            placements,
            track,
            own_seams,
            output_nal_prefix,
            initialization,
            input_slices_per_picture,
        })
    }

    pub fn initialization(&self) -> &[u8] {
        &self.initialization
    }

    pub fn write_fragment(
        &self,
        input: &[&[u8]],
        sequence: u32,
        output: &mut [u8],
    ) -> Result<usize, Error> {
        let mut trackers = [Tracker::default(); MAX_FEEDS];
        self.write_window_fragment(input, sequence, output, &mut trackers,
            FragmentBoundary { previous_end: None, standalone: true }, &mut Vec::new())
            .map(|(size, _, _)| size)
    }

    /// The caller owns a bounded window and fresh trackers; no reference state
    /// survives cancellation, rejection or a seek.
    pub(crate) fn write_window_fragment(
        &self,
        input: &[&[u8]],
        sequence: u32,
        output: &mut [u8],
        trackers: &mut [Tracker; MAX_FEEDS],
        boundary: FragmentBoundary,
        header_slab: &mut Vec<u8>,
    ) -> Result<(usize, i64, bool), Error> {
        self.write_window_fragment_to(input,sequence,FragmentOutput::Fixed(output),trackers,boundary,header_slab)
    }

    pub(crate) fn write_window_fragment_to(
        &self, input: &[&[u8]], sequence: u32, mut output: FragmentOutput<'_>,
        trackers: &mut [Tracker; MAX_FEEDS], boundary: FragmentBoundary, header_slab: &mut Vec<u8>,
    ) -> Result<(usize,i64,bool),Error> {
        let FragmentBoundary { previous_end, standalone } = boundary;
        if input.len() != self.sources.len() {
            return Err(Error::Metadata);
        }
        require_bounded_bytes(input)?;
        let parse_trace = crate::engine::NativeTrace::begin(c"PitwallNativeParse");
        let mut fragments = Vec::new();
        fragments
            .try_reserve_exact(input.len())
            .map_err(|_| Error::Limit)?;
        for (source, &media) in self.sources.iter().zip(input) {
            fragments.push(Fragment::parse_with_context(media, source.context)?);
        }
        drop(parse_trace);
        let reference = &fragments[0];
        if previous_end.is_some_and(|end| end != reference.decode_time) {
            return Err(Error::Timing);
        }
        if fragments
            .iter()
            .any(|fragment| fragment.samples.len() != reference.samples.len())
        {
            return Err(Error::Timing);
        }
        let pictures = reference.samples.len();
        check_slice_budget(pictures, self.input_slices_per_picture, self.placements.len())?;
        // The aggregate descriptor count was bounded above before reserving.
        // All payload tails still borrow the validated input; no full picture
        // or concatenated payload is materialized.
        let parts_count = pictures.checked_mul(self.placements.len()).ok_or(Error::Limit)?;
        let mut picture_parts = Vec::<SlabPart<'_>>::new();
        header_slab.clear();
        let header_ceiling = output.len().min(MAX_ATLAS_BYTES);
        picture_parts.try_reserve_exact(parts_count).map_err(|_| Error::Limit)?;
        let mut feed_slices: Vec<Vec<(usize, Slice<'_>)>> = Vec::new();
        feed_slices.try_reserve_exact(self.sources.len()).map_err(|_| Error::Limit)?;
        for source in &self.sources {
            let mut slices = Vec::new();
            slices.try_reserve_exact(source.tiles.len()).map_err(|_| Error::Limit)?;
            feed_slices.push(slices);
        }
        let mut output_bytes = 0usize;
        let mut can_gate_filter = self.own_seams;
        let rewrite_trace = crate::engine::NativeTrace::begin(c"PitwallNativePictures");
        let mut incoming=Vec::new();
        incoming.try_reserve_exact(self.sources.len()).map_err(|_|Error::Limit)?;
        for (index, source_sample) in reference.samples.iter().enumerate() {
            incoming.clear();
            incoming.extend(fragments.iter().map(|f|f.samples[index]));
            self.rewrite_picture(&incoming,*source_sample,previous_end.is_none() && index == 0,
                trackers,&mut feed_slices,header_slab,header_ceiling,&mut can_gate_filter,
                &mut output_bytes,output.len(),&mut picture_parts,None)?;
        }
        drop(rewrite_trace);
        if (standalone || self.output.pps.loop_across_tiles)
            && self.output.pps.loop_across_tiles != can_gate_filter {
            return Err(Error::Metadata);
        }
        let mut samples = Vec::new();
        samples
            .try_reserve_exact(pictures)
            .map_err(|_| Error::Limit)?;
        // Every placement contributes exactly one NAL to each picture.
        // Keep the old ordering and metadata, now borrowing a flat slab.
        if picture_parts.len() != parts_count || self.placements.is_empty() {
            return Err(Error::Metadata);
        }
        for (sample, nals) in reference.samples.iter()
            .zip(picture_parts.chunks_exact(self.placements.len())) {
            samples.push(SlabNalSample {
                nals,
                duration: sample.duration,
                flags: sample.flags,
                cto: i32::try_from(sample.composition_offset).map_err(|_| Error::Timing)?,
            });
        }
        let last = reference.samples.last().ok_or(Error::Timing)?;
        let end = last.decode_time.checked_add(i64::from(last.duration)).ok_or(Error::Timing)?;
        let prepared = clear_cmaf::PreparedSlabFragment::new(&samples,header_slab,self.output_nal_prefix)
            .ok_or(Error::Limit)?;
        let required = prepared.size();
        if required > output.len() { return Err(Error::Capacity); }
        let _write_trace = crate::engine::NativeTrace::begin(c"PitwallNativeMdat");
        let destination=output.prepare(required)?;
        let size = prepared.write(self.track,sequence,reference.decode_time as u64,destination)
            .ok_or(Error::Limit)?;
        Ok((size, end, can_gate_filter))
    }

    // Shared clear picture validation: all scratch and output limits remain
    // explicit, with no persistent borrowed media beyond the call.
    #[allow(clippy::too_many_arguments)]
    fn rewrite_picture<'b>(&self,incoming:&[Sample<'b>],incoming_reference:Sample<'b>,
        first_picture:bool,trackers:&mut [Tracker;MAX_FEEDS],
        feed_slices:&mut [Vec<(usize,Slice<'b>)>],header_slab:&mut Vec<u8>,
        header_ceiling:usize,can_gate_filter:&mut bool,output_bytes:&mut usize,
        output_limit:usize,picture_parts:&mut Vec<SlabPart<'b>>,prepared:Option<&PreparedRow>)->Result<Identity,Error>{
        // Only the private preflight can supply a contiguous prefix. Binding
        // a stored row always requires every lane, including all newcomers.
        if incoming.is_empty() || incoming.len()>self.sources.len() ||
            prepared.is_some_and(|p| incoming.len()!=self.sources.len() ||
                p.lanes==0 || p.lanes>=incoming.len()) {
            return Err(Error::Metadata);
        }
            let bound=prepared.map_or(0,|p|p.lanes);
            let mut order = prepared.map(|row| row.position);
            let mut saved=prepared.map(|row| row.parts.iter());
            for (feed, (source, incoming)) in self.sources.iter().zip(incoming.iter()).enumerate() {
                match_timing(&incoming_reference, self.sources[0].timescale, incoming, source.timescale)?;
                if feed<bound {continue;}
                // Split before the mutable borrow: only earlier feeds contain
                // this picture, and the first feed is the comparison reference.
                let (earlier, current) = feed_slices.split_at_mut(feed);
                let slices = &mut current[0];
                let (leading_eos, trailing_eos) = source.slices_into(incoming, slices)?;
                let first_slice = slices.first().ok_or(Error::Metadata)?;
                let picture = first_slice.1.prefix.picture.ok_or(Error::Metadata)?;
                if first_picture
                    && (!(16..=21).contains(&picture.nal_type) || incoming.flags & 0x1_0000 != 0)
                {
                    return Err(Error::Unsupported);
                }
                if slices.iter().any(|(_, slice)| {
                    slice.prefix.picture != Some(picture)
                        || slice.references != first_slice.1.references
                        || slice.prediction != first_slice.1.prediction
                        || slice.prefix.no_output_of_prior != first_slice.1.prefix.no_output_of_prior
                }) || prepared.is_some_and(|row| !row.matches(&first_slice.1))
                    || prepared.is_none() && earlier.first().is_some_and(|first| {
                    first[0].1.prefix.picture != Some(picture)
                        || first[0].1.references != first_slice.1.references
                        || first[0].1.prediction != first_slice.1.prediction
                        || first[0].1.prefix.no_output_of_prior != first_slice.1.prefix.no_output_of_prior
                }) {
                    return Err(Error::Metadata);
                }
                let eos = trackers[feed].take_end_of_sequence();
                let position = trackers[feed].advance(
                    picture,
                    source.parameters.prefix.poc_lsb_bits,
                    first_picture || eos || leading_eos,
                )?;
                if trailing_eos { trackers[feed].end_of_sequence(); }
                if order.is_some_and(|previous| previous != position) {
                    return Err(Error::Timing);
                }
                order = Some(position);
            }
            for placement in &self.placements {
                let Cell { feed, tile } = placement.cell;
                if feed>=incoming.len(){continue;}
                if feed<bound {
                    let row=prepared.ok_or(Error::Metadata)?;
                    let part=saved.as_mut().and_then(Iterator::next).ok_or(Error::Metadata)?;
                    let start=header_slab.len();
                    let header=row.headers.get(part.header.clone()).ok_or(Error::Extent)?;
                    if header.len()>header_ceiling.saturating_sub(start){return Err(Error::Capacity);}
                    header_slab.try_reserve(header.len()).map_err(|_|Error::Limit)?;
                    header_slab.extend_from_slice(header);
                    let tail=incoming[feed].bytes.get(part.tail.clone()).ok_or(Error::Extent)?;
                    *output_bytes=output_bytes.checked_add(header.len()+tail.len()+self.output_nal_prefix).ok_or(Error::Limit)?;
                    if *output_bytes>MAX_ATLAS_BYTES{return Err(Error::Limit);}
                    if *output_bytes>output_limit{return Err(Error::Capacity);}
                    picture_parts.push(SlabPart{header:start..header_slab.len(),tail});
                    continue;
                }
                let slices = &feed_slices[feed];
                // A complete raster-ordered source has index == tile. Some
                // inputs contain only selected independent slices: fall back
                // to the full exact lookup whenever the fast check misses.
                let index = slice_index(slices, tile).ok_or(Error::Metadata)?;
                let slice = &slices[index].1;
                let pps = &self.sources[feed].parameters.pps;
                let gate = pps.tiles && pps.loop_across_tiles && pps.loop_across_slices &&
                    slice.loop_filter_bit.is_some();
                *can_gate_filter &= gate;
                let filter = if self.output.pps.loop_across_tiles {
                    if !gate { return Err(Error::Metadata); }
                    Some(slice.loop_filter_across_slices == Some(true))
                } else { None };
                let nal = self.output.rewrite_tile_into_slab(slice, placement.address, filter,
                    header_slab, header_ceiling)?;
                *output_bytes = output_bytes
                    .checked_add(nal.header.len() + nal.tail.len() + self.output_nal_prefix)
                    .ok_or(Error::Limit)?;
                if *output_bytes > MAX_ATLAS_BYTES { return Err(Error::Limit); }
                if *output_bytes > output_limit { return Err(Error::Capacity); }
                picture_parts.push(nal);
            }
        if saved.as_mut().and_then(Iterator::next).is_some(){return Err(Error::Metadata);}
        order.ok_or(Error::Metadata)
    }

    /// Bounded append-only compositor. It does not publish a
    /// fragment until every source completes and full container proof passes.
    pub fn progressive(&self,lengths:&[usize],sequence:u32)->Result<ProgressiveAtlas<'_>,Error>{
        self.progressive_bounded(lengths,sequence,MAX_ATLAS_BYTES)
    }
    pub(crate) fn progressive_bounded(&self,lengths:&[usize],sequence:u32,limit:usize)->Result<ProgressiveAtlas<'_>,Error>{
        ProgressiveAtlas::from_owner(AtlasOwner::Borrowed(self),lengths,sequence,limit)
    }

    #[cfg(any(target_os="android",test))]
    pub(crate) fn into_progressive(self,lengths:&[usize],sequence:u32,limit:usize)->Result<ProgressiveAtlas<'static>,Error>{
        ProgressiveAtlas::from_owner(AtlasOwner::Owned(Box::new(self)),lengths,sequence,limit)
    }
}

enum AtlasOwner<'a>{Borrowed(&'a Atlas),#[cfg(any(target_os="android",test))] Owned(Box<Atlas>)}
impl std::ops::Deref for AtlasOwner<'_>{
    type Target=Atlas;
    fn deref(&self)->&Atlas{match self{Self::Borrowed(a)=>a,#[cfg(any(target_os="android",test))] Self::Owned(a)=>a.as_ref()}}
}

impl<'a> ProgressiveAtlas<'a>{
    fn from_owner(atlas:AtlasOwner<'a>,lengths:&[usize],sequence:u32,limit:usize)->Result<Self,Error>{
        if limit==0||limit>MAX_ATLAS_BYTES{return Err(Error::Capacity);}
        if sequence==0||lengths.len()!=atlas.sources.len(){return Err(Error::Metadata);}
        let sum=lengths.iter().try_fold(0usize,|sum,&n|{
            if n==0||n>crate::bmff::MAX_BYTES{return Err(Error::Limit);}
            sum.checked_add(n).ok_or(Error::Limit)
        })?;
        if sum>MAX_ATLAS_BYTES{return Err(Error::Limit);}
        let mut feeds=Vec::new();
        feeds.try_reserve_exact(lengths.len()).map_err(|_|Error::Limit)?;
        for &total in lengths{
            let mut bytes=Vec::new();
            bytes.try_reserve_exact(total).map_err(|_|Error::Limit)?;
            feeds.push(ProgressiveFeed{bytes,total,layout:None,validated_suffix:false,single_body:false,tail:None});
        }
        let can_gate_filter=atlas.own_seams;
        Ok(ProgressiveAtlas{atlas,feeds,sequence,prepared:Vec::new(),prepared_start:0,early_rows:0,preflight_failed:false,trackers:[Tracker::default();MAX_FEEDS],
            samples:Vec::new(),payload:Vec::new(),can_gate_filter,failed:false,limit})
    }
}

/// Geometric growth avoids copying the entire staged prefix per picture.
fn reserve_progressive_payload(payload: &mut Vec<u8>, required: usize, limit: usize) -> Result<(), Error> {
    if required > limit || payload.capacity() > limit { return Err(Error::Limit); }
    if required <= payload.capacity() { return Ok(()); }
    let target = required.max(payload.capacity().saturating_mul(2)).min(limit);
    payload.try_reserve_exact(target - payload.len()).map_err(|_| Error::Limit)?;
    if payload.capacity() > limit { return Err(Error::Limit); }
    Ok(())
}


struct ProgressiveFeed{
    bytes:Vec<u8>,total:usize,layout:Option<FragmentLayout>,validated_suffix:bool,
    #[cfg_attr(not(any(target_os="android",test)),allow(dead_code))]
    single_body:bool,tail:Option<Vec<u8>>,
}
impl ProgressiveFeed {
    fn append_with(&mut self,count:usize,fill:impl FnOnce(&mut [u8])->bool)->Result<(),Error>{
        let start=self.bytes.len();
        let end=start.checked_add(count).ok_or(Error::Extent)?;
        if end>self.total || end>self.bytes.capacity(){return Err(Error::Extent);}
        self.bytes.resize(end,0);
        if !fill(&mut self.bytes[start..end]){
            self.bytes[start..end].fill(0);
            self.bytes.truncate(start);
            return Err(Error::Extent);
        }
        Ok(())
    }
}
struct StagedSample{
    range:std::ops::Range<usize>,duration:u32,flags:u32,cto:i32,
}
// Only offsets into the immutable, unconsumed source samples. No self
// references, copies of payloads or access to submitted codec input.
struct PreparedPart {
    header:std::ops::Range<usize>,
    tail:std::ops::Range<usize>,
}
struct PreparedRow {
    lanes:usize,
    headers:Vec<u8>,
    parts:Vec<PreparedPart>,
    position:Identity,
    picture:crate::hevc_prefix::PicturePrefix,
    references:crate::hevc_references::References,
    prediction:Option<crate::hevc_slice::PredictionIdentity>,
    no_output:bool,
}
impl PreparedRow {
    fn matches(&self,slice:&Slice<'_>)->bool {
        Some(self.picture)==slice.prefix.picture && self.references==slice.references &&
            self.prediction==slice.prediction && self.no_output==slice.prefix.no_output_of_prior
    }
}

pub struct ProgressiveAtlas<'a>{
    prepared:Vec<PreparedRow>,prepared_start:usize,early_rows:usize,preflight_failed:bool,
    atlas:AtlasOwner<'a>,feeds:Vec<ProgressiveFeed>,sequence:u32,trackers:[Tracker;MAX_FEEDS],
    samples:Vec<StagedSample>,payload:Vec<u8>,can_gate_filter:bool,failed:bool,limit:usize,
}
impl ProgressiveAtlas<'_>{
    pub fn pictures_prepared(&self)->usize{self.samples.len()}
    pub fn incumbent_rows(&self)->usize{self.early_rows}

    /// A one-byte sentinel on an incumbent means its cache lease did not
    /// exist at open. Never resize a declared extent, an active feed or the
    /// vacant camera. The caller has admitted the aggregate byte budget.
    #[cfg(any(target_os="android",test))]
    pub(crate) fn declare_staged_incumbent(&mut self, lane: usize, size: usize) -> Result<(), Error> {
        if self.failed || lane >= self.feeds.len().saturating_sub(1) ||
            !(2..=crate::bmff::MAX_BYTES).contains(&size) {
            return Err(Error::Extent);
        }
        let input = &mut self.feeds[lane];
        if input.total != 1 || !input.bytes.is_empty() || input.layout.is_some() {
            return Err(Error::Metadata);
        }
        input.bytes.try_reserve_exact(size).map_err(|_| Error::Capacity)?;
        input.total = size;
        Ok(())
    }

    #[cfg(any(target_os="android",test))]
    pub(crate) fn push_staged_incumbent(&mut self, feed: usize, count: usize,
                                         fill: impl FnOnce(&mut [u8])->bool) -> Result<(),Error> {
        let incoming = self.feeds.len().checked_sub(1).ok_or(Error::Metadata)?;
        if self.failed || feed >= incoming { return Err(Error::Metadata); }
        let result = self.push_inner(feed,count,fill).and_then(|_| {
            // In the active path a leading subset can advance before slower
            // feeds. The staged path owns known extents for every incumbent.
            // Wait for those extents so all incumbent trackers move together.
            if self.feeds[..incoming].iter().all(|source| source.bytes.len() == source.total) {
                self.prepare_incumbents()?;
            }
            Ok(())
        });
        if result.is_err() { self.failed = true; }
        result
    }

    #[cfg(any(target_os="android",test))]
    pub(crate) fn bind_incoming(&mut self, actual: Atlas, length: usize, sequence: u32,
                                limit: usize) -> Result<(),Error> {
        let incoming = self.feeds.len().checked_sub(1).ok_or(Error::Metadata)?;
        if self.failed || self.preflight_failed || !self.samples.is_empty() ||
            self.early_rows == 0 || actual.sources.len() != self.feeds.len() ||
            actual.initialization != self.atlas.initialization ||
            actual.own_seams != self.atlas.own_seams ||
            self.feeds[..incoming].iter().any(|feed| feed.bytes.len() != feed.total || feed.layout.is_none()) ||
            self.prepared.iter().any(|row| row.lanes != incoming) ||
            !self.feeds[incoming].bytes.is_empty() || self.feeds[incoming].layout.is_some() {
            return Err(Error::Metadata);
        }
        if length == 0 || length > crate::bmff::MAX_BYTES || sequence == 0 || limit == 0 ||
            limit > self.limit || self.prepared.iter().map(|row| row.headers.len()).sum::<usize>() > limit/4 {
            return Err(Error::Limit);
        }
        let feed = &mut self.feeds[incoming];
        feed.bytes.try_reserve_exact(length).map_err(|_| Error::Capacity)?;
        feed.total = length;
        self.atlas = AtlasOwner::Owned(Box::new(actual));
        self.sequence = sequence;
        self.limit = limit;
        Ok(())
    }

    // Never wait for an extra byte to preflight. Work exclusively on complete
    // append-only samples while at least one lane is behind. A camera header
    // may already be present and several new lanes may be missing. Advance a
    // tracker's state exactly once, either here or during final binding.
    fn prepare_incumbents(&mut self)->Result<(),Error> {
        if self.feeds.len()<2 || self.samples.len()>=96 {return Ok(());}
        let assembled=self.samples.len();
        if self.prepared_start+self.prepared.len()<=assembled {
            self.prepared.clear();
            self.prepared_start=assembled;
        }
        let first=self.prepared_start+self.prepared.len();
        if first>=96 {return Ok(());}
        let complete=|f:&ProgressiveFeed| f.layout.as_ref().map_or(0,|v|
            v.samples.partition_point(|s|s.range.end<=f.bytes.len()));
        // Changing the prepared lane count while some rows are outstanding
        // would skip advances for newly included trackers. Hold it fixed.
        let n=self.prepared.last().map_or_else(||
            self.feeds.iter().take_while(|f|complete(f)>first).count(), |p|p.lanes);
        if n==0 || n==self.feeds.len(){return Ok(());}
        let lead=&self.feeds[..n];
        let stop=lead.iter().map(complete).min().unwrap_or(0).min(96);
        if stop<=first {return Ok(());}
        let count=lead[0].layout.as_ref().ok_or(Error::Metadata)?.samples.len();
        check_slice_budget(count,self.atlas.input_slices_per_picture,self.atlas.placements.len())?;
        let mut trackers=self.trackers;
        let mut gate=self.can_gate_filter;
        let mut rows=Vec::new();
        rows.try_reserve_exact(stop-first).map_err(|_|Error::Limit)?;
        let mut slices:Vec<_>=lead.iter().map(|_|Vec::new()).collect();
        let mut incoming=Vec::with_capacity(n);
        let mut output=Vec::with_capacity(self.atlas.placements.len());
        let prior:usize=self.prepared.iter().map(|r|r.headers.len()).sum();
        let mut remaining=(self.limit/4).min(128*1024).saturating_sub(prior);
        for i in first..stop {
            incoming.clear();
            for f in lead {
                let sample=f.layout.as_ref().and_then(|v|v.samples.get(i)).ok_or(Error::Metadata)?;
                incoming.push(sample.borrow(&f.bytes)?);
            }
            output.clear();
            let mut headers=Vec::new();
            let mut size=0;
            let position=self.atlas.rewrite_picture(&incoming,incoming[0],i==0,&mut trackers,
                &mut slices,&mut headers,remaining,&mut gate,&mut size,self.limit,&mut output,None)?;
            remaining=remaining.checked_sub(headers.len()).ok_or(Error::Capacity)?;
            let first=&slices[0].first().ok_or(Error::Metadata)?.1;
            let mut parts=Vec::new();
            parts.try_reserve_exact(output.len()).map_err(|_|Error::Limit)?;
            for (part,placement) in output.iter().zip(self.atlas.placements.iter().filter(|p| p.cell.feed<n)) {
                let source=incoming[placement.cell.feed].bytes;
                let offset=(part.tail.as_ptr() as usize).checked_sub(source.as_ptr() as usize).ok_or(Error::Extent)?;
                let end=offset.checked_add(part.tail.len()).ok_or(Error::Extent)?;
                if end>source.len(){return Err(Error::Extent);}
                parts.push(PreparedPart{header:part.header.clone(),tail:offset..end});
            }
            if parts.len()!=output.len(){return Err(Error::Metadata);}
            rows.push(PreparedRow{lanes:n,headers,parts,position,picture:first.prefix.picture.ok_or(Error::Metadata)?,
                references:first.references.clone(),prediction:first.prediction.clone(),
                no_output:first.prefix.no_output_of_prior});
        }
        self.prepared.try_reserve(rows.len()).map_err(|_|Error::Limit)?;
        self.early_rows+=rows.len();
        self.prepared.extend(rows);
        self.trackers=trackers;
        self.can_gate_filter=gate;
        Ok(())
    }


    // The independent moof+mdat is wholly contained in one HTTPS response.
    // No second request, no inferred suffix and no change to the parent proof.
    #[cfg(any(target_os="android",test))]
    pub(crate) fn single_body(&mut self, feed:usize, end:usize)->Result<(),Error>{
        if self.failed {return Err(Error::Metadata);}
        let input=self.feeds.get_mut(feed).ok_or(Error::Metadata)?;
        let layout=input.layout.as_ref().ok_or(Error::Metadata)?;
        if input.tail.is_some() || input.validated_suffix || input.bytes.len()>=end ||
            !layout.isolated_media(&input.bytes,input.total,end) {return Err(Error::Extent);}
        input.single_body=true;
        Ok(())
    }

    #[cfg(any(target_os="android",test))]
    pub(crate) fn attest_tail(&mut self, feed:usize, tail:Vec<u8>)->Result<(),Error>{
        if self.failed {return Err(Error::Metadata);}
        let input=self.feeds.get_mut(feed).ok_or(Error::Metadata)?;
        let layout=input.layout.as_ref().ok_or(Error::Metadata)?;
        if input.single_body || input.validated_suffix || input.bytes.len() >= layout.mdat_end {return Err(Error::Extent);}
        layout.check_tail(input.total,&tail)?;
        input.tail=Some(tail);
        input.validated_suffix=true;
        Ok(())
    }

    /// One feed's next bytes. Source bytes are append-only; never allow a
    /// caller to replace already inspected samples or append beyond the entity.
    pub fn push(&mut self,feed:usize,bytes:&[u8])->Result<(),Error>{
        self.push_with(feed,bytes.len(),|destination|{
            destination.copy_from_slice(bytes);true
        })
    }

    /// Fill the already reserved, uncommitted native input tail directly.
    /// A failed JNI transfer invalidates the whole candidate and never
    /// advances its parsed prefix. The closure cannot retain the slice.
    pub(crate) fn push_with(&mut self,feed:usize,count:usize,
                           fill:impl FnOnce(&mut [u8])->bool)->Result<(),Error>{
        if self.failed{return Err(Error::Metadata);}
        let result=self.push_inner(feed,count,fill);
        if result.is_err(){self.failed=true;}
        else if !self.preflight_failed && self.prepare_incumbents().is_err(){
            // Scratch work commits atomically. Normal assembly can continue.
            self.preflight_failed=true;
        }
        result
    }
    fn push_inner(&mut self,feed:usize,count:usize,fill:impl FnOnce(&mut [u8])->bool)->Result<(),Error>{
        let input=self.feeds.get_mut(feed).ok_or(Error::Metadata)?;
        input.append_with(count,fill)?;
        if let Some(tail)=input.tail.as_ref() {
            let start=input.total-tail.len();
            if input.bytes.len()>start && !tail.starts_with(&input.bytes[start..]) {
                return Err(Error::Metadata);
            }
        }
        if input.layout.is_none(){
            input.layout=prefix_layout(&input.bytes,input.total,self.atlas.sources[feed].context)?;
        }
        if input.bytes.len()==input.total && input.layout.as_ref().is_some_and(|layout| !layout.terminal_mdat){
            // A prefix proof never validates the parent. On the single-body
            // path also require the exact standalone clear index at EOF.
            #[cfg(any(target_os="android",test))]
            if input.single_body {
                let layout=input.layout.as_ref().ok_or(Error::Metadata)?;
                layout.check_tail(input.total,&input.bytes[layout.mdat_end..])?;
            }
            input.layout.as_ref().ok_or(Error::Metadata)?.validate_complete_suffix(
                &input.bytes,self.atlas.sources[feed].context)?;
            input.validated_suffix=true;
        }
        if self.feeds.iter().any(|f|f.layout.is_none()){return Ok(());}
        let reference=self.feeds[0].layout.as_ref().ok_or(Error::Metadata)?;
        let count=reference.samples.len();
        if self.feeds.iter().any(|f|f.layout.as_ref().unwrap().samples.len()!=count){
            return Err(Error::Timing);
        }
        check_slice_budget(count, self.atlas.input_slices_per_picture, self.atlas.placements.len())?;
        let ready = |index: usize| self.feeds.iter().all(|f|
            f.layout.as_ref().unwrap().samples[index].range.end<=f.bytes.len());
        if self.samples.len()>=count || !ready(self.samples.len()){return Ok(());}
        // Borrowed scratch exists only during this append. Reuse its capacity
        // for each complete picture delivered by this push; never hold an
        // input borrow across the next feed append or across a generation.
        let mut incoming=Vec::new();
        incoming.try_reserve_exact(self.feeds.len()).map_err(|_|Error::Limit)?;
        let mut slices=Vec::new();
        slices.try_reserve_exact(self.atlas.sources.len()).map_err(|_|Error::Limit)?;
        for source in &self.atlas.sources {
            let mut row=Vec::new();
            row.try_reserve_exact(source.tiles.len()).map_err(|_|Error::Limit)?;
            slices.push(row);
        }
        let mut parts=Vec::new();
        parts.try_reserve_exact(self.atlas.placements.len()).map_err(|_|Error::Limit)?;
        let mut headers=Vec::new();
        let metadata_bytes=100usize.checked_add(count.checked_mul(16).ok_or(Error::Limit)?).ok_or(Error::Limit)?;
        while self.samples.len()<count{
            let index=self.samples.len();
            if !ready(index){break;}
            incoming.clear();
            for f in &self.feeds {
                incoming.push(f.layout.as_ref().unwrap().samples[index].borrow(&f.bytes)?);
            }
            parts.clear();
            headers.clear();
            let mut total=self.payload.len();
            self.atlas.rewrite_picture(&incoming,incoming[0],index==0,&mut self.trackers,
                &mut slices,&mut headers,self.limit,&mut self.can_gate_filter,
                &mut total,self.limit,&mut parts,index.checked_sub(self.prepared_start).and_then(|i| self.prepared.get(i)))?;
            if total.checked_add(metadata_bytes).ok_or(Error::Limit)?>self.limit{return Err(Error::Capacity);}
            // Experimental staging copies only the finished rewritten sample;
            // no invalid or incomplete sample is ever exposed to a decoder.
            let start=self.payload.len();
            reserve_progressive_payload(&mut self.payload,total,self.limit)?;
            let prefix=self.atlas.output_nal_prefix;
            for part in &parts{
                let header=headers.get(part.header.clone()).ok_or(Error::Extent)?;
                let n=header.len().checked_add(part.tail.len()).ok_or(Error::Limit)?;
                if prefix<4&&n>=1usize<<(8*prefix){return Err(Error::Limit);}
                let length=u32::try_from(n).map_err(|_|Error::Limit)?.to_be_bytes();
                self.payload.extend_from_slice(&length[4-prefix..]);
                self.payload.extend_from_slice(header);
                self.payload.extend_from_slice(part.tail);
            }
            if self.payload.len()!=total{return Err(Error::Metadata);}
            self.samples.try_reserve(1).map_err(|_|Error::Limit)?;
            self.samples.push(StagedSample{range:start..total,duration:incoming[0].duration,
                flags:incoming[0].flags,cto:i32::try_from(incoming[0].composition_offset).map_err(|_|Error::Timing)?});
        }
        Ok(())
    }

    /// Construct a complete independent first-picture CMAF unit from the
    /// staged prefix. Only exact terminal-mdat layouts and fully received IDR
    /// samples qualify. This is a bounded capability probe, not permission
    /// to publish a parent segment with missing samples to Media3.
    #[cfg(any(target_os="android",test))]
    pub(crate) fn first_independent_unit(&self, max_bytes:usize)->Result<Vec<u8>,Error>{
        if self.failed || self.samples.is_empty() || max_bytes==0 ||
            self.feeds.iter().all(|f|f.bytes.len()==f.total) ||
            self.atlas.output.pps.loop_across_tiles!=self.can_gate_filter{
            return Err(Error::Metadata);
        }
        for (feed,source) in self.feeds.iter().zip(&self.atlas.sources){
            let layout=feed.layout.as_ref().ok_or(Error::Metadata)?;
            if !layout.terminal_mdat && !feed.validated_suffix && !feed.single_body{return Err(Error::Unsupported);}
            let first=layout.samples.first().ok_or(Error::Metadata)?.borrow(&feed.bytes)?;
            if first.flags&0x1_0000!=0 || !independent_idr(first.bytes,source.nal_prefix)?{
                return Err(Error::Unsupported);
            }
        }
        let first=self.samples.first().ok_or(Error::Metadata)?;
        let data=self.payload.get(first.range.clone()).ok_or(Error::Extent)?;
        if !independent_idr(data,self.atlas.output_nal_prefix)?{return Err(Error::Unsupported);}
        let clock=self.feeds[0].layout.as_ref().ok_or(Error::Metadata)?.decode_time;
        let samples=[clear_cmaf::Sample{data,duration:first.duration,flags:first.flags,cto:first.cto}];
        let size=clear_cmaf::size(&samples).ok_or(Error::Limit)?;
        if size>max_bytes || size>self.limit{return Err(Error::Capacity);}
        let mut unit=Vec::new();
        unit.try_reserve_exact(size).map_err(|_|Error::Limit)?;
        unit.resize(size,0);
        let sequence=clear_cmaf::split_sequence(self.sequence).ok_or(Error::Timing)?;
        if clear_cmaf::write(self.atlas.track,sequence,clock as u64,&samples,&mut unit)!=Some(size){
            return Err(Error::Metadata);
        }
        // Reparse the separately packaged unit with the actual output init.
        let init=Initialization::parse(self.atlas.initialization())?;
        let proof=Fragment::parse(&unit,&init)?;
        let parsed=proof.samples.first().ok_or(Error::Metadata)?;
        if proof.sequence!=sequence || proof.samples.len()!=1 || proof.decode_time!=clock ||
            parsed.bytes!=data || parsed.duration!=first.duration ||
            parsed.flags!=first.flags || parsed.composition_offset!=i64::from(first.cto){
            return Err(Error::Metadata);
        }
        Ok(unit)
    }

    /// Delivery is stricter than the diagnostic probe: the already validated
    /// output init must be unchanged and the complete declared sample timeline
    /// must match the authorized group before exposing the first IDR.
    #[cfg(any(target_os="android",test))]
    pub(crate) fn first_delivery_unit_diagnostic(&self,max_bytes:usize,start:i64,duration:i64,step:i64)
        ->Result<(Vec<u8>,i64),DeliveryError>{
        validate_delivery_request(start,duration,step)?;
        let reference=self.feeds.first().and_then(|f|f.layout.as_ref()).ok_or(Error::Metadata)?;
        let clock=reference.decode_time;
        validate_reference_clock(clock,start)?;
        validate_sample_step(reference.samples.iter().map(|sample|sample.duration),step)?;
        let start=clock;
        let last=reference.samples.last().ok_or(DeliveryError::SourceLayoutMismatch)?;
        validate_window_duration(start,last.decode_time,last.duration,duration)?;
        // All metadata is present in the moof, including future samples.
        // Compare every declared timestamp/flag before early publication.
        for (feed,source) in self.feeds.iter().zip(&self.atlas.sources){
            let other=feed.layout.as_ref().ok_or(DeliveryError::SourceLayoutMismatch)?;
            if other.samples.len()!=reference.samples.len(){return Err(DeliveryError::SourceLayoutMismatch);}
            if !other.terminal_mdat && !feed.validated_suffix && !feed.single_body{return Err(DeliveryError::SourceSuffixPending);}
            for (a,b) in reference.samples.iter().zip(&other.samples){
                let metadata=|s:&crate::cmaf_input::SampleExtent| Sample {
                    bytes:&[],duration:s.duration,flags:s.flags,composition_offset:s.composition_offset,
                    decode_time:s.decode_time,presentation_time:s.presentation_time,
                };
                if let Err(error)=match_timing(&metadata(a),self.atlas.sources[0].timescale,&metadata(b),source.timescale){
                    return Err(if error==Error::Timing { DeliveryError::SourceTimingMismatch } else { DeliveryError::General(error) });
                }
            }
        }
        Ok((self.first_independent_unit(max_bytes)?,clock))
    }

    /// Package each subsequent complete, aligned decode-order unit. The
    /// prior qualified IDR and append-only trackers establish reference
    /// continuity; these units need not themselves be random-access points.
    #[cfg(any(target_os="android",test))]
    pub(crate) fn continuation_unit(&self,ordinal:usize,max_bytes:usize)->Result<(Vec<u8>,i64),Error>{
        if ordinal==0 || self.failed || self.atlas.output.pps.loop_across_tiles!=self.can_gate_filter{
            return Err(Error::Metadata);
        }
        let layout=self.feeds[0].layout.as_ref().ok_or(Error::Metadata)?;
        let range=clear_cmaf::unit_range(layout.samples.len(),ordinal).ok_or(Error::Extent)?;
        if range.end>self.samples.len(){return Err(Error::Extent);}
        let extents=&layout.samples[range.clone()];
        let staged=&self.samples[range];
        let clock=extents.first().ok_or(Error::Timing)?.decode_time;
        let samples=staged.iter().map(|s|Ok(clear_cmaf::Sample{
            data:self.payload.get(s.range.clone()).ok_or(Error::Extent)?,
            duration:s.duration,flags:s.flags,cto:s.cto,
        })).collect::<Result<Vec<_>,Error>>()?;
        let size=clear_cmaf::size(&samples).ok_or(Error::Limit)?;
        if size>max_bytes || size>self.limit{return Err(Error::Capacity);}
        let mut unit=Vec::new();
        unit.try_reserve_exact(size).map_err(|_|Error::Limit)?;
        unit.resize(size,0);
        let sequence=clear_cmaf::unit_sequence(self.sequence,ordinal).ok_or(Error::Timing)?;
        if clear_cmaf::write(self.atlas.track,sequence,u64::try_from(clock).map_err(|_|Error::Timing)?,&samples,&mut unit)!=Some(size){
            return Err(Error::Metadata);
        }
        let init=Initialization::parse(self.atlas.initialization())?;
        let proof=Fragment::parse(&unit,&init)?;
        if proof.sequence!=sequence || proof.decode_time!=clock || proof.samples.len()!=samples.len(){
            return Err(Error::Metadata);
        }
        for ((actual,expected),extent) in proof.samples.iter().zip(&samples).zip(extents){
            if actual.bytes!=expected.data || actual.duration!=expected.duration || actual.flags!=expected.flags ||
                actual.composition_offset!=i64::from(expected.cto) || actual.decode_time!=extent.decode_time ||
                actual.presentation_time!=extent.presentation_time{return Err(Error::Metadata);}
        }
        Ok((unit,clock))
    }

    /// Full input proof remains mandatory, even though picture work happened
    /// earlier. Invalid/truncated input leaves the caller output untouched.
    pub fn finish(self,output:&mut [u8])->Result<usize,Error>{
        self.finish_to(FragmentOutput::Fixed(output))
    }
    pub(crate) fn finish_to(self,mut output:FragmentOutput<'_>)->Result<usize,Error>{
        if self.failed||self.feeds.iter().any(|f|f.bytes.len()!=f.total){return Err(Error::Extent);}
        if self.atlas.output.pps.loop_across_tiles!=self.can_gate_filter{return Err(Error::Metadata);}
        for (source,feed) in self.atlas.sources.iter().zip(&self.feeds){
            let proof=Fragment::parse_with_context(&feed.bytes,source.context)?;
            let layout=feed.layout.as_ref().ok_or(Error::Metadata)?;
            if proof.decode_time!=layout.decode_time||proof.samples.len()!=self.samples.len()||
                proof.samples.len()!=layout.samples.len(){return Err(Error::Timing);}
            for (sample,extent) in proof.samples.iter().zip(&layout.samples){
                if *sample!=extent.borrow(&feed.bytes)?{return Err(Error::Metadata);}
            }
        }
        let decode_time=self.feeds[0].layout.as_ref().ok_or(Error::Metadata)?.decode_time;
        let samples=self.samples.iter().map(|s|clear_cmaf::Sample{
            data:&self.payload[s.range.clone()],duration:s.duration,flags:s.flags,cto:s.cto,
        }).collect::<Vec<_>>();
        let required=clear_cmaf::size(&samples).ok_or(Error::Limit)?;
        let destination=output.prepare(required)?;
        clear_cmaf::write(self.atlas.track,self.sequence,decode_time as u64,&samples,destination).ok_or(Error::Limit)
    }
}

/// Preserve exact membership for sparse sources; complete raster-order
/// pictures take a single checked index instead of a binary search.
fn slice_index<T>(slices:&[(usize,T)],tile:usize)->Option<usize>{
    if slices.get(tile).is_some_and(|(index,_)|*index==tile){Some(tile)}
    else {slices.binary_search_by_key(&tile,|(index,_)|*index).ok()}
}

impl Source {
    fn slices_into<'b>(&self, sample: &Sample<'b>, slices: &mut Vec<(usize, Slice<'b>)>)
        -> Result<(bool, bool), Error> {
        // Borrowed slice state is never reused across pictures. Capacity is.
        slices.clear();
        let mut leading_eos = false;
        let mut trailing_eos = false;
        for unit in NalUnits::new(sample.bytes, self.nal_prefix)? {
            let (nal, header) = unit?;
            if header.layer_id != 0 ||
                u32::from(header.temporal_id_plus_one) > self.parameters.prefix.max_sub_layers
            {
                return Err(Error::Unsupported);
            }
            let nal = trim_terminal_zeros(nal)?;
            match header.unit_type {
                32..=34 => {
                    let expected = &self.parameter_sets[usize::from(header.unit_type - 32)];
                    if nal != expected.as_slice() {
                        let mut sets = self.parameter_sets.each_ref().map(Vec::as_slice);
                        sets[usize::from(header.unit_type - 32)] = nal;
                        let candidate = Parameters::parse(sets)?;
                        if hevc_output::parameter_identity(sets, &candidate, false)? != self.parameter_identity {
                            return Err(Error::Metadata);
                        }
                    }
                }
                36 => {
                    // EOS changes the next CRA POC epoch even though the
                    // reference does not copy non-VCL NALs into the atlas.
                    if slices.is_empty() { leading_eos = true; }
                    else { trailing_eos = true; }
                }
                35 | 37..=40 => {} // reference discards AUD/EOB/filler/SEI
                0..=31 => {
                    let slice = self.parameters.read_slice(nal)?;
                    let index = self.tiles.binary_search_by_key(&slice.prefix.address, |tile| tile.address)
                        .map_err(|_| Error::Metadata)?;
                    if slice.prefix.first != slices.is_empty() || slice.prefix.first != (index == 0)
                        || slices.last().is_some_and(|(previous, _)| *previous >= index)
                        || slice.prefix.picture.is_none() || slice.entry_points != 0
                    {
                        return Err(Error::Unsupported);
                    }
                    slices.push((index, slice));
                }
                _ => return Err(Error::Unsupported),
            }
        }
        if slices.is_empty() {
            return Err(Error::Metadata);
        }
        Ok((leading_eos, trailing_eos))
    }
}

/// A sync flag is not enough: every VCL NAL must be an actual IDR, and
/// at least one VCL NAL must exist. CRA/BLA and ordinary pictures cannot
/// qualify this independent single-picture probe.
#[cfg(any(target_os="android",test))]
fn independent_idr(bytes:&[u8],prefix:usize)->Result<bool,Error>{
    let mut kind=None;
    for unit in NalUnits::new(bytes,prefix)?{
        let (nal,header)=unit?;
        if header.unit_type<=31{
            if !matches!(header.unit_type,19|20) || header.layer_id!=0 ||
                header.temporal_id_plus_one!=1 {return Ok(false);}
            // first_slice_segment_in_pic_flag is the first RBSP bit.
            // Exactly one base-layer picture, including its first slice.
            let first=nal.get(2).ok_or(Error::Nal)? & 0x80 != 0;
            if first!=kind.is_none() || kind.is_some_and(|prev| prev!=header.unit_type){
                return Ok(false);
            }
            kind=Some(header.unit_type);
        }
    }
    Ok(kind.is_some())
}

/// JVM's Annex-B-equivalent composition strips terminal zero bytes before
/// rewriting a clear NAL. Do so on a borrowed range, not a full sample copy.
fn trim_terminal_zeros(nal: &[u8]) -> Result<&[u8], Error> {
    let end = nal.iter().rposition(|&byte| byte != 0).map_or(0, |i| i + 1);
    if end < 2 {
        return Err(Error::Nal);
    }
    Ok(&nal[..end])
}

fn tile_locations(parameters: &Parameters) -> Result<Vec<Tile>, Error> {
    let columns = &parameters.tile_columns;
    let rows = &parameters.tile_rows;
    if columns.len() > MAX_COLUMNS || rows.len() > MAX_ROWS {
        return Err(Error::Limit);
    }
    let prefix = parameters.prefix;
    let ctb = 1 << prefix.log2_ctb;
    let mut result = Vec::new();
    result
        .try_reserve_exact(columns.len() * rows.len())
        .map_err(|_| Error::Limit)?;
    let mut top = 0;
    for height in rows {
        let mut left = 0;
        for width in columns {
            result.push(Tile {
                address: top * prefix.width_in_ctbs + left,
                width: (width * ctb).min(prefix.coded_width - left * ctb),
                height: (height * ctb).min(prefix.coded_height - top * ctb),
            });
            left += width;
        }
        top += height;
    }
    Ok(result)
}

fn match_timing(a: &Sample<'_>, a_scale: u32, b: &Sample<'_>, b_scale: u32) -> Result<(), Error> {
    if (a.flags | b.flags) & 0xf000_0000 != 0 {
        return Err(Error::Metadata);
    }
    if a_scale == 0 || b_scale == 0 || (a.flags ^ b.flags) & 0x0fff_0000 != 0 {
        return Err(Error::Timing);
    }
    // Exact rational clock comparison. The i64-by-u32 product fits i128;
    // never round timestamps or alter the first source's output clock.
    let equal = |left: i64, right: i64| {
        i128::from(left) * i128::from(b_scale) == i128::from(right) * i128::from(a_scale)
    };
    if !equal(i64::from(a.duration), i64::from(b.duration))
        || !equal(a.decode_time, b.decode_time)
        || !equal(a.composition_offset, b.composition_offset)
        || !equal(a.presentation_time, b.presentation_time)
    {
        return Err(Error::Timing);
    }
    Ok(())
}

fn require_bounded_bytes(chunks: &[&[u8]]) -> Result<(), Error> {
    let total = chunks
        .iter()
        .try_fold(0usize, |total, bytes| total.checked_add(bytes.len()))
        .ok_or(Error::Limit)?;
    if total > MAX_ATLAS_BYTES {
        return Err(Error::Limit);
    }
    Ok(())
}

#[cfg(test)]
mod progressive_payload_tests {
    use super::{reserve_progressive_payload,ProgressiveFeed,DeliveryError,independent_idr,slice_index,
        validate_delivery_request,validate_reference_clock,validate_sample_step,validate_window_duration, Error};

    #[test]
    fn programme_and_four_or_five_onboards_fit_both_padded_grids() {
        // 1080p programme, three 540p onboards and one or two at 270p.
        // A 5x5 or 6x5 packing uses more than 24 placements despite having
        // only 22 or 23 source tiles. Count every output, including fillers.
        for small in [1, 2] {
            let inputs = 9 + 3 * 4 + small;
            for columns in [5, 6] {
                assert_eq!(super::check_slice_budget(288, inputs, columns * 5), Ok(()));
            }
        }
    }

    #[test]
    fn nine_feed_parent_reuses_input_scratch_and_counts_output_fillers() {
        // Six 2x2 sources and three 1x1 sources in a 6x5 atlas. Counting
        // input scratch 288 times incorrectly charged 16,416 descriptors.
        let inputs = 6 * 4 + 3;
        let outputs = 6 * 5;
        assert_eq!(super::check_slice_budget(288, inputs, outputs), Ok(()));
        assert_eq!(super::check_slice_budget(288, 32, 32), Ok(()));
        // Longer or wider fragments must still pass the original work cap.
        for (n, source, output) in [(289, inputs, outputs), (288, 33, 32), (288, 27, 33),
            (288, 1, 57), (0, 1, 1), (usize::MAX, 2, 2), (1, usize::MAX, 1)]
        {
            assert_eq!(super::check_slice_budget(n, source, output), Err(Error::Limit));
        }
        assert_eq!(super::check_slice_budget(512, 16, 16), Ok(()));
        assert_eq!(super::check_slice_budget(513, 16, 16), Err(Error::Limit));
    }

    #[test]
    fn delivery_timing_diagnostics_preserve_each_decline_gate() {
        assert_eq!(validate_delivery_request(-2,100,10),Err(DeliveryError::InvalidRequestTiming));
        assert_eq!(validate_delivery_request(-1,0,10),Err(DeliveryError::InvalidRequestTiming));
        assert_eq!(validate_delivery_request(-1,100,0),Err(DeliveryError::InvalidRequestTiming));
        assert_eq!(validate_delivery_request(-1,100,10),Ok(()));
        assert_eq!(validate_reference_clock(-1,-1),Err(DeliveryError::ReferenceClockMismatch));
        assert_eq!(validate_reference_clock(101,100),Err(DeliveryError::ReferenceClockMismatch));
        assert_eq!(validate_reference_clock(100,100),Ok(()));
        assert_eq!(validate_reference_clock(100,-1),Ok(()));
        assert_eq!(validate_sample_step([10,11],10),Err(DeliveryError::SampleStepMismatch));
        assert_eq!(validate_sample_step([10,10],10),Ok(()));
        assert_eq!(validate_window_duration(100,190,10,99),Err(DeliveryError::WindowDurationMismatch));
        assert_eq!(validate_window_duration(100,190,10,100),Ok(()));
        assert_eq!(validate_window_duration(i64::MIN, i64::MAX, u32::MAX, 1),
            Err(DeliveryError::WindowDurationMismatch));
        assert_eq!(DeliveryError::General(crate::bmff::Error::Timing).diagnostic_code(),7);
        assert_eq!(DeliveryError::InvalidRequestTiming.diagnostic_code(),9);
        assert_eq!(DeliveryError::ReferenceClockMismatch.diagnostic_code(),10);
        assert_eq!(DeliveryError::SampleStepMismatch.diagnostic_code(),11);
        assert_eq!(DeliveryError::WindowDurationMismatch.diagnostic_code(),12);
        assert_eq!(DeliveryError::SourceLayoutMismatch.diagnostic_code(),13);
        assert_eq!(DeliveryError::SourceTimingMismatch.diagnostic_code(),14);
        assert_eq!(DeliveryError::SourceSuffixPending.diagnostic_code(),15);
    }

    #[test]
    fn raster_fast_index_and_sparse_binary_lookup_agree() {
        // Every subset of an eight-tile raster is a legal sorted index
        // pattern; missing entries must never be accepted as another tile.
        for mask in 0u16..256 {
            let slices=(0usize..8).filter(|&i|mask & (1u16<<i)!=0)
                .map(|i|(i,())).collect::<Vec<_>>();
            for tile in 0..10 {
                let reference=slices.iter().position(|(index,_)|*index==tile);
                assert_eq!(slice_index(&slices,tile),reference);
            }
        }
    }

    #[test]
    fn independent_unit_requires_actual_idr_not_only_a_sync_flag(){
        let idr=[0,0,0,3,38,1,0x80];
        let cra=[0,0,0,3,42,1,0x80];
        let non_idr=[0,0,0,3,2,1,0x80];
        let vps=[0,0,0,3,64,1,0x80];
        assert_eq!(independent_idr(&idr,4),Ok(true));
        assert_eq!(independent_idr(&cra,4),Ok(false));
        assert_eq!(independent_idr(&non_idr,4),Ok(false));
        assert_eq!(independent_idr(&vps,4),Ok(false));
        assert_eq!(independent_idr(&[idr,non_idr].concat(),4),Ok(false));
        assert!(independent_idr(&idr[..6],4).is_err());
    }

    #[test]
    fn independent_unit_needs_one_complete_base_layer_picture_start(){
        let first=[0,0,0,3,38,1,0x80];
        let rest=[0,0,0,3,38,1,0x40];
        let mixed=[0,0,0,3,40,1,0x40];
        assert_eq!(independent_idr(&[first,rest].concat(),4),Ok(true));
        assert_eq!(independent_idr(&rest,4),Ok(false));
        assert_eq!(independent_idr(&[first,first].concat(),4),Ok(false));
        assert_eq!(independent_idr(&[first,mixed].concat(),4),Ok(false));
        assert_eq!(independent_idr(&[3,38,2,0x80],1),Ok(false));
        assert_eq!(independent_idr(&[3,38,9,0x80],1),Ok(false));
        assert!(independent_idr(&[2,38,1],1).is_err());
    }

    #[test]
    fn direct_fill_preserves_prefix_and_never_grows_reserved_owner() {
        let mut feed=ProgressiveFeed{bytes:Vec::with_capacity(8),total:8,layout:None,validated_suffix:false,single_body:false,tail:None};
        let address=feed.bytes.as_ptr();
        feed.append_with(3,|dst|{dst.copy_from_slice(b"abc");true}).unwrap();
        assert_eq!(feed.bytes,b"abc");
        assert!(feed.append_with(6,|_|panic!("unadmitted fill")).is_err());
        assert!(feed.append_with(4,|dst|{dst.fill(0xff);false}).is_err());
        assert_eq!(feed.bytes,b"abc");
        feed.append_with(5,|dst|{dst.copy_from_slice(b"defgh");true}).unwrap();
        assert_eq!(feed.bytes,b"abcdefgh");
        assert_eq!(address,feed.bytes.as_ptr());
        assert!(feed.append_with(1,|_|panic!("full owner")).is_err());
    }

    #[test]
    fn staging_growth_preserves_bytes_and_respects_ceiling() {
        let mut payload = Vec::new();
        let mut growths = 0;
        for n in 1..=128 {
            let previous = payload.capacity();
            reserve_progressive_payload(&mut payload, n, 128).unwrap();
            if payload.capacity() != previous { growths += 1; }
            payload.push(n as u8);
            assert!(payload.capacity() <= 128);
        }
        assert!(growths <= 8);
        assert_eq!(payload, (1u8..=128).collect::<Vec<_>>());
        assert!(reserve_progressive_payload(&mut payload, 129, 128).is_err());
        assert_eq!(payload.len(), 128);
    }
}

