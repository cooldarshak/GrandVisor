/// For the matched replay probe, reserve bandwidth for transport variance and
/// require additional headroom to switch back after a downgrade.
pub(crate) fn higher_rendition(estimate_bps: i64, demand_bps: i64, already_high: bool) -> bool {
    if estimate_bps <= 0 || demand_bps <= 0 {
        return false;
    }
    let margin = if already_high { 115 } else { 150 };
    i128::from(estimate_bps) * 100 >= i128::from(demand_bps) * margin
}

#[cfg(test)]
mod tests {
    use super::higher_rendition;

    #[test]
    fn drops_early_and_requires_headroom_to_upgrade() {
        assert!(!higher_rendition(1_149_999, 1_000_000, true));
        assert!(higher_rendition(1_150_000, 1_000_000, true));
        assert!(!higher_rendition(1_499_999, 1_000_000, false));
        assert!(higher_rendition(1_500_000, 1_000_000, false));
        assert!(!higher_rendition(-1, 1_000_000, true));
        assert!(!higher_rendition(i64::MAX, i64::MAX, true));
    }
}
