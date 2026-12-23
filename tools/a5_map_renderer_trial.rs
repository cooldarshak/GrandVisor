use femtovg::{renderer::OpenGl, Canvas, Color, LineJoin, Paint, Path};
use std::ffi::{c_char, c_void, CStr, CString};
use std::time::{Duration, Instant};

const WIDTH: i32 = 640;
const HEIGHT: i32 = 384;
const VERTICES: usize = 256;
const CARS: usize = 20;
const WARMUP: usize = 45;

#[link(name = "libEGL.so.1", kind = "dylib", modifiers = "+verbatim")]
#[link(name = "libGL.so.1", kind = "dylib", modifiers = "+verbatim")]
#[link(name = "gv_map_trial", kind = "static")]
extern "C" {
    fn gv_open(width: i32, height: i32) -> i32;
    fn gv_close();
    fn gv_gl_proc(name: *const c_char) -> *const c_void;
    fn gv_renderer() -> *const c_char;
    fn gv_clear(width: i32, height: i32);
    fn gv_finish();
    fn gv_read(width: i32, height: i32, pixels: *mut u8) -> i32;
    fn gv_nano_new() -> *mut c_void;
    fn gv_nano_free(canvas: *mut c_void);
    fn gv_nano_draw(
        canvas: *mut c_void,
        width: i32,
        height: i32,
        line: *const f32,
        vertices: i32,
        markers: *const f32,
        cars: i32,
    );
}

struct Context;
impl Context {
    fn new() -> Self {
        assert!(
            unsafe { gv_open(WIDTH, HEIGHT) } != 0,
            "Could not open a stencil-capable host pbuffer"
        );
        Self
    }
}
impl Drop for Context {
    fn drop(&mut self) {
        unsafe { gv_close() };
    }
}

struct Nano(*mut c_void);
impl Nano {
    fn new() -> Self {
        let canvas = unsafe { gv_nano_new() };
        assert!(!canvas.is_null(), "NanoVG initialization failed");
        Self(canvas)
    }
}
impl Drop for Nano {
    fn drop(&mut self) {
        unsafe { gv_nano_free(self.0) };
    }
}

fn track() -> [[f32; 2]; VERTICES] {
    std::array::from_fn(|index| {
        let t = index as f32 * std::f32::consts::TAU / VERTICES as f32;
        [
            320.0 + 186.0 * t.cos() + 52.0 * (3.0 * t + 0.5).cos(),
            192.0 + 108.0 * t.sin() + 39.0 * (5.0 * t - 0.3).sin(),
        ]
    })
}

fn markers(track: &[[f32; 2]; VERTICES], frame: usize) -> [[f32; 2]; CARS] {
    std::array::from_fn(|index| {
        let progress = (index * (VERTICES / CARS) * 5 + frame * (1 + index % 3)) % (5 * VERTICES);
        let [x, y] = track[progress / 5];
        let [next_x, next_y] = track[(progress / 5 + 1) % VERTICES];
        let fraction = (progress % 5) as f32 / 5.0;
        [x + (next_x - x) * fraction, y + (next_y - y) * fraction]
    })
}

#[derive(Default)]
struct Trial {
    submit: Vec<Duration>,
    complete: Vec<Duration>,
    checkpoint_pixels: Vec<u8>,
}

fn trial(
    frames: usize,
    track: &[[f32; 2]; VERTICES],
    mut draw: impl FnMut(&[[f32; 2]; CARS]),
) -> Trial {
    let mut result = Trial::default();
    for index in 0..WARMUP + frames {
        let cars = markers(track, index);
        unsafe { gv_clear(WIDTH, HEIGHT) };
        let started = Instant::now();
        draw(&cars);
        let submitted = started.elapsed();
        unsafe { gv_finish() };
        if index >= WARMUP {
            result.submit.push(submitted);
            result.complete.push(started.elapsed());
        }
    }
    result
        .checkpoint_pixels
        .resize((WIDTH * HEIGHT * 4) as usize, 0);
    assert!(
        unsafe { gv_read(WIDTH, HEIGHT, result.checkpoint_pixels.as_mut_ptr()) } != 0,
        "Could not read the finished fixture image"
    );
    result
}

