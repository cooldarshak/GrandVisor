//! Clear AVC access units in decoder order. Each lane starts at its own IDR.
//! Preserve entire prediction chains, including differently sized pictures.
//! A caller must establish authorization, SPS dimensions, 8-bit 4:2:0,
//! adaptive output support and closed GOPs before admission. The multi-lane
//! writer also requires a shared presentation grid.
use std::ops::Range;

// Same selection envelope as AppState.MAX_SINGLE_DECODER_FEEDS. Admission
// still prices the selected representations and checks hardware throughput.
pub(crate) const MAX_CAMERAS: usize = 24;
pub(crate) const MAX_GROUP: usize = 240;

pub(crate) fn valid_period(us: u64) -> bool {
    (8_333..=1_000_000).contains(&us)
}

pub struct Picture<'a> {
    pub pts_us: u64,
    /// One access unit without the container length prefixes.
    pub nals: Vec<&'a [u8]>,
}

pub struct Camera<'a> {
    pub id: u32,
    pub width: u32,
    pub height: u32,
    pub sps: &'a [u8],
    pub pps: &'a [u8],
    pub pictures: Vec<Picture<'a>>,
}

#[derive(Debug, PartialEq, Eq, Clone, Copy)]
pub struct Stamp {
    pub generation: u64,
    pub camera: u32,
    pub race_us: u64,
    pub decoder_us: u64,
    pub width: u32,
    pub height: u32,
}

pub struct Packet {
    pub bytes: Range<usize>,
    pub stamp: Stamp,
    pub restart: bool,
}

pub struct Batch {
    pub data: Vec<u8>,
    pub packets: Vec<Packet>,
    pub minimum_yuv_bytes: u64,
    pub period_us: u32,
    pub frames_per_lane: u32,
    pub next_race_us: u64,
    // Presentation slots sorted by synthetic decoder PTS, independent of B-frame order.
    pending: Vec<Option<Stamp>>,
    start: u64,
}

impl Batch {
    /// One claim per output, even on a reordered callback or late pre-seek delivery.
    pub fn claim(
        &mut self,
        generation: u64,
        decoder_us: u64,
        width: u32,
        height: u32,
    ) -> Option<Stamp> {
        let slot = usize::try_from(decoder_us.checked_sub(self.start)?).ok()?;
        let pending = self.pending.get_mut(slot)?;
        let stamp = pending.as_ref()?;
        if (stamp.generation, stamp.width, stamp.height) != (generation, width, height) {
            return None;
        }
        pending.take()
    }
}

#[derive(Default)]
pub struct Writer {
    next_decoder_us: u64,
    next_race_us: Option<u64>,
    generation: Option<u64>,
}

fn append(out: &mut Vec<u8>, nal: &[u8], kind: u8) -> Option<()> {
    if nal.len() < 2
        || nal[0] & 0x9f != kind
        || out.len().checked_add(4)?.checked_add(nal.len())? > 32 * 1024 * 1024
        || nal.windows(3).any(|x| x == [0, 0, 1])
    {
        return None;
    }
    out.extend_from_slice(&[0, 0, 0, 1]);
    out.extend_from_slice(nal);
    Some(())
}

