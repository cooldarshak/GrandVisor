//! Bound a sparse retained-HUD update to at most two GLES transfers.
//! Input indices are emitted in draw order by the vertex comparison loop.
use std::ops::Range;

#[derive(Default)]
pub(crate) struct DirtySpan {
    extent: Range<usize>,
    gap: Range<usize>,
}

impl DirtySpan {
    pub(crate) fn changed(&mut self, i: usize) {
        debug_assert!(i >= self.extent.end);
        if self.extent.is_empty() {
            self.extent.start = i;
        } else if i - self.extent.end > self.gap.len() {
            self.gap = self.extent.end..i;
        }
        self.extent.end = i + 1;
    }

    /// Skip only a large unchanged interval. Never issue one call per sprite.
    pub(crate) fn ranges(self, stride: usize) -> impl Iterator<Item = Range<usize>> {
        let chunks = if self.gap.len() * stride >= 4096 {
            [self.extent.start..self.gap.start, self.gap.end..self.extent.end]
        } else {
            [self.extent, 0..0]
        };
        chunks.into_iter().filter(|range| !range.is_empty())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sparse_updates_skip_stationary_rows_without_reordering() {
        let mut span = DirtySpan::default();
        for i in [2, 4, 75, 80, 1023] {
            span.changed(i);
        }
        assert_eq!(span.ranges(192).collect::<Vec<_>>(), [2..81, 1023..1024]);
    }

    #[test]
    fn every_changed_vertex_is_transferred_exactly_once() {
        for mask in 0..1024 {
            for spacing in [1, 21, 22, 23, 100] {
                let mut span = DirtySpan::default();
                let mut expected = Vec::new();
                for i in 0..10 {
                    if mask & (1 << i) != 0 {
                        span.changed(i * spacing);
                        expected.push(i * spacing);
                    }
                }
                let chunks: Vec<_> = span.ranges(192).collect();
                assert_eq!(chunks.is_empty(), expected.is_empty());
                assert!(chunks.len() <= 2);
                if chunks.len() == 2 {
                    assert!((chunks[1].start - chunks[0].end) * 192 >= 4096);
                }
                for index in expected {
                    assert_eq!(chunks.iter().filter(|r| r.contains(&index)).count(), 1);
                }
            }
        }
        let mut all = DirtySpan::default();
        for i in 0..1024 {
            all.changed(i);
        }
        assert!(all.ranges(192).eq(std::iter::once(0..1024)));
    }
}
