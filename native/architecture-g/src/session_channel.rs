//! Bounded, versioned session-core command admission. In the explicitly
//! selected eligible route this owns scalar reducer state; otherwise it can
//! compare through the diagnostic observer. No platform effects or native
//! queue, and no blocking on a contended registry for user commands.
use crate::session_core::{Effect, Event, SessionCore};
use std::collections::BTreeMap;
use std::sync::Mutex;

pub const VERSION: i32 = 1;
pub const OUT_WORDS: usize = 5;
const MAX_SESSIONS: usize = 8;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Error {
    Invalid,
    Busy,
    Capacity,
    Missing,
    Exhausted,
    Reducer,
}

#[derive(Default)]
struct Registry {
    next: i64,
    sessions: BTreeMap<i64, SessionCore>,
}

#[derive(Default)]
pub struct SessionChannel(Mutex<Registry>);

impl SessionChannel {
    pub fn open(&self, version: i32) -> Result<i64, Error> {
        if version != VERSION {
            return Err(Error::Invalid);
        }
        let mut state = self.0.try_lock().map_err(|_| Error::Busy)?;
        if state.sessions.len() >= MAX_SESSIONS {
            return Err(Error::Capacity);
        }
        let next = state.next.checked_add(1).ok_or(Error::Exhausted)?;
        state.next = next;
        state.sessions.insert(next, SessionCore::default());
        Ok(next)
    }

    pub fn command(
        &self,
        version: i32,
        handle: i64,
        opcode: i32,
        arg: i64,
        request: i64,
    ) -> Result<[i64; OUT_WORDS], Error> {
        if version != VERSION || handle <= 0 || arg < 0 || request < 0 {
            return Err(Error::Invalid);
        }
        let event = match opcode {
            1 if request > 0 => Event::Begin {
                actual: arg as u64,
                request: request as u64,
            },
            2 if request == 0 => Event::Accept { epoch: arg as u64 },
            3 if request == 0 => Event::Cancel { epoch: arg as u64 },
            4 if request == 0 => Event::PublishInstalled { actual: arg as u64 },
            _ => return Err(Error::Invalid),
        };
        let mut state = self.0.try_lock().map_err(|_| Error::Busy)?;
        let core = state.sessions.get_mut(&handle).ok_or(Error::Missing)?;
        let effect = match core.apply(event).map_err(|_| Error::Reducer)? {
            Effect::Began(_) => 1,
            Effect::Accepted => 2,
            Effect::Cancelled => 3,
            Effect::Published => 4,
            Effect::Ignored => 5,
        };
        let snapshot = core.snapshot();
        Ok([
            effect,
            snapshot.epoch as i64,
            snapshot.installed as i64,
            snapshot.pending.map_or(0, |p| p.epoch as i64),
            snapshot.pending.map_or(0, |p| p.request as i64),
        ])
    }

    pub fn control_command(
        &self, version: i32, handle: i64, epoch: i64, sequence: i64, input: [i32; 4],
    ) -> Result<i32, Error> {
        if version != VERSION || handle <= 0 {
            return Err(Error::Invalid);
        }
        let mut state = self.0.try_lock().map_err(|_| Error::Busy)?;
        let session = state.sessions.get_mut(&handle).ok_or(Error::Missing)?;
        session.control(epoch, sequence, input).ok_or(Error::Invalid)
    }

    pub fn seek_command(&self,version:i32,handle:i64,op:i32,target:i64)->Result<[i64;3],Error>{
        if version!=VERSION||handle<=0{return Err(Error::Invalid);}
        let mut state=self.0.try_lock().map_err(|_|Error::Busy)?;
        state.sessions.get_mut(&handle).ok_or(Error::Missing)?.apply_seek(op,target).ok_or(Error::Invalid)
    }

    /// Called only by the bounded background retirement worker after the
    /// immediate nonblocking close could not acquire the registry. No work
    /// or platform callback executes while this mutex is held.
    pub fn retire_after_drain(&self,version:i32,handle:i64)->Result<(),Error>{
        if version!=VERSION||handle<=0{return Err(Error::Invalid);}
        let mut state=self.0.lock().map_err(|_|Error::Busy)?;
        if handle>state.next{return Err(Error::Missing);}
        state.sessions.remove(&handle);
        // Already removed exact monotonic handle is also safely retired.
        Ok(())
    }

