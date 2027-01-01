//! A12 owner decisions and shadow observations. The owner keeps the bounded state, never a native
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
// Protected rolling sources do not use the archive lane array. These words
// hold the candidate version and reservation within the original request.
const ROLLING_VERSION: usize = LANE;
const ROLLING_RESERVATION: usize = LANE + 1;
const ROLLING_FEEDS: usize = LANE + 2;
const ROLLING_PROGRAMME: usize = LANE + 3;
const ROLLING_READ_MASK: usize = LANE + 4;
const PREVIOUS_BYTES: usize = 43;
const SKIPPED: usize = 44;
const LATEST: usize = 45;
const ROUTE: usize = 46;
const SESSION: usize = 47;
// Playback ownership codes are shared with Android's CameraPlaybackOwner.
// Cast receivers both report revisions, with different authority.
const GOOGLE_CAST: i64 = 4;
const PROTECTED_ATLAS: i64 = 2;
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

pub const DECISION_MIN: usize = 24;
pub const DECISION_MAX: usize = 52;
pub const DECISION_OUT: usize = 8;

/// One immutable owner snapshot. No native handle or second scheduler.
/// The adapter supplies only authorised acquisition options for the exact
/// resource, and verified entries with all platform margins included in
/// the read fence and readiness estimate. Recheck identity at publication.
/// Nonzero status leaves output untouched. A successful hold writes mode 0.
/// A missing entry (-1) allows acquisition without permission to publish.
pub fn decision(input: &[i64], output: &mut [i64]) -> i32 {
    if !(DECISION_MIN..=DECISION_MAX).contains(&input.len()) || output.len() != DECISION_OUT {
        return 1;
    }
    let (header, cuts) = input.split_at(DECISION_MIN);
    let [version, owner, epoch, intent, live_owner, live_epoch, live_intent, signal, deadline, now, priority, incumbent, authorised, decoders, reserve, floor, heat, memory, workers, options, position, frontier, estimate, speed] =
        <[i64; DECISION_MIN]>::try_from(header).unwrap();
    if version != 1
        || owner <= 0
        || epoch < 0
        || intent <= 0
        || signal <= 0
        || signal.checked_add(LIMIT) != Some(deadline)
        || now < signal
        || !(1..=3).contains(&priority)
        || !(0..=3).contains(&incumbent)
        || !(-1..=64).contains(&decoders)
        || reserve < -1
        || floor <= 0
        || !(-1..=6).contains(&heat)
        || !(-1..=1).contains(&memory)
        || !(0..=64).contains(&workers)
        || !(0..=7).contains(&options)
        || position < -1
        || frontier < -1
        || !(-1..=120_000).contains(&estimate)
        || !(1..=8_000).contains(&speed)
        || cuts.iter().any(|&cut| cut < -1)
    {
        return 1;
    }
    if (owner, epoch, intent) != (live_owner, live_epoch, live_intent) {
        return 2;
    }
    // Includes actual playback ownership, protection, permission and event
    // validity. No sender assumption can authorise a receiver publication.
    if authorised != 1 {
        return 3;
    }
    if priority < incumbent {
        return 4;
    }

    let mut flags = 0;
    if decoders != 1 {
        flags |= OWNER_UNKNOWN;
    }
    if heat < 0 || memory < 0 || reserve < 0 {
        flags |= UNKNOWN;
    }
    if heat >= 3 {
        flags |= THERMAL;
    }
    if memory == 0 {
        flags |= MEMORY_PRESSURE;
    }
    // estimate is elapsed ms, speed is in thousandths. Charge the
    // programme in media ms, rounding consumption up, including at 2x.
    let consumed_us = estimate.max(0) * speed;
    if reserve - (consumed_us + 999) / 1000 < floor {
        flags |= BUFFER_LOW;
    }
    // Exact resident data wins, followed by joining a matching producer.
    // Neither allocates a transport slot. Never silently open a duplicate.
    let mode = if options & 1 != 0 {
        1
    } else if options & 2 != 0 {
        2
    } else if options & 4 != 0 && workers > 0 {
        4
    } else {
        flags |= BUSY;
        0
    };
    let admitted = if flags == 0 { mode } else { 0 };
    let cut = if estimate < 0 || frontier < 0 || position < 0 {
        flags |= UNKNOWN;
        -1
    } else if admitted == 0 {
        -1
    } else {
        let fence = position.saturating_add(consumed_us).max(frontier);
        cuts.iter()
            .copied()
            .filter(|&us| us > fence)
            .min()
            .unwrap_or(-1)
    };
    if cut < 0 {
        flags |= NO_ENTRY;
    }
    // Recovery may finish late under the original deadline. Never reset
    // that deadline or infer a presentation from this planned entry.
    let due = if cut >= 0 {
        i128::from(now) + i128::from(cut - position) * i128::from(NS) / i128::from(speed)
    } else {
        i128::from(now) + i128::from(estimate.max(0)) * i128::from(NS)
    };
    if due >= i128::from(deadline) {
        flags |= LATE;
    }
    output.copy_from_slice(&[
        owner, epoch, intent, deadline, priority, admitted, cut, flags,
    ]);
    0
}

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
            || !(0..=GOOGLE_CAST).contains(&route)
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
            // A group may be parseable before every selected lane is
            // accounted for. Only the second transition can authorize a cut.
            if e[7] == 2
                && (s[PHASE] != USABLE
                    || (0..10).any(|i| s[REQUIRED] & (1 << i) != 0 && s[LANE + i] == 0))
            {
                return 3;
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
        // A rolling source or remote receiver owns its own timebase. A
        // staged revision is not a decoded picture. Never turn a receipt
        // into a local hardware presentation or invent an archive group.
        9 if s[PHASE] == REQUESTED || s[PHASE] == STAGED => {
            let [route, revision, session, required] = <[i64; 4]>::try_from(&e[5..9]).unwrap();
            let staged = if e[9] == 0 { now } else { e[9] };
            if !(1..=GOOGLE_CAST).contains(&route) || route != s[ROUTE] || session != s[SESSION]
                || required != s[REQUIRED] || revision <= s[PLAN] || s[GROUP] != -1
                || staged < s[START] || staged < s[FIRST] || staged > now
                || (route == PROTECTED_ATLAS && (e[10] != s[ROLLING_VERSION]
                    || e[11] != s[ROLLING_RESERVATION]))
            {
                return 2;
            }
            s[PLAN] = revision;
            s[FIRST] = staged;
            s[PHASE] = STAGED;
        }
        10..=12 if s[PHASE] == STAGED || op == 11 && s[PHASE] == REQUESTED => {
            if e[5] != s[ROUTE] || e[6] != s[PLAN] || e[7] != s[SESSION]
                || e[8] != s[REQUIRED] || s[GROUP] != -1 || s[PLAN] <= 0
            {
                return 2;
            }
            // A send can fail after stage and before the receiver accepts
            // it. Reject any subsequent observation of the retired revision
            // and allow a strictly newer one without restarting the intent.
            if op == 12 {
                s[PHASE] = REQUESTED;
                return 0;
            }
            // Submission and expiry use the same revision fence. Neither
            // a receipt nor abandonment certifies physical presentation.
            // Older ABI callers use zero and retain the conservative
            // reducer time. A new caller supplies the observed sender time
            // or local swap time, which may precede a delayed callback.
            let observed = if op == 10 && e[9] != 0 { e[9] } else { now };
            if observed < s[FIRST] || observed > now {
                return 2;
            }
            if op == 10 {
                s[SECOND] = observed;
            }
            s[VERDICT] = if observed >= s[DEADLINE] {
                -1
            } else if op == 11 {
                -2
            } else {
                0
            };
            s[PHASE] = FINISHED;
        }
        13 if s[PHASE] == REQUESTED && s[ROUTE] == PROTECTED_ATLAS && s[GROUP] == -1 => {
            // Media3 supplies the validated candidate window and the exact
            // programme position in its period. Never clamp a missing cut.
            let [version, period_ms, offset_ms, duration_ms] =
                <[i64; 4]>::try_from(&e[5..9]).unwrap();
            let Some(relative_ms) = period_ms.checked_sub(offset_ms) else {
                return 1;
            };
            let (Some(target_us), Some(relative_us)) =
                (period_ms.checked_mul(1000), relative_ms.checked_mul(1000)) else {
                return 1;
            };
            if version <= 0 || offset_ms < 0 || !(0..duration_ms).contains(&relative_ms) {
                return 1;
            }
            let Some(reservation) = s[ROLLING_RESERVATION].checked_add(1) else {
                return 1;
            };
            s[ROLLING_VERSION] = version;
            s[ROLLING_RESERVATION] = reservation;
            s[TARGET] = target_us;
            s[POSITION] = relative_us;
        }
        14 if s[PHASE] == REQUESTED && s[ROUTE] == PROTECTED_ATLAS && s[GROUP] == -1
            && s[ROLLING_VERSION] == 0 => {
            let [feeds, programme] = <[i64; 2]>::try_from(&e[5..7]).unwrap();
            let incoming = s[REQUIRED];
            if !(2..=8).contains(&feeds) || !(0..feeds).contains(&programme) || incoming <= 0
                || incoming >> feeds != 0 || incoming & (1 << programme) != 0
            {
                return 1;
            }
            if s[ROLLING_FEEDS] != 0 && (s[ROLLING_FEEDS] != feeds || s[ROLLING_PROGRAMME] != programme) {
                return 2;
            }
            // Give the retained programme and up to two selected incoming
            // cameras the first permits in the existing worker pool.
            let first = incoming & -incoming;
            let remainder = incoming ^ first;
            let second = remainder & -remainder;
            s[ROLLING_FEEDS] = feeds;
            s[ROLLING_PROGRAMME] = programme;
            s[ROLLING_READ_MASK] = (1 << programme) | first | second;
        }
        _ => return 3,
    }
    0
}

