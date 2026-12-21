//! Opt-in bounded native boundary receipts. Endpoint only; completed calls
//! publish local counters using try_lock so a diagnostic can never wait on
//! another hot-path metric writer. Busy/dropped samples remain unknown.
use std::sync::{Mutex, MutexGuard, LockResult, OnceLock, TryLockError};
use std::sync::atomic::{AtomicU64,Ordering};
use std::time::Instant;

#[derive(Clone,Copy)]
pub(crate) enum Op { MapFused, BoundFloor, TowerOrder, CastPrediction, HudFull, HudPose, HudUpload, HudPresence }
pub(crate) const OPS:usize=8;
pub(crate) const ROW_WORDS:usize=10;
// calls, accepted, JNI primitive read/write bytes, direct read/write bytes,
// instrumented mutex acquisitions, elapsed lock acquisition ns, observed
// native vector allocation capacity bytes, observed contended acquisitions. Not OS/GPU/allocator overhead.
pub(crate) const WORDS:usize=2+OPS*ROW_WORDS;
static ACTIVE:AtomicU64=AtomicU64::new(0);
static NEXT:AtomicU64=AtomicU64::new(0);
static DROPPED:AtomicU64=AtomicU64::new(0);
#[cfg(test)] static TEST_CONTENDED:std::sync::atomic::AtomicBool=std::sync::atomic::AtomicBool::new(false);
static ROWS:OnceLock<Mutex<[[u64;ROW_WORDS];OPS]>>=OnceLock::new();
fn rows()->&'static Mutex<[[u64;ROW_WORDS];OPS]>{ROWS.get_or_init(||Mutex::new([[0;ROW_WORDS];OPS]))}
pub(crate) fn begin()->Option<i64>{
    let mut table=rows().try_lock().ok()?;
    if ACTIVE.load(Ordering::Acquire)!=0{return None;}
    let token=NEXT.fetch_add(1,Ordering::Relaxed).checked_add(1)?;
    let wire=i64::try_from(token).ok()?;
    *table=[[0;ROW_WORDS];OPS];DROPPED.store(0,Ordering::Release);
    ACTIVE.store(token,Ordering::Release);
    Some(wire)
}
pub(crate) fn finish(token:i64)->Option<[i64;WORDS]>{
    let token=u64::try_from(token).ok()?;
    if token==0||ACTIVE.compare_exchange(token,0,Ordering::AcqRel,Ordering::Acquire).is_err(){return None;}
    finished_rows(token)
}
fn finished_rows(token:u64)->Option<[i64;WORDS]>{
    let table=rows().try_lock().ok()?;
    // A new probe may have started between deactivation and this lock.
    // Its counters must never be published under the previous token.
    if NEXT.load(Ordering::Relaxed)!=token{return None;}
    let mut out=[0;WORDS];out[0]=i64::try_from(token).ok()?;
    out[1]=i64::try_from(DROPPED.load(Ordering::Acquire)).ok()?;
    for (i,row) in table.iter().enumerate(){for (j,value) in row.iter().enumerate(){out[2+i*ROW_WORDS+j]=i64::try_from(*value).ok()?;}}
    Some(out)
}
pub(crate) struct Scope {token:u64,op:Op,row:[u64;ROW_WORDS]}
impl Scope {
    pub(crate) fn new(op:Op)->Self{
        let token=ACTIVE.load(Ordering::Relaxed);
        let mut row=[0;ROW_WORDS];row[0]=1;
        Self{token,op,row}
    }
    fn add(&mut self,i:usize,value:usize){if self.token!=0{self.row[i]=self.row[i].saturating_add(value as u64);}}
    pub(crate) fn accept(&mut self){self.add(1,1);}
    pub(crate) fn read(&mut self,bytes:usize){self.add(2,bytes);}
    pub(crate) fn write(&mut self,bytes:usize){self.add(3,bytes);}
    pub(crate) fn direct_read(&mut self,bytes:usize){self.add(4,bytes);}
    pub(crate) fn direct_write(&mut self,bytes:usize){self.add(5,bytes);}
    pub(crate) fn alloc(&mut self,bytes:usize){self.add(8,bytes);}
    pub(crate) fn lock<'a,T>(&mut self,mutex:&'a Mutex<T>)->LockResult<MutexGuard<'a,T>>{
        if self.token==0{return mutex.lock();}
        let start=Instant::now();
        // Only diagnostic calls probe contention; production uses the
        // original mutex.lock path. WouldBlock is an actual observation.
        let value=match mutex.try_lock(){
            Ok(guard)=>Ok(guard),
            Err(TryLockError::WouldBlock)=>{
                self.add(9,1);
                #[cfg(test)] TEST_CONTENDED.store(true,Ordering::Release);
                mutex.lock()
            },
            Err(TryLockError::Poisoned(error))=>Err(error),
        };
        self.add(6,1);
        self.row[7]=self.row[7].saturating_add(start.elapsed().as_nanos().min(u64::MAX as u128) as u64);
        value
    }
}
impl Drop for Scope{
    fn drop(&mut self){
        if self.token==0||ACTIVE.load(Ordering::Acquire)!=self.token{return;}
        if let Ok(mut table)=rows().try_lock(){
            if ACTIVE.load(Ordering::Acquire)!=self.token{return;}
            let row=&mut table[self.op as usize];
            for (total,value) in row.iter_mut().zip(self.row){*total=total.saturating_add(value);}
        }else if ACTIVE.load(Ordering::Acquire)==self.token{DROPPED.fetch_add(1,Ordering::Relaxed);}
    }
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test] fn exact_completed_receipts_and_stale_scope_rejection(){
        let token=begin().unwrap();
        assert!(begin().is_none());
        let late=Scope::new(Op::MapFused);
        {
            let mut s=Scope::new(Op::BoundFloor);
            let lock=Mutex::new(0);
            let _guard=s.lock(&lock).unwrap();
            s.write(28);s.accept();
        }
        for op in [Op::CastPrediction, Op::HudFull, Op::HudPose, Op::HudUpload, Op::HudPresence] {
            let mut receipt = Scope::new(op);
            receipt.read(8);
            receipt.direct_read(16);
            receipt.direct_write(32);
            receipt.alloc(64);
            receipt.accept();
        }
        let out=finish(token).unwrap();
        for index in 3..OPS {
            let at = 2 + index * ROW_WORDS;
            assert_eq!(&out[at..at+6], &[1,1,8,0,16,32]);
            assert_eq!(out[at+8], 64);
        }
        let at=2+ROW_WORDS;
        assert_eq!(&out[at..at+7],&[1,1,0,28,0,0,1]);
        assert_eq!(out[at+9],0);
        let next=begin().unwrap();drop(late);
        assert!(finished_rows(token as u64).is_none());
        let mutex=std::sync::Arc::new(Mutex::new(0));let guard=mutex.lock().unwrap();
        let worker_mutex=mutex.clone();
        TEST_CONTENDED.store(false,Ordering::Release);
        let worker=std::thread::spawn(move||{
            let mut scope=Scope::new(Op::TowerOrder);
            let _guard=scope.lock(&worker_mutex).unwrap();scope.accept();
        });
        let deadline=Instant::now()+std::time::Duration::from_secs(2);
        while !TEST_CONTENDED.load(Ordering::Acquire)&&Instant::now()<deadline{std::thread::yield_now();}
        let observed=TEST_CONTENDED.load(Ordering::Acquire);
        drop(guard);worker.join().unwrap();
        assert!(observed);
        let out=finish(next).unwrap();
        assert_eq!(out[2],0);
        let at=2+2*ROW_WORDS;
        assert_eq!(out[at+6],1);assert_eq!(out[at+9],1);
        assert!(finish(token).is_none());
    }
}
