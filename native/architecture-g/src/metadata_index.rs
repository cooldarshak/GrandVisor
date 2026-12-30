//! Bounded native metadata membership index. In its explicitly selected
//! candidate route, Rust owns hit/miss and LRU membership decisions; Kotlin
//! still owns payload bytes and every freshness/no-store/authorization gate.
//! No URL, token, media body or authorization crosses this model.
use std::sync::Mutex;
const MAX_PLAYLISTS: usize = 24;
const MAX_INITS: usize = 11;
pub(crate) const MAX: usize = MAX_PLAYLISTS + MAX_INITS;
pub(crate) const RECEIPT_WORDS: usize = MAX + 3;
const MAX_INIT_ENTRY_BYTES: i64 = 64 * 1024;
// Preserve the original byte budget as slot count increases for programme audio.
const MAX_INIT_BYTES: i64 = 8 * MAX_INIT_ENTRY_BYTES;
// Keep in sync with FiniteArchiveMetadataReuse. Individual input limits
// stay independent of the total for a full camera and programme set.
const MAX_PLAYLIST_WEIGHT:i64=16_384;
const MAX_SINGLE_WEIGHT:i64=12_000;
#[derive(Clone, Copy)]
struct Entry {key:i64,kind:i32,scope:i64,expires:i64,weight:i64,warm:bool,order:u64}
#[derive(Clone)]
struct Index { entries:[Option<Entry>;MAX], serial:u64 }
impl Default for Index {
    fn default() -> Self { Self { entries: [None; MAX], serial: 0 } }
}
impl Index {
    fn touch(&mut self)->Option<u64>{self.serial=self.serial.checked_add(1)?;Some(self.serial)}
    fn matches(&self,keys:&[i64])->bool{
        self.entries.iter().flatten().count()==keys.len()&&
            keys.iter().enumerate().all(|(i,k)|*k>0&&!keys[..i].contains(k)&&self.entries.iter().flatten().any(|e|e.key==*k))
    }
    fn evict(&mut self,kind:i32){
        loop {
            let (count,weight)=self.entries.iter().flatten().filter(|e|e.kind==kind)
                .fold((0,0),|(n,w),e|(n+1,w+e.weight));
            if (kind==1&&count<=MAX_PLAYLISTS&&weight<=MAX_PLAYLIST_WEIGHT)||(kind==2&&count<=MAX_INITS&&weight<=MAX_INIT_BYTES){break;}
            if let Some((i,_))=self.entries.iter().enumerate()
                .filter_map(|(i,e)|e.filter(|e|e.kind==kind).map(|e|(i,e.order))).min_by_key(|(_,order)|*order){
                self.entries[i]=None;
            }else{break;}
        }
    }
    #[allow(clippy::too_many_arguments)]
    fn command(&mut self,op:i32,kind:i32,key:i64,scope:i64,at:i64,weight:i64,flags:i32,keys:&[i64])->Option<i32>{
        let mut result=1;
        let owned=matches!(op,7..=9);
        let effective=match op{7=>1,8=>3,9=>4,_=>op};
        if owned&&!keys.is_empty(){return None;}
        match effective{
            1=>{
                let limit = match kind { 1 => MAX_SINGLE_WEIGHT, 2 => MAX_INIT_ENTRY_BYTES, _ => return None };
                if key<=0||scope<0||at<=0||!(1..=limit).contains(&weight)||flags&!1!=0{return None;}
                let order=self.touch()?;
                // At full total capacity, insert must evict within its own
                // kind before reserving a slot; the other kind is independent.
                let index=self.entries.iter().position(|e|e.is_some_and(|e|e.key==key));
                if let Some(i)=index{
                    if self.entries[i]?.kind!=kind{return None;}
                    self.entries[i]=None;
                }
                if self.entries.iter().all(Option::is_some){
                    let (i,_)=self.entries.iter().enumerate()
                        .filter_map(|(i,e)|e.filter(|e|e.kind==kind).map(|e|(i,e.order))).min_by_key(|(_,o)|*o)?;
                    self.entries[i]=None;
                }
                let slot=self.entries.iter_mut().find(|e|e.is_none())?;
                *slot=Some(Entry{key,kind,scope,expires:at,weight,warm:flags&1!=0,order});
                self.evict(kind);
            },
            2|5|6=>{
                if !matches!(kind,1|2)||key<0||scope<0||flags&!3!=0{return None;}
                // The candidate runs against exactly the retained index after
                // the owner's prune, using that same elapsed-time snapshot.
                // Unlike the legacy diagnostic operation, an invalid input
                // cannot touch the LRU or consume a warm marker. Neither a
                // stale model nor a partial membership match can decide a hit.
                if (op==5||op==6) && (at<0||weight!=0||
                    (op==5&&!self.matches(keys))||(op==6&&!keys.is_empty())||
                    self.entries.iter().flatten().any(|e|e.expires<=at)){
                    return None;
                }
                result=3;
                if let Some(i)=self.entries.iter().position(|e|e.is_some_and(|e|e.key==key&&e.kind==kind)){
                    let accepted=flags&1==0 || scope!=0&&self.entries[i]?.scope==scope;
                    // In the single-owner candidate, Kotlin does not touch the
                    // payload map after a scope-rejected native miss. Legacy
                    // op2/op5 preserve their existing mirror-access behavior.
                    if op!=6 || accepted {
                        let order=self.touch()?;
                        let e=self.entries[i].as_mut()?;
                        e.order=order;
                        if accepted {
                            result=2;
                            if flags&2==0{e.warm=false;}
                        }
                    }
                }
            },
            3=>{if at<0{return None;}for e in &mut self.entries{if e.is_some_and(|e|e.expires<=at){*e=None;}}},
            4=>{for e in &mut self.entries{if e.is_some_and(|e|e.warm){*e=None;}}},
            _=>return None,
        }
        if op==6||owned { Some(result) } else { self.matches(keys).then_some(result) }
    }
    /// Transactional candidate mutation; return only retired opaque keys and
    /// the next expiry. No Kotlin-supplied expected membership or LRU scan.
    #[allow(clippy::too_many_arguments)] // Same fields as the JNI command above.
    fn mutate(&mut self,op:i32,kind:i32,key:i64,scope:i64,at:i64,weight:i64,flags:i32)->Option<[i64;RECEIPT_WORDS]>{
        if !matches!(op,7..=9){return None;}
        let mut staged=self.clone();
        staged.command(op,kind,key,scope,at,weight,flags,&[])?;
        if op==7&&!staged.entries.iter().flatten().any(|e|e.key==key){return None;}
        let mut out=[0i64;RECEIPT_WORDS];let mut removed=0usize;
        for entry in self.entries.iter().flatten(){
            if !staged.entries.iter().flatten().any(|e|e.key==entry.key){out[3+removed]=entry.key;removed+=1;}
        }
        out[0]=removed as i64;
        out[1]=staged.entries.iter().flatten().count() as i64;
        out[2]=staged.entries.iter().flatten().map(|e|e.expires).min().unwrap_or(i64::MAX);
        *self=staged;Some(out)
    }
}
#[derive(Default)]
struct Registry { next:i64,indices:std::collections::BTreeMap<i64,Index> }
#[derive(Default)]
pub struct MetadataIndexChannel(Mutex<Registry>);
impl MetadataIndexChannel{
    #[cfg(any(target_os = "android", test))]
    pub(crate) fn active_count(&self) -> Option<i64> {
        Some(self.0.try_lock().ok()?.indices.len() as i64)
    }