#[cfg(test)]
mod tests {
    use super::*;
    fn snapshot() -> [i64; 28] {
        [
            1,
            12,
            2,
            3,
            12,
            2,
            3,
            NS,
            NS + LIMIT,
            NS,
            3,
            2,
            1,
            1,
            10_000,
            2_000,
            0,
            1,
            2,
            4,
            1_000_000,
            1_100_000,
            150,
            1_000,
            1_650_000,
            1_150_000,
            1_300_000,
            -1,
        ]
    }
    fn choose(input: &[i64]) -> [i64; DECISION_OUT] {
        let mut result = [-9; DECISION_OUT];
        assert_eq!(decision(input, &mut result), 0);
        result
    }
    #[test]
    fn immutable_deadline_and_earliest_usable_cut() {
        let mut row = snapshot();
        let first = choose(&row);
        assert_eq!(first, [12, 2, 3, NS + LIMIT, 3, 4, 1_300_000, 0]);
        row[24..].reverse();
        assert_eq!(choose(&row), first);
        row[9] += 400 * NS;
        let late = choose(&row);
        assert_eq!(late[3], first[3]);
        assert_eq!(late[7], LATE);
        row[21] = 1_300_000;
        assert_eq!(choose(&row)[6], 1_650_000);
        row[20] = i64::MAX - 1;
        assert_eq!(choose(&row)[6], -1);
    }
    #[test]
    fn invalid_stale_and_unauthorised_decisions_never_write() {
        let mut out = [-7; DECISION_OUT];
        for (index, value, status) in [
            (0, 2, 1),
            (4, 23, 2),
            (5, 3, 2),
            (6, 9, 2),
            (7, i64::MAX, 1),
            (8, LIMIT + NS + 1, 1),
            (9, NS - 1, 1),
            (10, 1, 4),
            (12, 0, 3),
            (19, 8, 1),
            (23, 0, 1),
            (24, -2, 1),
        ] {
            let mut row = snapshot();
            row[index] = value;
            assert_eq!(decision(&row, &mut out), status);
        }
        let row = snapshot();
        assert_eq!(decision(&row[..DECISION_MIN - 1], &mut out), 1);
        assert_eq!(decision(&[0; DECISION_MAX + 1], &mut out), 1);
        assert_eq!(decision(&row, &mut out[..DECISION_OUT - 1]), 1);
        assert_eq!(out, [-7; DECISION_OUT]);
    }
    #[test]
    fn bounded_acquisition_before_entry_and_no_duplicate_transport() {
        let mut row = snapshot();
        assert_eq!(&choose(&row[..DECISION_MIN])[5..], &[4, -1, NO_ENTRY]);
        for index in [20, 21, 22] {
            let mut unknown = row;
            unknown[index] = -1;
            assert_eq!(&choose(&unknown)[5..], &[4, -1, UNKNOWN | NO_ENTRY]);
        }
        row[18] = 0;
        for (options, mode) in [(7, 1), (3, 1), (6, 2), (2, 2), (4, 0), (0, 0)] {
            row[19] = options;
            let selected = choose(&row);
            assert_eq!(selected[5], mode);
            assert_eq!(selected[6], if mode == 0 { -1 } else { 1_300_000 });
        }
    }
    #[test]
    fn protect_decoder_and_main_reserve_under_speed_and_pressure() {
        let mut row = snapshot();
        row[23] = 1_500;
        row[22] = 151;
        row[14] = 2_227;
        assert_eq!(choose(&row)[5], 4);
        for (index, value, flag) in [
            (13, 2, OWNER_UNKNOWN),
            (14, 2_226, BUFFER_LOW),
            (16, 3, THERMAL),
            (16, -1, UNKNOWN),
            (17, 0, MEMORY_PRESSURE),
            (17, -1, UNKNOWN),
            (18, 0, BUSY),
        ] {
            let mut bad = row;
            bad[index] = value;
            assert_eq!(&choose(&bad)[5..], &[0, -1, flag | NO_ENTRY]);
        }
    }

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
    #[test]
    fn external_revision_is_exclusive_and_never_proves_scanout() {
        for route in 1..=GOOGLE_CAST {
            let mut state = [0; WORDS];
            assert_eq!(apply(&mut state, &event(1, &[NS, NS, NS, 1, 6, route, 40])), 0);
            let wrong_route = if route == GOOGLE_CAST { 3 } else { GOOGLE_CAST };
            let requested = state;
            assert_eq!(apply(&mut state, &event(9, &[wrong_route, 7, 40, 6])), 2);
            assert_eq!(state, requested);
            for revision in [7, 8] {
                assert_eq!(apply(&mut state, &event(9, &[route, revision, 40, 6])), 0);
            }
            let pending = state;
            for invalid in [[route, 7, 40, 6], [route, 8, 41, 6], [route, 8, 40, 2], [0, 8, 40, 6]] {
                assert_ne!(apply(&mut state, &event(10, &invalid)), 0);
                assert_eq!(state, pending);
            }
            let mut expired = pending;
            assert_eq!(apply(&mut expired, &event(11, &[route, 7, 40, 6])), 2);
            assert_eq!(expired, pending);
            assert_eq!(apply(&mut expired, &event(11, &[route, 8, 40, 6])), 0);
            assert_eq!((expired[PHASE], expired[VERDICT], expired[PUBLISHED]), (FINISHED, -2, -1));
            assert_eq!(apply(&mut expired, &event(10, &[route, 8, 40, 6])), 2);
            let finish = event(10, &[route, 8, 40, 6]);
            assert_eq!(apply(&mut state, &finish), 0);
            assert_eq!((state[PHASE], state[VERDICT], state[PUBLISHED]), (FINISHED, 0, -1));
            assert_ne!(apply(&mut state, &finish), 0);
        }
    }

