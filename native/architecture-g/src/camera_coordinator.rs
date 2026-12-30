//! A12 observation phase. The owner keeps the bounded state, never a native
//! address. No access to media, credentials, playback clocks or platform APIs.
//! Time is monotonic ns, except explicit estimate/buffer ms and media us.
pub const WORDS: usize = 48;
pub const EVENT: usize = 48;
pub type Row = [i64; WORDS];
const OWNER: usize = 0;
const EPOCH: usize = 1;
const INTENT: usize = 2;
const SIGNAL: usize = 3;
const DEADLINE: usize = 4;
const PHASE: usize = 5;
const PLAN: usize = 6;
const TARGET: usize = 7;
const READY: usize = 8;
const LOW: usize = 9;
const FLAGS: usize = 10;
const VERDICT: usize = 11;
const CONTROLLER: usize = 12;
const REQUIRED: usize = 13;
const GROUP: usize = 14;
const BYTES: usize = 15;
const HEAT: usize = 16;
const DECODERS: usize = 17;
const MEMORY: usize = 18;
const CONFIDENCE: usize = 19;
const FIRST: usize = 20;
const SECOND: usize = 21;
const MOTION: usize = 22;
const PRIOR_TARGET: usize = 23;
const POSITION: usize = 24;
const FRONTIER: usize = 25;
const SPEED: usize = 26;
const BUFFER: usize = 27;
const WORKERS: usize = 28;
const PRIOR_PLAN: usize = 29;
const PUBLISHED: usize = 30;
const CHOICE: usize = 31;
const START: usize = 32;
const LANE: usize = 33; // ten masks of exact read origins for current group
const PREVIOUS_BYTES: usize = 43;
const SKIPPED: usize = 44;
const LATEST: usize = 45;
const ROUTE: usize = 46;
const SESSION: usize = 47;
const NS: i64 = 1_000_000;
const LIMIT: i64 = 700 * NS;
const REQUESTED: i64 = 1;
const ACQUIRING: i64 = 2;
const USABLE: i64 = 3;
const STAGED: i64 = 4;
const COMMITTED: i64 = 5;
const FINISHED: i64 = 6;
const UNKNOWN: i64 = 1;
const BUSY: i64 = 2;
const MEMORY_PRESSURE: i64 = 4;
const THERMAL: i64 = 8;
const BUFFER_LOW: i64 = 16;
const NO_ENTRY: i64 = 32;
const LATE: i64 = 64;
const OWNER_UNKNOWN: i64 = 128;

