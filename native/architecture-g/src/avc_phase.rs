//! Select clear AVC pictures against the verified programme clock.
//! Source authorization, full independent GOPs and the clocks that produced
//! these intervals are checked by the archive reader.

use crate::avc_sequence::MAX_CAMERAS;
const MAX_ROWS: usize = 100;
const MAX_PICTURES_PER_CAMERA: usize = MAX_ROWS + 2 * crate::avc_sequence::MAX_GROUP;
const MAX_I420_BYTES: i64 = 1920 * 1080 * 3 / 2;
const HEADER_WORDS: usize = 3;
const PICTURE_WORDS: usize = 4;

pub(crate) fn valid_length(length: usize) -> bool {
    let min_words = HEADER_WORDS + 1 + 2 * (1 + PICTURE_WORDS);
    let max_words =
        HEADER_WORDS + MAX_ROWS + MAX_CAMERAS * (1 + MAX_PICTURES_PER_CAMERA * PICTURE_WORDS);
    (min_words..=max_words).contains(&length)
}

struct Lane<'a> {
    pictures: &'a [[i64; PICTURE_WORDS]],
    cursor: usize,
    charged: Option<usize>,
}

impl<'a> Lane<'a> {
    fn read(input: &mut &'a [i64]) -> Option<Self> {
        let &count = input.split_off_first()?;
        let count = usize::try_from(count).ok()?;
        if !(1..=MAX_PICTURES_PER_CAMERA).contains(&count) {
            return None;
        }
        let (pictures, tail) = input.split_off(..count * PICTURE_WORDS)?.as_chunks();
        debug_assert!(tail.is_empty());
        let mut seen = [false; MAX_PICTURES_PER_CAMERA];
        let mut previous_end = None;
        for &[start, end, decode_index, bytes] in pictures {
            let decoded = usize::try_from(decode_index).ok()?;
            if start < 0
                || !(8_320..=1_000_012).contains(&end.checked_sub(start)?)
                || !(1..=MAX_I420_BYTES).contains(&bytes)
                || previous_end.is_some_and(|previous| previous != start)
                || decoded >= count
                || std::mem::replace(&mut seen[decoded], true)
            {
                return None;
            }
            previous_end = Some(end);
        }
        Some(Self {
            pictures,
            cursor: 0,
            charged: None,
        })
    }

    fn picture_at(&mut self, programme_us: i64) -> Option<[i64; PICTURE_WORDS]> {
        let mut picture = self.pictures.get(self.cursor)?;
        // The cursor advances only past expired pictures. A future frame
        // cannot fill the interval before the first observed source picture.
        while picture[1] <= programme_us {
            self.cursor += 1;
            picture = self.pictures.get(self.cursor)?;
        }
        (picture[0] <= programme_us).then_some(*picture)
    }
}

/// Input: programme camera index, camera count, row count, programme PTS
/// values, then each camera's picture count and picture records containing
/// original start, exclusive end, per-camera input order index and I420 bytes.
/// Output: camera count, row count, unique detached bytes, then all rows with
/// the programme PTS followed by one original picture PTS per camera.
///
/// One window's unique selected pictures bound pixel retention under any
/// decoder output order. The caller budgets overlapping windows, free-pool
/// mappings, decoder and renderer resources and compressed input separately.
pub(crate) fn plan(mut input: &[i64], max_detached_bytes: i64) -> Option<Vec<i64>> {
    if !valid_length(input.len()) || max_detached_bytes <= 0 {
        return None;
    }
    let &[programme_camera, camera_count, row_count] = input.split_off(..HEADER_WORDS)? else {
        return None;
    };
    let programme_camera = usize::try_from(programme_camera).ok()?;
    let cameras = usize::try_from(camera_count).ok()?;
    let rows = usize::try_from(row_count).ok()?;
    if !(2..=MAX_CAMERAS).contains(&cameras)
        || !(1..=MAX_ROWS).contains(&rows)
        || programme_camera >= cameras
    {
        return None;
    }
    let programme_pts = input.split_off(..rows)?;
    let mut lanes = Vec::new();
    lanes.try_reserve_exact(cameras).ok()?;
    for _ in 0..cameras {
        lanes.push(Lane::read(&mut input)?);
    }
    if !input.is_empty() {
        return None;
    }

    let mut output = Vec::new();
    output
        .try_reserve_exact(HEADER_WORDS + rows * (cameras + 1))
        .ok()?;
    output.extend_from_slice(&[camera_count, row_count, 0]);
    let mut detached_bytes = 0i64;
    let mut next_programme_pts = None;
    for &time in programme_pts {
        if next_programme_pts.is_some_and(|next| next != time) {
            return None;
        }
        output.push(time);
        for (camera, lane) in lanes.iter_mut().enumerate() {
            let [start, end, _, bytes] = lane.picture_at(time)?;
            if camera == programme_camera {
                if start != time {
                    return None;
                }
                next_programme_pts = Some(end);
            }
            if lane.charged != Some(lane.cursor) {
                detached_bytes = detached_bytes.checked_add(bytes)?;
                if detached_bytes > max_detached_bytes {
                    return None;
                }
                lane.charged = Some(lane.cursor);
            }
            output.push(start);
        }
    }
    output[2] = detached_bytes;
    Some(output)
}

