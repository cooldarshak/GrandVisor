//! A2 demand-first scheduling candidate. Forecast/admission accounting only;
//! actual bytes and reader leases remain owned by the proven fragment arena.
//! An adapter cannot claim a producer closed merely because cancellation was
//! requested. No network, Android, media validation or authorization effects.
const CAPACITY: usize = 32;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Kind {
    Manifest,
    Initialization,
    Group,
}
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Key {
    pub epoch: u64,
    pub kind: Kind,
    /// Opaque exact source/rendition or ordered group identity.
    pub source: u64,
    pub number: u32,
}
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Role {
    Mandatory,
    Optional,
}
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum State {
    Queued,
    Running,
    Retiring,
}
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
struct Work {
    ticket: u64,
    key: Key,
    role: Role,
    deadline: u64,
    charge: u64,
    state: State,
}
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Admission {
    New(u64),
    Joined { ticket: u64, promoted: bool },
}
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Rejection {
    Invalid,
    Stale,
    Deadline,
    Capacity,
    OptionalHeadroom,
    Retiring,
    Overflow,
}
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Dispatch {
    Start { ticket: u64, key: Key, role: Role },
    Expired { ticket: u64 },
    OptionalDeclined { ticket: u64 },
    Idle,
}
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct Snapshot {
    pub queued: usize,
    pub running: usize,
    pub retiring: usize,
    pub optional_running: usize,
    pub forecast: u64,
}

/// Exact owners to cancel on the adapter after advancing a generation. A
/// queued work item has no producer; running work still needs close proof.
#[derive(Debug, Eq, PartialEq)]
pub struct EpochRetirement {
    queued: [u64; CAPACITY],
    queued_count: usize,
    running: [u64; CAPACITY],
    running_count: usize,
}
impl EpochRetirement {
    pub fn queued(&self) -> &[u64] {
        &self.queued[..self.queued_count]
    }
    pub fn running(&self) -> &[u64] {
        &self.running[..self.running_count]
    }
}

pub struct DemandScheduler {
    epoch: u64,
    next: u64,
    workers: usize,
    capacity: usize,
    optional_limit: u64,
    slots: [Option<Work>; CAPACITY],
}

impl DemandScheduler {
    pub fn new(epoch: u64, workers: usize, capacity: usize, optional_limit: u64) -> Option<Self> {
        if epoch == 0 || !(1..=8).contains(&workers) || !(workers..=CAPACITY).contains(&capacity) {
            return None;
        }
        Some(Self {
            epoch,
            next: 0,
            workers,
            capacity,
            optional_limit,
            slots: [None; CAPACITY],
        })
    }

    pub fn snapshot(&self) -> Snapshot {
        let mut result = Snapshot::default();
        for item in self.slots.iter().flatten() {
            // Admission uses checked accumulation; cancel/close only subtract.
            result.forecast += item.charge;
            match item.state {
                State::Queued => result.queued += 1,
                State::Running => result.running += 1,
                State::Retiring => result.retiring += 1,
            }
            if item.state != State::Queued && item.role == Role::Optional {
                result.optional_running += 1;
            }
        }
        result
    }