// Existing transfer upper bound includes competing reads. Never add a
// concurrent reference check twice, never infer availability from an IDR
// index, and never propose a renderer-owned or unpublished opportunity.
fn forecast(s: &mut Row, e: &Row) -> bool {
    let [group, position, speed, frontier, buffer, workers, busy, transfer, refs, assembly, lead, floor, skip, confidence, count] =
        <[i64; 15]>::try_from(&e[5..20]).unwrap();
    if group < 0
        || position < 0
        || !(1..=8_000).contains(&speed)
        || !(0..=28).contains(&count)
        || !(0..=60_000).contains(&lead)
        || floor < 0
        || !(0..=1).contains(&skip)
        || !(-1..=120_000).contains(&transfer)
        || !(0..=120_000).contains(&refs)
        || !(0..=120_000).contains(&assembly)
    {
        return false;
    }
    s[PRIOR_PLAN] = s[PLAN];
    s[PRIOR_TARGET] = s[TARGET];
    s[PLAN] = s[PLAN].saturating_add(1);
    if s[GROUP] != group {
        s[PREVIOUS_BYTES] = s[BYTES];
        s[BYTES] = 0;
        s[LANE..LANE + 10].fill(0);
    }
    s[GROUP] = group;
    s[POSITION] = position;
    s[SPEED] = speed;
    s[FRONTIER] = frontier;
    s[BUFFER] = buffer;
    s[WORKERS] = workers;
    s[SKIPPED] = skip;
    s[CONFIDENCE] = confidence;
    let ready = transfer.max(refs) + assembly + lead;
    s[READY] = ready;
    s[LOW] = buffer.saturating_sub((ready * speed + 999) / 1000);
    let mut flags = 0;
    if transfer < 0 || s[HEAT] < 0 || s[MEMORY] < 0 || buffer < 0 || confidence <= 0 {
        flags |= UNKNOWN;
    }
    if workers <= 0 || busy != 0 {
        flags |= BUSY;
    }
    if s[MEMORY] == 0 {
        flags |= MEMORY_PRESSURE;
    }
    if s[HEAT] >= 3 {
        flags |= THERMAL;
    }
    if s[LOW] < floor {
        flags |= BUFFER_LOW;
    }
    if s[DECODERS] != 1 || s[ROUTE] != 1 || frontier < 0 {
        flags |= OWNER_UNKNOWN;
    }
    let fence = position.saturating_add(ready * speed).max(frontier);
    s[TARGET] = e[20..20 + count as usize]
        .iter()
        .copied()
        .filter(|&v| v > fence)
        .min()
        .unwrap_or(-1);
    if s[TARGET] < 0 {
        flags |= NO_ENTRY;
        s[LATEST] = -1;
    } else {
        let cost = (s[TARGET] - position).saturating_mul(NS) / speed;
        let due = e[4].saturating_add(cost);
        s[LATEST] = due.saturating_sub(lead * NS);
        if due >= s[DEADLINE] {
            flags |= LATE;
        }
    }
    s[FLAGS] = flags;
    s[PHASE] = ACQUIRING;
    true
}

