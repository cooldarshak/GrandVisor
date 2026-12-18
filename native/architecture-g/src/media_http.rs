//! Android-only authorized media transport. No license/login requests enter this module.
use crate::bmff::Reader;
use reqwest::{Client,Response,Version,Url,Certificate};
use reqwest::header::{HeaderMap,HeaderName,HeaderValue,ACCEPT_ENCODING,RANGE,CONTENT_LENGTH,CONTENT_RANGE,CONTENT_ENCODING};
use std::{collections::HashMap,sync::{Arc,Condvar,Mutex,OnceLock},time::{Duration,Instant}};
use std::panic::{catch_unwind,AssertUnwindSafe};
use std::sync::atomic::{AtomicBool,AtomicU64,Ordering};
use sha2::{Digest,Sha256};

const MAX_CONFIG:usize=1024*1024;
const MAX_REQUEST:usize=128*1024;
const MAX_SESSIONS:usize=12;
const MANDATORY_RESERVE:usize=2;
fn may_reserve(active:usize,speculative:bool)->bool {
    active < if speculative {MAX_SESSIONS-MANDATORY_RESERVE}else{MAX_SESSIONS}
}
const MAX_READ:usize=64*1024;
const MAX_PENDING:usize=1024*1024;
const INVALID:i64=-1;
const TIMEOUT:i64=-2;
const IO:i64=-3;
const BUSY:i64=-4;
const EOF:i64=-5;
const CANCELLED:i64=-6;
const CLIENT_MISSING:i64=-7;
const PANIC:i64=-8;
// Local runtime/registry failure, never evidence of upstream transport.
const RUNTIME_FAILURE:i64=-9;
const CONFIRMED_TRANSPORT_IO:i64=-10;
const ADMISSION_WAIT:Duration=Duration::from_millis(1500);
type Result<T>=std::result::Result<T,i64>;

