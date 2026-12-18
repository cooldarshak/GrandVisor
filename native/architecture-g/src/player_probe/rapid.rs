/// Exact group boundaries from the muxed fixture, independent of cadence.
/// Each burst first selects the middle group and then supersedes that request
/// without consuming its output. Only the final target is eligible to render.
pub(crate) fn bursts(first: i64, second: i64, end: i64) -> Result<[[i64; 3]; 2], i64> {
    if !(0 < first && first < second && second < end && end <= 18_000_000)
    {
        return Err(-25);
    }
    if [first, second - first, end - second]
        .iter()
        .any(|n| !(500_000..=6_000_000).contains(n))
    {
        return Err(-25);
    }
    let middle = first + (second - first) / 2;
    let last = end - second;
    Ok([
        [first / 4, middle, second + last / 4],
        [second + last / 2, middle, first / 2],
    ])
}

#[test]
fn superseded_seek_uses_exact_nonuniform_boundaries() {
    assert_eq!(
        bursts(5_760_000, 11_300_000, 17_300_000),
        Ok([
            [1_440_000, 8_530_000, 12_800_000],
            [14_300_000, 8_530_000, 2_880_000]
        ])
    );
    for (a, b, c) in [
        (0, 1, 2),
        (500_000, 500_001, 1_100_000),
        (500_000, 1_000_000, 1_499_999),
        (6_000_001, 7_000_000, 8_000_000),
        (i64::MIN, 0, i64::MAX),
    ] {
        assert_eq!(bursts(a, b, c), Err(-25));
    }
}