/// Wire header: op, owner generation, seek epoch, intent, event observation.
/// Nonzero status never changes state. Replays cannot reset an intent's SLA.
pub fn apply(s: &mut Row, e: &Row) -> i32 {
    let [op, owner, epoch, id, now] = <[i64; 5]>::try_from(&e[..5]).unwrap();
    if owner <= 0 || epoch < 0 || id <= 0 || now <= 0 {
        return 1;
    }
    if op == 1 {
        let [signal, choice, start, controller, required, route, session] =
            <[i64; 7]>::try_from(&e[5..12]).unwrap();
        if signal <= 0
            || signal > choice
            || choice > start
            || start > now
            || !(0..=1023).contains(&required)
            || !(1..=3).contains(&controller)
            || !(0..=3).contains(&route)
        {
            return 1;
        }
        if owner <= s[OWNER] {
            return 2;
        }
        // Explicit retirement required. Automatic edits cannot preempt the
        // user's outstanding request. No simultaneous publishers.
        if s[PHASE] > 0 && s[PHASE] != FINISHED {
            return if s[CONTROLLER] == 1 && controller == 2 {
                4
            } else {
                3
            };
        }
        s.fill(0);
        s[OWNER] = owner;
        s[EPOCH] = epoch;
        s[INTENT] = id;
        s[SIGNAL] = signal;
        s[CHOICE] = choice;
        s[START] = start;
        s[DEADLINE] = signal.saturating_add(LIMIT);
        s[CONTROLLER] = controller;
        s[REQUIRED] = required;
        s[PHASE] = REQUESTED;
        s[ROUTE] = route;
        s[SESSION] = session;
        for idx in [
            TARGET,
            GROUP,
            HEAT,
            DECODERS,
            MEMORY,
            LATEST,
            LOW,
            READY,
            PRIOR_TARGET,
            PRIOR_PLAN,
            FRONTIER,
            PUBLISHED,
        ] {
            s[idx] = -1;
        }
        return 0;
    }
    if s[OWNER] != owner
        || s[EPOCH] != epoch
        || s[INTENT] != id
        || now < s[START]
        || s[PHASE] == FINISHED
    {
        return 2;
    }
    match op {
        2 => {
            s[BUFFER] = e[5];
            s[HEAT] = e[6];
            s[DECODERS] = e[7];
            s[MEMORY] = e[8];
        }
        3 if s[PHASE] < COMMITTED => {
            if !forecast(s, e) {
                return 1;
            }
        }
        4 if (ACQUIRING..COMMITTED).contains(&s[PHASE]) => {
            if e[5] != s[GROUP] || e[6] != s[PLAN] {
                return 2;
            }
            if !(0..10).contains(&e[7]) || !(1..=3).contains(&e[8]) || e[9] < 0 {
                return 1;
            }
            let lane = LANE + e[7] as usize;
            if s[lane] != 0 {
                return 3;
            }
            s[lane] = e[8];
            s[BYTES] = s[BYTES].saturating_add(e[9]);
        }
        5 if s[PHASE] == ACQUIRING || s[PHASE] == USABLE => {
            if e[5] != s[GROUP] || e[6] != s[PLAN] {
                return 2;
            }
            if e[7] != 1 && e[7] != 2 {
                return 1;
            }
            s[PHASE] = if e[7] == 1 { USABLE } else { STAGED };
        }
        6 => {
            // Result timestamps are observed at the renderer, not at the
            // delayed reporting callback. Missing evidence never earns PASS.
            let first = e[5];
            let second = e[6];
            s[FIRST] = first;
            s[SECOND] = second;
            s[MOTION] = e[7];
            let valid = s[PHASE] == COMMITTED
                && first >= s[START]
                && second > first
                && second <= now
                && e[7] == s[REQUIRED]
                && e[8] == 1
                && e[9] == 1
                && s[ROUTE] == 1;
            s[VERDICT] = if second >= s[DEADLINE] || (second <= 0 && now >= s[DEADLINE]) {
                -1
            } else if valid {
                1
            } else {
                0
            };
            s[PHASE] = FINISHED;
        }
        7 => {
            s[VERDICT] = if now >= s[DEADLINE] { -1 } else { -2 };
            s[PHASE] = FINISHED;
        }
        8 if s[PHASE] == STAGED => {
            if e[5] != s[GROUP] || e[6] != s[PLAN] || e[7] < 0 || e[7] <= s[FRONTIER] || e[8] != 1 {
                return 2;
            }
            s[PUBLISHED] = e[7];
            s[PHASE] = COMMITTED;
        }
        _ => return 3,
    }
    0
}

