//! Bounded FIFO lane decision model. The Android owner retains its condition,
//! monotonic timeout, cancellation, provider work, and exact fallback state.
use std::collections::{BTreeMap, VecDeque};
use std::sync::Mutex;

const MAX_LANES: usize = 32;
const MAX_WAITERS: usize = 16;
const ACTIVE: i32 = 1;
const QUEUED: i32 = 2;
const FULL: i32 = 3;
const CLOSED: i32 = 4;
const READY: i32 = 5;
const WAIT: i32 = 6;
const OK: i32 = 7;

struct Lane {
    max_waiters: usize,
    last_ticket: i64,
    active: Option<i64>,
    queued: VecDeque<i64>,
    closed: bool,
}
impl Lane {
    fn new(max_waiters: usize) -> Self {
        Self { max_waiters, last_ticket: 0, active: None, queued: VecDeque::new(), closed: false }
    }
    fn event(&mut self, op: i32, ticket: i64) -> Option<i32> {
        if op == 6 {
            if ticket != 0 { return None; }
            self.closed = true;
            return Some(OK);
        }
        if ticket <= 0 { return None; }
        match op {
            1 => {
                if ticket <= self.last_ticket { return None; }
                if self.closed { return Some(CLOSED); }
                if self.active.is_none() && self.queued.is_empty() {
                    self.active = Some(ticket);
                    self.last_ticket = ticket;
                    Some(ACTIVE)
                } else if self.queued.len() < self.max_waiters {
                    self.queued.push_back(ticket);
                    self.last_ticket = ticket;
                    Some(QUEUED)
                } else { Some(FULL) }
            },
            // Atomically test and claim the head. No separate grant can
            // race a timeout, closure, or retirement between JNI calls.
            7 => {
                if !self.queued.contains(&ticket) { return None; }
                if self.closed { return Some(CLOSED); }
                if self.active.is_some() || self.queued.front() != Some(&ticket) {
                    return Some(WAIT);
                }
                self.queued.pop_front();
                self.active = Some(ticket);
                Some(ACTIVE)
            },
            2 => {
                if !self.queued.contains(&ticket) { return None; }
                if self.closed { return Some(CLOSED); }
                if self.active.is_none() && self.queued.front() == Some(&ticket) { Some(READY) }
                else { Some(WAIT) }
            },
            3 => {
                if self.closed || self.active.is_some() || self.queued.front() != Some(&ticket) { return None; }
                self.queued.pop_front();
                self.active = Some(ticket);
                Some(ACTIVE)
            },
            4 => {
                let index = self.queued.iter().position(|&id| id == ticket)?;
                self.queued.remove(index);
                Some(OK)
            },
            5 => {
                if self.active != Some(ticket) { return None; }
                self.active = None;
                Some(OK)
            },
            _ => None,
        }
    }
}

#[derive(Default)]
struct Registry { next: i64, lanes: BTreeMap<i64, Lane> }
#[derive(Default)]
pub struct LaneChannel(Mutex<Registry>);
impl LaneChannel {
    #[cfg(any(target_os = "android", test))]
    pub(crate) fn active_count(&self) -> Option<i64> {
        Some(self.0.try_lock().ok()?.lanes.len() as i64)
    }

