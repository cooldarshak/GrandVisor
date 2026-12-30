//! Bounded native execution for conversion controls and clear atlas media jobs.
use crate::{atlas_job, convert_fixed_batch};
use std::cell::UnsafeCell;
use std::sync::{Arc,Condvar,Mutex};
use std::sync::atomic::{AtomicUsize,Ordering};
static NEXT_TOKEN:AtomicUsize=AtomicUsize::new(1);

// Owned by the JNI registry. UnsafeCell makes external, scoped Java writes
// explicit; this type never creates a Rust reference to the external bytes.
pub struct BridgeBuffer { bytes:Vec<UnsafeCell<u8>> }
impl BridgeBuffer {
    pub fn new(capacity:usize)->Option<Self> {
        if !(1..=MAX_BUFFER).contains(&capacity){return None;}
        let mut bytes=Vec::new();
        bytes.try_reserve_exact(capacity).ok()?;
        bytes.resize_with(capacity,||UnsafeCell::new(0));
        Some(Self{bytes})
    }
    pub fn capacity(&self)->usize{self.bytes.len()}
    pub fn address(&self)->*mut u8{self.bytes.as_ptr().cast::<u8>().cast_mut()}
}
use std::thread::{self,JoinHandle};
use std::time::{Duration,Instant};

pub const INVALID:i64=-1;
pub const STALE:i64=-2;
pub const PANIC:i64=-3;
pub const BACKPRESSURE:i64=-4;
pub const DEADLINE:i64=-5;
pub const CLOSED:i64=-6;
pub const OUTPUT_CAPACITY:i64=-7;
const MAX_BUFFER:usize=crate::bmff::MAX_ATLAS_BYTES;
const MAX_BUDGET:usize=192*1024*1024;
const WORKER_STACK:usize=512*1024;