#[derive(Default)]
struct ClientMetrics {
    tcp_connector_calls:AtomicU64, admissions:AtomicU64, peak_sessions:AtomicU64, peak_chunk:AtomicU64, delivered:AtomicU64,
    accepted:AtomicU64, discarded:AtomicU64, retired:AtomicU64,
}
// The reqwest connector layer observes new TCP connection attempts, not
// requests or completed connections. HTTP/3 bypasses this hyper connector.
#[derive(Clone)]
struct CountConnector(Arc<ClientMetrics>);
#[derive(Clone)]
struct CountService<S>{inner:S,metrics:Arc<ClientMetrics>}
impl<S> tower::Layer<S> for CountConnector {
    type Service=CountService<S>;
    fn layer(&self,inner:S)->Self::Service{CountService{inner,metrics:self.0.clone()}}
}
impl<S,R> tower::Service<R> for CountService<S> where S:tower::Service<R> {
    type Response=S::Response;
    type Error=S::Error;
    type Future=S::Future;
    fn poll_ready(&mut self,cx:&mut std::task::Context<'_>)->std::task::Poll<std::result::Result<(),Self::Error>>{
        self.inner.poll_ready(cx)
    }
    fn call(&mut self,request:R)->Self::Future{
        self.metrics.tcp_connector_calls.fetch_add(1,Ordering::Relaxed);
        self.inner.call(request)
    }
}
struct State{
    serial:i64,
    client:Option<(i32,[u8;32],Client,Arc<ClientMetrics>)>,
    active:HashMap<i64,Option<Arc<BodyOwner<Body>>>>,
}
struct Body{
    response:Response,
    metrics:Arc<ClientMetrics>,
    metadata:Vec<u8>,
    pending:Vec<u8>,
    offset:usize,
    remaining:Option<u64>,
}
// This is the one disposal path, including a response cancelled before its
// handle is published. Account only accepted application chunks. Unread
// transport buffers have unknown sizes and are outside this accounting.
impl Drop for Body {
    fn drop(&mut self) {
        let unread=self.pending.len().saturating_sub(self.offset);
        self.pending.fill(0);
        self.metadata.fill(0);
        self.metrics.discarded.fetch_add(unread as u64,Ordering::Relaxed);
        self.metrics.retired.fetch_add(1,Ordering::Release);
    }
}
struct BodyOwner<T> {
    closing:AtomicBool,
    body:Mutex<Option<T>>,
}
impl<T> BodyOwner<T>{
    fn retire(&self,dispose:impl FnOnce(T)){
        self.closing.store(true,Ordering::Release);
        let mut guard=self.body.lock().unwrap_or_else(|poison|poison.into_inner());
        if let Some(body)=guard.take(){dispose(body);}
    }
}
static STATE:OnceLock<Mutex<State>>=OnceLock::new();
static SLOT_READY:Condvar=Condvar::new();
static RUNTIME:OnceLock<Option<tokio::runtime::Runtime>>=OnceLock::new();
fn state()->&'static Mutex<State>{
    STATE.get_or_init(||Mutex::new(State{serial:0,client:None,active:HashMap::new()}))
}
fn runtime()->Result<&'static tokio::runtime::Runtime>{
    RUNTIME.get_or_init(||tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2).enable_all().build().ok()).as_ref().ok_or(RUNTIME_FAILURE)
}
fn known_transport_source(mut cause:&(dyn std::error::Error+'static))->bool{
    use std::io::ErrorKind::*;
    for _ in 0..16{
        if let Some(io)=cause.downcast_ref::<std::io::Error>(){
            if matches!(io.kind(),ConnectionRefused|ConnectionReset|ConnectionAborted|NotConnected|BrokenPipe|TimedOut|NetworkUnreachable|HostUnreachable){return true;}
        }
        let Some(next)=cause.source()else{break;};cause=next;
    }
    false
}
fn request_error(e:reqwest::Error)->i64{
    if e.is_timeout(){TIMEOUT}else if known_transport_source(&e){CONFIRMED_TRANSPORT_IO}else{IO}
}
// The Java media loader's interrupt is observed while the real async I/O
// future is outstanding, rather than waiting for the entire socket timeout.
// The callback runs only on the initiating JNI thread; Tokio workers own
// network state and never retain a Java reference.
fn interruptible<T,F>(future:F,mut cancelled:impl FnMut()->bool)->Result<T>
where F:std::future::Future<Output=std::result::Result<T,reqwest::Error>>{
    runtime()?.block_on(async{
        tokio::pin!(future);
        loop{
            if cancelled(){return Err(CANCELLED);}
            tokio::select!{
                biased;
                result=&mut future=>return result.map_err(request_error),
                _=tokio::time::sleep(Duration::from_millis(20))=>{}
            }
        }
    })
}
fn protocol(mode:i32)->Result<Version>{
    match mode{1=>Ok(Version::HTTP_11),2=>Ok(Version::HTTP_2),3=>Ok(Version::HTTP_3),_=>Err(INVALID)}
}
fn origin(a:&Url,b:&Url)->bool{
    a.scheme()=="https"&&b.scheme()=="https"&&a.host_str()==b.host_str()&&
        a.port_or_known_default()==b.port_or_known_default()&&b.username().is_empty()&&b.password().is_none()
}
fn field<'a>(reader:&mut Reader<'a>,limit:usize)->Result<&'a [u8]>{
    let n=reader.u32().map_err(|_|INVALID)? as usize;
    if n>limit{return Err(INVALID);}
    reader.take(n).map_err(|_|INVALID)
}
fn append(out:&mut Vec<u8>,bytes:&[u8])->Result<()>{
    if bytes.len()>MAX_REQUEST||out.len().checked_add(4+bytes.len()).ok_or(INVALID)?>MAX_REQUEST{return Err(INVALID);}
    out.extend_from_slice(&(bytes.len() as u32).to_be_bytes());out.extend_from_slice(bytes);Ok(())
}
pub(crate) fn prepare(mode:i32,roots:&[u8])->Result<()>{
    let version=protocol(mode)?;
    if roots.len()>MAX_CONFIG{return Err(INVALID);}
    let hash:[u8;32]=Sha256::digest(roots).into();
    {
        let lock=state().lock().map_err(|_|RUNTIME_FAILURE)?;
        if lock.client.as_ref().is_some_and(|(m,h,_,_)|*m==mode&&*h==hash){return Ok(());}
    }
    let mut reader=Reader::new(roots);
    let count=reader.u32().map_err(|_|INVALID)?;
    if !(1..=512).contains(&count){return Err(INVALID);}
    let metrics=Arc::new(ClientMetrics::default());
    let mut builder=Client::builder().https_only(true).no_proxy()
        // The application recovery owner controls retries. Do not silently
        // multiply a single authorized media attempt inside this provider.
        .retry(reqwest::retry::never())
        .connector_layer(CountConnector(metrics.clone()))
        .redirect(reqwest::redirect::Policy::custom(|attempt|{
            if attempt.previous().len()>=5||attempt.previous().first().is_none_or(|first|!origin(first,attempt.url())){
                attempt.stop()
            }else{attempt.follow()}
        }))
        .connect_timeout(Duration::from_secs(8))
        .read_timeout(Duration::from_secs(8))
        .pool_idle_timeout(Duration::from_secs(30)).pool_max_idle_per_host(3);
    let mut certificates=Vec::with_capacity(count as usize);
    for _ in 0..count{
        let der=field(&mut reader,16384)?;
        certificates.push(Certificate::from_der(der).map_err(|_|INVALID)?);
    }
    reader.finish().map_err(|_|INVALID)?;
    builder=builder.tls_certs_only(certificates);
    builder=match version{
        Version::HTTP_11=>builder.http1_only(),
        Version::HTTP_2=>builder.http2_prior_knowledge(),
        Version::HTTP_3=>builder.http3_prior_knowledge().http3_max_idle_timeout(Duration::from_secs(8)),
        _=>return Err(INVALID),
    };
    let rt=runtime()?;
    let _guard=rt.enter();
    let client=builder.build().map_err(|_|RUNTIME_FAILURE)?;
    state().lock().map_err(|_|RUNTIME_FAILURE)?.client=Some((mode,hash,client,metrics));
    SLOT_READY.notify_all();Ok(())
}
pub(crate) fn metrics(mode:i32)->Option<[i64;11]>{
    let s=state().lock().ok()?;
    let (_,_,_,m)=s.client.as_ref().filter(|(p,_,_,_)|*p==mode)?;
    Some([m.admissions.load(Ordering::Relaxed) as i64,m.peak_sessions.load(Ordering::Relaxed) as i64,
        m.peak_chunk.load(Ordering::Relaxed) as i64,m.delivered.load(Ordering::Relaxed) as i64,MAX_SESSIONS as i64,MAX_PENDING as i64,
        if mode==3{-1}else{m.tcp_connector_calls.load(Ordering::Relaxed) as i64},
        m.accepted.load(Ordering::Relaxed) as i64,m.discarded.load(Ordering::Relaxed) as i64,
        m.retired.load(Ordering::Acquire) as i64,s.active.len() as i64])
}
pub(crate) fn active_counts() -> Option<[i64;2]> {
    let registry = state().try_lock().ok()?;
    Some([i64::from(registry.client.is_some()), registry.active.len() as i64])
}

