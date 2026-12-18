//! Isolated programme PCM seek probe. Times are media microseconds unless marked.
pub(crate) struct AudioSeek {
    duration_ms: i64,
    step: usize,
    dispatched_ms: i64,
    pub receipt: [i64; 4],
}

impl AudioSeek {
    /// Both extractors share either the local descriptor, the seekable HTTP
    /// descriptor or a private range reader. No cutover during a seek trial.
    pub fn programme(
        duration_us: i64,
        cutover: bool,
        range_reader: bool,
        streaming: bool,
    ) -> Result<Option<Self>, i64> {
        if duration_us == 0 {
            return Ok(None);
        }
        if cutover || (range_reader && !streaming) || !(2_000_000..=6_000_000).contains(&duration_us) {
            return Err(-40);
        }
        Self::new(duration_us).map(Some)
    }


    pub fn new(duration_us: i64) -> Result<Self, i64> {
        if !(1_000_000..=6_000_000).contains(&duration_us) {
            return Err(-40);
        }
        Ok(Self {
            duration_ms: duration_us / 1000,
            step: 0,
            dispatched_ms: 0,
            receipt: [-1; 4],
        })
    }

    fn at(&self, percent: i64) -> i64 {
        self.duration_ms * percent / 100 * 1000
    }

    pub fn dispatch(&mut self, presented: i64, rate: i32, now_ms: i64) -> Option<(i64, i64)> {
        if self.step >= 2
            || rate <= 0
            || presented < i64::from(rate) / 10
            || (self.step > 0 && self.receipt[1] < 0)
        {
            return None;
        }
        self.step += 1;
        self.dispatched_ms = now_ms;
        Some((self.at(85), self.target()))
    }

    pub fn av_steps(&self) -> [[i64; 3]; 2] {
        [
            [self.at(20), self.at(85), self.at(55)],
            [self.at(70), self.at(85), self.at(20)],
        ]
    }

    pub fn generation(&self) -> usize {
        self.step
    }

    // Timing starts when the picture side requested the change. Polling
    // delay on the PCM worker is part of the measured rebase latency.
    pub fn on_video_cue(
        &mut self,
        epoch: usize,
        presented: i64,
        rate: i32,
        now_ms: i64,
        age_ms: i64,
    ) -> Result<Option<(i64, i64)>, i64> {
        if epoch == self.step {
            return Ok(None);
        }
        if epoch != self.step + 1 || age_ms < 0 || age_ms > now_ms {
            return Err(-45);
        }
        Ok(self.dispatch(presented, rate, now_ms - age_ms))
    }

    fn target(&self) -> i64 {
        self.at(match self.step {
            1 => 55,
            2 => 20,
            _ => 0,
        })
    }

    // Drop pre-roll in complete PCM frames before writing to a fresh sink.
    pub fn trim(&self, pts: i64, rate: i32, frames: i32) -> Result<i32, i64> {
        if !(0..=10_000_000).contains(&pts) || !(8_000..=48_000).contains(&rate) || frames < 0 {
            return Err(-41);
        }
        if self.step == 0 || self.receipt[2 * self.step - 2] >= 0 {
            return Ok(0);
        }
        let delta = self.target() - pts;
        if delta < -40_000 {
            return Err(-41);
        }
        Ok(((delta.max(0) * i64::from(rate) + 999_999) / 1_000_000).min(i64::from(frames)) as i32)
    }

    pub fn progressed(&mut self, first_pcm_pts: i64, now_ms: i64) -> Result<(), i64> {
        if self.step == 0 || self.receipt[2 * self.step - 2] >= 0 {
            return Ok(());
        }
        if !(self.target()..=self.target() + 40_000).contains(&first_pcm_pts)
            || now_ms < self.dispatched_ms
        {
            return Err(-41);
        }
        self.receipt[self.step * 2 - 2] = first_pcm_pts;
        self.receipt[self.step * 2 - 1] = now_ms - self.dispatched_ms;
        Ok(())
    }

    pub fn complete(&self) -> bool {
        self.receipt.iter().all(|n| *n >= 0)
    }
}

#[cfg(test)]
mod tests {
    use super::AudioSeek;

    #[test]
    fn range_and_descriptor_sources_use_identical_superseded_av_targets() {
        for duration in [2_000_000, 3_999_999, 6_000_000] {
            let local = AudioSeek::programme(duration, false, false, false).unwrap().unwrap();
            for range in [true, false] {
                let remote = AudioSeek::programme(duration, false, range, true).unwrap().unwrap();
                assert_eq!(local.av_steps(), remote.av_steps());
                assert!(AudioSeek::programme(duration, true, range, true).is_err());
            }
        }
        assert!(AudioSeek::programme(2_000_000, false, true, false).is_err());
        assert!(AudioSeek::programme(1_999_999, false, true, true).is_err());
        assert!(AudioSeek::programme(6_000_001, false, true, true).is_err());
        assert!(AudioSeek::programme(0, true, true, true).unwrap().is_none());
    }

    #[test]
    fn av_rebase_cannot_advance_without_video_or_use_stale_pcm() {
        let mut s = AudioSeek::new(2_000_000).unwrap();
        assert_eq!(
            s.av_steps(),
            [
                [400_000, 1_700_000, 1_100_000],
                [1_400_000, 1_700_000, 400_000]
            ]
        );
        assert_eq!(s.on_video_cue(0, 9000, 48000, 200, 0), Ok(None));
        assert_eq!(s.on_video_cue(2, 9000, 48000, 300, 0), Err(-45));
        assert_eq!(s.on_video_cue(1, 1000, 48000, 405, 5), Ok(None));
        assert_eq!(
            s.on_video_cue(1, 9000, 48000, 430, 30),
            Ok(Some((1_700_000, 1_100_000)))
        );
        assert_eq!(s.generation(), 1);
        assert_eq!(s.on_video_cue(1, 9000, 48000, 455, 55), Ok(None));
        assert!(s.progressed(415_000, 510).is_err());
        s.progressed(1_100_001, 520).unwrap();
        assert_eq!(s.receipt[1], 120);
        assert_eq!(
            s.on_video_cue(2, 9000, 48000, 900, 15),
            Ok(Some((1_700_000, 400_000)))
        );
        s.progressed(400_000, 1000).unwrap();
        assert_eq!(s.receipt[3], 115);
        assert!(s.complete());
    }

    #[test]
    fn audio_seek_requires_presented_progress_and_new_sink_for_each_rebase() {
        assert!(AudioSeek::new(999_999).is_err());
        let mut s = AudioSeek::new(2_000_000).unwrap();
        assert_eq!(s.dispatch(4799, 48000, 100), None);
        assert_eq!(s.dispatch(4800, 48000, 110), Some((1_700_000, 1_100_000)));
        assert_eq!(s.dispatch(5000, 48000, 111), None);
        assert!(s.trim(1_700_000, 48000, 1024).is_err());
        assert_eq!(s.trim(500_000, 48000, 1024), Ok(1024));
        assert_eq!(s.trim(1_099_999, 48000, 1024), Ok(1));
        assert!(s.progressed(1_099_999, 120).is_err());
        s.progressed(1_100_020, 180).unwrap();
        assert!(!s.complete());
        assert_eq!(s.dispatch(6000, 48000, 250), Some((1_700_000, 400_000)));
        assert!(s.progressed(1_100_020, 260).is_err());
        s.progressed(400_000, 300).unwrap();
        assert_eq!(s.receipt, [1_100_020, 70, 400_000, 50]);
        assert!(s.complete());
        assert_eq!(s.dispatch(6000, 48000, 400), None);
    }
}