    #[test]
    fn protected_acquisition_uses_the_original_selected_lanes_before_entry() {
        let mut state = [0; WORDS];
        let route = PROTECTED_ATLAS;
        let incoming = (1 << 2) | (1 << 6) | (1 << 7);
        assert_eq!(apply(&mut state, &event(1, &[NS, NS, NS, 2, incoming, route, 40])), 0);
        let initial = state;
        for invalid in [[7, 5], [8, 2], [8, 8], [9, 0]] {
            assert_eq!(apply(&mut state, &event(14, &invalid)), 1);
            assert_eq!(state, initial);
        }
        assert_eq!(apply(&mut state, &event(14, &[8, 5])), 0);
        assert_eq!(state[ROLLING_READ_MASK], (1 << 2) | (1 << 5) | (1 << 6));
        let admitted = state;
        assert_eq!(apply(&mut state, &event(14, &[8, 5])), 0);
        assert_eq!(apply(&mut state, &event(14, &[8, 4])), 2);
        assert_eq!(state, admitted);
        assert_eq!(apply(&mut state, &event(13, &[8, 1100, 1000, 300])), 0);
        assert_eq!(apply(&mut state, &event(14, &[8, 5])), 3);
        assert_eq!(state[DEADLINE], NS + LIMIT);
        assert_eq!(apply(&mut state, &event(7, &[])), 0);
        assert_eq!(apply(&mut state, &event(14, &[8, 5])), 2);
    }

