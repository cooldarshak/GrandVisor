/// Count changes on rendered video buffers. A fourth size invalidates the
/// exact recovery sequence even when the first three observations matched.
#[cfg(any(target_os = "android", test))]
pub(crate) fn record_width(sizes: &mut [i64; 4], width: i32) {
    let count = sizes[3] as usize;
    if count > 3 || width <= 0 || (count != 0 && sizes[count - 1] == i64::from(width)) {
        return;
    }
    if count < 3 {
        sizes[count] = i64::from(width);
    }
    sizes[3] += 1;
}

#[test]
fn adaptive_width_evidence_requires_exactly_three_runs() {
    let mut sizes = [0; 4];
    for width in [0, 1920, 1920, 960, 960, 1920, 1920] {
        record_width(&mut sizes, width);
    }
    assert_eq!(sizes, [1920, 960, 1920, 3]);
    record_width(&mut sizes, 960);
    assert_eq!(sizes[3], 4);
}