    pub fn admit(
        &mut self,
        key: Key,
        role: Role,
        deadline: u64,
        now: u64,
        charge: u64,
    ) -> Result<Admission, Rejection> {
        if key.source == 0 {
            return Err(Rejection::Invalid);
        }
        if key.epoch != self.epoch {
            return Err(Rejection::Stale);
        }
        if deadline <= now {
            return Err(Rejection::Deadline);
        }
        if let Some(item) = self.slots.iter_mut().flatten().find(|item| item.key == key) {
            if item.state == State::Retiring {
                return Err(Rejection::Retiring);
            }
            let promoted = item.role == Role::Optional && role == Role::Mandatory;
            if promoted {
                item.role = Role::Mandatory;
                // An optional timeout must not govern a later actual demand.
                item.deadline = deadline;
            } else if item.role == role {
                item.deadline = item.deadline.min(deadline);
            }
            return Ok(Admission::Joined {
                ticket: item.ticket,
                promoted,
            });
        }
        let snapshot = self.snapshot();
        let outstanding = snapshot.queued + snapshot.running + snapshot.retiring;
        // Reserve one admission slot for an arriving mandatory group and
        // never reject mandatory solely because a byte forecast was high.
        if outstanding >= self.capacity
            || (role == Role::Optional && outstanding >= self.capacity.saturating_sub(1))
        {
            return Err(Rejection::Capacity);
        }
        let forecast = snapshot
            .forecast
            .checked_add(charge)
            .ok_or(Rejection::Overflow)?;
        if role == Role::Optional && (charge == 0 || forecast > self.optional_limit) {
            return Err(Rejection::OptionalHeadroom);
        }
        let next = self
            .next
            .checked_add(1)
            .filter(|v| *v <= i64::MAX as u64)
            .ok_or(Rejection::Overflow)?;
        let slot = self
            .slots
            .iter_mut()
            .find(|slot| slot.is_none())
            .ok_or(Rejection::Capacity)?;
        *slot = Some(Work {
            ticket: next,
            key,
            role,
            deadline,
            charge,
            state: State::Queued,
        });
        self.next = next;
        Ok(Admission::New(next))
    }

    pub fn update_optional_limit(&mut self, limit: u64) {
        self.optional_limit = limit;
    }

    pub fn dispatch(&mut self, now: u64) -> Dispatch {
        // Emit expiration explicitly before starting something else. A queued
        // caller must receive its own deadline result, not disappear.
        if let Some(index) = self.slots.iter().position(|slot| {
            slot.is_some_and(|item| item.state == State::Queued && item.deadline <= now)
        }) {
            return Dispatch::Expired {
                ticket: self.slots[index].take().unwrap().ticket,
            };
        }
        let snapshot = self.snapshot();
        if snapshot.forecast > self.optional_limit {
            if let Some(index) = self.slots.iter().position(|slot| {
                slot.is_some_and(|item| item.state == State::Queued && item.role == Role::Optional)
            }) {
                return Dispatch::OptionalDeclined {
                    ticket: self.slots[index].take().unwrap().ticket,
                };
            }
        }
        if snapshot.running + snapshot.retiring >= self.workers {
            return Dispatch::Idle;
        }
        let best = self
            .slots
            .iter()
            .enumerate()
            .filter_map(|(index, slot)| {
                let item = slot.as_ref()?;
                if item.state != State::Queued
                    || (item.role == Role::Optional
                        && snapshot.optional_running >= self.workers.saturating_sub(1))
                {
                    return None;
                }
                Some((
                    index,
                    (
                        u8::from(item.role == Role::Optional),
                        item.deadline,
                        item.ticket,
                    ),
                ))
            })
            .min_by_key(|(_, priority)| *priority)
            .map(|(index, _)| index);
        let Some(index) = best else {
            return Dispatch::Idle;
        };
        let item = self.slots[index].as_mut().unwrap();
        item.state = State::Running;
        Dispatch::Start {
            ticket: item.ticket,
            key: item.key,
            role: item.role,
        }
    }

    pub fn cancel(&mut self, ticket: u64) -> bool {
        let Some(slot) = self
            .slots
            .iter_mut()
            .find(|slot| slot.is_some_and(|item| item.ticket == ticket))
        else {
            return false;
        };
        let item = slot.as_mut().unwrap();
        if item.state == State::Queued {
            *slot = None;
        } else {
            item.state = State::Retiring;
        }
        true
    }

    /// Called only when actual producer/body retirement has been confirmed.
    pub fn close_confirmed(&mut self, ticket: u64) -> bool {
        let Some(slot) = self.slots.iter_mut().find(|slot| {
            slot.is_some_and(|item| item.ticket == ticket && item.state != State::Queued)
        }) else {
            return false;
        };
        *slot = None;
        true
    }