    pub fn open(&self)->Option<i64>{
        let mut r=self.0.try_lock().ok()?;
        if r.indices.len()>=8{return None;}
        let id=r.next.checked_add(1)?;r.next=id;r.indices.insert(id,Index::default());Some(id)
    }
    #[allow(clippy::too_many_arguments)]
    pub fn command(&self,h:i64,op:i32,kind:i32,key:i64,scope:i64,at:i64,weight:i64,flags:i32,keys:&[i64])->Option<i32>{
        if !(1..=6).contains(&op){return None;}
        let mut registry = self.0.try_lock().ok()?;
        let index = registry.indices.get_mut(&h)?;
        // Only the owned lookup bypasses reconciliation. Legacy mutations
        // must not evict, touch or consume entries on a membership mismatch.
        if op == 6 { return index.command(op,kind,key,scope,at,weight,flags,keys); }
        let mut staged = index.clone();
        let result = staged.command(op,kind,key,scope,at,weight,flags,keys)?;
        *index = staged;
        Some(result)
    }
    #[allow(clippy::too_many_arguments)]
    pub fn mutate(&self,h:i64,op:i32,kind:i32,key:i64,scope:i64,at:i64,weight:i64,flags:i32)->Option<[i64;RECEIPT_WORDS]>{
        self.0.try_lock().ok()?.indices.get_mut(&h)?.mutate(op,kind,key,scope,at,weight,flags)
    }
    pub fn close(&self,h:i64)->bool{
        self.0.lock().ok().is_some_and(|mut r|r.indices.remove(&h).is_some())
    }
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn ten_video_inits_and_programme_audio_coexist_with_all_manifests() {
        let mut index = Index::default();
        for key in 1..=35 {
            let kind = if key <= 24 { 1 } else { 2 };
            let receipt = index.mutate(7,kind,key,7,100,500,1).unwrap();
            assert_eq!(&receipt[..3], &[0,key,100]);
        }
        assert_eq!(index.command(6,2,25,7,1,0,3,&[]), Some(2));
        let receipt = index.mutate(7,2,36,7,100,500,1).unwrap();
        assert_eq!(&receipt[..4], &[1,35,100,26]);
        let receipt = index.mutate(9,0,0,0,0,0,0).unwrap();
        assert_eq!(&receipt[..3], &[35,0,i64::MAX]);
        assert_eq!(receipt.len(), 38);
        assert!(receipt[3..].contains(&36));
    }