#[cfg(test)]
mod tests {
    use super::*;

    const START: i64 = 1_000_000;
    const PERIOD: i64 = 20_000;

    fn frames(start: i64, period: i64, count: usize) -> Vec<[i64; 4]> {
        let mut pictures: Vec<_> = (0..count)
            .map(|idx| {
                let start = start + idx as i64 * period;
                [start, start + period, idx as i64, 1536]
            })
            .collect();
        // Reordered input indices, independently of the presentation order.
        for group in pictures[1..].chunks_exact_mut(3) {
            let next = group[2][2];
            group[2][2] = group[1][2];
            group[1][2] = group[0][2];
            group[0][2] = next;
        }
        pictures
    }

    fn table(programme_camera: i64, programme: &[i64], lanes: &[&[[i64; 4]]]) -> Vec<i64> {
        let mut input = vec![programme_camera, lanes.len() as i64, programme.len() as i64];
        input.extend_from_slice(programme);
        for lane in lanes {
            input.push(lane.len() as i64);
            input.extend(lane.iter().flatten().copied());
        }
        input
    }

    #[test]
    fn original_staggered_pts_remain_visible_only_within_verified_intervals() {
        let programme = frames(START, PERIOD, 100);
        let a = frames(START - 11_000, PERIOD, 100);
        let b = frames(START - 14_000, PERIOD, 100);
        let c = frames(START - 5_000, PERIOD, 100);
        let rows: Vec<_> = programme.iter().map(|p| p[0]).collect();
        let cameras = [&a[..], &programme[..], &b[..], &c[..]];
        let input = table(1, &rows, &cameras);
        let output = plan(&input, 400 * 1536).unwrap();
        assert_eq!(output[..3], [4, 100, 400 * 1536]);
        for (&time, row) in rows.iter().zip(output[3..].chunks_exact(5)) {
            assert_eq!(
                row,
                [time, time - 11_000, time, time - 14_000, time - 5_000]
            );
        }
    }

    #[test]
    fn mixed_clocks_use_each_original_picture_even_above_four_cameras() {
        let rates = [30000, 24000, 25000, 29970, 50000, 59940, 60000, 120000];
        let pictures: Vec<Vec<_>> = rates
            .iter()
            .enumerate()
            .map(|(lane, &rate)| {
                let pts = |i: i64| START - lane as i64 * 500 + i * 1_000_000_000 / rate;
                (0..(rate / 500))
                    .map(|i| [pts(i), pts(i + 1), i, 1536])
                    .collect()
            })
            .collect();
        let rows: Vec<_> = pictures[0].iter().map(|p| p[0]).collect();
        let lanes: Vec<_> = pictures.iter().map(Vec::as_slice).collect();
        let input = table(0, &rows, &lanes);
        let receipt = plan(&input, i64::MAX).unwrap();
        assert_eq!(receipt[..2], [8, 60]);
        for (row, &time) in receipt[3..].chunks_exact(9).zip(&rows) {
            assert_eq!(row[0], time);
            for (lane, stamp) in lanes.iter().zip(&row[1..]) {
                let picture = lane.iter().find(|p| p[0] <= time && time < p[1]).unwrap();
                assert_eq!(*stamp, picture[0]);
            }
        }
        assert!(plan(&input, receipt[2] - 1).is_none());
    }