    /// Old executing owners continue consuming lanes and forecasts until close.
    pub fn advance_epoch(&mut self, epoch: u64) -> Option<EpochRetirement> {
        if epoch <= self.epoch {
            return None;
        }
        self.epoch = epoch;
        let mut retired = EpochRetirement {
            queued: [0; CAPACITY],
            queued_count: 0,
            running: [0; CAPACITY],
            running_count: 0,
        };
        for slot in &mut self.slots {
            if let Some(item) = slot.as_mut() {
                match item.state {
                    State::Queued => {
                        retired.queued[retired.queued_count] = item.ticket;
                        retired.queued_count += 1;
                        *slot = None;
                    }
                    State::Running => {
                        retired.running[retired.running_count] = item.ticket;
                        retired.running_count += 1;
                        item.state = State::Retiring;
                    }
                    State::Retiring => {}
                }
            }
        }
        Some(retired)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn key(epoch: u64, number: u32) -> Key {
        Key {
            epoch,
            kind: Kind::Group,
            source: 1,
            number,
        }
    }

    #[test]
    fn selected_lane_and_forecast_headroom_survive_optional_pressure() {
        let mut scheduler = DemandScheduler::new(1, 2, 4, 100).unwrap();
        let a = key(1, 1);
        let b = key(1, 2);
        let c = key(1, 3);
        assert_eq!(
            scheduler.admit(a, Role::Optional, 20, 0, 40),
            Ok(Admission::New(1))
        );
        assert_eq!(
            scheduler.admit(b, Role::Optional, 21, 0, 40),
            Ok(Admission::New(2))
        );
        assert_eq!(
            scheduler.admit(c, Role::Optional, 22, 0, 40),
            Err(Rejection::OptionalHeadroom)
        );
        assert_eq!(
            scheduler.dispatch(1),
            Dispatch::Start {
                ticket: 1,
                key: a,
                role: Role::Optional
            }
        );
        assert_eq!(scheduler.dispatch(1), Dispatch::Idle);
        assert_eq!(
            scheduler.admit(c, Role::Mandatory, 50, 1, 90),
            Ok(Admission::New(3))
        );
        assert_eq!(
            scheduler.dispatch(1),
            Dispatch::OptionalDeclined { ticket: 2 }
        );
        assert_eq!(
            scheduler.dispatch(1),
            Dispatch::Start {
                ticket: 3,
                key: c,
                role: Role::Mandatory
            }
        );
        assert_eq!(scheduler.snapshot().forecast, 130);
    }

    #[test]
    fn exact_demand_promotes_existing_producer_and_uses_mandatory_deadline() {
        let mut scheduler = DemandScheduler::new(1, 2, 4, 100).unwrap();
        let k = key(1, 2);
        assert_eq!(
            scheduler.admit(k, Role::Optional, 10, 0, 10),
            Ok(Admission::New(1))
        );
        assert_eq!(
            scheduler.admit(k, Role::Mandatory, 50, 1, 10),
            Ok(Admission::Joined {
                ticket: 1,
                promoted: true
            })
        );
        assert_eq!(
            scheduler.dispatch(15),
            Dispatch::Start {
                ticket: 1,
                key: k,
                role: Role::Mandatory
            }
        );
        assert!(scheduler.cancel(1));
        assert_eq!(
            scheduler.admit(k, Role::Mandatory, 100, 20, 10),
            Err(Rejection::Retiring)
        );
        assert_eq!(scheduler.snapshot().forecast, 10);
        assert!(scheduler.close_confirmed(1));
        assert!(!scheduler.close_confirmed(1));
        assert_eq!(
            scheduler.admit(k, Role::Mandatory, 100, 20, 10),
            Ok(Admission::New(2))
        );
    }

    #[test]
    fn seek_fences_old_work_without_releasing_executing_owners() {
        let mut scheduler = DemandScheduler::new(1, 2, 4, 100).unwrap();
        for n in 1..=3 {
            scheduler
                .admit(key(1, n), Role::Mandatory, 100, 0, 10)
                .unwrap();
        }
        scheduler.dispatch(1);
        scheduler.dispatch(1);
        let retired = scheduler.advance_epoch(2).unwrap();
        assert_eq!(retired.queued(), &[3]);
        assert_eq!(retired.running(), &[1, 2]);
        assert_eq!(
            scheduler.snapshot(),
            Snapshot {
                queued: 0,
                running: 0,
                retiring: 2,
                optional_running: 0,
                forecast: 20
            }
        );
        assert_eq!(
            scheduler.admit(key(1, 1), Role::Mandatory, 100, 1, 10),
            Err(Rejection::Stale)
        );
        scheduler
            .admit(key(2, 1), Role::Mandatory, 100, 1, 20)
            .unwrap();
        assert_eq!(scheduler.dispatch(1), Dispatch::Idle);
        assert!(scheduler.close_confirmed(1));
        assert_eq!(
            scheduler.dispatch(1),
            Dispatch::Start {
                ticket: 4,
                key: key(2, 1),
                role: Role::Mandatory
            }
        );
    }

    #[test]
    fn earliest_mandatory_deadline_and_stable_tie_then_expiry() {
        let mut s = DemandScheduler::new(1, 2, 4, 100).unwrap();
        s.admit(key(1, 1), Role::Mandatory, 20, 0, 1).unwrap();
        s.admit(key(1, 2), Role::Mandatory, 10, 0, 1).unwrap();
        s.admit(key(1, 3), Role::Mandatory, 10, 0, 1).unwrap();
        assert_eq!(
            s.dispatch(1),
            Dispatch::Start {
                ticket: 2,
                key: key(1, 2),
                role: Role::Mandatory
            }
        );
        assert_eq!(
            s.dispatch(1),
            Dispatch::Start {
                ticket: 3,
                key: key(1, 3),
                role: Role::Mandatory
            }
        );
        assert_eq!(s.dispatch(20), Dispatch::Expired { ticket: 1 });
        assert_eq!(s.snapshot().forecast, 2);
    }
}

/// Diagnostic-only session registry. Actual Kotlin work supplies group events;
/// the candidate is never allowed to dispatch platform effects.
#[derive(Default)]
pub struct ShadowChannel(std::sync::Mutex<ShadowRegistry>);
#[derive(Default)]
struct ShadowRegistry {
    next: i64,
    sessions: std::collections::BTreeMap<i64, ShadowSession>,
}
struct ShadowSession {
    scheduler: DemandScheduler,
    retired_queued: std::collections::BTreeSet<u64>,
}
impl ShadowChannel {
    #[cfg(any(target_os = "android", test))]
    pub(crate) fn active_count(&self) -> Option<i64> {
        Some(self.0.try_lock().ok()?.sessions.len() as i64)
    }