    #[test]
    fn byte_limit_replacement_and_refused_legacy_receipt_preserve_authority() {
        let index = MetadataIndexChannel::default();
        let h = index.open().unwrap();
        for key in 1..=11 {
            let weight = if key <= 7 { 65536 } else { 16384 };
            let receipt = index.mutate(h,7,2,key,7,100,weight,0).unwrap();
            assert_eq!(&receipt[..3], &[0,key,100]);
        }
        // Neither invalid size nor a bogus survivor set can replace key 1 or promote it.
        assert!(index.mutate(h,7,2,1,8,200,65537,0).is_none());
        assert!(index.command(h,1,2,1,8,200,1,0,&[1]).is_none());
        assert_eq!(index.command(h,6,2,1,8,10,0,1,&[]), Some(3));
        let receipt = index.mutate(h,7,2,11,7,100,16385,0).unwrap();
        assert_eq!(&receipt[..4], &[1,10,100,1]);
        assert_eq!(index.command(h,6,2,11,7,10,0,1,&[]), Some(2));
        assert!(index.close(h));
    }

    #[test]
    fn counts_follow_exact_metadata_index_ownership() {
        let channel = MetadataIndexChannel::default();
        let old = channel.open().unwrap();
        let current = channel.open().unwrap();
        assert_eq!(channel.active_count(), Some(2));
        assert!(channel.close(old));
        assert!(!channel.close(old));
        assert_eq!(channel.active_count(), Some(1));
        assert!(channel.close(current));
        assert_eq!(channel.active_count(), Some(0));
    }

