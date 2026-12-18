//! Isolated clear synthetic fixture; exercises the existing native Atlas writer.
//! Not part of the Android playback runtime. No protected samples.
use pitwall_g0::{
    clear_atlas::{Atlas, Cell, Grid},
    cmaf_input::{Fragment, Initialization},
    hevc_parameters::Parameters,
    hevc_nal::NalUnits,
};
use std::{env, fs, path::Path, time::Instant};
use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicUsize, Ordering::Relaxed};

// Host executable only. Requested Rust heap bytes, NOT allocator usable size,
// RSS/PSS, stack, external codecs, JNI or Android driver memory. The fixture
// is single-threaded; the allocation hooks themselves never allocate.
struct CountedSystem;
static LIVE: AtomicUsize = AtomicUsize::new(0);
static PEAK: AtomicUsize = AtomicUsize::new(0);
static REQUESTED: AtomicUsize = AtomicUsize::new(0);
static CALLS: AtomicUsize = AtomicUsize::new(0);

fn allocated(size: usize) {
    let live = LIVE.fetch_add(size, Relaxed) + size;
    PEAK.fetch_max(live, Relaxed);
    REQUESTED.fetch_add(size, Relaxed);
    CALLS.fetch_add(1, Relaxed);
}

#[global_allocator]
static ALLOCATOR: CountedSystem = CountedSystem;

unsafe impl GlobalAlloc for CountedSystem {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        let p = unsafe { System.alloc(layout) };
        if !p.is_null() { allocated(layout.size()); }
        p
    }
    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        let p = unsafe { System.alloc_zeroed(layout) };
        if !p.is_null() { allocated(layout.size()); }
        p
    }
    unsafe fn dealloc(&self, p: *mut u8, layout: Layout) {
        unsafe { System.dealloc(p, layout) };
        LIVE.fetch_sub(layout.size(), Relaxed);
    }
    unsafe fn realloc(&self, p: *mut u8, old: Layout, size: usize) -> *mut u8 {
        let next = unsafe { System.realloc(p, old, size) };
        if !next.is_null() {
            LIVE.fetch_sub(old.size(), Relaxed);
            allocated(size);
        }
        next
    }
}

struct HeapPhase {
    base: usize,
}
impl HeapPhase {
    fn begin() -> Self {
        let base = LIVE.load(Relaxed);
        PEAK.store(base, Relaxed);
        REQUESTED.store(0, Relaxed);
        CALLS.store(0, Relaxed);
        Self { base }
    }
    fn end(self, case: &str, phase: &str, fragment: usize, output_capacity: usize) {
        // Snapshot before formatting/logging. Realloc records logical requested
        // bytes, not whether the system allocator moved or retained the old block.
        let peak = PEAK.load(Relaxed);
        let live = LIVE.load(Relaxed);
        let requested = REQUESTED.load(Relaxed);
        let calls = CALLS.load(Relaxed);
        println!("M75_HEAP case={case} phase={phase} fragment={fragment} base_bytes={} peak_additional_bytes={} end_live_delta_bytes={} requested_bytes={requested} allocation_calls={calls} caller_output_capacity_bytes={output_capacity} scope=HOST_RUST_REQUESTED_ONLY",
            self.base, peak.saturating_sub(self.base), live as i128 - self.base as i128);
    }
}


fn grid<'a>(width: u32, height: u32, columns: &'a [u32], rows: &'a [u32], cells: &'a [Cell], fps: u32) -> Grid<'a> {
    Grid { width, height, columns, rows, cells, frame_rate: (fps, 1) }
}