#[cfg(test)]
mod tests {
    use super::*;
    fn event(op: i64, data: &[i64]) -> Row {
        let mut row = [0; WORDS];
        row[..5].copy_from_slice(&[op, 1, 10, 3, NS]);
        row[5..5 + data.len()].copy_from_slice(data);
        row
    }
    fn edit() -> Row {
        let mut state = [0; WORDS];
        assert_eq!(apply(&mut state, &event(1, &[NS, NS, NS, 1, 6, 1, 40])), 0);
        assert_eq!(apply(&mut state, &event(2, &[9000, 0, 1, 1])), 0);
        state
    }
    fn plan() -> Row {
        event(
            3,
            &[
                8, 1_000_000, 1000, 1_140_000, 9000, 2, 0, 170, 210, 10, 350, 2000, 0, 1, 4,
                1_100_000, 1_550_000, 1_650_000, 1_580_000,
            ],
        )
    }
    #[test]
    fn no_wait_double_count_and_diminishing_margin() {
        let mut s = edit();
        let mut p = plan();
        assert_eq!(apply(&mut s, &p), 0);
        assert_eq!(s[READY], 570);
        assert_eq!(s[TARGET], 1_580_000);
        assert_eq!(s[FLAGS], 0);
        assert_eq!(apply(&mut s, &event(4, &[8, 1, 1, 2, 1024])), 0);
        p[8] = 1_580_000;
        assert_eq!(apply(&mut s, &p), 0);
        assert_eq!(s[TARGET], 1_650_000);
        assert_eq!(s[PRIOR_TARGET], 1_580_000);
        assert_eq!(s[BYTES], 1024);
        p[6] += 90_000;
        p[5] += 1;
        p[4] += 90 * NS;
        assert_eq!(apply(&mut s, &p), 0);
        assert_eq!(s[TARGET], -1);
        assert_eq!(s[FLAGS], NO_ENTRY);
        assert_eq!(s[DEADLINE], NS + LIMIT);
        assert_eq!(s[BYTES], 0);
        assert_eq!(s[PREVIOUS_BYTES], 1024);
    }
    #[test]
    fn preemption_duplicate_retry_seek_and_epoch() {
        let mut s = edit();
        let mut automatic = event(1, &[NS, NS, NS, 2, 2, 1, 40]);
        automatic[1] = 2;
        assert_eq!(apply(&mut s, &automatic), 4);
        assert_eq!(apply(&mut s, &plan()), 0);
        let receipt = event(4, &[8, 1, 2, 1, 3]);
        assert_eq!(apply(&mut s, &receipt), 0);
        assert_eq!(apply(&mut s, &receipt), 3);
        assert_eq!(apply(&mut s, &plan()), 0);
        let snapshot = s;
        assert_eq!(apply(&mut s, &receipt), 2);
        assert_eq!(s, snapshot);
        assert_eq!(apply(&mut s, &event(5, &[8, 2, 1])), 0);
        assert_eq!(apply(&mut s, &event(5, &[8, 2, 2])), 0);
        assert_eq!(apply(&mut s, &event(8, &[8, 2, 1_140_000, 1])), 2);
        assert_eq!(apply(&mut s, &event(8, &[8, 2, 1_650_000, 1])), 0);
        assert_eq!(apply(&mut s, &event(8, &[8, 2, 1_650_000, 1])), 3);
        assert_eq!(apply(&mut s, &event(7, &[])), 0);
        assert_eq!(apply(&mut s, &receipt), 2);
        automatic[2] += 1;
        assert_eq!(apply(&mut s, &automatic), 0);
        assert_eq!(apply(&mut s, &receipt), 2);
    }
    #[test]
    fn strict_limit_and_evidence() {
        for (second, mask, audio, expected) in [
            (NS + LIMIT - 1, 6, 1, 1),
            (NS + LIMIT, 6, 1, -1),
            (NS + LIMIT - 1, 2, 1, 0),
            (NS + LIMIT - 1, 6, 0, 0),
            (NS + 1, 6, 1, 0),
        ] {
            let mut s = edit();
            assert_eq!(apply(&mut s, &plan()), 0);
            assert_eq!(apply(&mut s, &event(5, &[8, 1, 2])), 0);
            assert_eq!(apply(&mut s, &event(8, &[8, 1, 1_580_000, 1])), 0);
            let mut end = event(6, &[NS + 1, second, mask, audio, 1]);
            end[4] = NS + LIMIT + 1;
            assert_eq!(apply(&mut s, &end), 0);
            assert_eq!(s[VERDICT], expected);
            assert_eq!(apply(&mut s, &end), 2);
        }
    }
    #[test]
    fn measured_resources_are_independent_of_old_thresholds() {
        for floor in [4000, 6000, 8000, 9000, 12000] {
            for delta in [-1, 0, 1] {
                let mut s = edit();
                let mut p = plan();
                p[9] = floor + delta;
                p[10] = 1;
                p[16] = floor - 570;
                assert_eq!(apply(&mut s, &p), 0);
                assert_eq!(s[FLAGS], if delta < 0 { BUFFER_LOW } else { 0 });
                assert_eq!(apply(&mut s, &event(2, &[floor, 3, 2, 0])), 0);
                p[11] = 1;
                assert_eq!(apply(&mut s, &p), 0);
                assert_eq!(
                    s[FLAGS] & !BUFFER_LOW,
                    BUSY | THERMAL | MEMORY_PRESSURE | OWNER_UNKNOWN
                );
            }
        }
    }
}