// Android platform FFI is confined to the existing audited bridge.
// Host tests retain the same scope API without linking Android libraries.
#[cfg(target_os = "android")]
pub(crate) use crate::jni_bridge::NativeTrace;
#[cfg(not(target_os = "android"))]
pub(crate) struct NativeTrace;
#[cfg(not(target_os = "android"))]
impl NativeTrace {
    pub(crate) fn begin(_name: &'static std::ffi::CStr) -> Self { Self }
}
#[cfg(not(target_os = "android"))]
impl Drop for NativeTrace {
    fn drop(&mut self) {}
}
const OVERHEAD_RESERVE:usize=64*1024;

#[derive(Clone,Copy,Debug)]
pub struct Budget {
    pub slots:usize,
    pub input:usize,
    pub output:usize,
    pub ceiling:usize,
}
impl Budget {
    /// Includes native payload buffers, two private JVM bridge buffers,
    /// worker stack reservation and conservative control overhead.
    pub fn reserved(self)->Option<usize> { self.reserved_with_bridge(true) }
    pub fn reserved_atlas(self)->Option<usize> { self.reserved_with_bridge(false) }
    /// Full compact atlas admission, including worker scratch. Checked in
    /// native code independently of the Android-side headroom forecast.
    pub fn atlas_required(self)->Option<usize> {
        let required=self.reserved_atlas()?.checked_add(
            atlas_job::workspace_reserve(self.input,self.output)?)?;
        (required<=self.ceiling).then_some(required)
    }
    fn reserved_with_bridge(self, bridge:bool)->Option<usize> {
        if !(2..=8).contains(&self.slots) ||
            !(1..=MAX_BUFFER).contains(&self.input) ||
            !(1..=MAX_BUFFER).contains(&self.output) ||
            self.ceiling>MAX_BUDGET {return None;}
        let bytes=(self.input.checked_add(self.output)?).checked_mul(self.slots+usize::from(bridge))?
            .checked_add(WORKER_STACK+OVERHEAD_RESERVE)?;
        (bytes<=self.ceiling).then_some(bytes)
    }
}
struct Buffers { input:Vec<u8>,output:Vec<u8> }
impl Buffers {
    fn new(budget:Budget)->Option<Self> {
        Some(Self{input:buffer(budget.input)?,output:buffer(budget.output)?})
    }
}
fn buffer(capacity:usize)->Option<Vec<u8>> {
    let mut out=Vec::new();
    out.try_reserve_exact(capacity).ok()?;
    out.resize(capacity,0);
    Some(out)
}
#[derive(Clone,Copy,Debug,PartialEq,Eq)]
enum Stage { Free,Filling,Queued,Running,Ready,Reading,Copying,ReleasePending,Failed }
#[derive(Clone, Copy)]
enum Command {
    Convert { prefix: usize, count: usize },
    ClearAtlas,
    ClearAtlasOwned,
}
#[derive(Clone,Copy)]
struct Work {
    token:i64,generation:i64,len:usize,command:Command,
    foreground:bool,deadline:Instant,
}
struct Slot {
    buffers:Option<Buffers>,
    stage:Stage,
    work:Option<Work>,
    result:i64,
    running_bytes:usize,
    small_owned_jobs:u8,
    retire_on_recycle:bool,
}
impl Slot {
    /// The completed worker no longer reads its input. Retire a sustained
    /// oversized allocation without copying it, touching the output, or
    /// changing the admitted job limits. Do not react to one small segment.
    fn observe_owned_input(&mut self, used:usize, successful:bool) {
        let buffers=self.buffers.as_mut().expect("completed buffers");
        let capacity=buffers.input.capacity();
        if successful && capacity>=1024*1024 && used<=capacity/2 {
            self.small_owned_jobs=self.small_owned_jobs.saturating_add(1);
            if self.small_owned_jobs>=8 {
                buffers.input=Vec::new();
                self.small_owned_jobs=0;
            }
        } else {
            self.small_owned_jobs=0;
        }
    }
    fn recycle(&mut self) {
        debug_assert!(self.buffers.is_some());
        if self.work.is_some_and(|w|matches!(w.command,Command::ClearAtlasOwned)) {
            self.buffers.as_mut().expect("owned buffers").output=Vec::new();
        }
        if self.retire_on_recycle {
            self.buffers=None;
            self.small_owned_jobs=0;
            self.retire_on_recycle=false;
        }
        self.stage=Stage::Free;
        self.work=None;
        self.result=0;
    }
}
struct State {
    slots:Vec<Slot>,
    generation:i64,
    closed:bool,
    compact_atlas:bool,
    // Coalesced pressure/pause command. The worker, not the caller,
    // retires parser state only at a safe job boundary.
    trim_workspace:bool,
    // Some only at a worker boundary. None while mutable parser work is
    // in-flight; never pretend an unobserved allocation is zero.
    known_workspace_capacity:Option<usize>,
    payload_allocations:u64,
    peak_pairs:usize,
    copied_input:u64,
    copied_output:u64,
    last_admitted_input:usize,
}
impl State {
    fn payload_capacity(&self)->usize {
        self.slots.iter().map(|slot|slot.buffers.as_ref().map_or(slot.running_bytes,
            |b| b.input.capacity()+b.output.capacity())).sum()
    }
    // Choose the smallest backing that fits real admitted demand. Never
    // replace a usable warm slot just because another slot appears first.
    fn free_slot_for(&self, input:usize, output:usize)->Option<usize> {
        self.slots.iter().enumerate().filter(|(_,slot)|slot.stage==Stage::Free)
            .min_by_key(|(_,slot)| {
                let (a,b)=slot.buffers.as_ref().map_or((0,0), |b|(b.input.capacity(),b.output.capacity()));
                let fits=a>=input && b>=output;
                // If none fits, reuse an existing slot rather than retaining
                // two allocations; insufficient backing is retired before growth.
                (!fits, if fits {a.saturating_add(b)} else {usize::MAX-a.saturating_add(b)})
            }).map(|(index,_)|index)
    }
    fn owned_running(&self)->usize {
        self.slots.iter().filter(|slot|slot.stage==Stage::Running &&
            slot.work.is_some_and(|w|matches!(w.command,Command::ClearAtlasOwned))).count()
    }
    fn index(&self, token:i64)->Option<usize> {
        if token<=0{return None;}
        self.slots.iter().position(|s|s.work.is_some_and(|w|w.token==token))
    }
    fn next(&self)->Option<usize> {
        self.slots.iter().enumerate().filter(|(_,s)|s.stage==Stage::Queued)
            .min_by_key(|(_,s)|{
                let w=s.work.expect("queued work");
                (!w.foreground,w.deadline,w.token)
            }).map(|(i,_)|i)
    }
}
// Worker wakeup and completion are independent predicates; a waiter must
// never consume a notification intended for the sole submission worker.
type Shared=Arc<(Mutex<State>,Condvar,Condvar)>;
#[cfg(any(target_os="android",test))]
pub(crate) struct CompletionWaiter(Shared);
#[cfg(any(target_os="android",test))]
impl CompletionWaiter {
    pub(crate) fn await_result(&self, token:i64, wait_ms:u64)->i64 {
        if !(1..=100).contains(&wait_ms) {return INVALID;}
        let Some(until)=Instant::now().checked_add(Duration::from_millis(wait_ms)) else{return INVALID;};
        let mut state=self.0.0.lock().expect("engine mutex");
        loop {
            let status=Engine::acquire_locked(&mut state,token);
            if status!=0{return status;}
            let remaining=until.saturating_duration_since(Instant::now());
            if remaining.is_zero(){return 0;}
            let (next,_)=self.0.2.wait_timeout(state,remaining).expect("completion condvar");
            state=next;
        }
    }
}

/// Single reusable worker, deliberately conservative until target-device
/// measurements justify additional workers. No JNI references cross this boundary.
pub struct Engine {
    shared:Shared,
    worker:Option<JoinHandle<()>>,
    budget:Budget,
    reserved_bytes:usize,
}
impl Engine {
    pub fn new(budget:Budget)->Option<Self> {
        Self::new_reserved(budget, budget.reserved()?, false)
    }
    // Clear atlas JNI transfers directly to/from the owned slot, not the
    // separate G-A bridge. Keep the same queue, lease and workspace bounds.
    pub fn new_atlas(budget:Budget)->Option<Self> {
        Self::new_reserved(budget, budget.reserved_atlas()?, true)
    }
    fn new_reserved(budget:Budget,reserved_bytes:usize,compact_atlas:bool)->Option<Self> {
        let mut slots=Vec::new();
        slots.try_reserve_exact(budget.slots).ok()?;
        // Reserve all logical slots, but leave every compact slot unmaterialized
        // until actual work is admitted. Owned jobs never need a fixed output.
        for _ in 0..budget.slots {
            let buffers=if compact_atlas {None} else {Some(Buffers::new(budget)?)};
            slots.push(Slot{buffers,stage:Stage::Free,work:None,result:0,running_bytes:0,small_owned_jobs:0,retire_on_recycle:false});
        }
        let initial_pairs=if compact_atlas {0} else {budget.slots};
        let shared=Arc::new((Mutex::new(State{slots,generation:1,closed:false,compact_atlas,trim_workspace:false,
            known_workspace_capacity:Some(0),payload_allocations:initial_pairs as u64,peak_pairs:initial_pairs,copied_input:0,copied_output:0,last_admitted_input:0}),Condvar::new(),Condvar::new()));
        let cloned=Arc::clone(&shared);
        let worker=thread::Builder::new().name("pitwall-native-stitch".into())
            .stack_size(WORKER_STACK).spawn(move || run_worker(cloned,budget.output)).ok()?;
        Some(Self{shared,worker:Some(worker),budget,reserved_bytes})
    }
    pub fn generation(&self)->i64 {
        let state=self.shared.0.lock().expect("engine mutex");
        if state.closed {CLOSED} else {state.generation}
    }
    pub fn reserved(&self)->usize {self.reserved_bytes}
    pub fn owned_running(&self)->usize {
        let s=self.shared.0.lock().expect("engine mutex");
        s.owned_running()
    }
    /// Materialized payload capacity. During owned Running jobs this is a
    /// lower bound: dynamic output is counted at Ready, and until then remains
    /// charged as future commitment. Excludes parser scratch and residency.
    pub fn allocated_payload_bytes(&self)->usize {
        let s=self.shared.0.lock().expect("engine mutex");
        s.payload_capacity()
    }
    /// Outstanding ceiling not already materialized in slots or bridge. The
    /// OS headroom sample already reflects resident allocations; reserve only
    /// future commitments when another native owner requests new capacity.
    pub fn future_commitment(&self, bridge_bytes:usize)->usize {
        self.future_from_capacity(self.allocated_payload_bytes(), bridge_bytes)
    }
    fn future_from_capacity(&self,payload:usize,bridge_bytes:usize)->usize {
        // The ceiling is a device admission limit, not a planned allocation.
        // Count only actual slot/bridge/stack reservations and bounded scratch.
        // Keep the conservative workspace forecast until physical residence
        // and simultaneous ownership are established; known capacity is
        // diagnostic, not extra headroom.
        let workspace=atlas_job::workspace_reserve(self.budget.input,self.budget.output)
            .unwrap_or(self.budget.ceiling);
        self.reserved_bytes.saturating_add(workspace).min(self.budget.ceiling)
            .saturating_sub(payload.saturating_add(bridge_bytes))
    }
    /// One mutex sample, unlike separate JNI calls that could observe
    /// different phases of an output moving between worker and publication.
    pub fn memory_snapshot(&self,bridge_bytes:usize)->[u64;11] {
        let s=self.shared.0.lock().expect("engine mutex");
        let payload=s.payload_capacity();
        [self.reserved_bytes as u64,payload as u64,bridge_bytes as u64,
         s.payload_allocations,(s.peak_pairs*(self.budget.input+self.budget.output)) as u64,
         s.copied_input,s.copied_output,self.future_from_capacity(payload,bridge_bytes) as u64,
         s.owned_running() as u64,s.known_workspace_capacity.unwrap_or(0) as u64,
         u64::from(s.known_workspace_capacity.is_some())]
    }
    /// Counts payload-pair allocations and exact bytes passed across the slot
    /// boundary, not allocator-global or resident-page estimates.
    pub fn payload_stats(&self)->[u64;4] {
        let s=self.shared.0.lock().expect("engine mutex");
        [s.payload_allocations,(s.peak_pairs*(self.budget.input+self.budget.output)) as u64,
            s.copied_input,s.copied_output]
    }
    /// Pressure or pause retires every idle compact pair. In-flight slots
    /// keep their bytes until recycled, then retire rather than stay warm.
    pub fn trim_idle_payload(&self)->usize {
        let mut s=self.shared.0.lock().expect("engine mutex");
        if !s.compact_atlas { return 0; }
        let mut bytes=0;
        for slot in &mut s.slots {
            if slot.stage==Stage::Free {
                if let Some(b)=slot.buffers.take() {bytes+=b.input.capacity()+b.output.capacity();}
                slot.small_owned_jobs=0;
            } else {
                slot.retire_on_recycle=true;
            }
        }
        // Wake a sleeping worker too. The returned byte count remains
        // strictly the synchronous slot capacity; workspace is asynchronous.
        s.trim_workspace=true;
        self.shared.1.notify_one();
        bytes
    }
    /// Keep one warm free pair; never touch a queued, running or leased slot.
    fn trim_free_spares(state:&mut State) {
        if !state.compact_atlas {return;}
        let target=state.last_admitted_input;
        let warm=state.slots.iter().enumerate().filter_map(|(i,slot)| {
            if slot.stage!=Stage::Free{return None;}
            let b=slot.buffers.as_ref()?;
            let a=b.input.capacity();
            let total=a.saturating_add(b.output.capacity());
            if total==0{return None;}
            // Prefer the smallest sufficient capacity for the most recent
            // actual request; if none fits, keep the largest useful input.
            let key=(a<target, if a>=target {total} else {usize::MAX-a},total);
            Some((i,key))
        }).min_by_key(|(_,key)|*key).map(|(i,_)|i);
        for (i,slot) in state.slots.iter_mut().enumerate() {
            if slot.stage==Stage::Free && Some(i)!=warm {
                slot.buffers=None;slot.small_owned_jobs=0;
            }
        }
    }
    /// Caller derives deadline from media buffer slack. Speculative work
    /// cannot consume the final free slot; foreground wins among queued work.
    pub fn submit(&self,generation:i64,source:&[u8],prefix:usize,count:usize,
                  foreground:bool,slack_ms:u64)->i64 {
        if !(1..=4).contains(&prefix) || !(1..=64).contains(&count) ||
            source.len() > crate::annex_b::MAX_BYTES || !source.len().is_multiple_of(count) {
            return INVALID;
        }
        self.enqueue(generation, source, Command::Convert { prefix, count }, foreground, slack_ms)
    }
    /// Clear CMAF jobs require extra parser/rewrite headroom. Run with the same
    /// single worker, lease, queue priority, deadline and generation checks.
    pub fn submit_clear_atlas(&self, generation: i64, source: &[u8],
                              foreground: bool, slack_ms: u64) -> i64 {
        self.submit_clear_atlas_with(generation, source.len(), foreground, slack_ms, |dst| {
            dst.copy_from_slice(source); true
        })
    }
    pub fn submit_clear_atlas_with(&self, generation:i64, len:usize, foreground:bool,
                                    slack_ms:u64, fill:impl FnOnce(&mut [u8])->bool)->i64 {
        let remaining = self.budget.ceiling - self.reserved();
        if atlas_job::workspace_reserve(self.budget.input, self.budget.output)
            .is_none_or(|additional| additional > remaining) {
            return BACKPRESSURE;
        }
        self.enqueue_with(generation, len, Command::ClearAtlas, foreground, slack_ms, fill)
    }
    pub fn submit_clear_atlas_owned_with(&self,generation:i64,len:usize,foreground:bool,
                                          slack_ms:u64,fill:impl FnOnce(&mut [u8])->bool)->i64 {
        let remaining=self.budget.ceiling-self.reserved();
        if atlas_job::workspace_reserve(self.budget.input,self.budget.output)
            .is_none_or(|additional|additional>remaining) {return BACKPRESSURE;}
        self.enqueue_with(generation,len,Command::ClearAtlasOwned,foreground,slack_ms,fill)
    }
    fn enqueue(&self, generation: i64, source: &[u8], command: Command,
               foreground: bool, slack_ms: u64) -> i64 {
        self.enqueue_with(generation,source.len(),command,foreground,slack_ms,|dst|{
            dst.copy_from_slice(source); true
        })
    }
    fn enqueue_with(&self,generation:i64,len:usize,command:Command,foreground:bool,
                    slack_ms:u64,fill:impl FnOnce(&mut [u8])->bool)->i64 {
        if len == 0 || len > self.budget.input || !(1..=60_000).contains(&slack_ms) {
            return INVALID;
        }
        let Some(deadline)=Instant::now().checked_add(Duration::from_millis(slack_ms)) else {return INVALID;};
        let lock_wait=NativeTrace::begin(c"PitwallNativeSubmitLockWait");
        let mut s=self.shared.0.lock().expect("engine mutex");
        drop(lock_wait);
        let _lock_hold=NativeTrace::begin(c"PitwallNativeSubmitLockHold");
        if s.closed {return CLOSED;}
        if generation!=s.generation {return STALE;}
        let owned=matches!(command,Command::ClearAtlasOwned);
        if owned && !s.compact_atlas {return INVALID;}
        let free=s.slots.iter().filter(|slot|slot.stage==Stage::Free).count();
        if free==0 || (!foreground && free<2) {return BACKPRESSURE;}
        let required_input=if owned {len} else {self.budget.input};
        let required_output=if owned {0} else {self.budget.output};
        let Some(index)=s.free_slot_for(required_input,required_output) else {return BACKPRESSURE;};
        if Instant::now()>=deadline {return DEADLINE;}
        let Ok(raw)=NEXT_TOKEN.fetch_update(Ordering::Relaxed,Ordering::Relaxed,
            |v|v.checked_add(1).filter(|next|i64::try_from(*next).is_ok())) else {return INVALID;};
        let token=i64::try_from(raw).expect("checked token");
        let compact=s.compact_atlas;
        let slot=&mut s.slots[index];
        // Reserve: Filling excludes reuse, dispatch, release and seek recycling.
        // The whole logical slot remains charged until commit or abort.
        slot.work=Some(Work{token,generation,len,command,foreground,deadline});
        slot.stage=Stage::Filling;
        let materializing=slot.buffers.is_none();
        let mut buffers=slot.buffers.take().unwrap_or_else(||Buffers{input:Vec::new(),output:Vec::new()});
        // Count only backing guaranteed to survive private growth. Missing
        // capacity stays in future_commitment until allocation is complete.
        let grow=buffers.input.capacity()<required_input;
        slot.running_bytes=if grow {0} else {buffers.input.capacity()};
        if !owned {slot.running_bytes+=buffers.output.capacity();}
        drop(s);
        drop(_lock_hold);
        let prepared=std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let _private=NativeTrace::begin(if foreground {c"PitwallNativeForegroundFill"} else {c"PitwallNativeSpeculativeFill"});
            if owned {buffers.output=Vec::new();}
            if grow {
                buffers.input=Vec::new();
                buffers.input=buffer(required_input).ok_or(BACKPRESSURE)?;
            } else {
                buffers.input.resize(required_input,0);
            }
            if !owned && buffers.output.len()!=required_output {
                buffers.output=buffer(required_output).ok_or(BACKPRESSURE)?;
            }
            // Publish capacity only. The worker cannot observe unfilled data.
            {
                let mut s=self.shared.0.lock().expect("engine mutex");
                let slot=&mut s.slots[index];
                slot.running_bytes=buffers.input.capacity()+buffers.output.capacity();
                if materializing {s.payload_allocations=s.payload_allocations.saturating_add(1);}
                let pairs=s.slots.iter().filter(|slot|slot.buffers.is_some() || slot.running_bytes>0).count();
                s.peak_pairs=s.peak_pairs.max(pairs);
                if s.closed {return Err(CLOSED);}
                if generation!=s.generation {return Err(STALE);}
                if s.slots[index].retire_on_recycle {return Err(BACKPRESSURE);}
            }
            if Instant::now()>=deadline {return Err(DEADLINE);}
            let _copy=NativeTrace::begin(c"PitwallNativeInputFill");
            if fill(&mut buffers.input[..len]) {Ok(())} else {Err(INVALID)}
        })).unwrap_or(Err(PANIC));
        let wait=NativeTrace::begin(c"PitwallNativePublishWait");
        let mut s=self.shared.0.lock().expect("engine mutex");
        drop(wait);
        let hold=NativeTrace::begin(c"PitwallNativePublishHold");
        let rejected=if s.closed {Some(CLOSED)}
            else if generation!=s.generation {Some(STALE)}
            else if s.slots[index].retire_on_recycle {Some(BACKPRESSURE)}
            else if Instant::now()>=deadline {Some(DEADLINE)} else {prepared.err()};
        let slot=&mut s.slots[index];
        debug_assert!(slot.stage==Stage::Filling && slot.work.is_some_and(|w|w.token==token));
        if let Some(code)=rejected {
            drop(s);
            drop(hold);
            let wipe=NativeTrace::begin(c"PitwallNativeSubmissionAbort");
            buffers.input.fill(0);
            let retained=if compact {drop(buffers);None} else {Some(buffers)};
            drop(wipe);
            // Abort only after disposing the private backing. No intervening
            // generation can take a Filling slot, even while the wipe runs.
            let mut s=self.shared.0.lock().expect("engine mutex");
            let slot=&mut s.slots[index];
            slot.buffers=retained;
            slot.running_bytes=0;
            slot.small_owned_jobs=0;
            slot.retire_on_recycle=false;
            slot.stage=Stage::Free;
            slot.work=None;
            drop(s);
            self.shared.2.notify_all();
            return code;
        }
        // Commit: generation, pressure and absolute deadline checked above.
        slot.running_bytes=0;
        slot.buffers=Some(buffers);
        slot.stage=Stage::Queued;
        s.last_admitted_input=required_input;
        s.copied_input=s.copied_input.saturating_add(len as u64);
        drop(s);
        drop(hold);
        let _notify=NativeTrace::begin(c"PitwallNativeSubmitNotify");
        self.shared.1.notify_one();
        token
    }
    /// Pending=0; positive length grants the sole read lease. The caller must
    /// release READY/FAILED results, including stale acquired reads after seek.
    pub fn acquire(&self,token:i64)->i64 {
        let mut s=self.shared.0.lock().expect("engine mutex");
        Self::acquire_locked(&mut s,token)
    }
    #[cfg(any(target_os="android",test))]
    pub(crate) fn completion_waiter(&self)->CompletionWaiter {
        CompletionWaiter(Arc::clone(&self.shared))
    }
    fn acquire_locked(s:&mut State,token:i64)->i64 {
        if s.closed {return CLOSED;}
        let Some(i)=s.index(token) else {return STALE;};
        if s.slots[i].work.expect("active slot").generation!=s.generation {return STALE;}
        let slot=&mut s.slots[i];
        match slot.stage {
            Stage::Filling|Stage::Queued|Stage::Running=>0,
            Stage::Ready=>{slot.stage=Stage::Reading;slot.result},
            Stage::Failed=>slot.result,
            Stage::Reading|Stage::Copying|Stage::ReleasePending=>INVALID,
            Stage::Free=>STALE,
        }
    }
    pub fn copy(&self,token:i64,offset:usize,destination:&mut [u8])->i64 {
        self.read_with(token,offset,destination.len(),|src|{destination.copy_from_slice(src);true})
    }
    pub fn read_with(&self,token:i64,offset:usize,count:usize,read:impl FnOnce(&[u8])->bool)->i64 {
        let mut s=self.shared.0.lock().expect("engine mutex");
        if s.closed{return CLOSED;}
        let Some(i)=s.index(token) else {return STALE;};
        let slot=&s.slots[i];
        if slot.work.expect("active slot").generation!=s.generation{return STALE;}
        if slot.stage!=Stage::Reading || count==0{return INVALID;}
        let len=slot.result as usize;
        if offset>len || count>len-offset{return INVALID;}
        if slot.buffers.as_ref().is_none_or(|b|b.output.len()<offset+count) {return INVALID;}
        // A synchronous copy exclusively pins this exact lease. A concurrent
        // release records intent; its slot cannot recycle until the copy exits.
        let slot=&mut s.slots[i];
        let buffers=slot.buffers.take().expect("read buffers");
        slot.running_bytes=buffers.input.capacity()+buffers.output.capacity();
        slot.stage=Stage::Copying;
        drop(s);
        let copied=std::panic::catch_unwind(std::panic::AssertUnwindSafe(||{
            let _copy=NativeTrace::begin(c"PitwallNativeReadCopy");
            read(&buffers.output[offset..offset+count])
        }));
        let mut s=self.shared.0.lock().expect("engine mutex");
        let closed=s.closed;
        let generation=s.generation;
        let slot=&mut s.slots[i];
        let stale=slot.work.is_none_or(|w|w.token!=token || w.generation!=generation);
        slot.running_bytes=0;
        slot.buffers=Some(buffers);
        if slot.stage==Stage::ReleasePending {
            slot.recycle();
            Self::trim_free_spares(&mut s);
        } else {slot.stage=Stage::Reading;}
        let status=match copied {
            Ok(true)=>{s.copied_output=s.copied_output.saturating_add(count as u64);count as i64},
            Ok(false)=>INVALID,
            Err(_)=>PANIC,
        };
        drop(s);
        self.shared.2.notify_all();
        if closed {CLOSED} else if stale {STALE} else {status}
    }
    // Two-phase handoff: inspect capacity, reserve the destination arena,
    // then recheck the exact reading lease and dimensions before transfer.
    pub fn owned_output_dimensions(&self,token:i64,offset:usize,size:usize)->Option<(usize,usize)> {
        let s=self.shared.0.lock().ok()?;
        let slot=&s.slots[s.index(token)?];
        let w=slot.work?;
        if s.closed || w.generation!=s.generation || slot.stage!=Stage::Reading ||
            !matches!(w.command,Command::ClearAtlasOwned) {return None;}
        let output=&slot.buffers.as_ref()?.output;
        let len=usize::try_from(slot.result).ok()?;
        if size==0 || offset.checked_add(size)?!=len || output.len()!=len {return None;}
        Some((output.capacity(),len))
    }
    pub fn take_owned_output(&self,token:i64,capacity:usize,len:usize)->Option<Vec<u8>> {
        let mut s=self.shared.0.lock().ok()?;
        let i=s.index(token)?;
        let w=s.slots[i].work?;
        if s.closed || w.generation!=s.generation || s.slots[i].stage!=Stage::Reading ||
            !matches!(w.command,Command::ClearAtlasOwned) {return None;}
        let output=&mut s.slots[i].buffers.as_mut()?.output;
        if output.capacity()!=capacity || output.len()!=len {return None;}
        Some(std::mem::take(output))
    }
    pub fn release(&self,token:i64)->i64 {
        let mut s=self.shared.0.lock().expect("engine mutex");
        if s.closed{return CLOSED;}
        let Some(i)=s.index(token) else {return STALE;};
        let slot=&mut s.slots[i];
        if slot.stage==Stage::Copying {slot.stage=Stage::ReleasePending;return 1;}
        if !matches!(slot.stage,Stage::Reading|Stage::Ready|Stage::Failed) {return INVALID;}
        slot.recycle();
        Self::trim_free_spares(&mut s);
        self.shared.2.notify_all();
        1
    }
    /// Invalidate pending/ready old results; running work can finish only
    /// into its still-owned buffers and is discarded; reading slots stay
    /// reserved until release. No stale publication or pointer recycling.
    pub fn seek(&self)->i64 {
        let mut s=self.shared.0.lock().expect("engine mutex");
        if s.closed{return CLOSED;}
        let Some(generation)=s.generation.checked_add(1) else {return INVALID;};
        s.generation=generation;
        for slot in &mut s.slots {
            if matches!(slot.stage,Stage::Queued|Stage::Ready|Stage::Failed) {slot.recycle();}
        }
        Self::trim_free_spares(&mut s);
        self.shared.1.notify_all();
        self.shared.2.notify_all();
        generation
    }
    /// Join outside the state lock; caller must be on a background thread.
    /// JNI never exposes a raw native view, so no external pointer can outlive close.
    pub(crate) fn request_close(&self) {
        {
            let mut s=self.shared.0.lock().expect("engine mutex");
            s.closed=true;
            self.shared.1.notify_all();
            self.shared.2.notify_all();
        }
    }
    pub fn close(&mut self)->bool {
        self.request_close();
        self.worker.take().is_none_or(|w|w.join().is_ok())
    }
}
impl Drop for Engine {fn drop(&mut self){self.close();}}
fn run_worker(shared:Shared,output_ceiling:usize) {
    let mut atlas = atlas_job::Dispatcher::default();
    loop {
        let (index,work,mut buffers)={
            let mut s=shared.0.lock().expect("engine mutex");
            loop {
                if s.closed{return;}
                atlas.invalidate(s.generation);
                if s.trim_workspace {
                    atlas.trim_workspace();
                    s.trim_workspace=false;
                }
                s.known_workspace_capacity=Some(atlas.known_workspace_capacity());
                if let Some(index)=s.next() {
                    // From this point until the next job boundary parser
                    // capacities may change without holding the state mutex.
                    s.known_workspace_capacity=None;
                    let slot=&mut s.slots[index];
                    let work=slot.work.expect("queued work");
                    if Instant::now()>=work.deadline {
                        slot.stage=Stage::Failed;slot.result=DEADLINE;shared.2.notify_all();continue;
                    }
                    slot.stage=Stage::Running;
                    let buffers=slot.buffers.take().expect("queued buffers");
                    // For owned jobs the final output is not allocated yet.
                    // Count only known resident bytes until completion; the
                    // remaining slot commitment protects dynamic output admission.
                    slot.running_bytes=buffers.input.capacity()+buffers.output.capacity();
                    break (index,work,buffers);
                }
                s=shared.1.wait(s).expect("engine condvar");
            }
        };
        let result=std::panic::catch_unwind(std::panic::AssertUnwindSafe(||{
            let input = &buffers.input[..work.len];
            match work.command {
                Command::Convert { prefix, count } =>
                    convert_fixed_batch(input, work.len / count, count, prefix, &mut buffers.output).ok_or(INVALID),
                Command::ClearAtlas | Command::ClearAtlasOwned => {
                    let _trace = NativeTrace::begin(c"PitwallNativeAtlas");
                    let result=if matches!(work.command,Command::ClearAtlasOwned) {
                        atlas.run_owned_single(work.generation,input,&mut buffers.output,output_ceiling)
                    } else {atlas.run(work.generation,input,&mut buffers.output)};
                    result.map_err(|error| {
                        if error == crate::bmff::Error::Capacity { OUTPUT_CAPACITY }
                        else{
                            #[cfg(target_os="android")]
                            crate::jni_bridge::log_clear_atlas_rejection(error);
                            INVALID
                        }
                    })
                },
            }
        }));
        let publication=NativeTrace::begin(c"PitwallNativeFinishToPublish");
        let mut s=shared.0.lock().expect("engine mutex");
        let obsolete=s.closed || work.generation!=s.generation;
        s.known_workspace_capacity=Some(atlas.known_workspace_capacity());
        let slot=&mut s.slots[index];
        slot.running_bytes=0;
        slot.buffers=Some(buffers);
        if obsolete {slot.small_owned_jobs=0;slot.recycle();Engine::trim_free_spares(&mut s);shared.2.notify_all();continue;}
        slot.result=if Instant::now()>=work.deadline {DEADLINE} else {
            match result {Ok(Ok(n))=>n as i64,Ok(Err(code))=>code,Err(_)=>PANIC}
        };
        if matches!(work.command,Command::ClearAtlasOwned) {
            slot.observe_owned_input(work.len,slot.result>0);
        } else {
            slot.small_owned_jobs=0;
        }
        slot.stage=if slot.result>0 {Stage::Ready} else {Stage::Failed};
        drop(s);
        drop(publication);
        let _notify=NativeTrace::begin(c"PitwallNativeCompletionNotify");
        shared.2.notify_all();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn budget()->Budget {Budget{slots:2,input:4096,output:8192,ceiling:1024*1024}}
    fn wait(engine:&Engine,token:i64)->i64 {
        let until=Instant::now()+Duration::from_secs(5);
        loop {
            let n=engine.completion_waiter().await_result(token,100);
            if n!=0{return n;}
            assert!(Instant::now()<until,"worker did not finish");
        }
    }
    #[test]
    fn completion_waiter_observes_ready_stale_and_closed_without_registry() {
        let mut engine=Engine::new(budget()).unwrap();
        let waiter=engine.completion_waiter();
        let token=engine.submit(engine.generation(),&[2,2,1],1,1,true,5000);
        assert!(token>0);
        assert_eq!(wait(&engine,token),6);
        assert_eq!(waiter.await_result(token,100),INVALID); // sole lease already acquired
        assert_eq!(engine.release(token),1);
        assert_eq!(waiter.await_result(token,100),STALE);
        let token=engine.submit(engine.generation(),&[2,2,1],1,1,true,5000);
        assert!(token>0);
        assert_eq!(engine.seek(),2);
        assert_eq!(waiter.await_result(token,100),STALE);
        assert!(engine.close());
        assert_eq!(waiter.await_result(token,100),CLOSED);
        assert_eq!(waiter.await_result(token,101),INVALID);
    }
    #[test]
    fn large_mixed_atlas_budget_retains_exact_workspace_gate() {
        let input=14_550_000;
        let output=17_710_000;
        let proposed=Budget{slots:2,input,output,ceiling:MAX_BUDGET};
        let required=proposed.reserved_atlas().unwrap()+atlas_job::workspace_reserve(input,output).unwrap();
        assert!(output>16*1024*1024 && required<=MAX_BUDGET);
        assert!((Budget{ceiling:required,..proposed}).reserved_atlas().is_some());
        assert!((Budget{output:MAX_BUFFER+1,..proposed}).reserved_atlas().is_none());
    }
    #[test]
    fn build896_tv_exact_native_budget_accepts_workspace_but_not_one_byte_less() {
        for (input,output) in [(5474084,7002945),(5226177,6258463),
                               (5591105,6324612),(5221449,6295460)] {
            let proposed=Budget{slots:2,input,output,ceiling:MAX_BUDGET};
            let required=proposed.atlas_required().unwrap();
            let exact=Budget{ceiling:required,..proposed};
            assert_eq!(exact.atlas_required(),Some(required));
            assert_eq!(Budget{ceiling:required-1,..exact}.atlas_required(),None);
            let mut engine=Engine::new_atlas(exact).unwrap();
            assert_eq!(engine.allocated_payload_bytes(),0);
            assert_eq!(engine.future_commitment(0),required);
            // A rejected fill is not a media publication. It proves the
            // full native workspace gate permits a bounded worker command.
            assert_eq!(engine.submit_clear_atlas_with(1,4,true,5000,|_|false),INVALID);
            assert!(engine.close());
        }
    }
    #[test]
    fn future_commitment_is_planned_capacity_not_device_ceiling() {
        let b=Budget{slots:2,input:4*1024*1024,output:8*1024*1024,ceiling:192*1024*1024};
        let mut engine=Engine::new_atlas(b).unwrap();
        let planned=b.reserved_atlas().unwrap()+atlas_job::workspace_reserve(b.input,b.output).unwrap();
        assert_eq!(engine.future_commitment(0),planned-engine.allocated_payload_bytes());
        assert!(engine.future_commitment(0)<b.ceiling-engine.allocated_payload_bytes());
        engine.trim_idle_payload();
        assert_eq!(engine.future_commitment(0),planned);
        assert!(engine.close());
    }
    #[test]
    fn memory_snapshot_is_consistent_during_worker_and_trim_boundaries() {
        let b=Budget{slots:2,input:4096,output:8192,ceiling:12*1024*1024};
        let mut engine=Engine::new_atlas(b).unwrap();
        let initial=engine.memory_snapshot(0);
        assert_eq!(initial[1],0);
        assert_eq!(&initial[9..],[0,1]);
        let token=engine.submit(engine.generation(),&[2,2,1],1,1,true,5000);
        assert!(token>0);
        for _ in 0..100 {
            let values=engine.memory_snapshot(0);
            assert!(values[1]<=values[4] && values[4]<=values[0]);
            assert_eq!(values[7],engine.future_from_capacity(values[1] as usize,0) as u64);
            if values[10]==0 {assert_eq!(values[9],0);}
        }
        assert!(wait(&engine,token)>0);
        assert_eq!(&engine.memory_snapshot(0)[9..],[0,1]);
        assert_eq!(engine.release(token),1);
        engine.trim_idle_payload();
        let trimmed=engine.memory_snapshot(0);
        assert_eq!(trimmed[1],0);
        assert_eq!(&trimmed[9..],[0,1]);
        assert!(engine.close());
    }

    #[test]
    fn direct_atlas_slot_transfer_is_bounded_and_atomic() {
        let b=Budget{slots:2,input:4096,output:8192,ceiling:12*1024*1024};
        let mut engine=Engine::new_atlas(b).unwrap();
        assert_eq!(engine.reserved()+b.input+b.output,b.reserved().unwrap());
        let generation=engine.generation();
        assert_eq!(engine.submit_clear_atlas_with(generation,8,true,5000,|dst|{
            dst.fill(0x71);false
        }),INVALID);
        let token=engine.submit_clear_atlas_with(generation,4,true,5000,|dst|{
            dst.copy_from_slice(b"bad!");true
        });
        assert!(token>0);
        assert_eq!(engine.read_with(token,0,1,|_|panic!("unacquired output")),INVALID);
        assert!(engine.close());
    }

    #[test]
    fn idle_trim_preserves_a_read_lease_and_rematerializes_on_demand() {
        let b=Budget{slots:2,input:4096,output:8192,ceiling:12*1024*1024};
        let engine=Engine::new_atlas(b).unwrap();
        let pair=b.input+b.output;
        assert_eq!(engine.trim_idle_payload(),0);
        assert_eq!(engine.allocated_payload_bytes(),0);
        let token=engine.submit(engine.generation(),&[2,2,1],1,1,true,5000);
        assert_eq!(wait(&engine,token),6);
        assert_eq!(engine.trim_idle_payload(),0);
        let mut bytes=[0;6];
        assert_eq!(engine.copy(token,0,&mut bytes),6);
        assert_eq!(bytes,[0,0,0,1,2,1]);
        assert_eq!(engine.release(token),1);
        assert_eq!(engine.allocated_payload_bytes(),0);
        assert_eq!(engine.trim_idle_payload(),0);
        let next=engine.submit(engine.generation(),&[2,2,1],1,1,true,5000);
        assert_eq!(wait(&engine,next),6);
        assert_eq!(engine.copy(next,0,&mut bytes),6);
        assert_eq!(bytes,[0,0,0,1,2,1]);
        assert_eq!(engine.release(next),1);
        assert_eq!(engine.allocated_payload_bytes(),pair);
        assert_eq!(engine.payload_stats()[0],2);
    }
    #[test]
    fn pressure_during_pending_work_preserves_output_until_release() {
        let b=Budget{slots:2,input:4096,output:8192,ceiling:12*1024*1024};
        let engine=Engine::new_atlas(b).unwrap();
        let token=engine.submit(engine.generation(),&[2,2,1],1,1,true,5000);
        assert!(token>0);
        assert_eq!(engine.trim_idle_payload(),0);
        assert_eq!(wait(&engine,token),6);
        let mut out=[0;6];
        assert_eq!(engine.copy(token,0,&mut out),6);
        assert_eq!(out,[0,0,0,1,2,1]);
        assert_eq!(engine.release(token),1);
        assert_eq!(engine.allocated_payload_bytes(),0);
    }

    #[test]
    fn idle_workspace_trim_wakes_worker_without_changing_generation() {
        let b=Budget{slots:2,input:4096,output:8192,ceiling:12*1024*1024};
        let engine=Engine::new_atlas(b).unwrap();
        let generation=engine.generation();
        engine.trim_idle_payload();
        let until=Instant::now()+Duration::from_secs(5);
        loop {
            if !engine.shared.0.lock().unwrap().trim_workspace {break;}
            assert!(Instant::now()<until,"workspace trim not consumed");
            thread::yield_now();
        }
        assert_eq!(engine.generation(),generation);
        let token=engine.submit(generation,&[2,2,1],1,1,true,5000);
        assert_eq!(wait(&engine,token),6);
        let mut bytes=[0;6];
        assert_eq!(engine.copy(token,0,&mut bytes),6);
        assert_eq!(bytes,[0,0,0,1,2,1]);
        assert_eq!(engine.release(token),1);
    }

    #[test]
    fn compact_spare_slot_is_lazy_and_preserves_foreground_admission() {
        let b=Budget{slots:2,input:4096,output:8192,ceiling:12*1024*1024};
        let mut engine=Engine::new_atlas(b).unwrap();
        let g=engine.generation();
        assert_eq!(engine.reserved(),b.reserved_atlas().unwrap());
        {
            let s=engine.shared.0.lock().unwrap();
            assert!(s.slots.iter().all(|slot|slot.buffers.is_none()));
            assert_eq!(s.payload_allocations,0);
        }
        // A malformed atlas is safely rejected, but its failed result still
        // occupies the slot until release, just like a ready/read lease.
        for _ in 0..4 {
            let token=engine.submit_clear_atlas(g,b"GBC1",false,5000);
            assert!(token>0);
            assert_eq!(wait(&engine,token),INVALID);
            assert_eq!(engine.release(token),1);
            assert!(engine.shared.0.lock().unwrap().slots[1].buffers.is_none());
        }
        let first=engine.submit_clear_atlas(g,b"GBC1",false,5000);
        assert!(first>0);
        assert_eq!(wait(&engine,first),INVALID);
        assert_eq!(engine.submit_clear_atlas(g,b"GBC1",false,5000),BACKPRESSURE);
        let foreground=engine.submit_clear_atlas(g,b"GBC1",true,5000);
        assert!(foreground>first);
        assert_eq!(wait(&engine,foreground),INVALID);
        assert_eq!(engine.submit_clear_atlas(g,b"GBC1",true,5000),BACKPRESSURE);
        assert!(engine.shared.0.lock().unwrap().slots[1].buffers.is_some());
        assert_eq!(engine.release(first),1);
        assert_eq!(engine.release(foreground),1);
        assert_eq!(engine.seek(),g+1);
        assert!(engine.close());
    }

    #[test]
    fn compact_owned_input_materializes_only_submitted_bytes_and_reuses_capacity() {
        let b=Budget{slots:2,input:4096,output:8192,ceiling:12*1024*1024};
        let engine=Engine::new_atlas(b).unwrap();
        let g=engine.generation();
        assert_eq!(engine.allocated_payload_bytes(),0);
        assert_eq!(engine.payload_stats()[0],0);
        for len in [64usize,32,128,96] {
            let token=engine.submit_clear_atlas_owned_with(g,len,true,5000,|dst| {
                assert_eq!(dst.len(),len);
                dst.fill(0);
                true
            });
            assert!(token>0);
            // Malformed input must never reach a successful read lease.
            assert_eq!(wait(&engine,token),INVALID);
            let capacity=engine.allocated_payload_bytes();
            assert!(capacity>=len && capacity<=128);
            assert_eq!(engine.release(token),1);
            assert_eq!(engine.allocated_payload_bytes(),capacity);
        }
        assert_eq!(engine.allocated_payload_bytes(),128);
        assert_eq!(engine.payload_stats()[0],1);
        // A fixed-output command following the compact owned path must still
        // materialize its original input and output limits.
        let token=engine.submit(g,&[2,2,1],1,1,true,5000);
        assert_eq!(wait(&engine,token),6);
        let mut out=[0;6];
        assert_eq!(engine.copy(token,0,&mut out),6);
        assert_eq!(out,[0,0,0,1,2,1]);
        assert_eq!(engine.release(token),1);
        assert_eq!(engine.allocated_payload_bytes(),b.input+b.output);
        assert_eq!(engine.trim_idle_payload(),b.input+b.output);
        assert_eq!(engine.allocated_payload_bytes(),0);
    }
    #[test]
    fn rejected_owned_fill_does_not_leave_warm_staging() {
        let b=Budget{slots:2,input:4096,output:8192,ceiling:12*1024*1024};
        let engine=Engine::new_atlas(b).unwrap();
        let generation=engine.shared.0.lock().unwrap().generation;
        let result=engine.submit_clear_atlas_owned_with(generation,2048,true,5000,|dst|{
            dst.fill(7); false
        });
        assert_eq!(result,INVALID);
        assert_eq!(engine.allocated_payload_bytes(),0);
        assert_eq!(engine.shared.0.lock().unwrap().last_admitted_input,0);
    }
    #[test]
    fn sustained_small_owned_jobs_retire_input_without_touching_output() {
        let mut slot=Slot {
            buffers:Some(Buffers{input:buffer(2*1024*1024).unwrap(),output:vec![7,8,9]}),
            stage:Stage::Ready,work:None,result:3,running_bytes:0,small_owned_jobs:0,retire_on_recycle:false,
        };
        for _ in 0..7 {slot.observe_owned_input(256*1024,true);}
        assert!(slot.buffers.as_ref().unwrap().input.capacity()>=2*1024*1024);
        // A failed or larger job breaks the sustained-size evidence.
        slot.observe_owned_input(256*1024,false);
        for _ in 0..7 {slot.observe_owned_input(256*1024,true);}
        slot.observe_owned_input(2*1024*1024,true);
        assert_eq!(slot.small_owned_jobs,0);
        for _ in 0..8 {slot.observe_owned_input(256*1024,true);}
        let b=slot.buffers.as_ref().unwrap();
        assert_eq!(b.input.capacity(),0);
        assert_eq!(b.output,[7,8,9]);
        assert_eq!(slot.stage,Stage::Ready);
        assert_eq!(slot.result,3);
    }
    #[test]
    fn warm_slot_selection_fits_actual_demand_without_retaining_two() {
        let b=Budget{slots:3,input:4096,output:8192,ceiling:12*1024*1024};
        let engine=Engine::new_atlas(b).unwrap();
        let mut state=engine.shared.0.lock().unwrap();
        for (slot,cap) in state.slots.iter_mut().zip([256,1024,2048]) {
            slot.buffers=Some(Buffers{input:buffer(cap).unwrap(),output:Vec::new()});
        }
        assert_eq!(state.free_slot_for(900,0),Some(1));
        assert_eq!(state.free_slot_for(1400,0),Some(2));
        state.last_admitted_input=900;
        Engine::trim_free_spares(&mut state);
        assert_eq!(state.payload_capacity(),1024);
        assert_eq!(state.free_slot_for(900,0),Some(1));
        assert!(state.slots[0].buffers.is_none() && state.slots[2].buffers.is_none());
    }

    #[test]
    fn empty_retired_staging_does_not_evict_a_warm_free_slot() {
        let b=Budget{slots:2,input:4096,output:8192,ceiling:12*1024*1024};
        let engine=Engine::new_atlas(b).unwrap();
        let mut state=engine.shared.0.lock().unwrap();
        state.slots[0].buffers=Some(Buffers{input:Vec::new(),output:Vec::new()});
        state.slots[1].buffers=Some(Buffers{input:buffer(512).unwrap(),output:Vec::new()});
        Engine::trim_free_spares(&mut state);
        assert!(state.slots[0].buffers.is_none());
        assert_eq!(state.slots[1].buffers.as_ref().unwrap().input.capacity(),512);
        assert_eq!(state.payload_capacity(),512);
    }
    #[test]
    fn compact_seek_trims_free_spares_but_not_active_slots() {
        let b=Budget{slots:2,input:4096,output:8192,ceiling:12*1024*1024};
        let mut engine=Engine::new_atlas(b).unwrap();
        let pair=b.input+b.output;
        assert_eq!(engine.allocated_payload_bytes(),0);
        let g=engine.generation();
        let one=engine.submit(g,&[2,2,1],1,1,true,5000);
        assert!(one>0);
        assert_eq!(wait(&engine,one),6);
        let two=engine.submit(g,&[2,2,1],1,1,true,5000);
        assert!(two>0);
        assert_eq!(wait(&engine,two),6);
        assert_eq!(engine.allocated_payload_bytes(),2*pair);
        assert_eq!(engine.release(two),1);
        assert!(engine.seek()>g);
        assert_eq!(engine.allocated_payload_bytes(),2*pair);
        assert_eq!(engine.read_with(one,0,1,|_|panic!("stale read")),STALE);
        assert_eq!(engine.release(one),1);
        assert_eq!(engine.allocated_payload_bytes(),pair);
        assert_eq!(engine.reserved(),b.reserved_atlas().unwrap());
        assert!(engine.close());
    }

    #[test]
    fn real_four_feed_budget_is_admitted_without_weakening_workspace_checks() {
        let input = 6_300_000;
        let output = 7_800_000;
        let b = Budget { slots: 2, input, output, ceiling: 96 * 1024 * 1024 };
        let required = b.reserved().unwrap() + atlas_job::workspace_reserve(input, output).unwrap();
        assert!(required > 32 * 1024 * 1024 && required <= b.ceiling);
        let mut engine = Engine::new(b).unwrap();
        let token = engine.submit_clear_atlas(1, b"bad", true, 5000);
        assert!(token > 0);
        assert!(engine.close());
        assert!(Budget { ceiling: MAX_BUDGET + 1, ..b }.reserved().is_none());
        assert!(Budget { input: MAX_BUFFER + 1, ..b }.reserved().is_none());
    }

    #[test]
    fn clear_atlas_requires_workspace_headroom_beyond_fixed_slots() {
        let budget = Budget { slots: 2, input: 32, output: 32, ceiling: 1024 * 1024 };
        let engine = Engine::new(budget).unwrap();
        let generation = engine.generation();
        assert_eq!(engine.submit_clear_atlas(generation, b"GBC1", true, 5000), BACKPRESSURE);
        assert!(engine.submit(generation, &[2, 2, 1], 1, 1, true, 5000) > 0);
    }

    #[test]
    fn checked_budget_rejects_overflow_and_insufficient_headroom(){
        assert_eq!(budget().reserved(),Some(3*(4096+8192)+WORKER_STACK+OVERHEAD_RESERVE));
        assert!(Budget{slots:usize::MAX,..budget()}.reserved().is_none());
        assert!(Budget{input:usize::MAX,..budget()}.reserved().is_none());
        assert!(Budget{ceiling:4096,..budget()}.reserved().is_none());
        assert!(Budget{ceiling:MAX_BUDGET+1,..budget()}.reserved().is_none());
    }
    #[test]
    fn leases_backpressure_seek_and_close(){
        let mut e=Engine::new(budget()).unwrap();
        let g=e.generation();
        let a=e.submit(g,&[2,2,1],1,1,false,5000);
        assert!(a>0);
        assert_eq!(e.submit(g,&[2,2,1],1,1,false,5000),BACKPRESSURE);
        let b=e.submit(g,&[2,2,1],1,1,true,5000);
        assert!(b>a);
        assert_eq!(e.submit(g,&[2,2,1],1,1,true,5000),BACKPRESSURE);
        assert_eq!(wait(&e,a),6);
        assert_eq!(e.acquire(a),INVALID);
        let mut out=[0x55;6];
        assert_eq!(e.copy(a,0,&mut out),6);
        assert_eq!(out,[0,0,0,1,2,1]);
        assert_eq!(e.copy(a,5,&mut out),INVALID);
        assert_eq!(e.seek(),g+1);
        assert_eq!(e.copy(a,0,&mut out),STALE);
        assert_eq!(e.acquire(b),STALE);
        assert_eq!(e.submit(g,&[2,2,1],1,1,true,5000),STALE);
        assert_eq!(e.release(a),1);
        assert_eq!(e.release(a),STALE);
        assert!(e.close());assert!(e.close());
        assert_eq!(e.submit(g+1,&[2,2,1],1,1,true,5000),CLOSED);
    }
    #[test]
    fn malformed_batch_and_failed_lease_are_explicit(){
        let e=Engine::new(budget()).unwrap();
        let g=e.generation();
        let token=e.submit(g,&[2,2,1,3,2,1],1,2,true,5000);
        assert!(token>0);assert_eq!(wait(&e,token),INVALID);
        let mut out=[0x55;12];
        assert_eq!(e.copy(token,0,&mut out),INVALID);
        assert_eq!(out,[0x55;12]);
        assert_eq!(e.release(token),1);
        let valid=e.submit(g,&[2,2,1,2,2,1],1,2,true,5000);
        assert_eq!(wait(&e,valid),12);
        assert_eq!(e.copy(valid,6,&mut out[..6]),6);
        assert_eq!(&out[..6],&[0,0,0,1,2,1]);
        assert_eq!(e.release(valid),1);
    }
    #[test]
    fn deadline_priority_and_fifo_ties(){
        let now=Instant::now();
        let mk=|token,foreground,ms|Slot{buffers:None,stage:Stage::Queued,
            work:Some(Work{token,generation:1,len:3,command:Command::Convert{prefix:1,count:1},foreground,
                deadline:now+Duration::from_millis(ms)}),result:0,running_bytes:0,small_owned_jobs:0,retire_on_recycle:false};
        let mut s=State{slots:vec![mk(1,false,1),mk(2,true,40),mk(3,true,20),mk(4,true,20)],generation:1,closed:false,compact_atlas:false,trim_workspace:false,known_workspace_capacity:Some(0),payload_allocations:0,peak_pairs:0,copied_input:0,copied_output:0,last_admitted_input:0};
        assert_eq!(s.next(),Some(2));s.slots[2].stage=Stage::Running;
        assert_eq!(s.next(),Some(3));s.slots[3].stage=Stage::Running;
        assert_eq!(s.next(),Some(1));s.slots[1].stage=Stage::Running;
        assert_eq!(s.next(),Some(0));
    }
    #[test]
    fn randomized_seek_and_release_stress(){
        let e=Engine::new(budget()).unwrap();
        let mut seed=0x71f42c99u32;
        for _ in 0..200 {
            seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);
            let g=e.generation();
            let token=e.submit(g,&[2,2,1],1,1,true,5000);
            if token==BACKPRESSURE {thread::yield_now();continue;}
            assert!(token>0);
            if seed&1==0 {assert_eq!(e.seek(),g+1);assert_eq!(e.acquire(token),STALE);}
            else {
                assert_eq!(wait(&e,token),6);
                let mut out=[0;6];
                if seed&2==0 {
                    assert_eq!(e.seek(),g+1);assert_eq!(e.copy(token,0,&mut out),STALE);
                }else{assert_eq!(e.copy(token,0,&mut out),6);}
                assert_eq!(e.release(token),1);
            }
        }
    }
    #[test]
    fn expired_queued_work_never_reaches_read_lease(){
        let e=Engine::new(budget()).unwrap();
        // Deterministically insert an expired job under the state lock.
        {
            let mut s=e.shared.0.lock().unwrap();
            let slot=&mut s.slots[0];
            slot.work=Some(Work{token:42,generation:1,len:3,command:Command::Convert{prefix:1,count:1},
                foreground:true,deadline:Instant::now()});
            slot.stage=Stage::Queued;
            e.shared.1.notify_one();
        }
        assert_eq!(wait(&e,42),DEADLINE);
        let mut bytes=[0x55;6];
        assert_eq!(e.copy(42,0,&mut bytes),INVALID);
        assert_eq!(bytes,[0x55;6]);
        assert_eq!(e.release(42),1);
    }
    #[test]
    fn repeated_native_bridge_and_worker_churn_releases_every_owner(){
        let mut previous=0;
        for _ in 0..64 {
            let input=BridgeBuffer::new(4096).unwrap();
            let output=BridgeBuffer::new(8192).unwrap();
            assert_eq!(input.capacity(),4096);
            assert_eq!(output.capacity(),8192);
            assert_ne!(input.address(),output.address());
            let mut e=Engine::new(budget()).unwrap();
            let token=e.submit(e.generation(),&[2,2,1],1,1,true,5000);
            assert!(token>previous);
            if previous>0 {assert_eq!(e.acquire(previous),STALE);}
            previous=token;
            assert_eq!(wait(&e,token),6);
            if token%2==0{assert_eq!(e.seek(),2);}
            // Teardown also owns abandoned read leases: no native pointer escaped.
            assert!(e.close());
        }
        assert!(BridgeBuffer::new(0).is_none());
        assert!(BridgeBuffer::new(MAX_BUFFER+1).is_none());
    }
    #[test]
    fn concurrent_seek_does_not_publish_old_generation(){
        use std::sync::Barrier;
        let e=Arc::new(Engine::new(budget()).unwrap());
        let barrier=Arc::new(Barrier::new(2));
        let g=e.generation();
        let token=e.submit(g,&[2,2,1],1,1,true,5000);
        let e2=Arc::clone(&e);let b2=Arc::clone(&barrier);
        let t=thread::spawn(move ||{b2.wait();assert_eq!(e2.acquire(token),STALE);});
        assert_eq!(e.seek(),g+1);barrier.wait();t.join().unwrap();
    }
}
