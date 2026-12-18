//! Convert a presented PCM frame count into the programme time shared by audio and video.
#[derive(Clone, Copy)]
pub(crate) struct AudioClockSample {
    pub(crate) start_pts_us: i64,
    pub(crate) rate: i64,
    pub(crate) presented_frames: i64,
    pub(crate) written_frames: i64,
    pub(crate) timestamp_ns: i64,
}

impl AudioClockSample {
    pub(crate) fn programme_time_us(self, now_ns: i64) -> Option<i64> {
        let age_ns = now_ns.checked_sub(self.timestamp_ns)?;
        if !(0..=250_000_000).contains(&age_ns)
            || !((8_000..=48_000).contains(&self.rate))
            || self.written_frames <= 0
            || self.presented_frames < 0
            || self.presented_frames > self.written_frames
        {
            return None;
        }
        let frames = self
            .presented_frames
            .checked_add(age_ns * self.rate / 1_000_000_000)?
            .min(self.written_frames);
        self.start_pts_us
            .checked_add(frames.checked_mul(1_000_000)? / self.rate)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample() -> AudioClockSample {
        AudioClockSample {
            start_pts_us: 20_000,
            rate: 48_000,
            presented_frames: 4_800,
            written_frames: 7_200,
            timestamp_ns: 100_000_000,
        }
    }

    #[test]
    fn shares_the_programme_origin_and_stops_at_submitted_pcm() {
        assert_eq!(sample().programme_time_us(120_000_000), Some(140_000));
        assert_eq!(sample().programme_time_us(200_000_000), Some(170_000));
    }

    #[test]
    fn rejects_stale_future_and_impossible_audio_positions() {
        assert_eq!(sample().programme_time_us(400_000_000), None);
        assert_eq!(sample().programme_time_us(99_999_999), None);
        assert_eq!(
            AudioClockSample { presented_frames: 9_600, ..sample() }
                .programme_time_us(150_000_000),
            None
        );
    }
}