    #[test]
    fn charges_a_slower_source_picture_once_per_window() {
        let programme = frames(START, PERIOD, 4);
        let slower = frames(START, PERIOD * 2, 2);
        let rows: Vec<_> = programme.iter().map(|p| p[0]).collect();
        let input = table(0, &rows, &[&programme, &slower]);
        let output = plan(&input, 6 * 1536).unwrap();
        assert_eq!(output[..3], [2, 4, 6 * 1536]);
        assert_eq!(
            output[3..],
            [
                START,
                START,
                START,
                START + PERIOD,
                START + PERIOD,
                START,
                START + 2 * PERIOD,
                START + 2 * PERIOD,
                START + 2 * PERIOD,
                START + 3 * PERIOD,
                START + 3 * PERIOD,
                START + 2 * PERIOD,
            ]
        );
        assert!(plan(&input, 6 * 1536 - 1).is_none());
        assert!(plan(&input, 0).is_none());
    }

    #[test]
    fn rejects_gap_overlap_future_expired_and_off_grid_rows() {
        let programme = frames(START, PERIOD, 4);
        let rows: Vec<_> = programme.iter().map(|p| p[0]).collect();
        for lane in [
            frames(START + 1, PERIOD, 4),
            frames(START - PERIOD - 1, PERIOD, 4),
            frames(START, 0, 4),
            frames(START, 8319, 4),
            frames(START, 1000013, 4),
        ] {
            assert!(plan(&table(0, &rows, &[&programme, &lane]), i64::MAX).is_none());
        }
        for phase in [-1, 1] {
            let mut shifted = programme.clone();
            shifted[2][0] += phase;
            shifted[2][1] += phase;
            assert!(plan(&table(0, &rows, &[&programme, &shifted]), i64::MAX).is_none());
        }
        for invalid_rows in [
            [START, START],
            [START + PERIOD, START],
            [START, START + 2 * PERIOD],
            [START + 1, START + PERIOD + 1],
        ] {
            assert!(plan(
                &table(0, &invalid_rows, &[&programme, &programme]),
                i64::MAX
            )
            .is_none());
        }
    }

    #[test]
    fn enforces_exact_shape_decode_indices_and_positive_picture_bytes() {
        let programme = frames(START, PERIOD, 4);
        let input = table(0, &[START], &[&programme, &programme]);
        assert!(plan(&input, 3072).is_some());
        assert!((0..input.len()).all(|n| plan(&input[..n], 3072).is_none()));
        let mut trailing = input.clone();
        trailing.push(0);
        assert!(plan(&trailing, 3072).is_none());
        for (index, replacement) in [
            (0, -1),
            (1, 1),
            (1, MAX_CAMERAS as i64 + 1),
            (2, 0),
            (2, 101),
            (4, MAX_PICTURES_PER_CAMERA as i64 + 1),
        ] {
            let mut malformed = input.clone();
            malformed[index] = replacement;
            assert!(plan(&malformed, 3072).is_none());
        }
        for (field, invalid) in [(2, 0), (2, -1), (2, 4), (3, 0), (3, MAX_I420_BYTES + 1)] {
            let mut lane = programme.clone();
            lane[1][field] = invalid;
            assert!(plan(&table(0, &[START], &[&programme, &lane]), i64::MAX).is_none());
        }
        let mut interval = programme.clone();
        interval[0] = [i64::MAX, i64::MIN, 0, 1536];
        assert!(plan(&table(0, &[START], &[&programme, &interval]), i64::MAX).is_none());
    }

    #[test]
    fn largest_legal_shape_stays_within_output_ceiling() {
        let lane = frames(START, PERIOD, MAX_PICTURES_PER_CAMERA);
        let rows: Vec<_> = lane.iter().take(MAX_ROWS).map(|p| p[0]).collect();
        let input = table(0, &rows, &[lane.as_slice(); MAX_CAMERAS]);
        assert!(valid_length(input.len()));
        assert!(!valid_length(input.len() + 1));
        let output = plan(&input, i64::MAX).unwrap();
        assert_eq!(output.len(), HEADER_WORDS + MAX_ROWS * (MAX_CAMERAS + 1));
        assert_eq!(output[2], (MAX_CAMERAS * MAX_ROWS * 1536) as i64);
    }
}