    pub fn open(&self, epoch: i64) -> Option<i64> {self.open_with_lanes(epoch,2)}
    pub fn open_with_lanes(&self, epoch: i64, workers:usize) -> Option<i64> {
        if epoch <= 0 { return None; }
        let mut registry = self.0.try_lock().ok()?;
        if registry.sessions.len() >= 8 { return None; }
        let handle = registry.next.checked_add(1)?;
        registry.sessions.insert(handle, ShadowSession{scheduler:DemandScheduler::new(epoch as u64,workers,32,i64::MAX as u64)?,retired_queued:Default::default()});
        registry.next = handle;
        Some(handle)
    }
    /// Request returns a positive opaque ticket. The shadow accepts an exact
    /// actual group identity and forecast; memory/worker authority remains Kotlin.
    #[allow(clippy::too_many_arguments)]
    pub fn admit(&self, handle:i64, epoch:i64, number:i32, optional:bool, now:i64, deadline:i64, charge:i64)->Option<i64> {
        if epoch<=0||number<0{return None;}
        self.admit_key(handle,Key{epoch:epoch as u64,kind:Kind::Group,source:1,number:number as u32},optional,now,deadline,charge)
    }
    // Metadata caller has already acquired its actual Kotlin bounded lane;
    // no observed deadline is available, so only source identity/lane
    // parity is checked. The native model does not start a request.
    #[allow(clippy::too_many_arguments)]
    pub fn admit_metadata(&self,handle:i64,epoch:i64,kind:i32,source:i64,optional:bool,now:i64,charge:i64)->Option<i64>{
        if epoch<=0||source<=0{return None;}
        let kind=match kind{1=>Kind::Manifest,2=>Kind::Initialization,_=>return None};
        self.admit_key(handle,Key{epoch:epoch as u64,kind,source:source as u64,number:0},optional,now,i64::MAX,charge)
    }
    fn admit_key(&self,handle:i64,key:Key,optional:bool,now:i64,deadline:i64,charge:i64)->Option<i64>{
        if handle<=0||now<0||deadline<=now||charge<=0{return None;}
        let mut registry=self.0.try_lock().ok()?;
        let session=registry.sessions.get_mut(&handle)?;
        let scheduler=&mut session.scheduler;
        if key.epoch>scheduler.epoch {
            let retired=scheduler.advance_epoch(key.epoch)?;
            if session.retired_queued.len()+retired.queued().len()>32{return None;}
            session.retired_queued.extend(retired.queued().iter().copied());
        }
        match scheduler.admit(key,
            if optional{Role::Optional}else{Role::Mandatory},deadline as u64,now as u64,charge as u64).ok()? {
            Admission::New(ticket)=>Some(ticket as i64),
            Admission::Joined{..}=>None, // actual single-flight calls only the producer
        }
    }
    /// Exact actual lane acquisition must agree with the candidate dispatch.
    pub fn start(&self,handle:i64,ticket:i64,now:i64)->bool {
        if ticket<=0||now<0{return false;}
        self.0.try_lock().ok().and_then(|mut registry|{
            let scheduler=&mut registry.sessions.get_mut(&handle)?.scheduler;
            Some(matches!(scheduler.dispatch(now as u64),Dispatch::Start{ticket:t,..} if t==ticket as u64))
        }).unwrap_or(false)
    }
    pub fn finish(&self,handle:i64,ticket:i64,started:bool)->bool {
        if ticket<=0{return false;}
        self.0.try_lock().ok().and_then(|mut registry|{
            let session=registry.sessions.get_mut(&handle)?;
            Some(if started{session.scheduler.close_confirmed(ticket as u64)}else{
                session.retired_queued.remove(&(ticket as u64)) ||
                    (session.scheduler.slots.iter().flatten().any(|work|
                        work.ticket==ticket as u64 && work.state==State::Queued) &&
                        session.scheduler.cancel(ticket as u64))
            })
        }).unwrap_or(false)
    }
    pub fn close(&self,handle:i64)->bool {
        // Tiny fixed bounded registry, no platform calls or IO under mutex.
        self.0.lock().ok().is_some_and(|mut registry|registry.sessions.remove(&handle).is_some())
    }
}

#[cfg(test)]
mod shadow_tests {
    use super::*;
    #[test]
    fn actual_group_shadow_reports_order_and_retirement_without_effects() {
        let channel=ShadowChannel::default();
        let h=channel.open(1).unwrap();
        let a=channel.admit(h,1,1,true,5,100,8).unwrap();
        assert!(channel.start(h,a,6));
        let b=channel.admit(h,1,2,false,6,100,8).unwrap();
        assert!(channel.start(h,b,7));
        let old_queued=channel.admit(h,1,3,false,7,100,8).unwrap();
        let c=channel.admit(h,2,2,false,8,100,8).unwrap();
        assert!(channel.finish(h,old_queued,false));
        assert!(channel.finish(h,a,true));
        assert!(channel.start(h,c,9));
        assert!(channel.finish(h,b,true));
        assert!(channel.finish(h,c,true));
        assert!(channel.close(h));
        assert!(!channel.start(h,c,10));
        assert_eq!(channel.active_count(),Some(0));
    }
    #[test]
    fn metadata_exact_keys_and_lane_reserve() {
        let channel=ShadowChannel::default();
        let h=channel.open_with_lanes(1,4).unwrap();
        let a=channel.admit_metadata(h,1,1,7,true,10,2048).unwrap();
        assert!(channel.start(h,a,10));
        // Same source identity but init kind is distinct from manifest.
        let b=channel.admit_metadata(h,1,2,7,true,10,2048).unwrap();
        assert!(channel.start(h,b,10));
        let c=channel.admit_metadata(h,1,1,8,true,10,2048).unwrap();
        assert!(channel.start(h,c,10));
        let d=channel.admit_metadata(h,1,1,9,false,10,2048).unwrap();
        assert!(channel.start(h,d,10));
        assert!(channel.admit_metadata(h,1,1,7,true,11,2048).is_none());
        assert!(channel.admit_metadata(h,1,3,9,true,11,2048).is_none());
        for ticket in [a,b,c,d]{assert!(channel.finish(h,ticket,true));}
        assert!(channel.close(h));
    }
    #[test]
    fn metadata_lane_model_matches_measured_eight_worker_cap() {
        let channel=ShadowChannel::default();
        let h=channel.open_with_lanes(1,8).unwrap();
        let tickets:Vec<i64>=(1..=8).map(|source|{
            let ticket=channel.admit_metadata(h,1,1,source,false,10,2048).unwrap();
            assert!(channel.start(h,ticket,10));
            ticket
        }).collect();
        assert!(channel.admit_metadata(h,1,1,9,false,10,2048).is_some());
        for ticket in tickets{assert!(channel.finish(h,ticket,true));}
        assert!(channel.close(h));
    }
    #[test]
    fn queued_cancel_cannot_confirm_a_running_producer() {
        let channel=ShadowChannel::default();
        let h=channel.open(1).unwrap();
        let running=channel.admit(h,1,1,false,5,100,8).unwrap();
        assert!(channel.start(h,running,6));
        assert!(!channel.finish(h,running,false));
        assert!(channel.finish(h,running,true));
        assert!(channel.close(h));
    }
    #[test]
    fn incompatible_actual_order_is_not_reported_as_parity() {
        let channel=ShadowChannel::default();
        let h=channel.open(1).unwrap();
        let optional=channel.admit(h,1,1,true,5,100,8).unwrap();
        let mandatory=channel.admit(h,1,2,false,6,100,8).unwrap();
        assert!(!channel.start(h,optional,7));
        assert!(channel.finish(h,mandatory,true));
        assert!(channel.close(h));
    }
}

/// Eligibility-only warm demand policy over actual immutable clock/budget
/// observations. This cannot admit a network request or change quality.
/// Unknown/stale or unqualified observations keep the existing optional
/// limit; the platform still enforces pressure, cache and request admission.
#[allow(clippy::too_many_arguments)] // Flat JNI observation fields.
pub fn warm_limit(op:i32,limit:i32,local:bool,advancing:bool,now:i64,observed:i64,
    buffered:i64,speed:f32,high:i64,allocator:i64,budget:i64,cache:i64,forecast:i64)->Option<i32>{
    if !(0..=2).contains(&limit)||!(1..=2).contains(&op){return None;}
    if !local||!advancing||now<0||observed<0||buffered<0||!speed.is_finite()||!(0.5..=1.5).contains(&speed){return Some(limit);}
    let elapsed=now.checked_sub(observed)?;
    if !(0..=2000).contains(&elapsed){return Some(limit);}
    let remaining=buffered.checked_sub((elapsed as f64*speed as f64).ceil() as i64)?;
    if op==1{return Some(if remaining>=25_000{limit.min(1)}else{limit});}
    if high<=0||remaining<high||allocator<0||budget<=0||cache<0||forecast<0{return Some(limit);}
    let available=budget-allocator.min(budget);
    Some(if cache>=available||forecast>available-cache{0}else{limit})
}
#[cfg(test)]
mod warm_demand_tests {
    use super::warm_limit;
    #[test]
    fn exact_qualified_fresh_clock_and_budget_boundaries(){
        let f=|op,now,buffered,speed,cache,forecast|warm_limit(op,2,true,true,now,1000,buffered,speed,25_000,45,60,cache,forecast);
        assert_eq!(f(1,3000,28_000,1.5,0,0),Some(1));
        assert_eq!(f(1,3000,27_999,1.5,0,0),Some(2));
        assert_eq!(f(1,3001,50_000,1.0,0,0),Some(2));
        assert_eq!(f(2,2000,30_000,1.0,5,10),Some(2));
        assert_eq!(f(2,2000,30_000,1.0,6,10),Some(0));
        assert_eq!(f(2,2000,30_000,1.0,15,0),Some(0));
        assert_eq!(f(2,2000,30_000,f32::NAN,15,0),Some(2));
        assert_eq!(f(2,2000,30_000,1.0,15,-1),Some(2));
    }
}

/// Actual finite foreground provider worker limit. Android snapshots platform
/// capability/pressure before this decision; speculation and decoder limits
/// are not controlled by this policy. Invalid source counts reject to adapter.
pub fn foreground_workers(feeds:i32,cores:i32,low_ram:bool,low_memory:bool,thermal:i32,
                          os_surplus:i64,jvm_headroom:i64)->Option<i32>{
    if !(1..=8).contains(&feeds) {return None;}
    let baseline=feeds.min(4);
    if low_ram||low_memory||!(0..=2).contains(&thermal)||cores<6||
        os_surplus<512*1024*1024||jvm_headroom<192*1024*1024 {Some(baseline)}
    else {Some(feeds)}
}
#[cfg(test)]
mod foreground_worker_tests{
    use super::foreground_workers;
    #[test]
    fn only_capable_foreground_uses_more_than_four_workers(){
        let mib=1024*1024;
        for feeds in 1..=8 {
            assert_eq!(foreground_workers(feeds,6,false,false,2,512*mib,192*mib),Some(feeds));
            assert_eq!(foreground_workers(feeds,5,false,false,2,512*mib,192*mib),Some(feeds.min(4)));
            assert_eq!(foreground_workers(feeds,6,false,false,2,512*mib-1,192*mib),Some(feeds.min(4)));
            assert_eq!(foreground_workers(feeds,6,false,false,2,512*mib,192*mib-1),Some(feeds.min(4)));
            assert_eq!(foreground_workers(feeds,6,false,true,2,512*mib,192*mib),Some(feeds.min(4)));
            assert_eq!(foreground_workers(feeds,6,true,false,2,512*mib,192*mib),Some(feeds.min(4)));
            assert_eq!(foreground_workers(feeds,6,false,false,-1,512*mib,192*mib),Some(feeds.min(4)));
            assert_eq!(foreground_workers(feeds,6,false,false,3,512*mib,192*mib),Some(feeds.min(4)));
        }
        assert_eq!(foreground_workers(0,8,false,false,0,i64::MAX,i64::MAX),None);
        assert_eq!(foreground_workers(9,8,false,false,0,i64::MAX,i64::MAX),None);
    }
}

/// One bounded snapshot of Android's sleeping waiters, ordered by deadline
/// and request id. No URLs or VM objects cross this boundary. Return 0 for
/// invalid input, 1 for full, 2 for wait-in-place, 3 to grant the head or
/// 4 + insertion index for a new sleeping waiter.
pub fn recovery_admission(
    id: i64, deadline: i64, now: i64, next_probe: i64, busy: bool, limit: i32, rows: &[i64],
) -> Option<i32> {
    if !rows.len().is_multiple_of(2) || rows.len() > 32 {
        return None;
    }
    let mut ranked = [0_i64; 48];
    for (row, target) in rows.chunks_exact(2).zip(ranked.chunks_exact_mut(3)) {
        target[..2].copy_from_slice(row);
    }
    ranked_recovery_admission(id, deadline, now, next_probe, busy, limit, 0, &ranked[..rows.len() / 2 * 3])
}

/// Rows carry id, deadline, priority. Programme refill has priority zero.
/// Preparation can wait but cannot consume the last available wait slot.
#[allow(clippy::too_many_arguments)]
pub fn ranked_recovery_admission(
    id: i64, deadline: i64, now: i64, next_probe: i64, busy: bool, limit: i32,
    priority: i64, rows: &[i64],
) -> Option<i32> {
    if id <= 0 || !(0..=1).contains(&priority) || !(1..=16).contains(&limit)
        || !rows.len().is_multiple_of(3) || rows.len() > limit as usize * 3 {
        return None;
    }
    let target = (priority, deadline, id);
    let mut previous = None;
    let mut position = 0;
    let mut present = false;
    for (i, row) in rows.chunks_exact(3).enumerate() {
        let key = (row[2], row[1], row[0]);
        if row[0] <= 0 || !(0..=1).contains(&row[2]) || previous.is_some_and(|prior| prior >= key)
            || rows[..i*3].chunks_exact(3).any(|prior| prior[0] == row[0])
        {
            return None;
        }
        previous = Some(key);
        if row[0] == id {
            if key != target { return None; }
            present = true;
        } else if key < target {
            position += 1;
        }
    }
    let count = rows.len() / 3;
    let can_grant = position == 0 && !busy && now >= next_probe;
    Some(if !present && (count == limit as usize || (priority == 1 && count + 1 == limit as usize && !can_grant)) {
        1
    } else if can_grant {
        3
    } else if present {
        2
    } else {
        4 + position
    })
}

#[cfg(test)]
#[test]
fn recovery_admission_enforces_bounds_order_identity_and_cooldown() {
    let decide = |id, deadline, now, busy, rows: &[i64]| {
        recovery_admission(id, deadline, now, 10, busy, 2, rows)
    };
    let full = [2, 50, 3, 50];
    assert_eq!(decide(2,50,10,false,&full),Some(3));
    assert_eq!(decide(2,50,10,true,&full),Some(2));
    assert_eq!(decide(2,50,9,false,&full),Some(2));
    assert_eq!(decide(3,50,10,false,&full),Some(2));
    assert_eq!(decide(4,40,10,false,&full),Some(1));
    assert_eq!(decide(4,40,9,false,&full[..2]),Some(4));
    assert_eq!(decide(4,50,10,false,&full[..2]),Some(5));
    assert_eq!(decide(4,40,10,false,&full[..2]),Some(3));
    assert_eq!(decide(2,51,10,false,&full),None);
    for invalid in [&[1][..], &[2,50,1,50], &[2,50,2,51], &[1,1,2,2,3,3]] {
        assert_eq!(decide(2,50,10,false,invalid),None);
    }
}

#[cfg(test)]
#[test]
fn recovery_admission_reserves_refill_and_orders_it_before_preparation() {
    let candidate = [2, 20, 1];
    assert_eq!(ranked_recovery_admission(3, 30, 11, 10, true, 2, 1, &candidate), Some(1));
    assert_eq!(ranked_recovery_admission(3, 30, 11, 10, true, 2, 0, &candidate), Some(4));
    let ranked = [3, 30, 0, 2, 20, 1];
    assert_eq!(ranked_recovery_admission(3, 30, 11, 10, false, 2, 0, &ranked), Some(3));
    assert_eq!(ranked_recovery_admission(2, 20, 11, 10, false, 2, 1, &ranked), Some(2));
    assert_eq!(ranked_recovery_admission(2, 20, 11, 10, false, 2, 1, &[2, 20, 1, 3, 30, 0]), None);
}