    #[test]
    fn protected_cut_requires_the_exact_window_and_reservation_for_revision() {
        let mut state = [0; WORDS];
        let route = PROTECTED_ATLAS;
        assert_eq!(apply(&mut state, &event(1, &[NS, NS, NS, 2, 6, route, 40])), 0);
        let initial = state;
        for window in [[0, 1100, 1000, 300], [8, 999, 1000, 300], [8, 1300, 1000, 300],
                       [8, 1100, -1, 300], [8, i64::MAX, 0, i64::MAX]] {
            assert_eq!(apply(&mut state, &event(13, &window)), 1);
            assert_eq!(state, initial);
        }
        assert_eq!(apply(&mut state, &event(13, &[8, 1101, 1000, 300])), 0);
        let prior = state[ROLLING_RESERVATION];
        assert_eq!(apply(&mut state, &event(13, &[8, 1109, 1000, 300])), 0);
        let reservation = state[ROLLING_RESERVATION];
        assert_eq!(reservation, prior + 1);
        assert_eq!((state[TARGET], state[POSITION]), (1_109_000, 109_000));
        let planned = state;
        for stale in [[route, 10, 40, 6, 0, 8, prior], [route, 10, 40, 6, 0, 9, reservation],
                      [route, 10, 40, 6, 0, 0, 0]] {
            assert_eq!(apply(&mut state, &event(9, &stale)), 2);
            assert_eq!(state, planned);
        }
        assert_eq!(apply(&mut state, &event(9, &[route, 10, 40, 6, 0, 8, reservation])), 0);
        let pending = state;
        assert_eq!(apply(&mut state, &event(13, &[9, 1109, 1000, 300])), 3);
        assert_eq!(state, pending);
        assert_eq!(apply(&mut state, &event(10, &[route, 10, 40, 6])), 0);
        assert_eq!((state[VERDICT], state[PUBLISHED], state[DEADLINE]), (0, -1, NS + LIMIT));

        let mut receiver = [0; WORDS];
        assert_eq!(apply(&mut receiver, &event(1, &[NS, NS, NS, 2, 6, GOOGLE_CAST, 40])), 0);
        assert_eq!(apply(&mut receiver, &event(13, &[8, 1109, 1000, 300])), 3);
    }

