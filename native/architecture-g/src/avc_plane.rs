//! Plan a single visible plane only. Android owns input until Image.close().
//! The caller must never assume that the final row includes stride padding.
#[derive(Debug)]
pub(crate) struct Plane {
    pub start: usize,
    pub end: usize,
    pub size: usize,
    row: usize,
    pixel: usize,
    width: usize,
}
impl Plane {
    pub fn new(crop: [i32; 4], strides: [i32; 2], capacity: usize) -> Option<Self> {
        let [x, y, w, h] = crop.map(|n| usize::try_from(n).ok());
        let (x, y, width, height) = (x?, y?, w?, h?);
        let row = usize::try_from(strides[0]).ok()?;
        let pixel = usize::try_from(strides[1]).ok()?;
        if width == 0
            || width > 1920
            || height == 0
            || height > 1080
            || pixel == 0
            || capacity > isize::MAX as usize
        {
            return None;
        }
        let left = x.checked_mul(pixel)?;
        let span = (width - 1).checked_mul(pixel)?.checked_add(1)?;
        if left.checked_add(span)? > row {
            return None;
        }
        let start = y.checked_mul(row)?.checked_add(left)?;
        let end = start
            .checked_add((height - 1).checked_mul(row)?)?
            .checked_add(span)?;
        (end <= capacity).then_some(Self {
            start,
            end,
            size: width * height,
            row,
            pixel,
            width,
        })
    }

    pub fn write(&self, input: &[u8], out: &mut [u8]) -> Option<()> {
        if input.len() != self.end - self.start || out.len() != self.size {
            return None;
        }
        if self.row == self.width && self.pixel == 1 {
            out.copy_from_slice(input);
        } else {
            for (line, target) in input.chunks(self.row).zip(out.chunks_exact_mut(self.width)) {
                if self.pixel == 1 {
                    target.copy_from_slice(&line[..self.width]);
                } else if self.pixel == 2 {
                    // Interleaved UV. Fixed pairs let the compiler vectorize.
                    // The last valid sample need not have a trailing partner.
                    let (last, body) = target.split_last_mut()?;
                    *last = line[body.len() * 2];
                    for (dest, pair) in body.iter_mut().zip(line.chunks_exact(2)) {
                        *dest = pair[0];
                    }
                } else {
                    for (dest, source) in target.iter_mut().zip(line.iter().step_by(self.pixel)) {
                        *dest = *source;
                    }
                }
            }
        }
        Some(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn cropped_interleaved_padded_and_tight_planes_equal_reference() {
        for pixel in [1, 2, 3] {
            for left in [0, 2] {
                for pad in [0, 27] {
                    for (w, h) in [(1, 1), (4, 3), (960, 540), (1920, 1080)] {
                        let row = (left + w) * pixel + pad;
                        let n = (row * h + (left + w - 1) * pixel + 1) as usize;
                        let input: Vec<u8> = (0..n).map(|i| (i % 251) as u8).collect();
                        let p = Plane::new([left, 1, w, h], [row, pixel], n).unwrap();
                        assert_eq!(p.end, n);
                        let mut out = vec![0; p.size];
                        p.write(&input[p.start..p.end], &mut out).unwrap();
                        for (i, b) in out.iter().enumerate() {
                            let i = i as i32;
                            assert_eq!(
                                *b,
                                input[((1 + i / w) * row + (left + i % w) * pixel) as usize]
                            );
                        }
                        assert!(Plane::new([left, 1, w, h], [row, pixel], n - 1).is_none());
                    }
                }
            }
        }
    }
    #[test]
    fn malformed_extents_never_write() {
        for strides in [[-1, 1], [0, 1], [4, 0], [3, 2], [i32::MAX, i32::MAX]] {
            assert!(Plane::new([1, 1, 2, 2], strides, 20).is_none());
        }
        for crop in [
            [-1, 0, 1, 1],
            [0, 0, 0, 1],
            [0, 0, 1, 0],
            [0, i32::MAX, 2, 2],
        ] {
            assert!(Plane::new(crop, [2, 1], 20).is_none());
        }
        let p = Plane::new([0, 0, 2, 2], [2, 1], 4).unwrap();
        let mut out = [9; 4];
        assert!(p.write(&[0; 3], &mut out).is_none());
        assert!(p.write(&[0; 4], &mut out[..3]).is_none());
        assert_eq!(out, [9; 4]);
    }
}