pub(crate) fn retire(){if let Ok(mut s)=state().lock(){s.client=None;SLOT_READY.notify_all();}}
fn decode_request(packet:&[u8])->Result<(Url,HeaderMap)>{
    if packet.len()>MAX_REQUEST{return Err(INVALID);}
    let mut reader=Reader::new(packet);
    let url=Url::parse(std::str::from_utf8(field(&mut reader,32768)?).map_err(|_|INVALID)?).map_err(|_|INVALID)?;
    if url.scheme()!="https"||url.host_str().is_none()||!url.username().is_empty()||url.password().is_some()||url.fragment().is_some(){return Err(INVALID);}
    let count=reader.u32().map_err(|_|INVALID)?;
    if count>128{return Err(INVALID);}
    let mut headers=HeaderMap::new();
    for _ in 0..count{
        let name=HeaderName::from_bytes(field(&mut reader,256)?).map_err(|_|INVALID)?;
        let value=HeaderValue::from_bytes(field(&mut reader,32768)?).map_err(|_|INVALID)?;
        if matches!(name.as_str(),"host"|"range"|"accept-encoding"|"content-length"|"transfer-encoding"|"connection"|"proxy-authorization"|"upgrade"){return Err(INVALID);}
        if headers.insert(name,value).is_some(){return Err(INVALID);}
    }
    reader.finish().map_err(|_|INVALID)?;
    Ok((url,headers))
}
fn strict_range(response:&Response,start:u64,length:Option<u64>)->Result<Option<u64>>{
    let status=response.status().as_u16();
    if status!=200&&status!=206{return Ok(None);}
    let headers=response.headers();
    if headers.get_all(CONTENT_ENCODING).iter().any(|v|v!="identity"){return Err(INVALID);}
    let declared_values=headers.get_all(CONTENT_LENGTH);
    let mut declared=declared_values.iter();
    let size=declared.next().map(|v|v.to_str().ok().and_then(|s|s.parse::<u64>().ok()).ok_or(INVALID)).transpose()?;
    if declared.next().is_some(){return Err(INVALID);}
    if status==200{
        // A nonzero range cannot be satisfied by silently skipping bytes.
        if start!=0||length.is_some(){return Err(INVALID);}
        return Ok(size);
    }
    let range_values=headers.get_all(CONTENT_RANGE);
    let mut ranges=range_values.iter();
    let value=ranges.next().ok_or(INVALID)?.to_str().map_err(|_|INVALID)?;
    if ranges.next().is_some(){return Err(INVALID);}
    let (extent,total)=value.strip_prefix("bytes ").and_then(|v|v.split_once('/')).ok_or(INVALID)?;
    let (first,last)=extent.split_once('-').ok_or(INVALID)?;
    let first=first.parse::<u64>().map_err(|_|INVALID)?;
    let last=last.parse::<u64>().map_err(|_|INVALID)?;
    let total=total.parse::<u64>().map_err(|_|INVALID)?;
    let span=last.checked_sub(first).and_then(|x|x.checked_add(1)).ok_or(INVALID)?;
    if first!=start||last>=total||size.is_some_and(|n|n!=span)||length.is_some_and(|n|n!=span)||
        length.is_none()&&last.checked_add(1)!=Some(total){return Err(INVALID);}
    Ok(Some(span))
}
fn version_name(version:Version)->&'static str{
    match version{Version::HTTP_11=>"http/1.1",Version::HTTP_2=>"h2",Version::HTTP_3=>"h3",_=>"unknown"}
}
fn make_body(client:Client,metrics:Arc<ClientMetrics>,mode:i32,packet:&[u8],head:bool,start:u64,length:Option<u64>,cancelled:impl FnMut()->bool)->Result<Body>{
    let (url,headers)=decode_request(packet)?;
    let requested=protocol(mode)?;
    let mut request=if head{client.head(url)}else{client.get(url)}
        .version(requested).headers(headers).header(ACCEPT_ENCODING,"identity");
    if start>0||length.is_some(){
        let range=match length{
            Some(n) if n>0=>format!("bytes={start}-{}",start.checked_add(n-1).ok_or(INVALID)?),
            Some(_)=>return Err(INVALID),None=>format!("bytes={start}-")
        };
        request=request.header(RANGE,range);
    }
    // reqwest constructs its read-timeout Sleep in send(),
    // before the returned future is polled. Defer construction into the
    // Tokio runtime: calling send() on the JNI loader thread panics.
    let send_started = Instant::now();
    let response=interruptible(async move {request.send().await},cancelled)?;
    let headers_wait_ns = i64::try_from(send_started.elapsed().as_nanos()).unwrap_or(i64::MAX);
    if response.version()!=requested{return Err(INVALID);}
    let status=response.status().as_u16();
    let remaining=if head{Some(0)}else{strict_range(&response,start,length)?};
    let mut metadata=Vec::new();
    metadata.extend_from_slice(&(status as u32).to_be_bytes());
    metadata.extend_from_slice(&(remaining.and_then(|n|i64::try_from(n).ok()).unwrap_or(-1)).to_be_bytes());
    append(&mut metadata,version_name(response.version()).as_bytes())?;
    append(&mut metadata,response.url().as_str().as_bytes())?;
    let count=response.headers().len();
    if count>256{return Err(INVALID);}
    metadata.extend_from_slice(&(count as u32).to_be_bytes());
    for (name,value) in response.headers(){append(&mut metadata,name.as_str().as_bytes())?;append(&mut metadata,value.as_bytes())?;}
    // Optional fixed timing suffix consumed by the matching Android adapter. All durations are monotonic.
    metadata.extend_from_slice(&headers_wait_ns.to_be_bytes());
    Ok(Body{response,metrics,metadata,pending:Vec::new(),offset:0,remaining})
}
// A reserved slot must retire even on unwind, early validation failure,
// timeout, cancellation or failure after response creation. An unfinished
// reservation is never visible as an opened media body.
struct Reservation {id:i64,committed:bool}
impl Drop for Reservation{
    fn drop(&mut self){
        if !self.committed {
            if let Ok(mut s)=state().lock(){s.active.remove(&self.id);}
            SLOT_READY.notify_all();
        }
    }
}
fn reserve(mode:i32,speculative:bool,cancelled:&mut impl FnMut()->bool)->Result<(Reservation,Client,Arc<ClientMetrics>)>{
    let deadline=Instant::now()+ADMISSION_WAIT;
    loop{
        // JNI cancellation callback runs outside the registry mutex.
        if cancelled(){return Err(CANCELLED);}
        let mut s=state().lock().map_err(|_|RUNTIME_FAILURE)?;
        let (_,_,client,metrics)=s.client.as_ref().filter(|(m,_,_,_)|*m==mode).ok_or(CLIENT_MISSING)?;
        let (client,metrics)=(client.clone(),metrics.clone());
        if may_reserve(s.active.len(),speculative) {
            let id=s.serial.checked_add(1).ok_or(INVALID)?;
            s.serial=id;s.active.insert(id,None);
            metrics.admissions.fetch_add(1,Ordering::Relaxed);
            metrics.peak_sessions.fetch_max(s.active.len() as u64,Ordering::Relaxed);
            return Ok((Reservation{id,committed:false},client,metrics));
        }
        if speculative{return Err(BUSY);}
        let remaining=deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero(){return Err(BUSY);}
        let (guard,_)=SLOT_READY.wait_timeout(s,remaining.min(Duration::from_millis(20))).map_err(|_|RUNTIME_FAILURE)?;
        drop(guard);
    }
}
pub(crate) fn open(mode:i32,packet:&[u8],head:bool,start:i64,length:i64,speculative:bool,mut cancelled:impl FnMut()->bool)->Result<i64>{
    if start<0||length==0||length< -1{return Err(INVALID);}
    let admission_started = Instant::now();
    let (mut reservation,client,metrics)=reserve(mode,speculative,&mut cancelled)?;
    let admission_ns = i64::try_from(admission_started.elapsed().as_nanos()).unwrap_or(i64::MAX);
    let mut response=catch_unwind(AssertUnwindSafe(||make_body(client,metrics,mode,packet,head,start as u64,
        u64::try_from(length).ok(),&mut cancelled))).map_err(|_|PANIC)??;
    response.metadata.extend_from_slice(&admission_ns.to_be_bytes());
    if cancelled(){return Err(CANCELLED);}
    {
        let mut s=state().lock().map_err(|_|RUNTIME_FAILURE)?;
        let slot=s.active.get_mut(&reservation.id).ok_or(INVALID)?;
        *slot=Some(Arc::new(BodyOwner{closing:AtomicBool::new(false),body:Mutex::new(Some(response))}));
    }
    reservation.committed=true;
    Ok(reservation.id)
}
fn body(id:i64)->Result<Arc<BodyOwner<Body>>>{
    state().lock().map_err(|_|RUNTIME_FAILURE)?.active.get(&id).and_then(|x|x.clone()).ok_or(INVALID)
}
pub(crate) fn metadata(id:i64)->Result<Vec<u8>>{
    let owner=body(id)?;
    let guard=owner.body.lock().map_err(|_|RUNTIME_FAILURE)?;
    if owner.closing.load(Ordering::Acquire){return Err(CANCELLED);}
    Ok(guard.as_ref().ok_or(CANCELLED)?.metadata.clone())
}
pub(crate) fn read<C>(id:i64,maximum:usize,context:&mut C,
    mut cancelled:impl FnMut(&mut C)->bool,
    deliver:impl FnOnce(&mut C,&[u8])->Result<()>)->Result<usize>{
    if cancelled(context){return Err(CANCELLED);}
    if maximum==0||maximum>MAX_READ{return Err(INVALID);}
    let owner=body(id)?;
    let mut guard=owner.body.lock().map_err(|_|RUNTIME_FAILURE)?;
    if owner.closing.load(Ordering::Acquire){return Err(CANCELLED);}
    let b=guard.as_mut().ok_or(CANCELLED)?;
    let mut cancelled=|context:&mut C|owner.closing.load(Ordering::Acquire)||cancelled(context);
    if cancelled(context){return Err(CANCELLED);}
    if b.remaining==Some(0){return Err(EOF);}
    while b.offset==b.pending.len(){
        b.pending.fill(0);b.pending.clear();b.offset=0;
        let chunk=catch_unwind(AssertUnwindSafe(||interruptible(async {b.response.chunk().await},||cancelled(context)))).map_err(|_|PANIC)??;
        match chunk{
            Some(bytes) if bytes.is_empty()=>continue,
            Some(bytes)=>{
                if bytes.len()>MAX_PENDING||b.remaining.is_some_and(|n|bytes.len() as u64>n){return Err(INVALID);}
                b.metrics.peak_chunk.fetch_max(bytes.len() as u64,Ordering::Relaxed);
                b.pending.extend_from_slice(&bytes);
                b.metrics.accepted.fetch_add(bytes.len() as u64,Ordering::Relaxed);
            }
            None=>return if b.remaining.is_none(){Err(EOF)}else{Err(INVALID)},
        }
    }
    if cancelled(context){return Err(CANCELLED);}
    // Borrow the existing bounded pending buffer directly for the short JNI
    // copy; do not hold a Java array pin during network I/O. Advance the
    // cursor only after the destination confirms the copy.
    let count=crate::media_delivery::deliver_pending(&b.pending,&mut b.offset,maximum,
        |bytes|deliver(context,bytes)).map_err(|error|match error{
            crate::media_delivery::DeliveryError::Extent=>INVALID,
            crate::media_delivery::DeliveryError::Destination(code)=>code,
        })?;
    b.metrics.delivered.fetch_add(count as u64,Ordering::Relaxed);
    if let Some(n)=b.remaining.as_mut(){*n-=count as u64;}
    Ok(count)
}
pub(crate) fn close(id:i64)->bool{
    // Keep the slot reserved until the actual response and any active read
    // have retired. Close also cancels polling on a different loader thread.
    let owner=match state().lock(){
        Ok(s)=>match s.active.get(&id){Some(Some(owner))=>owner.clone(),Some(None)=>return false,None=>return true},
        Err(_)=>return false,
    };
    owner.retire(drop);
    if let Ok(mut s)=state().lock(){s.active.remove(&id);}else{return false;}
    SLOT_READY.notify_all();
    true
}