    #[cfg(any(target_os = "android", test))]
    pub(crate) fn active_count(&self) -> Option<i64> {
        Some(self.0.try_lock().ok()?.sessions.len() as i64)
    }

    pub fn close(&self, version: i32, handle: i64) -> Result<(), Error> {
        if version != VERSION || handle <= 0 {
            return Err(Error::Invalid);
        }
        let mut state = self.0.try_lock().map_err(|_| Error::Busy)?;
        state
            .sessions
            .remove(&handle)
            .map(|_| ())
            .ok_or(Error::Missing)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn background_retire_is_exact_and_never_retires_replacement(){
        let channel=SessionChannel::default();
        let old=channel.open(VERSION).unwrap();
        assert_eq!(channel.active_count(),Some(1));
        assert_eq!({ let _guard=channel.0.lock().unwrap(); channel.active_count() },None);
        channel.close(VERSION,old).unwrap();
        let current=channel.open(VERSION).unwrap();
        assert_eq!(channel.retire_after_drain(VERSION,old),Ok(()));
        assert!(channel.command(VERSION,current,4,1,0).is_ok());
        assert_eq!(channel.retire_after_drain(VERSION,i64::MAX),Err(Error::Missing));
        assert_eq!(channel.retire_after_drain(VERSION,current),Ok(()));
        assert_eq!(channel.command(VERSION,current,4,1,0),Err(Error::Missing));
        assert_eq!(channel.active_count(),Some(0));
    }

    #[test]
    fn controls_require_the_same_owner_epoch_and_contiguous_sequence() {
        let channel = SessionChannel::default();
        let handle = channel.open(VERSION).unwrap();
        let apply = |epoch, sequence, op| channel.control_command(VERSION, handle, epoch, sequence, [op, 0, 0, 0]);
        assert!(apply(0, 1, 2).is_ok());
        assert_eq!(apply(0, 1, 2), Err(Error::Invalid));
        channel.command(VERSION, handle, 1, 0, 1).unwrap();
        assert_eq!(apply(0, 2, 2), Err(Error::Invalid));
        assert_eq!(apply(1, 3, 2), Err(Error::Invalid));
        assert_eq!(apply(1, 2, 5), Err(Error::Invalid));
        assert!(apply(1, 2, 4).is_ok());
        channel.close(VERSION, handle).unwrap();
        assert_eq!(apply(1, 3, 1), Err(Error::Missing));
    }

    #[test]
    fn capacity_and_stale_handles_never_alias() {
        let channel = SessionChannel::default();
        let handles: Vec<_> = (0..MAX_SESSIONS)
            .map(|_| channel.open(VERSION).unwrap())
            .collect();
        assert_eq!(channel.open(VERSION), Err(Error::Capacity));
        let old = handles[0];
        channel.close(VERSION, old).unwrap();
        let next = channel.open(VERSION).unwrap();
        assert_ne!(old, next);
        assert_eq!(channel.command(VERSION, old, 1, 42, 8), Err(Error::Missing));
        assert_eq!(channel.close(VERSION, old), Err(Error::Missing));
        assert_eq!(
            channel.command(VERSION, next, 1, 42, 8),
            Ok([1, 1, 42, 1, 8])
        );
        assert_eq!(
            channel.command(VERSION, next, 2, 1, 0),
            Ok([2, 1, 42, 0, 0])
        );
    }

    #[test]
    fn version_and_contention_fail_without_mutation() {
        let channel = SessionChannel::default();
        assert_eq!(channel.open(VERSION + 1), Err(Error::Invalid));
        let handle = channel.open(VERSION).unwrap();
        assert_eq!(
            channel.command(VERSION + 1, handle, 1, 3, 4),
            Err(Error::Invalid)
        );
        assert_eq!(
            channel.command(VERSION, handle, 1, 3, 0),
            Err(Error::Invalid)
        );
        let held = channel.0.lock().unwrap();
        assert_eq!(channel.command(VERSION, handle, 1, 3, 4), Err(Error::Busy));
        assert_eq!(channel.close(VERSION, handle), Err(Error::Busy));
        drop(held);
        assert_eq!(
            channel.command(VERSION, handle, 1, 3, 4),
            Ok([1, 1, 3, 1, 4])
        );
    }
}