fn femto(frames: usize, points: &[[f32; 2]; VERTICES]) -> Trial {
    let _egl = Context::new();
    let renderer = unsafe {
        OpenGl::new_from_function(|name| gv_gl_proc(CString::new(name).unwrap().as_ptr()))
    }
    .expect("FemtoVG OpenGL initialization failed");
    let mut canvas = Canvas::new(renderer).expect("FemtoVG canvas initialization failed");
    canvas.set_size(WIDTH as u32, HEIGHT as u32, 1.0);
    let mut circuit = Path::new();
    circuit.move_to(points[0][0], points[0][1]);
    for &[x, y] in &points[1..] {
        circuit.line_to(x, y);
    }
    circuit.close();
    let mut stroke = Paint::color(Color::rgb(174, 179, 187));
    stroke.set_line_width(6.0);
    stroke.set_line_join(LineJoin::Round);
    stroke.set_stencil_strokes(true);
    let orange = Paint::color(Color::rgb(247, 162, 58));
    let blue = Paint::color(Color::rgb(90, 190, 255));
    trial(frames, points, |cars| {
        canvas.stroke_path(&circuit, &stroke);
        for (index, &[x, y]) in cars.iter().enumerate() {
            let mut circle = Path::new();
            circle.circle(x, y, 5.0);
            canvas.fill_path(&circle, if index % 2 == 0 { &orange } else { &blue });
        }
        canvas.flush();
    })
}

fn nano(frames: usize, points: &[[f32; 2]; VERTICES]) -> Trial {
    let _egl = Context::new();
    let canvas = Nano::new();
    trial(frames, points, |cars| unsafe {
        gv_nano_draw(
            canvas.0,
            WIDTH,
            HEIGHT,
            points.as_ptr().cast(),
            VERTICES as i32,
            cars.as_ptr().cast(),
            CARS as i32,
        );
    })
}

fn report_times(name: &str, samples: &mut [Duration]) {
    samples.sort_unstable();
    let estimate =
        |rank: usize| samples[(samples.len() * rank).div_ceil(100) - 1].as_secs_f64() * 1_000.0;
    println!(
        "{name} frames={} p50_ms={:.4} p95_ms={:.4}",
        samples.len(),
        estimate(50),
        estimate(95)
    );
}

fn report_image(a: &[u8], b: &[u8]) {
    let mut overlap = 0;
    let mut union = 0;
    let mut rgba_error = 0u64;
    for (p, q) in a.chunks_exact(4).zip(b.chunks_exact(4)) {
        overlap += usize::from(p[3] >= 128 && q[3] >= 128);
        union += usize::from(p[3] >= 128 || q[3] >= 128);
        if p[3] >= 128 || q[3] >= 128 {
            rgba_error += p
                .iter()
                .zip(q)
                .map(|(x, y)| u64::from(x.abs_diff(*y)))
                .sum::<u64>();
        }
    }
    assert!(
        union > CARS * 20 && overlap > 0,
        "One or both fixture images are empty or displaced"
    );
    println!(
        "checkpoint_pixels={union} overlap={:.5} mean_rgba_error={:.5}",
        overlap as f64 / union as f64,
        rgba_error as f64 / (union * 4 * 255) as f64
    );
}

fn main() {
    let frames = std::env::args().nth(1).map_or(240, |value| {
        value.parse::<usize>().expect("positive frame count")
    });
    assert!(
        frames > 0 && frames <= 10_000,
        "Supply between 1 and 10000 frames per renderer per order"
    );
    {
        let _egl = Context::new();
        let renderer = unsafe { CStr::from_ptr(gv_renderer()) };
        println!("scope=HOST_SOFTWARE_EGL_ONLY renderer={:?} raster={WIDTH}x{HEIGHT} track_vertices={VERTICES} cars={CARS}", renderer);
    }
    let points = track();
    let mut first_femto = femto(frames, &points);
    let mut second_nano = nano(frames, &points);
    let mut first_nano = nano(frames, &points);
    let mut second_femto = femto(frames, &points);
    assert_eq!(
        first_nano.checkpoint_pixels, second_nano.checkpoint_pixels,
        "NanoVG checkpoint varies between orders"
    );
    assert_eq!(
        first_femto.checkpoint_pixels, second_femto.checkpoint_pixels,
        "FemtoVG checkpoint varies between orders"
    );
    report_image(
        &first_femto.checkpoint_pixels,
        &first_nano.checkpoint_pixels,
    );
    first_femto.submit.append(&mut second_femto.submit);
    first_femto.complete.append(&mut second_femto.complete);
    first_nano.submit.append(&mut second_nano.submit);
    first_nano.complete.append(&mut second_nano.complete);
    report_times("femtovg_submit", &mut first_femto.submit);
    report_times("femtovg_complete", &mut first_femto.complete);
    report_times("nanovg_submit", &mut first_nano.submit);
    report_times("nanovg_complete", &mut first_nano.complete);
}