    #[test]
    fn owned_mutations_return_exact_evictions_expiry_and_preserve_other_kind(){
        let mut i=Index::default();
        let a=i.mutate(7,1,1,7,100,8200,1).unwrap();assert_eq!(&a[..3],&[0,1,100]);
        let b=i.mutate(7,2,2,0,200,1,0).unwrap();assert_eq!(&b[..3],&[0,2,100]);
        let c=i.mutate(7,1,3,7,300,8200,0).unwrap();assert_eq!(&c[..4],&[1,2,200,1]);
        assert_eq!(i.command(6,1,1,7,50,0,1,&[]),Some(3));
        assert_eq!(i.command(6,1,3,7,50,0,1,&[]),Some(2));
        let d=i.mutate(8,0,0,0,200,0,0).unwrap();assert_eq!(&d[..4],&[1,1,300,2]);
        let e=i.mutate(9,0,0,0,0,0,0).unwrap();assert_eq!(&e[..3],&[0,1,300]);
        assert!(i.mutate(7,1,4,0,400,12001,0).is_none());
        assert_eq!(i.command(6,1,3,7,200,0,1,&[]),Some(2));
    }
    #[test]
    fn exact_membership_scope_lru_and_unused_warm(){
        let mut i=Index::default();
        assert_eq!(i.command(1,1,1,7,100,100,1,&[1]),Some(1));
        assert_eq!(i.command(1,2,2,0,200,1,1,&[1,2]),Some(1));
        assert_eq!(i.command(2,1,1,8,0,0,1,&[1,2]),Some(3));
        assert_eq!(i.command(2,1,1,7,0,0,1,&[1,2]),Some(2));
        assert_eq!(i.command(4,0,0,0,0,0,0,&[1]),Some(1));
        assert_eq!(i.command(3,0,0,0,100,0,0,&[]),Some(1));
    }
    #[test]
    fn full_replay_set_survives_until_aggregate_limit() {
        let mut i = Index::default();
        for k in 1..=19 {
            let weight = if k <= 8 { 20 } else { 1397 };
            let mutation = i.mutate(7,1,k,7,100,weight,0).unwrap();
            assert_eq!(mutation[0], 0);
        }
        let used = 8 * 20 + 11 * 1397;
        assert_eq!(i.mutate(7,1,20,7,100,16384-used,0).unwrap()[0],0);
        let overflow = i.mutate(7,1,21,7,100,1,0).unwrap();
        assert_eq!(&overflow[..4], &[1,20,100,1]);
    }
    #[test]
    fn weighted_and_entry_limit_preserve_the_other_kind(){
        let mut i=Index::default();
        assert_eq!(i.command(1,2,1,0,100,1,0,&[1]),Some(1));
        assert_eq!(i.command(1,1,2,0,100,8200,0,&[1,2]),Some(1));
        assert_eq!(i.command(1,1,3,0,100,8200,0,&[1,3]),Some(1));
        assert_eq!(i.command(2,1,2,0,0,0,0,&[1,3]),Some(3));
        assert_eq!(i.command(2,1,3,0,0,0,0,&[1,3]),Some(2));
        assert_eq!(i.command(3,0,0,0,100,0,0,&[1]),None);
    }
    #[test]
    fn rejected_candidate_scope_does_not_promote_lru_before_eviction(){
        let mut i=Index::default();
        for key in 1..=24 {
            let ids:Vec<i64>=(1..=key).collect();
            assert_eq!(i.command(1,1,key,7,100,1,0,&ids),Some(1));
        }
        let serial=i.serial;
        assert_eq!(i.command(6,1,1,8,50,0,1,&[]),Some(3));
        assert_eq!(i.serial,serial);
        let survivors:Vec<i64>=(2..=25).collect();
        assert_eq!(i.command(1,1,25,7,100,1,0,&survivors),Some(1));
        assert_eq!(i.command(6,1,1,7,50,0,1,&[]),Some(3));
        assert_eq!(i.command(6,1,2,7,50,0,1,&[]),Some(2));
    }
    #[test]
    fn owner_lookup_uses_last_committed_membership_without_copying_keys(){
        let mut i=Index::default();
        assert_eq!(i.command(1,1,1,7,100,100,1,&[1]),Some(1));
        assert_eq!(i.command(6,1,1,7,50,0,1,&[]),Some(2));
        assert_eq!(i.command(6,1,1,8,50,0,1,&[]),Some(3));
        let serial=i.serial;
        assert_eq!(i.command(6,1,1,7,100,0,1,&[]),None);
        assert_eq!(i.command(6,1,1,7,50,0,1,&[1]),None);
        assert_eq!(i.serial,serial);
        assert_eq!(i.command(3,0,0,0,100,0,0,&[]),Some(1));
        assert_eq!(i.command(6,1,1,7,100,0,1,&[]),Some(3));
    }
    #[test]
    fn candidate_requires_exact_fresh_membership_and_keeps_invalid_attempts_non_mutating(){
        let mut i=Index::default();
        assert_eq!(i.command(1,1,1,7,100,100,1,&[1]),Some(1));
        assert_eq!(i.command(1,2,2,0,200,1,1,&[1,2]),Some(1));
        let before=i.serial;
        assert_eq!(i.command(5,1,1,7,50,0,1,&[1]),None);
        assert_eq!(i.command(5,1,1,7,50,0,1,&[1,1]),None);
        assert_eq!(i.command(5,1,1,7,100,0,1,&[1,2]),None);
        assert_eq!(i.command(5,1,1,7,-1,0,1,&[1,2]),None);
        assert_eq!(i.command(5,1,1,7,50,1,1,&[1,2]),None);
        assert_eq!(i.serial,before);
        assert!(i.entries.iter().flatten().all(|e|e.warm));
        assert_eq!(i.command(5,1,1,8,50,0,1,&[1,2]),Some(3));
        assert!(i.entries.iter().flatten().all(|e|e.warm));
        assert_eq!(i.command(5,1,1,7,50,0,3,&[1,2]),Some(2));
        assert!(i.entries.iter().flatten().all(|e|e.warm));
        assert_eq!(i.command(5,1,1,7,50,0,1,&[2,1]),Some(2));
        assert_eq!(i.command(5,2,0,0,50,0,0,&[1,2]),Some(3));
        assert_eq!(i.command(4,0,0,0,0,0,0,&[1]),Some(1));
        assert_eq!(i.command(3,0,0,0,100,0,0,&[]),Some(1));
        assert_eq!(i.command(5,1,1,7,100,0,1,&[]),Some(3));
    }
}