    #[test]
    fn protected_contraction_keeps_its_request_clock_without_incoming_lanes() {
        let mut state = [0; WORDS];
        let route = PROTECTED_ATLAS;
        assert_eq!(apply(&mut state, &event(1, &[NS, NS, NS, 3, 0, route, 40])), 0);
        assert_eq!(apply(&mut state, &event(14, &[3, 0])), 1);
        assert_eq!(apply(&mut state, &event(13, &[8, 1109, 1000, 300])), 0);
        let reserved = state[ROLLING_RESERVATION];
        assert_eq!(apply(&mut state, &event(9, &[route, 10, 40, 0, 0, 8, reserved - 1])), 2);
        assert_eq!(apply(&mut state, &event(9, &[route, 10, 40, 0, 0, 8, reserved])), 0);
        assert_eq!(apply(&mut state, &event(10, &[route, 10, 40, 0])), 0);
        assert_eq!((state[START], state[DEADLINE], state[VERDICT]), (NS, NS + LIMIT, 0));
    }

    #[test]
    fn withdrawn_revision_rejects_late_evidence_and_preserves_retry_deadline() {
        for route in 1..=GOOGLE_CAST {
            let mut state = [0; WORDS];
            assert_eq!(apply(&mut state, &event(1, &[NS, NS, NS, 2, 6, route, 40])), 0);
            let revision = [route, 7, 40, 6];
            let retry = [route, 8, 40, 6];
            assert_eq!(apply(&mut state, &event(9, &revision)), 0);
            let staged = state;
            assert_eq!(apply(&mut state, &event(12, &retry)), 2);
            assert_eq!(state, staged);
            assert_eq!(apply(&mut state, &event(12, &revision)), 0);
            assert_eq!(state[PHASE], REQUESTED);
            let withdrawn = state;
            assert_ne!(apply(&mut state, &event(10, &revision)), 0);
            assert_ne!(apply(&mut state, &event(9, &revision)), 0);
            assert_eq!(state, withdrawn);
            let mut expired = withdrawn;
            assert_eq!(apply(&mut expired, &event(11, &revision)), 0);
            assert_eq!((expired[PHASE], expired[VERDICT]), (FINISHED, -2));
            assert_eq!(apply(&mut state, &event(9, &retry)), 0);
            assert_eq!(apply(&mut state, &event(11, &revision)), 2);
            assert_eq!(state[DEADLINE], NS + LIMIT);
            let mut receipt = event(10, &retry);
            receipt[4] = NS + LIMIT;
            assert_eq!(apply(&mut state, &receipt), 0);
            assert_eq!((state[PHASE], state[VERDICT]), (FINISHED, -1));
        }
    }