fn compose(dir: &Path, out: &Path, case: (&str, usize, usize, usize, bool), geometry: (u32, u32, u32)) {
    let (name, count, cols, rows, mixed) = case;
    let (tile_width, tile_height, fps) = geometry;
    assert!(fps > 0 && 90_000u32.is_multiple_of(fps));
    let step = i64::from(90_000 / fps);
    let init: Vec<_> = (0..count)
        .map(|i| fs::read(dir.join(format!("feed-{i}-init.mp4"))).unwrap())
        .collect();
    let inits: Vec<_> = init.iter().map(Vec::as_slice).collect();
    let tracks: Vec<_> = inits.iter().map(|b| Initialization::parse(b).unwrap()).collect();
    let params: Vec<_> = tracks.iter().map(|t| Parameters::parse(t.configuration.parameter_sets()).unwrap()).collect();
    let primary = &params[0];
    assert_eq!(primary.prefix.coded_width, tile_width * if mixed { 2 } else { 1 });
    assert_eq!(primary.prefix.coded_height, tile_height * if mixed { 2 } else { 1 });
    let ctb = primary.prefix.coded_width / primary.prefix.width_in_ctbs;
    assert!(ctb > 0 && tile_width.is_multiple_of(ctb) && tile_height.is_multiple_of(ctb));
    let cw = tile_width / ctb;
    let rh = tile_height / ctb;
    for (i, p) in params.iter().enumerate() {
        let split = mixed && i == 0;
        assert_eq!(p.prefix.coded_width, tile_width * if split { 2 } else { 1 });
        assert_eq!(p.prefix.coded_height, tile_height * if split { 2 } else { 1 });
        assert_eq!(p.prefix.display_width, p.prefix.coded_width);
        assert_eq!(p.prefix.display_height, p.prefix.coded_height);
        assert_eq!(p.tile_columns, vec![cw; if split { 2 } else { 1 }]);
        assert_eq!(p.tile_rows, vec![rh; if split { 2 } else { 1 }]);
    }
    assert!(tracks.iter().all(|t| t.timescale == 90_000));
    let filler = Cell { feed: count - 1, tile: 0 };
    let mut cells = vec![filler; cols * rows];
    let mut remaining = Vec::new();
    for y in 0..rows {
        for x in 0..cols {
            if mixed && x < 2 && y < 2 {
                cells[y * cols + x] = Cell { feed: 0, tile: y * 2 + x };
            } else {
                remaining.push(y * cols + x);
            }
        }
    }
    let first = if mixed { 1 } else { 0 };
    assert!(remaining.len() >= count - first);
    for (feed, slot) in (first..count).zip(remaining.iter().copied()) {
        cells[slot] = Cell { feed, tile: 0 };
    }
    let mut filler_slots = vec![false; cells.len()];
    for &slot in remaining.iter().skip(count - first) { filler_slots[slot] = true; }
    let columns = vec![cw; cols];
    let row_heights = vec![rh; rows];
    let width = tile_width * cols as u32;
    let height = tile_height * rows as u32;

    let started = Instant::now();
    let heap_phase = HeapPhase::begin();
    let atlas = Atlas::new(&inits, grid(width, height, &columns, &row_heights, &cells, fps), 9)
        .unwrap_or_else(|err| panic!("case={name} candidate must be natively conforming: {err:?}"));
    let init_us = started.elapsed().as_micros();
    heap_phase.end(name, "init", 0, 0);
    let parsed_init = Initialization::parse(atlas.initialization()).unwrap();
    let output_params = Parameters::parse(parsed_init.configuration.parameter_sets()).unwrap();
    assert_eq!((output_params.prefix.coded_width, output_params.prefix.coded_height), (width, height));
    assert_eq!((output_params.prefix.display_width, output_params.prefix.display_height), (width, height));
    // Negative placement and cross-source filter tests. Never alter the sources.
    let mut bad = cells.clone();
    bad[0].tile = usize::MAX;
    assert!(Atlas::new(&inits, grid(width, height, &columns, &row_heights, &bad, fps), 9).is_err());
    assert!(Atlas::new_with_filter(&inits, grid(width, height, &columns, &row_heights, &cells, fps), 9, true).is_err());
    fs::write(out.join(format!("{name}-init.mp4")), atlas.initialization()).unwrap();
    let mut stream = atlas.initialization().to_vec();
    let mut total_in = 0usize;
    let mut total_out = 0usize;
    for index in 0..2 {
        let media: Vec<_> = (0..count).map(|i|
            fs::read(dir.join(format!("feed-{i}-fragment-{index}.m4s"))).unwrap()).collect();
        let refs: Vec<_> = media.iter().map(Vec::as_slice).collect();
        let parsed: Vec<_> = refs.iter().zip(&tracks).map(|(b, t)| Fragment::parse(b, t).unwrap()).collect();
        assert!(parsed.iter().all(|p| p.samples.len() == 12));
        let expected = &parsed[0];
        assert_eq!(expected.decode_time, index as i64 * 12 * step);
        assert_eq!(expected.samples[0].flags & 0x10000, 0);
        // Each fragment is independent, including the second, as in a direct seek.
        let mut output = vec![0; 16 * 1024 * 1024];
        let started = Instant::now();
        let heap_phase = HeapPhase::begin();
        let length = atlas.write_fragment(&refs, index as u32 + 1, &mut output).unwrap();
        let compose_us = started.elapsed().as_micros();
        heap_phase.end(name, "compose", index, output.capacity());
        output.truncate(length);
        let actual = Fragment::parse(&output, &parsed_init).unwrap();
        assert_eq!(actual.sequence, index as u32 + 1);
        assert_eq!(actual.decode_time, expected.decode_time);
        assert_eq!(actual.samples.len(), expected.samples.len());
        for (a, e) in actual.samples.iter().zip(&expected.samples) {
            assert_eq!((a.decode_time, a.presentation_time, a.duration, a.flags),
                (e.decode_time, e.presentation_time, e.duration, e.flags));
        }
        // Count actual emitted, length-prefixed VCL NAL bytes, not an area
        // estimate. The writer emits one NAL per placement in raster order.
        // This fixture-only pass is outside the measured writer heap/time phase.
        let prefix = parsed_init.configuration.nal_length_size();
        let mut unique_bytes = 0usize;
        let mut filler_bytes = 0usize;
        for sample in &actual.samples {
            let mut count = 0usize;
            let mut accounted = 0usize;
            for unit in NalUnits::new(sample.bytes, prefix).unwrap() {
                let (nal, header) = unit.unwrap();
                assert!(header.unit_type <= 31);
                assert!(count < filler_slots.len());
                let bytes = prefix + nal.len();
                accounted += bytes;
                if filler_slots[count] { filler_bytes += bytes; }
                else { unique_bytes += bytes; }
                count += 1;
            }
            assert_eq!(count, cells.len());
            assert_eq!(accounted, sample.bytes.len());
        }
        assert!(unique_bytes + filler_bytes <= length);
        println!("M75_FILLER case={name} fragment={index} frames={} filler_cells={} unique_vcl_bytes={unique_bytes} filler_vcl_bytes={filler_bytes} media_bytes={length} scope=EXACT_EMITTED_LENGTH_PREFIXED_VCL",
            actual.samples.len(), filler_slots.iter().filter(|&&f| f).count());
        let mut short = vec![0x93; length - 1];
        assert!(atlas.write_fragment(&refs, index as u32 + 1, &mut short).is_err());
        assert!(short.iter().all(|&v| v == 0x93));
        let mut wrong = refs.clone();
        wrong[count - 1] = &refs[count - 1][..refs[count - 1].len() - 1];
        let mut malformed = vec![0x93; length];
        assert!(atlas.write_fragment(&wrong, index as u32 + 1, &mut malformed).is_err());
        assert!(malformed.iter().all(|&v| v == 0x93));
        // Mix nonmatching decode times; the result must fail before any write.
        if count > 1 {
            let other = fs::read(dir.join(format!("feed-{}-fragment-{}.m4s", count - 1, 1 - index))).unwrap();
            wrong[count - 1] = &other;
            let mut rejected = vec![0x93; length];
            assert!(atlas.write_fragment(&wrong, index as u32 + 1, &mut rejected).is_err());
            assert!(rejected.iter().all(|&v| v == 0x93));
        }
        total_in += refs.iter().map(|b| b.len()).sum::<usize>();
        total_out += length;
        fs::write(out.join(format!("{name}-fragment-{index}.m4s")), &output).unwrap();
        stream.extend_from_slice(&output);
        println!("M75_FRAGMENT case={name} fragment={index} compose_us={compose_us} input_bytes={} output_bytes={length}", refs.iter().map(|b| b.len()).sum::<usize>());
    }
    fs::write(out.join(format!("{name}.mp4")), stream).unwrap();
    let unique = params.iter().map(|p| u64::from(p.prefix.coded_width) * u64::from(p.prefix.coded_height)).sum::<u64>();
    let area = u64::from(width) * u64::from(height);
    assert!(area >= unique);
    println!("M75_ATLAS case={name} feeds={count} coded={width}x{height} unique_pixels={unique} filler_pixels={} init_us={init_us} input_media_bytes={total_in} output_media_bytes={total_out} physical_memory=NOT_MEASURED", area - unique);
}
fn main() {
    let args: Vec<_> = env::args_os().skip(1).collect();
    assert!(args.len() == 2 || args.len() == 3 || args.len() == 6, "usage: m75_atlas_probe FIXTURE_DIR OUTPUT_DIR [CASE [TILE_W TILE_H FPS]]");
    let dir = Path::new(&args[0]);
    let out = Path::new(&args[1]);
    fs::create_dir_all(out).unwrap();
    let selected = args.get(2).map(|s| s.to_str().expect("case must be UTF-8"));
    let geometry = if args.len() == 6 {
        let value = |i: usize| args[i].to_str().unwrap().parse::<u32>().unwrap();
        (value(3), value(4), value(5))
    } else { (128, 64, 25) };
    assert!(geometry == (128, 64, 25) || geometry == (960, 512, 50));
    if let Some(case) = selected.filter(|case| case.starts_with("reserved-")) {
        let (_, sizes) = case.split_once('-').expect("reservation case");
        let (slots, feeds) = sizes.split_once('-').expect("reservation slots and feeds");
        let slots = slots.parse::<usize>().expect("reservation slot count");
        let feeds = feeds.parse::<usize>().expect("reservation feed count");
        let (columns, rows) = match slots {
            2 => (2, 1),
            4 => (2, 2),
            8 => (4, 2),
            _ => panic!("unknown reservation capacity"),
        };
        assert!((1..=slots).contains(&feeds));
        compose(&dir.join("uniform"), out, (case, feeds, columns, rows, false), geometry);
        return;
    }
    let cases = [
        ("four", 4, 2, 4, true), ("four_wide", 4, 4, 2, true),
        ("eight_reference", 8, 4, 4, true), ("eight_compact", 8, 3, 4, true),
        ("eight_wide", 8, 4, 3, true), ("three_reference", 3, 2, 2, false),
        ("three_compact", 3, 1, 3, false),
    ];
    assert!(selected.is_none() || cases.iter().any(|c| Some(c.0) == selected), "unknown case");
    for (name, n, c, r, mixed) in cases {
        if selected.is_none() || selected == Some(name) {
            compose(&dir.join(if mixed { "mixed" } else { "uniform" }), out, (name, n, c, r, mixed), geometry);
        }
    }
}