impl Writer {
    /// The sequence clock is an opaque output identity. It must not pace audio
    /// or video. Use race_us for synchronized presentation after decoding.
    pub fn write(
        &mut self,
        generation: u64,
        cameras: &[Camera<'_>],
        period_us: u64,
        yuv_budget: u64,
    ) -> Option<Batch> {
        self.write_with_headers(generation, cameras, period_us, yuv_budget, [0, 0], None)
    }

    /// Reserve gaps for transport headers so the wire encoder can fill them
    /// without allocating and copying a second complete compressed batch.
    pub(crate) fn write_with_headers(
        &mut self,
        generation: u64,
        cameras: &[Camera<'_>],
        period_us: u64,
        yuv_budget: u64,
        headers: [usize; 2],
        end_us: Option<u64>,
    ) -> Option<Batch> {
        if !(2..=MAX_CAMERAS).contains(&cameras.len()) {
            return None;
        }
        self.write_batch(generation, cameras, period_us, yuv_budget, headers, end_us)
    }

    pub(crate) fn write_independent_gop_with_headers(
        &mut self,
        generation: u64,
        camera: &Camera<'_>,
        period_us: u64,
        yuv_budget: u64,
        headers: [usize; 2],
        end_us: Option<u64>,
    ) -> Option<Batch> {
        self.write_batch(
            generation,
            std::slice::from_ref(camera),
            period_us,
            yuv_budget,
            headers,
            end_us,
        )
    }

    fn write_batch(
        &mut self,
        generation: u64,
        cameras: &[Camera<'_>],
        period_us: u64,
        yuv_budget: u64,
        [batch_header, packet_header]: [usize; 2],
        end_us: Option<u64>,
    ) -> Option<Batch> {
        if !valid_period(period_us) || self.generation.is_some_and(|g| g > generation) {
            return None;
        }
        let count = cameras[0].pictures.len();
        if !(1..=MAX_GROUP).contains(&count) {
            return None;
        }
        let start = cameras[0].pictures[0].pts_us;
        if self.generation == Some(generation) && self.next_race_us != Some(start) {
            return None;
        }
        let end = end_us.unwrap_or(start.checked_add(count as u64 * period_us)?);
        let span = end.checked_sub(start)?;
        let n = count as u64;
        if span.abs_diff(n * period_us) > n / 2 {
            return None;
        }
        // A 90 kHz clock can straddle two microsecond ticks. Preserve PTS,
        // but use the whole group interval to identify the display slot.
        let tolerance = if span == n * period_us && matches!(period_us, 20_000 | 40_000) {
            0
        } else {
            13
        };
        let total = cameras.len() * count;
        let next = self.next_decoder_us.checked_add(total as u64)?;
        if next > i64::MAX as u64 || end > i64::MAX as u64 {
            return None;
        }
        let mut capacity = batch_header.checked_add(total.checked_mul(packet_header)?)?;
        for camera in cameras {
            if camera.pictures.len() != count {
                return None;
            }
            for nal in [camera.sps, camera.pps]
                .into_iter()
                .chain(camera.pictures.iter().flat_map(|p| p.nals.iter().copied()))
            {
                capacity = capacity.checked_add(4)?.checked_add(nal.len())?;
            }
        }
        if capacity > 32 * 1024 * 1024 {
            return None;
        }
        let mut data = Vec::new();
        data.try_reserve_exact(capacity).ok()?;
        data.resize(batch_header, 0);
        let mut batch = Batch {
            data,
            packets: Vec::with_capacity(total),
            minimum_yuv_bytes: 0,
            period_us: period_us as u32,
            frames_per_lane: count as u32,
            next_race_us: end,
            pending: vec![None; total],
            start: self.next_decoder_us,
        };
        for (lane, c) in cameras.iter().enumerate() {
            if cameras[..lane].iter().any(|a| a.id == c.id)
                || c.width == 0
                || c.height == 0
                || c.width > 1920
                || c.height > 1080
                || c.width % 2 != 0
                || c.height % 2 != 0
                || c.sps.len() > 4096
                || c.pps.len() > 4096
            {
                return None;
            }
            batch.minimum_yuv_bytes +=
                u64::from(c.width) * u64::from(c.height) * 3 / 2 * count as u64;
            if batch.minimum_yuv_bytes > yuv_budget {
                return None;
            }
            for (decode, p) in c.pictures.iter().enumerate() {
                let delta = p.pts_us.checked_sub(start)?;
                let scaled = delta.checked_mul(n)?;
                let display = scaled.checked_add(span / 2)? / span;
                if display >= n
                    || scaled.abs_diff(display * span) > tolerance * n
                    || p.pts_us >= end
                    || (decode == 0 && delta != 0)
                    || p.nals.is_empty()
                    || p.nals.len() > 512
                {
                    return None;
                }
                let slot = lane * count + display as usize;
                let stamp = Stamp {
                    generation,
                    camera: c.id,
                    race_us: p.pts_us,
                    decoder_us: batch.start + slot as u64,
                    width: c.width,
                    height: c.height,
                };
                if batch.pending[slot].replace(stamp).is_some() {
                    return None;
                }
                let offset = batch.data.len() + packet_header;
                batch.data.resize(offset, 0);
                let restart = decode == 0;
                if restart {
                    append(&mut batch.data, c.sps, 7)?;
                    append(&mut batch.data, c.pps, 8)?;
                }
                let mut vcl = false;
                for nal in &p.nals {
                    let kind = nal.first()? & 31;
                    match kind {
                        5 if restart && nal[0] & 0x60 != 0 => vcl = true,
                        1 if !restart => vcl = true,
                        6 | 9 if !vcl => (),
                        _ => return None,
                    }
                    append(&mut batch.data, nal, kind)?;
                }
                if !vcl {
                    return None;
                }
                batch.packets.push(Packet {
                    bytes: offset..batch.data.len(),
                    stamp,
                    restart,
                });
            }
        }
        self.next_decoder_us = next;
        self.next_race_us = Some(end);
        self.generation = Some(generation);
        Some(batch)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn lane(id: u32, width: u32, start: u64) -> Camera<'static> {
        Camera {
            id,
            width,
            height: 720,
            sps: &[103, 77],
            pps: &[104, 238],
            pictures: [0, 2, 1]
                .into_iter()
                .map(|n| Picture {
                    pts_us: start + n * 20000,
                    nals: vec![if n == 0 { &[101, 128] } else { &[65, 128] }],
                })
                .collect(),
        }
    }
    #[test]
    fn reordered_callbacks_follow_race_time_through_quality_change_and_seek() {
        let mut w = Writer::default();
        let mut a = w
            .write(1, &[lane(1, 1280, 0), lane(2, 960, 0)], 20000, u64::MAX)
            .unwrap();
        assert_eq!(a.packets[1].stamp.decoder_us, 2);
        assert_eq!(a.packets[2].stamp.decoder_us, 1);
        assert!(a.claim(2, 4, 960, 720).is_none());
        assert!(a.claim(1, 4, 1280, 720).is_none());
        assert_eq!(a.claim(1, 4, 960, 720).unwrap().race_us, 20000);
        assert!(a.claim(1, 4, 960, 720).is_none());
        let b = w
            .write(
                1,
                &[lane(1, 960, 60000), lane(2, 1280, 60000)],
                20000,
                u64::MAX,
            )
            .unwrap();
        assert_eq!(b.packets[0].stamp.decoder_us, 6);
        let mut c = w
            .write(2, &[lane(1, 960, 0), lane(2, 1280, 0)], 20000, u64::MAX)
            .unwrap();
        assert!(c.claim(1, 6, 960, 720).is_none());
        assert_eq!(c.packets[0].stamp.decoder_us, 12);
    }
    #[test]
    fn rejects_incomplete_and_oversized_batches_atomically() {
        let mut w = Writer::default();
        let mut cams = [lane(1, 1280, 0), lane(2, 960, 0)];
        assert!(w.write(1, &cams, 20000, 1024).is_none());
        cams[1].pictures[2].pts_us = 40000;
        assert!(w.write(1, &cams, 20000, u64::MAX).is_none());
        cams[1] = lane(2, 960, 0);
        cams[1].pictures[0].nals[0] = &[65, 128];
        assert!(w.write(1, &cams, 20000, u64::MAX).is_none());
        cams[1] = lane(2, 960, 0);
        assert_eq!(
            w.write(1, &cams, 20000, u64::MAX).unwrap().packets[0]
                .stamp
                .decoder_us,
            0
        );
    }
}