    pub fn open(&self, max_waiters: i32) -> Option<i64> {
        let max_waiters = usize::try_from(max_waiters).ok()?;
        if max_waiters > MAX_WAITERS { return None; }
        let mut registry = self.0.try_lock().ok()?;
        if registry.lanes.len() >= MAX_LANES { return None; }
        let id = registry.next.checked_add(1)?;
        registry.next = id;
        registry.lanes.insert(id, Lane::new(max_waiters));
        Some(id)
    }
    pub fn event(&self, handle: i64, op: i32, ticket: i64) -> Option<i32> {
        self.0.try_lock().ok()?.lanes.get_mut(&handle)?.event(op, ticket)
    }
    /// Retires model only. The owner must retain real active work and waiters
    /// until their actual close/cancellation receipts (or abandon on mismatch).
    pub fn retire(&self, handle: i64) -> bool {
        self.0.lock().ok().is_some_and(|mut r| r.lanes.remove(&handle).is_some())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fifo_head_cancel_and_rejected_operations_preserve_state() {
        let mut lane = Lane::new(2);
        assert_eq!(lane.event(1, 1), Some(ACTIVE));
        assert_eq!(lane.event(1, 2), Some(QUEUED));
        assert_eq!(lane.event(1, 3), Some(QUEUED));
        assert_eq!(lane.event(1, 4), Some(FULL));
        assert_eq!(lane.event(1, 2), None);
        assert_eq!(lane.event(3, 2), None);
        assert_eq!(lane.event(5, 3), None);
        assert_eq!(lane.event(2, 2), Some(WAIT));
        assert_eq!(lane.event(5, 1), Some(OK));
        assert_eq!(lane.event(2, 2), Some(READY));
        assert_eq!(lane.event(2, 3), Some(WAIT));
        assert_eq!(lane.event(3, 3), None);
        assert_eq!(lane.event(4, 2), Some(OK));
        assert_eq!(lane.event(2, 2), None);
        assert_eq!(lane.event(1, 5), Some(QUEUED));
        assert_eq!(lane.event(2, 3), Some(READY));
        assert_eq!(lane.event(3, 3), Some(ACTIVE));
        assert_eq!(lane.event(4, 3), None);
        assert_eq!(lane.event(2, 5), Some(WAIT));
        assert_eq!(lane.event(5, 3), Some(OK));
        assert_eq!(lane.event(3, 5), Some(ACTIVE));
        assert_eq!(lane.event(5, 5), Some(OK));
        assert_eq!(lane.event(1, 6), Some(ACTIVE));
    }

    #[test]
    fn close_wakes_waiters_without_releasing_active_and_is_idempotent() {
        let mut lane = Lane::new(1);
        assert_eq!(lane.event(1, 1), Some(ACTIVE));
        assert_eq!(lane.event(1, 2), Some(QUEUED));
        assert_eq!(lane.event(6, 1), None);
        assert_eq!(lane.event(2, 2), Some(WAIT));
        assert_eq!(lane.event(6, 0), Some(OK));
        assert_eq!(lane.event(6, 0), Some(OK));
        assert_eq!(lane.event(2, 2), Some(CLOSED));
        assert_eq!(lane.event(1, 3), Some(CLOSED));
        assert_eq!(lane.event(3, 2), None);
        assert_eq!(lane.event(4, 2), Some(OK));
        assert_eq!(lane.event(5, 1), Some(OK));
        assert_eq!(lane.event(5, 1), None);
        assert!(lane.active.is_none() && lane.queued.is_empty());
    }

    #[test]
    fn atomic_claim_preserves_order_and_rejects_stale_and_closed_tickets() {
        let mut lane = Lane::new(2);
        assert_eq!(lane.event(1, 1), Some(ACTIVE));
        assert_eq!(lane.event(1, 2), Some(QUEUED));
        assert_eq!(lane.event(1, 3), Some(QUEUED));
        assert_eq!(lane.event(7, 2), Some(WAIT));
        assert_eq!(lane.event(5, 1), Some(OK));
        assert_eq!(lane.event(7, 3), Some(WAIT));
        assert_eq!(lane.event(7, 2), Some(ACTIVE));
        assert_eq!(lane.event(7, 2), None);
        assert_eq!(lane.event(6, 0), Some(OK));
        assert_eq!(lane.event(5, 2), Some(OK));
        assert_eq!(lane.event(7, 3), Some(CLOSED));
        assert_eq!(lane.event(4, 3), Some(OK));
        assert_eq!(lane.event(7, 3), None);
    }

    #[test]
    fn exact_registry_bound_retirement_and_zero_waiters() {
        let channel = LaneChannel::default();
        assert_eq!(channel.active_count(),Some(0));
        assert_eq!(channel.open(-1), None);
        assert_eq!(channel.open(17), None);
        let handles: Vec<i64> = (0..MAX_LANES).map(|_| channel.open(0).unwrap()).collect();
        assert_eq!(channel.open(0), None);
        let first = handles[0];
        assert_eq!(channel.event(first, 1, 1), Some(ACTIVE));
        assert_eq!(channel.event(first, 1, 2), Some(FULL));
        assert!(channel.retire(first));
        assert!(!channel.retire(first));
        assert_eq!(channel.event(first, 5, 1), None);
        let replacement = channel.open(0).unwrap();
        assert!(replacement > *handles.last().unwrap());
        assert_eq!(channel.event(replacement, 5, 1), None);
        assert_eq!(channel.event(replacement, 1, 1), Some(ACTIVE));
    }
}
