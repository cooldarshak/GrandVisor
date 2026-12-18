//! Keep trace I/O off the PCM/codec paths. All labels are generated locally.
use std::{fmt::Write as _, sync::Mutex, time::Instant};

#[cfg(any(target_os = "android", test))]
pub(crate) fn pcm_lead_frames(rate: i32, burst: i32, streaming: bool) -> i32 {
    // The comparison injects a 600 ms transport pause. Keep a bounded
    // reserve for it without changing local playback or hiding underruns.
    let reserve = if streaming { rate * 3 / 4 } else { rate / 10 };
    reserve.max(burst * 4)
}

pub(crate) struct Timeline {
    started: Instant,
    lines: Mutex<String>,
}

impl Timeline {
    pub(crate) fn new() -> Self {
        Self {
            started: Instant::now(),
            lines: Mutex::new(String::with_capacity(16_384)),
        }
    }

    pub(crate) fn record(&self, lane: &str, message: &str) {
        if let Ok(mut lines) = self.lines.lock() {
            if lines.len() < 32_768 && message.len() <= 512 {
                let _ = writeln!(
                    lines,
                    "native elapsedUs={} {lane} {message}",
                    self.started.elapsed().as_micros()
                );
            }
        }
    }

    pub(crate) fn flush(&self, path: &str) {
        use std::io::Write as _;
        if let (Ok(lines), Ok(mut file)) = (
            self.lines.lock(),
            std::fs::OpenOptions::new().append(true).open(path),
        ) {
            let _ = file.write_all(lines.as_bytes());
        }
    }
}

#[derive(Default)]
pub(crate) struct SinkTrace {
    previous: Option<i32>,
    last_us: u128,
}

impl SinkTrace {
    pub(crate) fn observe(&mut self, elapsed_us: u128, xruns: i32, force: bool) -> bool {
        if force
            || self.previous != Some(xruns)
            || elapsed_us.saturating_sub(self.last_us) >= 250_000
        {
            self.previous = Some(xruns);
            self.last_us = elapsed_us;
            true
        } else {
            false
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn streaming_reserves_the_injected_pause_and_keeps_local_lead() {
        assert_eq!(pcm_lead_frames(48_000, 1_603, false), 6_412);
        assert_eq!(pcm_lead_frames(48_000, 1_603, true), 36_000);
        assert_eq!(pcm_lead_frames(8_000, 2_048, true), 8_192);
    }

    #[test]
    fn every_underrun_change_overrides_periodic_sampling() {
        let mut trace = SinkTrace::default();
        assert!(trace.observe(0, 0, false));
        assert!(!trace.observe(1, 0, false));
        assert!(trace.observe(2, 1, false));
        assert!(trace.observe(3, -1, false));
        assert!(trace.observe(250_003, -1, false));
        assert!(trace.observe(250_004, -1, true));
    }

    #[test]
    fn paired_extractors_retain_their_own_failure_stage() {
        let trace = Timeline::new();
        std::thread::scope(|s| {
            s.spawn(|| trace.record("AAC", "UNEXPECTED_TRACK_COUNT actual=1 expected=2"));
            trace.record("VIDEO", "TRACKS_VERIFIED");
        });
        for _ in 0..3000 {
            trace.record("AAC", "periodic");
        }
        let path = std::env::temp_dir().join(format!("gv-a31-{}-trace", std::process::id()));
        let file = std::fs::File::create_new(&path).unwrap();
        drop(file);
        trace.flush(path.to_str().unwrap());
        let data = std::fs::read_to_string(&path).unwrap();
        std::fs::remove_file(path).unwrap();
        assert!(data.contains("AAC UNEXPECTED_TRACK_COUNT actual=1 expected=2"));
        assert!(data.contains("VIDEO TRACKS_VERIFIED"));
        assert!(data.len() < 33_000);
    }
}