#[cfg(test)]
mod admission_tests {
    use super::*;
    #[test]
    fn speculative_admission_never_takes_the_last_two_selected_slots(){
        assert!(may_reserve(9,true));
        assert!(!may_reserve(10,true));
        assert!(may_reserve(10,false));
        assert!(may_reserve(11,false));
        assert!(!may_reserve(12,false));
    }
    #[test]
    fn retirement_waits_for_reader_and_disposes_once(){
        use std::sync::mpsc;
        let owner=Arc::new(BodyOwner{closing:AtomicBool::new(false),body:Mutex::new(Some(17))});
        let guard=owner.body.lock().unwrap();
        let (tx,rx)=mpsc::channel();
        let other=owner.clone();
        let thread=std::thread::spawn(move||other.retire(|n|tx.send(n).unwrap()));
        let deadline=Instant::now()+Duration::from_secs(2);
        while !owner.closing.load(Ordering::Acquire) && Instant::now()<deadline{
            std::thread::yield_now();
        }
        assert!(owner.closing.load(Ordering::Acquire));
        assert!(rx.try_recv().is_err());
        drop(guard);
        assert_eq!(rx.recv_timeout(Duration::from_secs(2)).unwrap(),17);
        thread.join().unwrap();
        owner.retire(|_|panic!("double disposal"));
        assert!(owner.body.lock().unwrap().is_none());
    }
    #[test]
    fn typed_transport_errors_are_distinct_from_unknown_or_tls_like_invalid_data(){
        use std::io::{Error,ErrorKind};
        for kind in [ErrorKind::ConnectionRefused,ErrorKind::ConnectionReset,ErrorKind::ConnectionAborted,
            ErrorKind::NotConnected,ErrorKind::BrokenPipe,ErrorKind::TimedOut,ErrorKind::NetworkUnreachable,ErrorKind::HostUnreachable]{
            assert!(known_transport_source(&Error::from(kind)));
        }
        for kind in [ErrorKind::InvalidData,ErrorKind::PermissionDenied,ErrorKind::Other,ErrorKind::InvalidInput,ErrorKind::NotFound]{
            assert!(!known_transport_source(&Error::from(kind)));
        }
        assert_ne!(CONFIRMED_TRANSPORT_IO,IO);
        assert_ne!(CONFIRMED_TRANSPORT_IO,RUNTIME_FAILURE);
    }
    #[test]
    fn missing_provider_is_not_session_capacity_or_network_failure() {
        retire();
        assert_eq!(open(1, &[], false, 0, -1, false, || false), Err(CLIENT_MISSING));
        assert_ne!(CLIENT_MISSING, BUSY);
        assert_ne!(CLIENT_MISSING, IO);
        assert_ne!(CLIENT_MISSING, RUNTIME_FAILURE);
        assert_ne!(RUNTIME_FAILURE, IO);
    }
}