    #[test]
    fn revision_observation_keeps_its_timestamp_across_delayed_processing() {
        for route in 1..=GOOGLE_CAST {
            let mut state = [0; WORDS];
            assert_eq!(apply(&mut state, &event(1, &[NS, NS, NS, 1, 6, route, 40])), 0);
            let staged = NS + 100 * NS;
            let mut stage = event(9, &[route, 8, 40, 6, staged]);
            stage[4] = staged + NS;
            assert_eq!(apply(&mut state, &stage), 0);
            let pending = state;
            let processed = NS + LIMIT + 30 * NS;
            let mut finish = event(10, &[route, 8, 40, 6, staged - 1]);
            finish[4] = processed;
            assert_eq!(apply(&mut state, &finish), 2);
            assert_eq!(state, pending);
            finish[9] = processed + 1;
            assert_eq!(apply(&mut state, &finish), 2);
            assert_eq!(state, pending);
            for (evidence, verdict) in [(NS + LIMIT - 1, 0), (NS + LIMIT, -1)] {
                finish[9] = evidence;
                state = pending;
                assert_eq!(apply(&mut state, &finish), 0);
                assert_eq!((state[PHASE], state[VERDICT], state[PUBLISHED]), (FINISHED, verdict, -1));
                assert_eq!(state[SECOND], evidence);
            }
        }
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
        let partial = s;
        assert_eq!(apply(&mut s, &event(5, &[8, 2, 2])), 3);
        assert_eq!(s, partial);
        assert_eq!(apply(&mut s, &event(4, &[8, 2, 1, 3, 64])), 0);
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
            assert_eq!(apply(&mut s, &event(4, &[8, 1, 1, 1, 32])), 0);
            assert_eq!(apply(&mut s, &event(4, &[8, 1, 2, 2, 64])), 0);
            let acquiring = s;
            assert_eq!(apply(&mut s, &event(5, &[8, 1, 2])), 3);
            assert_eq!(s, acquiring);
            assert_eq!(apply(&mut s, &event(5, &[8, 1, 1])), 0);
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

// The caller supplies only independently verified entries, in arbitrary order.
// Rank both boundaries in one pass so an advancing renderer has a successor.
pub fn entries(times: &[i64], fence: i64, end: i64) -> [i64; 2] {
    let mut first = end;
    let mut next = end;
    for &time in times {
        if time <= fence || time >= next || time == first {
            continue;
        }
        if time < first {
            next = first;
            first = time;
        } else {
            next = time;
        }
    }
    [first, next].map(|t| if t == end { -1 } else { t })
}

// Slot budget for requested reads. Programme reads never acquire these slots.
pub fn slots(reserve: i64, floor: i64, constrained: bool, preparing: i32) -> i32 {
    if preparing < 0 || floor <= 0 || reserve < floor.saturating_add(2000) {
        return 0;
    }
    let capacity = match (constrained, reserve) {
        (true, ..6000) => 0,
        (true, _) | (_, ..9000) => 1,
        (_, ..12000) => 2,
        _ => 3,
    };
    (capacity - preparing).max(0)
}

#[cfg(test)]
mod entry_tests {
    use super::*;

    #[test]
    fn excludes_claimed_and_duplicate_entries() {
        assert_eq!(entries(&[10, 8, 6, 6, 2, 4, 9], 4, 10), [6, 8]);
        assert_eq!(entries(&[8, 8], 6, 10), [8, -1]);
        assert_eq!(entries(&[6, 8, 10], 8, 10), [-1, -1]);
    }

    #[test]
    fn admission_preserves_programme_floor_and_tv_cap() {
        assert_eq!(slots(3999, 2000, false, 0), 0);
        assert_eq!(slots(4000, 2000, false, 0), 1);
        assert_eq!(slots(5999, 2000, true, 0), 0);
        assert_eq!(slots(12000, 2000, true, 0), 1);
        assert_eq!(slots(12000, 2000, false, 1), 2);
        assert_eq!(slots(9000, 2000, false, 3), 0);
    }
}

// Scalar policy calls also cover rolling, secure and receiver paths where
// the platform, not this module, owns access to bytes and codec callbacks.
// -1 is an unsupported snapshot. Zero is an authoritative negative answer.
pub fn policy(op: i32, a: i64, b: i64, c: i64, d: i64, e: i64) -> i64 {
    match op {
        // Programme plus the two latest incoming lanes in the first wave.
        1 if (0..=32).contains(&a) => {
            if a <= 4 {
                0
            } else {
                1 | (3 << (a - 2))
            }
        }
        // Preserve the original deadline across retries. A matching download
        // is joined even when no worker remains. No new lower priority read
        // when a manual edit owns the last slot.
        2 if (0..=1).contains(&a)
            && (0..=1).contains(&b)
            && (1..=3).contains(&d)
            && (0..=3).contains(&e) =>
        {
            if a == 1 {
                1
            } else if b == 1 {
                2
            } else if c > 0 && d >= e {
                4
            } else {
                0
            }
        }
        // Upper bound for the missing waves, with no charge for a hit.
        3 if (1..=32).contains(&a) && (0..=a).contains(&b) => {
            let missing = a - b;
            if missing == 0 {
                return 0;
            }
            let waves = 1 + (missing - 1) / c.max(1);
            let read = if d > 0 {
                d.min(4000)
            } else if missing >= 4 {
                1400
            } else if a == 4 {
                1200
            } else {
                return 0;
            };
            (waves * read + 100).min(6000)
        }
        // A predecessor is useful when there is time to read and reconstruct it.
        4 if a >= 0 && (0..=1).contains(&d) => {
            let runway = if (1..=5000).contains(&b) {
                b * 5 / 4 + 350 + (c.clamp(1, 10) - 1) * 20
            } else {
                700
            };
            i64::from(a > 0 && (a >= runway || d == 0))
        }
        // Platform load replacement priority, including paired receiver.
        5 if (1..=3).contains(&a) && (0..=3).contains(&b) => i64::from(a >= b),
        // Media workers. b is remaining wall time, adjusted for speed and age.
        6 if (1..=64).contains(&a) && b >= 0 && (0..=64).contains(&c) && (1..=32).contains(&d) => {
            let ceiling = if d >= 4 && b >= 7000 && c <= 1 {
                4
            } else if b < 4000 {
                1
            } else if b < 8000 {
                2
            } else {
                4
            };
            let base = a.min(ceiling).min((4 - c).max(1));
            if e <= 0 || d <= base || a <= 4 || c >= a || b <= 8000 {
                return base;
            }
            let extra = ((b - 8000) / e).min(4);
            base.max(d.min(4).min(a - c - 1).min(base + extra))
        }
        // Splice observations stay under the platform reader lock. The
        // platform checks object identity and applies the single decision.
        // a = observed phase (idle, armed, claimed, opened, submitted).
        7 => i64::from(a == 0 && b > c && b < d && e > 0), // arm
        8 => i64::from(a == 1 && b == c && d == e),        // exact group and continuation
        9 => i64::from(a == 3 && b > d && b >= 0 && b < c && e == 0), // earlier reveal
        10 => i64::from(a == 3 && b >= c && b < d && e == 1), // submitted in range
        11 => i64::from(a == 4 && b >= 0 && b < c),        // publish
        12 => i64::from(a == 1),                           // cancellable only before claim
        13 => i64::from((2..=4).contains(&a)),             // retire on irreversible failure
        // Receiver time is monotonic and local. Never mix sender and sink clocks.
        14 if a >= 0 && b >= a && c > 0 => c.min((700 - (b - a)).max(0)),
        15 if (0..=604_800_000).contains(&a)
            && (0..=604_800_000).contains(&b)
            && c > 0
            && d >= 0
            && e > 0 =>
        {
            let runway = (a - b).saturating_sub(c);
            if runway <= 0 || d >= runway * 1000 {
                0
            } else {
                e.min(runway - (d + 999) / 1000)
            }
        }
        // Clamp the existing foreground budget while the programme refills.
        // Inputs are worker cap, media reserve at 1x, active programme reads,
        // constrained device and thermal status. Joins need no new slot.
        19 if (0..=3).contains(&a) => match c {
            0 => a,
            1 if b >= 12_000 && d == 0 && (0..=2).contains(&e) => a.min(1),
            _ => 0,
        },
        // Rank queued optional reads on one owner's clock. Active reads
        // keep their permit. Lower keys win; equal keys keep arrival order.
        20 if (1..=3).contains(&a) && (0..(1_i64 << 61)).contains(&b) => ((3 - a) << 61) | b,
        // Published HLS/DASH probes use the actual media owner's reserve.
        // Only the explicit comparison arm can spend a third slot.
        18 if (0..=1).contains(&b) && (0..=1).contains(&c) && d >= 0 => {
            if b == 1 {
                1
            } else if c == 1 && a >= 8000 && d == 0 {
                3
            } else {
                2
            }
        }
        // Measured acquisition. Compare the same floor and thermal
        // snapshot as baseline, without reserving a second set of workers.
        17 if (1..=60_000).contains(&b) && (0..=1).contains(&d) && (-1..=6).contains(&e) => {
            let baseline = i64::from(slots(a, b, d == 1, 0));
            if baseline == 0 || d == 1 {
                return baseline;
            }
            if e >= 3 {
                return 1;
            }
            if e < 0 || !(1..=5000).contains(&c) {
                return baseline;
            }
            let headroom = a - b - 1000;
            if a >= 8000 && headroom >= 4 * c {
                3
            } else if a >= 6000 && headroom >= 3 * c {
                2
            } else {
                1
            }
        }
        16 if (1..=60_000).contains(&d) => {
            i64::from(a >= 2 * d && c > 0 && b > c && b <= (a.saturating_sub(d)).min(1920))
        }
        _ => -1,
    }
}

#[cfg(test)]
mod policy_tests {
    use super::policy;
    #[test]
    fn read_order_prefers_manual_then_director_then_speculation() {
        let rank = |priority, deadline| policy(20, priority, deadline, 0, 0, 0);
        assert!(rank(3, 3000) < rank(2, 0));
        assert!(rank(2, 3000) < rank(1, 0));
        assert!(rank(2, 1000) < rank(2, 2000));
        assert_eq!(rank(3, -1), -1);
        assert_eq!(rank(0, 0), -1);
        assert_eq!(rank(1, 1_i64 << 61), -1);
    }
    #[test]
    fn receiver_pcm_and_local_deadline() {
        assert_eq!(policy(14, 500, 1199, 80, 0, 0), 1);
        assert_eq!(policy(14, 500, 1200, 80, 0, 0), 0);
        assert_eq!(policy(15, 1400, 1100, 100, 199_001, 90), 0);
        assert_eq!(policy(15, 1400, 1100, 100, 195_500, 90), 4);
        assert_eq!(policy(16, 4000, 500, 100, 2000, 0), 1);
        assert_eq!(policy(16, 4000, 100, 100, 2000, 0), 0);
    }
    #[test]
    fn measured_acquisition_respects_reserve_thermal_and_tv() {
        for (reserve, expected) in [
            (3999, 0),
            (4000, 1),
            (5999, 1),
            (6000, 2),
            (7999, 2),
            (8000, 3),
            (8999, 3),
            (9000, 3),
            (11999, 3),
            (12000, 3),
        ] {
            assert_eq!(policy(17, reserve, 2000, 1000, 0, 0), expected);
            assert_eq!(
                policy(17, reserve, 2000, 1, 1, 0),
                i64::from(reserve >= 6000)
            );
            assert_eq!(policy(17, reserve, 2000, 0, 0, 3), expected.min(1));
        }
        assert_eq!(policy(19, 3, 12000, 0, 0, 2), 3);
        assert_eq!(policy(19, 3, 12000, 1, 0, 2), 1);
        assert_eq!(policy(19, 3, 11999, 1, 0, 2), 0);
        assert_eq!(policy(19, 3, 12000, 1, 1, 2), 0);
        assert_eq!(policy(19, 3, 12000, 1, 0, 3), 0);
        assert_eq!(policy(19, 3, 12000, 2, 0, 2), 0);
        assert_eq!(policy(18, 8000, 1, 1, 0, 0), 1);
        assert_eq!(policy(18, 8000, 0, 1, 0, 0), 3);
        assert_eq!(policy(18, 8000, 0, 1, 1, 0), 2);
        assert_eq!(policy(18, -1, 0, 1, 0, 0), 2);
        assert_eq!(policy(17, 8000, 2000, 1251, 0, 0), 2);
        assert_eq!(policy(17, 8000, 2000, 1667, 0, 0), 1);
        assert_eq!(policy(17, 8000, 2000, 500, 0, -1), 1);
    }
    #[test]
    fn irreversible_reader_transition() {
        assert_eq!(policy(7, 0, 100, 100, 300, 1), 0);
        assert_eq!(policy(7, 0, 101, 100, 300, 1), 1);
        assert_eq!(policy(8, 1, 2, 2, 101, 102), 0);
        assert_eq!(policy(8, 1, 2, 2, 101, 101), 1);
        for phase in 2..=4 {
            assert_eq!(policy(12, phase, 0, 0, 0, 0), 0);
            assert_eq!(policy(13, phase, 0, 0, 0, 0), 1);
        }
        assert_eq!(policy(9, 3, 90, 101, 80, 0), 1);
        assert_eq!(policy(9, 3, 90, 101, 90, 0), 0);
        assert_eq!(policy(10, 3, 90, 90, 300, 0), 0);
        assert_eq!(policy(10, 3, 90, 90, 300, 1), 1);
        assert_eq!(policy(11, 3, 90, 300, 0, 0), 0);
        assert_eq!(policy(11, 4, 90, 300, 0, 0), 1);
    }
    #[test]
    fn platform_priorities_and_deadlines() {
        assert_eq!(policy(1, 10, 0, 0, 0, 0), 769);
        assert_eq!(policy(2, 0, 1, 0, 2, 3), 2);
        assert_eq!(policy(2, 0, 0, 1, 2, 3), 0);
        assert_eq!(policy(2, 0, 0, 1, 3, 2), 4);
        assert_eq!(policy(3, 5, 1, 2, 500, 0), 1100);
        assert_eq!(policy(4, 699, 0, 1, 1, 0), 0);
        assert_eq!(policy(4, 700, 0, 1, 1, 0), 1);
        assert_eq!(policy(5, 2, 3, 0, 0, 0), 0);
        assert_eq!(policy(6, 8, 10000, 1, 6, 500), 4);
        assert_eq!(policy(6, 8, 3999, 1, 6, 500), 1);
        assert_eq!(policy(6, 8, 10000, 5, 6, 500), 2);
    }
}
