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
    // One metrics owner per installed transport, including root-store changes
    // that keep the same protocol. Open handles may drain after retirement.
    superseded:AtomicBool, active:AtomicU64,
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
type Transport=(i32,[u8;32],Client,Arc<ClientMetrics>);
struct Slot{
    metrics:Arc<ClientMetrics>,
    body:Option<Arc<BodyOwner<Body>>>,
}
impl Drop for Slot{
    fn drop(&mut self){self.metrics.active.fetch_sub(1,Ordering::Relaxed);}
}
#[derive(Default)]
struct State{
    serial:i64,
    // Identity, rather than a wrapping counter, prevents ABA after retire.
    // Every prepare, including a cache hit, supersedes older builders.
    latest:Option<Arc<()>>,
    client:Option<Transport>,
    active:HashMap<i64,Slot>,
}
impl State{
    fn current(&self,ticket:&Arc<()>)->bool{
        self.latest.as_ref().is_some_and(|latest|Arc::ptr_eq(latest,ticket))
    }
    fn detach(&mut self)->Option<Transport>{
        let old=self.client.take();
        if let Some((_,_,_,metrics))=&old{metrics.superseded.store(true,Ordering::Release);}
        old
    }
}
fn begin_prepare()->Result<Arc<()>>{
    let ticket=Arc::new(());
    state().lock().map_err(|_|RUNTIME_FAILURE)?.latest=Some(ticket.clone());
    Ok(ticket)
}
fn install(ticket:&Arc<()>,transport:Transport)->Result<()>{
    let previous={
        let mut s=state().lock().map_err(|_|RUNTIME_FAILURE)?;
        if !s.current(ticket){return Err(CANCELLED);}
        let old=s.detach();
        s.client=Some(transport);
        old
    };
    SLOT_READY.notify_all();
    drop(previous);
    Ok(())
}
// Durations are monotonic nanoseconds. -1 means the phase was never
// entered. Never report a failed send as observed response headers.
pub(crate) type OpenSpans=[i64;6]; // admission, prepare, headers OR failure, validation, HTTP status
pub(crate) type BodySpans=[i64;4]; // summed waits, first data wait, polls, last failed wait
fn elapsed_ns(start:Instant)->i64{
    i64::try_from(start.elapsed().as_nanos()).unwrap_or(i64::MAX)
}
fn record_wait(spans:&mut BodySpans,wait:i64,data:bool,failed:bool){
    spans[0]=spans[0].max(0).saturating_add(wait);
    if data && spans[1]<0{spans[1]=spans[0];}
    spans[2]=spans[2].max(0).saturating_add(1);
    if failed{spans[3]=wait;}
}
struct Body{
    waits:Option<BodySpans>,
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
    STATE.get_or_init(||Mutex::new(State::default()))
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
    let ticket=begin_prepare()?;
    let hash:[u8;32]=Sha256::digest(roots).into();
    {
        let lock=state().lock().map_err(|_|RUNTIME_FAILURE)?;
        if !lock.current(&ticket){return Err(CANCELLED);}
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
    install(&ticket,(mode,hash,client,metrics))
}
pub(crate) fn metrics(mode:i32)->Option<[i64;11]>{
    let s=state().lock().ok()?;
    let (_,_,_,m)=s.client.as_ref().filter(|(p,_,_,_)|*p==mode)?;
    Some([m.admissions.load(Ordering::Relaxed) as i64,m.peak_sessions.load(Ordering::Relaxed) as i64,
        m.peak_chunk.load(Ordering::Relaxed) as i64,m.delivered.load(Ordering::Relaxed) as i64,MAX_SESSIONS as i64,MAX_PENDING as i64,
        if mode==3{-1}else{m.tcp_connector_calls.load(Ordering::Relaxed) as i64},
        m.accepted.load(Ordering::Relaxed) as i64,m.discarded.load(Ordering::Relaxed) as i64,
        m.retired.load(Ordering::Acquire) as i64,m.active.load(Ordering::Relaxed) as i64])
}
pub(crate) fn active_counts() -> Option<[i64;2]> {
    let registry = state().try_lock().ok()?;
    Some([i64::from(registry.client.is_some()), registry.active.len() as i64])
}

pub(crate) fn retire(){
    let previous=if let Ok(mut s)=state().lock(){
        s.latest=None;
        s.detach()
    }else{return;};
    SLOT_READY.notify_all();
    drop(previous);
}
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
fn make_body(client:Client,metrics:Arc<ClientMetrics>,mode:i32,packet:&[u8],head:bool,start:u64,length:Option<u64>,cancelled:impl FnMut()->bool,spans:&mut OpenSpans,sampled:bool)->Result<Body>{
    let preparing=Instant::now();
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
    // Timestamp actual reqwest invocation inside the runtime. Cancellation
    // before first poll has no send and no response.
    let mut sent=None;
    let mut completed=None;
    let result=interruptible(async {
        let now=Instant::now();
        spans[1]=i64::try_from(now.duration_since(preparing).as_nanos()).unwrap_or(i64::MAX);
        sent=Some(now);
        let response=request.send().await;
        completed=Some(Instant::now());
        response
    },cancelled);
    // The timeout/cancellation path may drop the future before completion.
    let returned=completed.unwrap_or_else(Instant::now);
    if let Some(start)=sent{
        let wait=i64::try_from(returned.duration_since(start).as_nanos()).unwrap_or(i64::MAX);
        spans[if result.is_ok(){2}else{3}]=wait;
    }
    let response=result?;
    spans[5]=i64::from(response.status().as_u16());
    let headers_wait_ns=spans[2];
    let parsed=(||{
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
        Ok(Body{response,metrics,metadata,pending:Vec::new(),offset:0,remaining,
            waits:sampled.then_some([-1;4])})
    })();
    spans[4]=elapsed_ns(returned);
    parsed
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
    // Bind before the first callback and capacity wait. An old request must
    // never migrate silently onto another client, even in the same mode.
    let expected={
        let s=state().lock().map_err(|_|RUNTIME_FAILURE)?;
        s.client.as_ref().filter(|(m,_,_,_)|*m==mode).ok_or(CLIENT_MISSING)?.3.clone()
    };
    loop{
        if cancelled(){return Err(CANCELLED);}
        let mut s=state().lock().map_err(|_|RUNTIME_FAILURE)?;
        if expected.superseded.load(Ordering::Acquire){return Err(CANCELLED);}
        // The cancellation callback and mutex wait share the same budget.
        // A late wake must not grant a permit after admission expired.
        if Instant::now()>=deadline {return Err(BUSY);}
        if may_reserve(s.active.len(),speculative) {
            let client=s.client.as_ref().ok_or(CLIENT_MISSING)?.2.clone();
            let id=s.serial.checked_add(1).ok_or(RUNTIME_FAILURE)?;
            let active=expected.active.fetch_add(1,Ordering::Relaxed)+1;
            s.serial=id;
            s.active.insert(id,Slot{metrics:expected.clone(),body:None});
            expected.admissions.fetch_add(1,Ordering::Relaxed);
            expected.peak_sessions.fetch_max(active,Ordering::Relaxed);
            return Ok((Reservation{id,committed:false},client,expected));
        }
        if speculative{return Err(BUSY);}
        let remaining=deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero(){return Err(BUSY);}
        let (guard,_)=SLOT_READY.wait_timeout(s,remaining.min(Duration::from_millis(20))).map_err(|_|RUNTIME_FAILURE)?;
        drop(guard);
    }
}
pub(crate) fn open(mode:i32,packet:&[u8],head:bool,start:i64,length:i64,speculative:bool,cancelled:impl FnMut()->bool)->Result<i64>{
    open_timed(mode,packet,head,start,length,speculative,cancelled,&mut [-1;6],false)
}
pub(crate) fn open_timed(mode:i32,packet:&[u8],head:bool,start:i64,length:i64,speculative:bool,
    mut cancelled:impl FnMut()->bool,spans:&mut OpenSpans,sampled:bool)->Result<i64>{
    spans.fill(-1);
    if start<0||length==0||length< -1{return Err(INVALID);}
    let admission_started = Instant::now();
    let admitted=reserve(mode,speculative,&mut cancelled);
    let admission_ns=elapsed_ns(admission_started);
    spans[0]=admission_ns;
    let (mut reservation,client,metrics)=admitted?;
    let preparing=Instant::now();
    let result=catch_unwind(AssertUnwindSafe(||make_body(client,metrics.clone(),mode,packet,head,start as u64,
        u64::try_from(length).ok(),||metrics.superseded.load(Ordering::Acquire)||cancelled(),spans,sampled)));
    if spans[1]<0{spans[1]=elapsed_ns(preparing);}
    let result=result.map_err(|_|PANIC)?;
    if metrics.superseded.load(Ordering::Acquire){return Err(CANCELLED);}
    let mut response=result?;
    response.metadata.extend_from_slice(&admission_ns.to_be_bytes());
    if cancelled(){return Err(CANCELLED);}
    {
        let mut s=state().lock().map_err(|_|RUNTIME_FAILURE)?;
        if metrics.superseded.load(Ordering::Acquire){return Err(CANCELLED);}
        let slot=s.active.get_mut(&reservation.id).ok_or(INVALID)?;
        slot.body=Some(Arc::new(BodyOwner{closing:AtomicBool::new(false),body:Mutex::new(Some(response))}));
    }
    reservation.committed=true;
    Ok(reservation.id)
}
fn body(id:i64)->Result<Arc<BodyOwner<Body>>>{
    state().lock().map_err(|_|RUNTIME_FAILURE)?.active.get(&id).and_then(|x|x.body.clone()).ok_or(INVALID)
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
        // Only charge waits for actual chunk requests. Slicing a pending
        // buffer, Java delivery and gaps between consumer reads are excluded.
        let started=b.waits.as_ref().map(|_|Instant::now());
        let result=catch_unwind(AssertUnwindSafe(||interruptible(async {b.response.chunk().await},||cancelled(context))))
            .unwrap_or(Err(PANIC));
        if let (Some(start),Some(waits))=(started,b.waits.as_mut()){
            let data=matches!(&result,Ok(Some(bytes)) if !bytes.is_empty());
            let failed=match &result{
                Err(_)=>true,
                Ok(None)=>b.remaining.is_some(),
                Ok(Some(bytes))=>bytes.len()>MAX_PENDING||b.remaining.is_some_and(|n|bytes.len() as u64>n),
            };
            record_wait(waits,elapsed_ns(start),data&&!failed,failed);
        }
        match result?{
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
pub(crate) fn close(id:i64)->bool{close_timed(id,&mut [-1;4])}
pub(crate) fn close_timed(id:i64,waits:&mut BodySpans)->bool{
    waits.fill(-1);
    // Keep the slot reserved until the actual response and any active read
    // have retired. Close also cancels polling on a different loader thread.
    let owner=match state().lock(){
        Ok(s)=>match s.active.get(&id){Some(slot)=>match &slot.body{Some(owner)=>owner.clone(),None=>return false},None=>return true},
        Err(_)=>return false,
    };
    owner.retire(|body|{if let Some(measured)=body.waits{*waits=measured;}});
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
    static PROVIDER_TEST:Mutex<()>=Mutex::new(());
    fn transport(mode:i32,root:u8)->Transport{
        let _guard=runtime().unwrap().enter();
        let client=Client::builder().https_only(true).no_proxy().build().unwrap();
        (mode,[root;32],client,Arc::default())
    }
    #[test]
    fn latest_prepare_wins_even_when_reconfirming_or_retiring(){
        let _test=PROVIDER_TEST.lock().unwrap();
        retire();
        let first=begin_prepare().unwrap();
        let old=transport(1,1);
        install(&begin_prepare().unwrap(),transport(2,2)).unwrap();
        assert_eq!(install(&first,old),Err(CANCELLED));
        assert!(metrics(1).is_none());
        assert_eq!(metrics(2).unwrap()[0],0);
        let stale=begin_prepare().unwrap();
        let roots=b"existing installed root hash";
        let mut existing=transport(1,0);
        existing.1=Sha256::digest(roots).into();
        install(&stale,existing).unwrap();
        let pending=begin_prepare().unwrap();
        prepare(1,roots).unwrap();
        assert_eq!(install(&pending,transport(2,2)),Err(CANCELLED));
        assert!(metrics(1).is_some());
        let retired=begin_prepare().unwrap();
        retire();
        assert_eq!(install(&retired,transport(1,0)),Err(CANCELLED));
        assert_eq!(active_counts(),Some([0,0]));
    }
    #[test]
    fn reservations_are_generation_local_but_capacity_is_global(){
        let _test=PROVIDER_TEST.lock().unwrap();
        retire();
        install(&begin_prepare().unwrap(),transport(1,1)).unwrap();
        let mut slots=Vec::new();
        for _ in 0..10{slots.push(reserve(1,true,&mut ||false).unwrap());}
        assert!(matches!(reserve(1,true,&mut ||false),Err(BUSY)));
        for _ in 0..2{slots.push(reserve(1,false,&mut ||false).unwrap());}
        let wait_for_slot=||{
            let (ready,waiting)=std::sync::mpsc::sync_channel(1);
            let blocked=std::thread::spawn(move||reserve(1,false,&mut ||{
                let _=ready.try_send(());
                false
            }));
            waiting.recv_timeout(Duration::from_secs(2)).unwrap();
            blocked
        };
        // Releasing a reservation wakes the mandatory thirteenth request.
        let selected=wait_for_slot();
        slots.pop();
        slots.push(selected.join().unwrap().unwrap());
        assert_eq!(metrics(1).unwrap()[1],12);
        let blocked=wait_for_slot();
        install(&begin_prepare().unwrap(),transport(1,2)).unwrap();
        assert!(matches!(blocked.join().unwrap(),Err(CANCELLED)));
        assert!(slots[0].2.superseded.load(Ordering::Acquire));
        assert_eq!(metrics(1).unwrap()[10],0);
        assert_eq!(active_counts(),Some([1,12]));
        assert!(matches!(reserve(1,true,&mut ||false),Err(BUSY)));
        slots.pop();
        let fresh=reserve(1,false,&mut ||false).unwrap();
        drop(slots);
        let counters=metrics(1).unwrap();
        assert_eq!((counters[0],counters[1],counters[10]),(1,1,1));
        drop(fresh);
        assert_eq!(metrics(1).unwrap()[10],0);
        assert_eq!(open(1,&[],false,0,-1,false,||false),Err(INVALID));
        assert_eq!(active_counts(),Some([1,0]));
        retire();
    }
    #[test]
    fn timing_distinguishes_no_send_from_failed_send_and_body_waits(){
        let _test=PROVIDER_TEST.lock().unwrap();
        retire();
        let mut spans=[0;6];
        assert_eq!(open_timed(1,&[],false,0,-1,false,||false,&mut spans,true),Err(CLIENT_MISSING));
        assert!(spans[0]>=0);
        assert_eq!(&spans[1..],&[-1;5]);
        install(&begin_prepare().unwrap(),transport(1,2)).unwrap();
        assert_eq!(open_timed(1,&[],false,0,-1,false,||false,&mut spans,true),Err(INVALID));
        assert!(spans[0]>=0 && spans[1]>=0);
        assert_eq!(&spans[2..],&[-1;4]);
        // A loopback port with no listener exercises real reqwest failure.
        let port=std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port();
        let mut request=Vec::new();
        append(&mut request,format!("https://127.0.0.1:{port}/").as_bytes()).unwrap();
        request.extend_from_slice(&0_u32.to_be_bytes());
        assert!(matches!(open_timed(1,&request,false,0,-1,false,||false,&mut spans,true),
            Err(CONFIRMED_TRANSPORT_IO|IO|TIMEOUT)));
        assert!(spans[0]>=0 && spans[1]>=0 && spans[3]>=0);
        assert_eq!((spans[2],spans[4],spans[5]),(-1,-1,-1));
        assert_eq!(metrics(1).unwrap()[10],0);
        retire();
        let mut body=[-1;4];
        record_wait(&mut body,2,false,false);
        record_wait(&mut body,8,true,false);
        record_wait(&mut body,5,true,false);
        record_wait(&mut body,3,false,true);
        assert_eq!(body,[18,10,4,3]);
    }
    #[test]
    fn missing_provider_is_not_session_capacity_or_network_failure() {
        let _test=PROVIDER_TEST.lock().unwrap();
        retire();
        assert_eq!(open(1, &[], false, 0, -1, false, || false), Err(CLIENT_MISSING));
        assert_ne!(CLIENT_MISSING, BUSY);
        assert_ne!(CLIENT_MISSING, IO);
        assert_ne!(CLIENT_MISSING, RUNTIME_FAILURE);
        assert_ne!(RUNTIME_FAILURE, IO);
    }
}
