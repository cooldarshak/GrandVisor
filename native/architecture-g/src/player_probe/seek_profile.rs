//! Local probe timing only. All offsets use the same dispatch instant.
//! Formatting and file access occur after measuring target buffer release.

#[derive(Default)]
pub(crate) struct SeekProfile {
    pub before_flush_us: u128,
    pub after_flush_us: u128,
    pub positioned_us: u128,
    pub previous_sync_us: i64,
    pub absolute_target_us: i64,
    pub discarded_pictures: u32,
}

impl SeekProfile {
    pub fn receipt(&self, step: usize, released_us: u128, first_pts_us: i64) -> String {
        format!(
            "NATIVE_SEEK_TARGET_RELEASED step={} absoluteTargetUs={} previousSyncUs={} \
             beforeFinalFlushUs={} finalFlushUs={} positionUs={} prerollToReleaseUs={} \
             discardedPictures={} firstPtsUs={} dispatchToReleaseUs={}",
            step,
            self.absolute_target_us,
            self.previous_sync_us,
            self.before_flush_us,
            self.after_flush_us.saturating_sub(self.before_flush_us),
            self.positioned_us.saturating_sub(self.after_flush_us),
            released_us.saturating_sub(self.positioned_us),
            self.discarded_pictures,
            first_pts_us,
            released_us
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rapid_seek_exposes_superseded_work_separately_from_final_position() {
        let receipt = SeekProfile {
            before_flush_us: 125,
            after_flush_us: 180,
            positioned_us: 280,
            absolute_target_us: 3_456_000,
            previous_sync_us: 1_920_000,
            discarded_pictures: 77,
        }
        .receipt(1, 1_005, 3_460_000);
        assert_eq!(
            receipt,
            "NATIVE_SEEK_TARGET_RELEASED step=1 absoluteTargetUs=3456000 previousSyncUs=1920000 \
             beforeFinalFlushUs=125 finalFlushUs=55 positionUs=100 prerollToReleaseUs=725 \
             discardedPictures=77 firstPtsUs=3460000 dispatchToReleaseUs=1005"
        );
    }
}
