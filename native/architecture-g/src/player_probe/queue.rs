//! Diagnostic only. Track accepted compressed input and actual decoder output
//! in presentation time. Never infer playable duration from HTTP byte counts.
#[derive(Default)]
pub struct Queue {
    last: i64,
    active: Option<i64>,
    input: Option<i64>,
    first: Option<i64>,
    output: Option<i64>,
    delivered: Vec<(i64, i64)>,
    invalid_delivery: bool,
}

impl Queue {
    pub fn begin(&mut self) -> Option<i64> {
        if self.active.is_some() {
            return None;
        }
        let id = self.last.checked_add(1)?;
        *self = Self {
            last: id,
            active: Some(id),
            ..Self::default()
        };
        Some(id)
    }

    pub fn owner(&self) -> Option<i64> {
        self.active
    }

    pub fn end(&mut self, id: i64) -> bool {
        if self.active != Some(id) {
            return false;
        }
        self.active = None;
        self.delivered = Vec::new();
        true
    }

    pub fn sample(&mut self, id: i64, input: bool, pts: i64) {
        if self.active != Some(id) || pts < 0 {
            return;
        }
        if input {
            self.input = Some(self.input.unwrap_or(pts).max(pts));
        } else {
            self.first.get_or_insert(pts);
            self.output = Some(pts);
        }
    }

    // Android can call a custom AMediaDataSource when the seekable
    // descriptor is unavailable. Only successful readAt returns count.
    pub fn delivered(&mut self, id: i64, offset: i64, bytes: usize) {
        if self.active != Some(id) || self.invalid_delivery || bytes == 0 {
            return;
        }
        let Some(mut end) = i64::try_from(bytes)
            .ok()
            .and_then(|n| offset.checked_add(n))
            .filter(|&n| offset >= 0 && n <= 32_000_000)
        else {
            self.invalid_delivery = true;
            return;
        };
        let first = self.delivered.partition_point(|&(_, stop)| stop < offset);
        let mut start = offset;
        let mut last = first;
        while let Some(&(begin, stop)) = self.delivered.get(last) {
            if begin > end {
                break;
            }
            start = start.min(begin);
            end = end.max(stop);
            last += 1;
        }
        if first == last && (self.delivered.len() == 128 || self.delivered.try_reserve(1).is_err())
        {
            self.invalid_delivery = true;
            return;
        }
        self.delivered.splice(first..last, [(start, end)]);
    }

    // End is exclusive. Seeking to the index, repeating a read or leaving
    // even a one-byte hole cannot move the complete sample boundary.
    pub fn extent_end(&self, id: i64, start: i64) -> Option<i64> {
        if self.active != Some(id) || self.invalid_delivery {
            return None;
        }
        self.delivered
            .iter()
            .find(|&&(a, b)| a <= start && start < b)
            .map(|&(_, b)| b)
    }

    pub fn snapshot(&self, id: i64) -> Option<[i64; 3]> {
        if self.active != Some(id) {
            return None;
        }
        Some([self.first?, self.output?, self.input?])
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn extent_delivery_is_exact_across_seek_holes_retries_and_replaced_readers() {
        let mut q = Queue::default();
        let token = q.begin().unwrap();
        q.delivered(token, 10022, 1686);
        q.delivered(token, 0, 10021);
        q.delivered(token, 2500, 7500);
        assert_eq!(q.extent_end(token, 1323), Some(10021));
        assert_eq!(q.extent_end(token, 10021), None);
        q.delivered(token, 10021, 1);
        assert_eq!(q.extent_end(token, 1323), Some(11708));
        assert!(q.end(token));
        let next = q.begin().unwrap();
        q.delivered(token, 0, 9000);
        assert_eq!(q.extent_end(next, 1323), None);
        q.delivered(next, 0, 4096);
        assert_eq!(q.extent_end(token, 1323), None);
        assert_eq!(q.extent_end(next, 1323), Some(4096));
    }

    #[test]
    fn excess_fragments_or_overflow_cannot_be_reported_as_a_complete_prefix() {
        let mut q = Queue::default();
        let id = q.begin().unwrap();
        for i in 0..128 {
            q.delivered(id, 2 * i, 1);
        }
        assert_eq!(q.extent_end(id, 0), Some(1));
        q.delivered(id, 512, 1);
        assert_eq!(q.extent_end(id, 0), None);
        assert!(q.end(id));
        let id = q.begin().unwrap();
        q.delivered(id, 0, 1);
        q.delivered(id, i64::MAX, 1);
        assert_eq!(q.extent_end(id, 0), None);
    }

    #[test]
    fn measured_high_water_ignores_reordered_input_and_retired_generations() {
        let mut queue = Queue::default();
        let id = queue.begin().unwrap();
        assert_eq!(queue.begin(), None);
        assert_eq!(queue.owner(), Some(id));
        queue.sample(id, true, 200);
        queue.sample(id, true, 120);
        assert_eq!(queue.snapshot(id), None);
        queue.sample(id, false, 50);
        queue.sample(id, false, 100);
        assert_eq!(queue.snapshot(id), Some([50, 100, 200]));
        assert!(queue.end(id));
        let next = queue.begin().unwrap();
        assert!(!queue.end(id));
        queue.sample(id, true, 300);
        queue.sample(next, false, 1);
        assert_eq!(queue.snapshot(id), None);
        assert_eq!(queue.snapshot(next), None);
    }
}
