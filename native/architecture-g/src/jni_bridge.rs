//! Audited synchronous JNI boundary for the debug-only G.0 diagnostic.
//! Java owns the two private direct buffers. Never retain raw addresses.
use crate::{annex_b::MAX_BYTES, convert_fixed_batch};
use jni::{objects::{JByteBuffer,JClass},sys::jint,JNIEnv};
use std::{panic::{catch_unwind,AssertUnwindSafe},slice};

// Android API 23+ (our minimum is 29). Keep platform FFI inside the
// existing audited unsafe boundary, not the safe stitching engine.
#[link(name = "android")]
unsafe extern "C" {
    fn ATrace_isEnabled() -> bool;
    fn ATrace_beginSection(name: *const std::ffi::c_char);
    fn ATrace_endSection();
}

/// Thread-bound RAII trace section. No JNI object, media data, or raw
/// pointer is retained. The Rc marker prevents moving the guard to a
/// different worker or sharing it across threads.
pub(crate) struct NativeTrace {
    active: bool,
    _thread_bound: std::marker::PhantomData<std::rc::Rc<()>>,
}
impl NativeTrace {
    pub(crate) fn begin(name: &'static std::ffi::CStr) -> Self {
        // SAFETY: these NDK functions are available on every supported
        // Android API level. CStr provides a valid NUL-terminated name
        // with static lifetime. Begin/end execute on the same thread.
        let active = unsafe { ATrace_isEnabled() };
        if active { unsafe { ATrace_beginSection(name.as_ptr()) }; }
        Self { active, _thread_bound: std::marker::PhantomData }
    }
}
impl Drop for NativeTrace {
    fn drop(&mut self) {
        // SAFETY: this guard cannot cross threads and only ends a section
        // that was begun. Normal returns and unwinding both close the scope.
        if self.active { unsafe { ATrace_endSection() }; }
    }
}

#[link(name="log")]
unsafe extern "C" {
    fn __android_log_write(priority:std::ffi::c_int,tag:*const std::ffi::c_char,text:*const std::ffi::c_char)->std::ffi::c_int;
}
pub(crate) fn log_clear_atlas_rejection(error:crate::bmff::Error){
    use crate::bmff::Error;
    let reason=match error{
        Error::Extent=>c"GB_CLEAR_REJECT category=EXTENT",
        Error::Unsupported=>c"GB_CLEAR_REJECT category=UNSUPPORTED",
        Error::Protected=>c"GB_CLEAR_REJECT category=PROTECTED",
        Error::Metadata=>c"GB_CLEAR_REJECT category=METADATA",
        Error::Limit=>c"GB_CLEAR_REJECT category=LIMIT",
        Error::Capacity=>c"GB_CLEAR_REJECT category=CAPACITY",
        Error::Timing=>c"GB_CLEAR_REJECT category=TIMING",
        Error::Nal=>c"GB_CLEAR_REJECT category=NAL",
    };
    // SAFETY: liblog receives only static NUL-terminated literals, no media bytes.
    unsafe{__android_log_write(5,c"PitwallNativeAtlas".as_ptr(),reason.as_ptr());}
}

const INVALID: jint = -1;
const PANIC: jint = -3;

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_ArchitectureG0Probe_nativeVersion(
    _env: JNIEnv<'_>, _class: JClass<'_>,
) -> jint {
    2
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_ArchitectureG0Probe_nativeConvert(
    mut env: JNIEnv<'_>, _class: JClass<'_>,
    input: JByteBuffer<'_>, input_len: jint, prefix: jint,
    output: JByteBuffer<'_>, output_limit: jint, batch_count: jint,
) -> jint {
    let result = catch_unwind(AssertUnwindSafe(|| -> Option<jint> {
        let len = usize::try_from(input_len).ok()?;
        let limit = usize::try_from(output_limit).ok()?;
        let width = usize::try_from(prefix).ok()?;
        let count = usize::try_from(batch_count).ok()?;
        if !(1..=64).contains(&count) || len % count != 0 { return None; }
        if len == 0 || limit == 0 || len > MAX_BYTES || limit > MAX_BYTES || !(1..=4).contains(&width) {
            return None;
        }
        if len > env.get_direct_buffer_capacity(&input).ok()? ||
            limit > env.get_direct_buffer_capacity(&output).ok()? {
            return None;
        }
        if env.call_method(&output, "isReadOnly", "()Z", &[]).ok()?.z().ok()? {
            return None;
        }
        let input_ptr = env.get_direct_buffer_address(&input).ok()?;
        let output_ptr = env.get_direct_buffer_address(&output).ok()?;
        if input_ptr.is_null() || output_ptr.is_null() { return None; }
        let start_in = input_ptr as usize;
        let start_out = output_ptr as usize;
        let end_in = start_in.checked_add(len)?;
        let end_out = start_out.checked_add(limit)?;
        if start_in < end_out && start_out < end_in { return None; }
        // SAFETY: the private Java caller owns two allocated direct buffers,
        // serializes all access and close, and never shares their references.
        // Local JNI refs keep them live until return. Requested sizes were
        // checked against their capacities and the two ranges cannot alias.
        // No borrowed slice, address or JNI reference leaves this scope.
        let source = unsafe { slice::from_raw_parts(input_ptr.cast_const(), len) };
        let destination = unsafe { slice::from_raw_parts_mut(output_ptr, limit) };
        jint::try_from(convert_fixed_batch(source,len / count,count,width,destination)?).ok()
    }));
    match result {
        Ok(Some(size)) => size,
        Ok(None) => INVALID,
        Err(_) => PANIC,
    }
}

// G-A session registry. One engine per process until measured headroom supports
// overlapping sessions. Handles are monotonically assigned, never raw pointers.
use crate::engine::{Budget,BridgeBuffer,Engine,BACKPRESSURE,CLOSED,STALE};
use jni::sys::{jboolean,jlong,jobject};
use std::sync::{Mutex,OnceLock};
struct Session {
    id:i64,
    engine:Engine,
    bridge_bytes:usize,
    input:Option<Mutex<BridgeBuffer>>,
    output:Option<Mutex<BridgeBuffer>>,
}
struct Registry {serial:i64,active:Option<Arc<Session>>, reserving:bool, retirement:crate::retirement_fence::RetirementFence}
static ENGINES:OnceLock<Mutex<Registry>>=OnceLock::new();
fn registry()->&'static Mutex<Registry> {
    ENGINES.get_or_init(||Mutex::new(Registry{serial:0,active:None,reserving:false,retirement:Default::default()}))
}
fn registry_commitment(r:&Registry)->usize{
    // The detached worker may still hold/reserve its full arena. Until its
    // exact destruction receipt, admit no incremental headroom allocation.
    if r.retirement.retiring(){return usize::MAX;}
    r.active.as_ref().map_or(0,|s|{
        let bridge=s.bridge_bytes;
        s.engine.future_commitment(bridge)
    })
}
fn guarded(f:impl FnOnce()->i64)->jlong {
    catch_unwind(AssertUnwindSafe(f)).unwrap_or(i64::from(PANIC))
}
// Admission stays exclusive while an allocation moves into storage. The
// arena and any JNI descriptor work run without holding the engine registry.
struct Admission;
impl Admission {
    fn reserve()->Option<(Self,usize)> {
        let mut r=registry().lock().ok()?;
        if r.reserving || r.retirement.retiring() {return None;}
        let committed=registry_commitment(&r);
        r.reserving=true;
        Some((Self,committed))
    }
}
impl Drop for Admission {
    fn drop(&mut self) {
        registry().lock().unwrap_or_else(|e|e.into_inner()).reserving=false;
    }
}
fn pin_session(handle:jlong)->Option<EnginePin> {
    let r=registry().lock().ok()?;
    Some(EnginePin(Some(Arc::clone(r.active.as_ref().filter(|s|s.id==handle)?))))
}
fn session_call(handle:jlong,f:impl FnOnce(&Session)->i64)->i64 {
    let Some(pin)=pin_session(handle) else {return STALE;};
    f(pin.0.as_deref().expect("live session pin"))
}
static ENGINE_UNPINNED:std::sync::Condvar=std::sync::Condvar::new();
struct EnginePin(Option<Arc<Session>>);
impl Drop for EnginePin {
    fn drop(&mut self) {
        // Close detached its session under this same mutex. It retains the
        // original Arc until every operation (including unwind) has left.
        let guard=registry().lock().unwrap_or_else(|e|e.into_inner());
        drop(self.0.take());
        drop(guard);
        ENGINE_UNPINNED.notify_all();
    }
}
fn engine_call(handle:jlong,f:impl FnOnce(&Engine)->i64)->i64 {
    session_call(handle,|s|f(&s.engine))
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeAbi(
    _env:JNIEnv<'_>,_class:JClass<'_>)->jint {2}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeOpen(
    _env:JNIEnv<'_>,_class:JClass<'_>,slots:jint,input:jint,output:jint,ceiling:jlong)->jlong {
    open_session(slots,input,output,ceiling,false)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeOpenAtlas(
    _env:JNIEnv<'_>,_class:JClass<'_>,slots:jint,input:jint,output:jint,ceiling:jlong)->jlong {
    open_session(slots,input,output,ceiling,true)
}
fn open_session(slots:jint,input:jint,output:jint,ceiling:jlong,compact:bool)->jlong {
    guarded(||{
        let (Ok(slots),Ok(input),Ok(output),Ok(ceiling))=(usize::try_from(slots),usize::try_from(input),
            usize::try_from(output),usize::try_from(ceiling)) else {return i64::from(INVALID);};
        let budget=Budget{slots,input,output,ceiling};
        let reserved=if compact {budget.atlas_required()} else {budget.reserved()};
        if reserved.is_none(){return i64::from(INVALID);}
        let Some((_permit,_))=Admission::reserve() else {return BACKPRESSURE;};
        let id={
            let r=registry().lock().expect("engine registry");
            // A close may have detached the previous session after reserve.
            // Recheck both predicates together before materializing an owner.
            if r.active.is_some()||r.retirement.retiring(){return BACKPRESSURE;}
            let Some(id)=r.serial.checked_add(1) else {return i64::from(INVALID);};
            id
        };
        // Do not retain idle fragment backing while admitting a new atlas.
        // Live immutable leases remain untouched.
        crate::fragment_storage::trim();
        let (input,output)=if compact {(None,None)} else {
            let Some(input)=BridgeBuffer::new(input) else {return BACKPRESSURE;};
            let Some(output)=BridgeBuffer::new(output) else {return BACKPRESSURE;};
            (Some(input),Some(output))
        };
        let Some(engine)=(if compact {Engine::new_atlas(budget)} else {Engine::new(budget)}) else {return BACKPRESSURE;};
        let bridge_bytes=input.as_ref().map_or(0,BridgeBuffer::capacity)+output.as_ref().map_or(0,BridgeBuffer::capacity);
        let session=Arc::new(Session{id,engine,bridge_bytes,input:input.map(Mutex::new),output:output.map(Mutex::new)});
        let mut r=registry().lock().expect("engine registry");
        r.serial=id;r.active=Some(session);id
    })
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeBridge(
    mut env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,output:jboolean)->jobject {
    catch_unwind(AssertUnwindSafe(||{
        let Some(pin)=pin_session(handle) else {return std::ptr::null_mut();};
        let session=pin.0.as_deref().expect("live session pin");
        let Some(bridge)=(if output!=0{session.output.as_ref()}else{session.input.as_ref()}) else {return std::ptr::null_mut();};
        let bridge=bridge.lock().expect("session bridge");
        // SAFETY: these are nonmoving session-owned UnsafeCell allocations.
        // Only the private Java session holds the two views; it synchronizes
        // operations and drops both references before nativeClose. The worker
        // only accesses separate owned slot buffers. No view is returned to
        // Media3 or arbitrary callers, and no Java view survives session close.
        let result=unsafe{env.new_direct_byte_buffer(bridge.address(),bridge.capacity())};
        match result {
            Ok(buffer)=>jni::objects::JObject::from(buffer).into_raw(),
            Err(_)=>std::ptr::null_mut(),
        }
    })).unwrap_or(std::ptr::null_mut())
}
fn submit_from_bridge(
    env: &JNIEnv<'_>, handle: jlong, input: &JByteBuffer<'_>, length: jint, limit: usize,
    submit: impl FnOnce(&Engine, &[u8]) -> jlong,
) -> jlong {
    let Ok(n) = usize::try_from(length) else { return i64::from(INVALID); };
    if n == 0 || n > limit || env.get_direct_buffer_capacity(input).ok().is_none_or(|cap| n > cap) {
        return i64::from(INVALID);
    }
    let Ok(ptr) = env.get_direct_buffer_address(input) else { return i64::from(INVALID); };
    if ptr.is_null() { return i64::from(INVALID); }
    session_call(handle, |session| {
        let Some(bridge)=session.input.as_ref() else {return i64::from(INVALID);};
        let bridge=bridge.lock().expect("input bridge");
        if ptr != bridge.address() || n > bridge.capacity() { return i64::from(INVALID); }
        // SAFETY: exact live registry buffer; the Java session monitor excludes
        // writes and close. The session pin retains its backing allocation.
        let bytes = unsafe { slice::from_raw_parts(ptr.cast_const(), n) };
        submit(&session.engine, bytes)
    })
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeSubmit(
    env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,generation:jlong,input:JByteBuffer<'_>,
    length:jint,prefix:jint,count:jint,foreground:jboolean,slack:jlong)->jlong {
    guarded(||{
        let (Ok(p),Ok(c),Ok(ms)) = (usize::try_from(prefix),usize::try_from(count),
            u64::try_from(slack)) else { return i64::from(INVALID); };
        submit_from_bridge(&env, handle, &input, length, MAX_BYTES,
            |engine, bytes| engine.submit(generation, bytes, p, c, foreground != 0, ms))
    })
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeSubmitClearAtlas(
    env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,generation:jlong,input:JByteBuffer<'_>,
    length:jint,foreground:jboolean,slack:jlong)->jlong {
    guarded(||{
        let Ok(ms) = u64::try_from(slack) else { return i64::from(INVALID); };
        submit_from_bridge(&env, handle, &input, length, crate::bmff::MAX_ATLAS_BYTES,
            |engine, bytes| engine.submit_clear_atlas(generation, bytes, foreground != 0, ms))
    })
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeAcquire(
    _env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,token:jlong)->jlong {
    guarded(||engine_call(handle,|e|e.acquire(token)))
}
// Pin only the engine while the registry is locked. The
// worker and close/seek can progress while JNI waits; no bridge pointer
// or Session reference escapes the registry guard.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeAwait(
    _env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,token:jlong,wait_ms:jlong)->jlong {
    guarded(||{
        let Ok(wait)=u64::try_from(wait_ms) else{return i64::from(INVALID);};
        engine_call(handle,|engine|engine.completion_waiter().await_result(token,wait))
    })
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeCopy(
    mut env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,token:jlong,offset:jint,
    output:JByteBuffer<'_>,length:jint)->jlong {
    guarded(||{
        let (Ok(offset),Ok(n))=(usize::try_from(offset),usize::try_from(length)) else {return i64::from(INVALID);};
        if n==0 || n>crate::bmff::MAX_ATLAS_BYTES || env.get_direct_buffer_capacity(&output).ok().is_none_or(|cap|n>cap){
            return i64::from(INVALID);
        }
        if !matches!(env.call_method(&output,"isReadOnly","()Z",&[]).and_then(|v|v.z()),Ok(false)){
            return i64::from(INVALID);
        }
        let Ok(ptr)=env.get_direct_buffer_address(&output) else {return i64::from(INVALID);};
        if ptr.is_null(){return i64::from(INVALID);}
        session_call(handle,|session|{
            let Some(bridge)=session.output.as_ref() else {return i64::from(INVALID);};
            let bridge=bridge.lock().expect("output bridge");
            if ptr!=bridge.address() || n>bridge.capacity(){return i64::from(INVALID);}
            // SAFETY: exact live private writable output allocation. Java
            // monitor, session pin and bridge guard exclude access and destruction.
            let dst=unsafe{slice::from_raw_parts_mut(ptr,n)};
            session.engine.copy(token,offset,dst)
        })
    })
}
// No pinned Java arrays, no raw pointer retained, and no aggregate heap
// packet or extra bridge buffer. JNI copies each source region directly into
// the exclusive unpublished native input slot during this synchronous call.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeSubmitAtlasParts(
    mut env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,generation:jlong,
    parts:jni::objects::JObjectArray<'_>,length:jint,foreground:jboolean,slack:jlong)->jlong {
    submit_atlas_parts(&mut env,handle,generation,parts,length,foreground,slack,false)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeSubmitAtlasOwnedParts(
    mut env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,generation:jlong,
    parts:jni::objects::JObjectArray<'_>,length:jint,foreground:jboolean,slack:jlong)->jlong {
    submit_atlas_parts(&mut env,handle,generation,parts,length,foreground,slack,true)
}
#[allow(clippy::too_many_arguments)]
fn submit_atlas_parts(env:&mut JNIEnv<'_>,handle:jlong,generation:jlong,parts:jni::objects::JObjectArray<'_>,
                      length:jint,foreground:jboolean,slack:jlong,owned:bool)->jlong {
    guarded(||{
        let (Ok(len),Ok(ms))=(usize::try_from(length),u64::try_from(slack)) else {return i64::from(INVALID);};
        if len==0 || len>crate::bmff::MAX_ATLAS_BYTES{return i64::from(INVALID);}
        let Ok(count)=env.get_array_length(&parts) else {return i64::from(INVALID);};
        if !(1..=256).contains(&count){return i64::from(INVALID);}
        engine_call(handle,|engine|{
            let fill=|dst:&mut [u8]|{
            let mut offset=0usize;
            for index in 0..count {
                let Ok(obj)=env.get_object_array_element(&parts,index) else {return false;};
                let array=jni::objects::JByteArray::from(obj);
                if array.is_null(){return false;}
                let Ok(n)=env.get_array_length(&array) else {return false;};
                let Ok(n)=usize::try_from(n) else {return false;};
                let Some(end)=offset.checked_add(n) else {return false;};
                if n==0 || end>dst.len(){return false;}
                // SAFETY: i8 and u8 have identical byte layout and alignment.
                // The native slot is exclusively borrowed until this call returns.
                let target=unsafe{slice::from_raw_parts_mut(dst[offset..end].as_mut_ptr().cast::<i8>(),n)};
                let ok=env.get_byte_array_region(&array,0,target).is_ok();
                let released=env.delete_local_ref(array).is_ok();
                if !ok || !released{return false;}
                offset=end;
            }
            offset==dst.len()
            };
            if owned {engine.submit_clear_atlas_owned_with(generation,len,foreground!=0,ms,fill)}
            else {engine.submit_clear_atlas_with(generation,len,foreground!=0,ms,fill)}
        })
    })
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeAdoptAtlasFragment(
    _env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,token:jlong,offset:jint,length:jint,incremental:jlong,cache_allowed:jboolean)->jlong {
    guarded(|| {
        let (Ok(offset),Ok(size),Ok(incremental))=(usize::try_from(offset),usize::try_from(length),usize::try_from(incremental))
            else {return i64::from(INVALID);};
        let Some((_permit,_))=Admission::reserve() else {return BACKPRESSURE;};
        session_call(handle,|s|{
            let Some((capacity,packet_len))=s.engine.owned_output_dimensions(token,offset,size)
                else {return BACKPRESSURE;};
            let bridge=s.bridge_bytes;
            let spare=incremental.saturating_sub(s.engine.future_commitment(bridge));
            // Moving the buffer adds no resident allocation NOW, but reserve
            // enough incremental headroom for the next bounded output job.
            crate::fragment_storage::adopt(capacity,packet_len,offset,size,spare,cache_allowed!=0,
                ||s.engine.take_owned_output(token,capacity,packet_len)).unwrap_or(BACKPRESSURE)
        })
    })
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeReadAtlasArray(
    env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,token:jlong,offset:jint,
    target:jni::objects::JByteArray<'_>,target_offset:jint,length:jint)->jlong {
    guarded(||{
        let (Ok(offset),Ok(start),Ok(n))=(usize::try_from(offset),usize::try_from(target_offset),
            usize::try_from(length)) else {return i64::from(INVALID);};
        if n==0 || n>crate::bmff::MAX_ATLAS_BYTES{return i64::from(INVALID);}
        let Ok(cap)=env.get_array_length(&target) else {return i64::from(INVALID);};
        let Ok(cap)=usize::try_from(cap) else {return i64::from(INVALID);};
        if start>cap || n>cap-start{return i64::from(INVALID);}
        engine_call(handle,|engine|engine.read_with(token,offset,n,|src|{
            // SAFETY: signed byte reinterpretation, borrowed read lease remains
            // pinned for the complete synchronous JNI region copy.
            let signed=unsafe{slice::from_raw_parts(src.as_ptr().cast::<i8>(),src.len())};
            env.set_byte_array_region(&target,target_offset,signed).is_ok()
        }))
    })
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeReadAtlasFragment(
    _env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,token:jlong,offset:jint,id:jlong,length:jint)->jlong {
    guarded(|| {
        let (Ok(offset),Ok(n))=(usize::try_from(offset),usize::try_from(length)) else {return i64::from(INVALID);};
        if n==0 || n>crate::bmff::MAX_ATLAS_BYTES {return i64::from(INVALID);}
        engine_call(handle,|engine| {
            // JVM owns this unpublished fragment exclusively. The arena
            // callback returns before the engine pin reacquires the registry.
            crate::fragment_storage::write_unpublished(id,n,|dst|engine.copy(token,offset,dst))
                .unwrap_or(i64::from(INVALID))
        })
    })
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeRelease(
    _env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,token:jlong)->jlong {
    guarded(||engine_call(handle,|e|e.release(token)))
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeAllocatedPayloadBytes(
    _env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong)->jlong {
    guarded(||engine_call(handle,|e|e.allocated_payload_bytes() as i64))
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeSeek(
    _env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong)->jlong {
    guarded(||engine_call(handle,|e|{
        let result=e.seek();
        if result>0 {crate::fragment_storage::trim();}
        result
    }))
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeClose(
    _env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong)->jlong {
    guarded(||{
        let mut session={
            let mut r=registry().lock().expect("engine registry");
            if !r.active.as_ref().is_some_and(|s|s.id==handle)||!r.retirement.begin(handle){return CLOSED;}
            // Revoke the exact handle before taking its private allocations.
            // Keep admission closed but never hold registry lock during join.
            r.active.take().expect("active engine")
        };
        session.engine.request_close();
        let retiring=NativeTrace::begin(c"PitwallNativeRetireToRelease");
        {
            let guard=registry().lock().expect("engine registry");
            let drained=ENGINE_UNPINNED.wait_while(guard,|_|Arc::strong_count(&session)>1)
                .expect("engine retirement");
            drop(drained);
        }
        let joined=Arc::get_mut(&mut session).expect("drained engine").engine.close();
        drop(session);
        drop(retiring);
        crate::fragment_storage::trim();
        let mut r=registry().lock().expect("engine registry");
        if !r.retirement.finish(handle){return i64::from(PANIC);}
        if joined{1}else{i64::from(PANIC)}
    })
}

// Synchronous bounded metadata-only call. No direct buffer or ciphertext,
// no native engine registry/arena, no retained JNI references.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeProtectedHeader(
    env: JNIEnv<'_>, _class: JClass<'_>, packet: jni::objects::JByteArray<'_>,
) -> jni::sys::jbyteArray {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let len = usize::try_from(env.get_array_length(&packet).ok()?).ok()?;
        if len == 0 || len > crate::protected_header::MAX_PACKET {
            return None;
        }
        let mut input = env.convert_byte_array(&packet).ok()?;
        let generated = crate::protected_header::write(&input);
        input.fill(0);
        let mut output = generated.ok()?;
        let result = env.byte_array_from_slice(&output).ok().map(|value| value.into_raw());
        output.fill(0);
        result
    }));
    result.ok().flatten().unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeProtectedPlan(
    env: JNIEnv<'_>, _class: JClass<'_>, packet: jni::objects::JByteArray<'_>, kind: jint,
) -> jni::sys::jbyteArray {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let len = usize::try_from(env.get_array_length(&packet).ok()?).ok()?;
        if len == 0 || len > crate::protected_plan::MAX_PACKET {
            return None;
        }
        let mut input = env.convert_byte_array(&packet).ok()?;
        let generated = match kind {
            1 => crate::protected_plan::slice_prefix(&input),
            2 => crate::protected_plan::sample_map(&input),
            3 => crate::protected_plan::slice_batch(&input),
            4 => crate::protected_plan::output_parameters(&input),
            5 => crate::protected_plan::output_configuration(&input),
            _ => Err(crate::bmff::Error::Unsupported),
        };
        input.fill(0);
        let mut output = generated.ok()?;
        let result = env.byte_array_from_slice(&output).ok().map(|value| value.into_raw());
        output.fill(0);
        result
    }));
    result.ok().flatten().unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeProtectedInit(
    env: JNIEnv<'_>, _class: JClass<'_>, source: JByteArray<'_>, configuration: JByteArray<'_>,
    layout: JIntArray<'_>,
) -> jni::sys::jbyteArray {
    let result = catch_unwind(AssertUnwindSafe(|| {
        if env.get_array_length(&layout).ok()? != 27 ||
            !(1..=2*1024*1024).contains(&env.get_array_length(&source).ok()?) ||
            !(8..=2*1024*1024).contains(&env.get_array_length(&configuration).ok()?) { return None; }
        let mut fields=[0i32;27]; env.get_int_array_region(&layout,0,&mut fields).ok()?;
        let mut input=env.convert_byte_array(&source).ok()?;
        let config=env.convert_byte_array(&configuration).ok()?;
        let packed=crate::protected_init::pack(&input,&config,&fields);
        input.fill(0);
        let mut packed=packed?;
        let result=env.byte_array_from_slice(&packed).ok().map(|v|v.into_raw());
        packed.fill(0);
        result
    }));
    result.ok().flatten().unwrap_or(std::ptr::null_mut())
}

/// Copy only already validated clear-prefix and opaque-tail spans into an
/// unpublished private native owner. No encryption/decryption is performed.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeProtectedSample(
    mut env:JNIEnv<'_>,_class:JClass<'_>,output:JByteBuffer<'_>,offset:jint,size:jint,
    width:jint,parts:JObjectArray<'_>,ranges:JIntArray<'_>,
)->jint {
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        let count=usize::try_from(env.get_array_length(&parts).ok()?).ok()?;
        let width=usize::try_from(width).ok()?;
        let size=usize::try_from(size).ok()?;
        let offset=usize::try_from(offset).ok()?;
        let cap=env.get_direct_buffer_capacity(&output).ok()?;
        if count==0||count%2!=0||count>880||!(1..=4).contains(&width)||
            size==0||size>8*1024*1024||cap>64*1024*1024||
            offset.checked_add(size)?>cap||env.get_array_length(&ranges).ok()? as usize!=count*2||
            env.call_method(&output,"isReadOnly","()Z",&[]).ok()?.z().ok()?{return None;}
        let ptr=env.get_direct_buffer_address(&output).ok()?;
        if ptr.is_null(){return None;}
        // SAFETY: caller owns this unpublished writable direct extent for
        // the synchronous call, and no other writer can access it.
        let dst=unsafe{slice::from_raw_parts_mut(ptr.add(offset),size)};
        let mut pos=0usize;
        let mut verification=[0i8;32*1024];
        for i in (0..count).step_by(2){
            let mut pair=[0i32;4];env.get_int_array_region(&ranges,(i*2)as i32,&mut pair).ok()?;
            let first=usize::try_from(pair[1]).ok()?;
            let tail=usize::try_from(pair[3]).ok()?;
            let nal=first.checked_add(tail)?;
            if pair[0]!=0||first<2||tail==0||nal>u32::MAX as usize||
                (width<4&&nal >= (1usize<<(width*8))){return None;}
            let end=pos.checked_add(width)?.checked_add(nal)?;
            if end>size{return None;}
            dst[pos..pos+width].copy_from_slice(&(nal as u32).to_be_bytes()[4-width..]);pos+=width;
            for k in 0..2{
                let array=JByteArray::from(env.get_object_array_element(&parts,(i+k)as i32).ok()?);
                let start=usize::try_from(pair[k*2]).ok()?;
                let len=usize::try_from(pair[k*2+1]).ok()?;
                let limit=usize::try_from(env.get_array_length(&array).ok()?).ok()?;
                if start.checked_add(len)?>limit{return None;}
                // SAFETY: i8 and u8 have the same extent/alignment; JNI
                // writes directly into the private, bounded destination.
                let target=unsafe{slice::from_raw_parts_mut(dst.as_mut_ptr().add(pos).cast::<i8>(),len)};
                env.get_byte_array_region(&array,start as i32,target).ok()?;
                // Independently compare the exact opaque source range with
                // the final destination, using bounded scratch, not a NAL copy.
                let mut checked=0;
                while checked<len {
                    let n=(len-checked).min(verification.len());
                    env.get_byte_array_region(&array,(start+checked)as i32,&mut verification[..n]).ok()?;
                    if target[checked..checked+n]!=verification[..n]{return None;}
                    checked+=n;
                }
                env.delete_local_ref(array).ok()?;pos+=len;
            }
        }
        if pos!=size{return None;}Some(())
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}

// Private generic fragment memory. Java serializes lifetime of each direct
// view and never exposes it to Media3 or other callers; only bounded reads
// are permitted after publication. The handle is not an address.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeFragmentAllocate(
    _env: JNIEnv<'_>, _class: JClass<'_>, size: jint,
) -> jlong {
    guarded(|| usize::try_from(size).ok().and_then(crate::fragment_storage::allocate).unwrap_or(BACKPRESSURE))
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeFragmentAllocateBounded(
    _env: JNIEnv<'_>, _class: JClass<'_>, size: jint, limit:jlong,
) -> jlong {
    guarded(|| {
        let (Ok(size),Ok(limit))=(usize::try_from(size),usize::try_from(limit)) else {return i64::from(INVALID);};
        crate::fragment_storage::allocate_bounded(size,limit).unwrap_or(BACKPRESSURE)
    })
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeFragmentAllocateHeadroom(
    _env: JNIEnv<'_>, _class: JClass<'_>, size:jint, incremental:jlong,
)->jlong {
    guarded(|| {
        let (Ok(size),Ok(incremental))=(usize::try_from(size),usize::try_from(incremental)) else {return i64::from(INVALID);};
        let Some((_permit,committed))=Admission::reserve() else {return BACKPRESSURE;};
        crate::fragment_storage::allocate_headroom(size,incremental.saturating_sub(committed)).unwrap_or(BACKPRESSURE)
    })
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeFragmentView(
    mut env: JNIEnv<'_>, _class: JClass<'_>, id: jlong,
) -> jobject {
    catch_unwind(AssertUnwindSafe(|| {
        let Some((ptr, len)) = crate::fragment_storage::view(id) else { return std::ptr::null_mut(); };
        // SAFETY: a private Java owner holds the handle until every view is
        // retired; the native arena does not access live allocations.
        match unsafe { env.new_direct_byte_buffer(ptr, len) } {
            Ok(buffer) => jni::objects::JObject::from(buffer).into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    })).unwrap_or(std::ptr::null_mut())
}
/// Compare a private immutable lease with an independent heap reference.
/// The Java shared-owner monitor keeps the direct view alive; JNI copies only
/// bounded chunks and never pins or duplicates the entire reference array.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeFragmentMatches(
    env: JNIEnv<'_>, _class: JClass<'_>, buffer: JByteBuffer<'_>, reference: jni::objects::JByteArray<'_>,
) -> jint {
    let result = catch_unwind(AssertUnwindSafe(|| -> Option<bool> {
        let len = usize::try_from(env.get_array_length(&reference).ok()?).ok()?;
        if len == 0 || len > 64 * 1024 * 1024 || env.get_direct_buffer_capacity(&buffer).ok()? != len {
            return None;
        }
        let ptr = env.get_direct_buffer_address(&buffer).ok()?;
        // SAFETY: private immutable direct lease held by Java until return.
        // Length is checked against capacity; no borrowed address escapes.
        let actual = unsafe { slice::from_raw_parts(ptr.cast_const(), len) };
        let mut scratch = [0i8; 16 * 1024];
        for (index, part) in actual.chunks(scratch.len()).enumerate() {
            env.get_byte_array_region(&reference, (index * scratch.len()) as i32,
                &mut scratch[..part.len()]).ok()?;
            // SAFETY: i8/u8 have identical size/alignment and the requested
            // extent was initialized by GetByteArrayRegion.
            let expected = unsafe { slice::from_raw_parts(scratch.as_ptr().cast::<u8>(), part.len()) };
            if part != expected { return Some(false); }
        }
        Some(true)
    }));
    match result { Ok(Some(true)) => 1, Ok(Some(false)) => 0, Ok(None) => INVALID, Err(_) => PANIC }
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeFragmentRelease(
    _env: JNIEnv<'_>, _class: JClass<'_>, id: jlong,
) -> jlong {
    guarded(|| if crate::fragment_storage::release(id) { 1 } else { STALE })
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeEngineMemorySnapshot(
    env: JNIEnv<'_>, _class: JClass<'_>,
) -> jni::sys::jlongArray {
    catch_unwind(AssertUnwindSafe(|| {
        let r = registry().lock().expect("engine registry");
        if r.reserving || r.retirement.retiring(){return std::ptr::null_mut();} // unknown, never zero
        let values = r.active.as_ref().map_or([0,0,0,0,0,0,0,0,0,0,0,1], |s| {
            let bridge=s.bridge_bytes;
            let snapshot=s.engine.memory_snapshot(bridge).map(|v|i64::try_from(v).unwrap_or(i64::MAX));
            let mut values=[0;12];
            values[0]=s.id;
            values[1..].copy_from_slice(&snapshot);
            values
        });
        drop(r);
        let Ok(array) = env.new_long_array(values.len() as jint) else { return std::ptr::null_mut(); };
        if env.set_long_array_region(&array, 0, &values).is_err() { return std::ptr::null_mut(); }
        array.into_raw()
    })).unwrap_or(std::ptr::null_mut())
}
// None means a registry was busy or unavailable. Retrying happens off the viewer thread.
fn playback_registry_counts() -> Option<[i64;9]> {
    let [client, responses] = crate::media_http::active_counts()?;
    let progressive = progressive_registry().try_lock().ok()?.len() as i64;
    let replay_indices = replay_indices().try_lock().ok()?.1.len() as i64;
    Some([1, a2_session_channel().active_count()?, a2_scheduler_channel().active_count()?,
          a2_metadata_index().active_count()?, a2_lane_channel().active_count()?,
          client, responses, progressive, replay_indices])
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativePlaybackRegistrySnapshot(
    env: JNIEnv<'_>, _class: JClass<'_>,
) -> jni::sys::jlongArray {
    catch_unwind(AssertUnwindSafe(|| {
        let counts = playback_registry_counts()?;
        let values = env.new_long_array(counts.len() as jint).ok()?;
        env.set_long_array_region(&values, 0, &counts).ok()?;
        Some(values.into_raw())
    })).ok().flatten().unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeFragmentMemorySnapshot(
    env: JNIEnv<'_>, _class: JClass<'_>,
) -> jni::sys::jlongArray {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(snapshot) = crate::fragment_storage::snapshot() else { return std::ptr::null_mut(); };
        let values = snapshot.map(|v| i64::try_from(v).unwrap_or(i64::MAX));
        let Ok(array) = env.new_long_array(values.len() as jint) else { return std::ptr::null_mut(); };
        if env.set_long_array_region(&array, 0, &values).is_err() { return std::ptr::null_mut(); }
        array.into_raw()
    })).unwrap_or(std::ptr::null_mut())
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeFragmentTrim(
    _env: JNIEnv<'_>, _class: JClass<'_>,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Ok(r) = registry().lock() {
            if let Some(s) = r.active.as_ref() { s.engine.trim_idle_payload(); }
        }
        crate::fragment_storage::trim();
        crate::protected_plan::clear_configuration_cache();
    }));
}


// G-C audio and telemetry. JNI references are scoped to one call; the
// bounded primitive arrays carry cursor state and results without mirroring
// the complete session histories. A failure never publishes partial data.
use jni::objects::{JFloatArray,JIntArray,JLongArray,JObjectArray,JByteArray,JShortArray};
use crate::hot_path::{self,PositionCursor,MAX_DRIVERS,MAX_HISTORY};

// Archive timestamp ownership is independent of media/DRM leases. A bounded
// native registry owns immutable packets; a JVM reference-queue owner retires
// the packet only after its last shared timing reader is unreachable.
use crate::compact_timing::{CompactTimes, CompactCoordinates, CompactTelemetry, CompactSnapshotDeltas, CompactTimeWindow, CompactCoordinateWindow};
use std::collections::HashMap;
use std::sync::Arc;
const COMPACT_TIMING_LIMIT: usize = 64 * 1024 * 1024;
struct CompactTimingRegistry {
    serial: i64,
    bytes: usize,
    entries: HashMap<i64, Arc<CompactTimes>>,
    windows: HashMap<i64, Arc<CompactTimeWindow>>,
    positions: HashMap<i64, Arc<CompactCoordinates>>,
    position_windows: HashMap<i64, Arc<CompactCoordinateWindow>>,
    telemetry: HashMap<i64, Arc<CompactTelemetry>>,
    snapshot_deltas: HashMap<i64, Arc<CompactSnapshotDeltas>>,
}
static COMPACT_TIMING: OnceLock<Mutex<CompactTimingRegistry>> = OnceLock::new();
fn compact_registry() -> &'static Mutex<CompactTimingRegistry> {
    COMPACT_TIMING.get_or_init(|| Mutex::new(CompactTimingRegistry {
        serial: 0, bytes: 0, entries: HashMap::new(), windows: HashMap::new(), positions: HashMap::new(), position_windows: HashMap::new(), telemetry: HashMap::new(), snapshot_deltas: HashMap::new(),
    }))
}
enum CompactHistory {
    Direct(Arc<CompactTimes>),
    Window(Arc<CompactTimeWindow>),
}
impl CompactHistory {
    fn len(&self) -> usize {
        match self { Self::Direct(p) => p.len(), Self::Window(p) => p.len() }
    }
    fn at(&self, index: usize) -> Option<i64> {
        match self { Self::Direct(p) => p.at(index), Self::Window(p) => p.at(index) }
    }
}
fn compact_history(handle: i64) -> Option<CompactHistory> {
    let registry = compact_registry().lock().ok()?;
    if let Some(packet) = registry.entries.get(&handle) {
        Some(CompactHistory::Direct(packet.clone()))
    } else {
        Some(CompactHistory::Window(registry.windows.get(&handle)?.clone()))
    }
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeCreateCompactTimeWindow(
    env: JNIEnv<'_>, _class: JClass<'_>, parents: JLongArray<'_>,
    starts: JIntArray<'_>, lengths: JIntArray<'_>,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| -> Option<jlong> {
        let n = usize::try_from(env.get_array_length(&parents).ok()?).ok()?;
        if n == 0 || n > CompactTimeWindow::MAX_SPANS ||
            env.get_array_length(&starts).ok()? as usize != n ||
            env.get_array_length(&lengths).ok()? as usize != n { return None; }
        let mut handles = [0i64; CompactTimeWindow::MAX_SPANS];
        let mut offsets = [0i32; CompactTimeWindow::MAX_SPANS];
        let mut counts = [0i32; CompactTimeWindow::MAX_SPANS];
        env.get_long_array_region(&parents, 0, &mut handles[..n]).ok()?;
        env.get_int_array_region(&starts, 0, &mut offsets[..n]).ok()?;
        env.get_int_array_region(&lengths, 0, &mut counts[..n]).ok()?;
        let mut registry = compact_registry().lock().ok()?;
        let mut spans = Vec::new();
        spans.try_reserve_exact(n).ok()?;
        for i in 0..n {
            // Only direct parents. Prevent cycles and recursive alias lookup.
            spans.push((registry.entries.get(&handles[i])?.clone(),
                usize::try_from(offsets[i]).ok()?, usize::try_from(counts[i]).ok()?));
        }
        let window = Arc::new(CompactTimeWindow::from_spans(spans, n)?);
        let total = registry.bytes.checked_add(window.index_bytes())?;
        if total > COMPACT_TIMING_LIMIT { return None; }
        let handle = registry.serial.checked_add(1)?;
        registry.windows.try_reserve(1).ok()?;
        registry.windows.insert(handle, window);
        registry.serial = handle;
        registry.bytes = total;
        Some(handle)
    })).ok().flatten().unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeCreateCompactTimes(
    mut env: JNIEnv<'_>, _class: JClass<'_>, source: JLongArray<'_>,
    count: jint, token: JLongArray<'_>,
) -> jobject {
    let result = catch_unwind(AssertUnwindSafe(|| -> Option<jobject> {
        let n = usize::try_from(count).ok()?;
        let len = CompactTimes::storage_len(n)?;
        if (env.get_array_length(&source).ok()? as usize) < n ||
            env.get_array_length(&token).ok()? != 1 { return None; }
        let mut registry = compact_registry().lock().ok()?;
        let total = registry.bytes.checked_add(len)?;
        if total > COMPACT_TIMING_LIMIT { return None; }
        let handle = registry.serial.checked_add(1)?;
        registry.entries.try_reserve(1).ok()?;
        let packet = Arc::new(CompactTimes::from_reader(n, |start, out| {
            env.get_long_array_region(&source, start as i32, out).ok()
        })?);
        // SAFETY: this allocation remains in the registry until the JVM
        // CompactTimes holder is unreachable. The Java boundary immediately
        // converts this private buffer into a read-only view, never exposes
        // the mutable buffer, and fences the holder through each scalar read.
        // Native queries use Arc clones rather than dereferencing JNI pointers.
        let buffer = unsafe { env.new_direct_byte_buffer(packet.bytes().as_ptr() as *mut u8, len).ok()? };
        env.set_long_array_region(&token, 0, &[handle]).ok()?;
        registry.serial = handle;
        registry.bytes = total;
        registry.entries.insert(handle, packet);
        Some(buffer.into_raw())
    }));
    match result { Ok(Some(buffer)) => buffer, _ => std::ptr::null_mut() }
}
enum CompactCoordinateHistory {
    Direct(Arc<CompactCoordinates>),
    Window(Arc<CompactCoordinateWindow>),
}
impl CompactCoordinateHistory {
    fn len(&self)->usize { match self { Self::Direct(p)=>p.len(),Self::Window(p)=>p.len() } }
    fn at(&self,index:usize)->Option<(f32,f32)> { match self { Self::Direct(p)=>p.at(index),Self::Window(p)=>p.at(index) } }
}
fn compact_coordinates_from(registry:&CompactTimingRegistry,handle:i64)->Option<CompactCoordinateHistory>{
    if let Some(packet)=registry.positions.get(&handle){Some(CompactCoordinateHistory::Direct(packet.clone()))}
    else{Some(CompactCoordinateHistory::Window(registry.position_windows.get(&handle)?.clone()))}
}
fn compact_coordinates(handle: i64) -> Option<CompactCoordinateHistory> {
    compact_coordinates_from(&*compact_registry().lock().ok()?,handle)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeCreateCompactCoordinateWindow(
    env: JNIEnv<'_>, _class: JClass<'_>, parents: JLongArray<'_>,
    starts: JIntArray<'_>, lengths: JIntArray<'_>,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| -> Option<jlong> {
        let n=usize::try_from(env.get_array_length(&parents).ok()?).ok()?;
        if n==0||n>CompactTimeWindow::MAX_SPANS||
            env.get_array_length(&starts).ok()? as usize!=n||
            env.get_array_length(&lengths).ok()? as usize!=n{return None;}
        let mut handles=[0i64;CompactTimeWindow::MAX_SPANS];
        let mut offsets=[0i32;CompactTimeWindow::MAX_SPANS];
        let mut counts=[0i32;CompactTimeWindow::MAX_SPANS];
        env.get_long_array_region(&parents,0,&mut handles[..n]).ok()?;
        env.get_int_array_region(&starts,0,&mut offsets[..n]).ok()?;
        env.get_int_array_region(&lengths,0,&mut counts[..n]).ok()?;
        let mut registry=compact_registry().lock().ok()?;
        let mut spans=Vec::new();
        spans.try_reserve_exact(n).ok()?;
        for i in 0..n{
            spans.push((registry.positions.get(&handles[i])?.clone(),
                usize::try_from(offsets[i]).ok()?,usize::try_from(counts[i]).ok()?));
        }
        let window=Arc::new(CompactCoordinateWindow::from_spans(spans,n)?);
        let total=registry.bytes.checked_add(window.index_bytes())?;
        if total>COMPACT_TIMING_LIMIT{return None;}
        let handle=registry.serial.checked_add(1)?;
        registry.position_windows.try_reserve(1).ok()?;
        registry.position_windows.insert(handle,window);
        registry.serial=handle;
        registry.bytes=total;
        Some(handle)
    })).ok().flatten().unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeCreateCompactCoordinates(
    mut env: JNIEnv<'_>, _class: JClass<'_>, xs: JFloatArray<'_>, ys: JFloatArray<'_>,
    count: jint, token: JLongArray<'_>,
) -> jobject {
    let result = catch_unwind(AssertUnwindSafe(|| -> Option<jobject> {
        let n = usize::try_from(count).ok()?;
        let len = CompactCoordinates::storage_len(n)?;
        if (env.get_array_length(&xs).ok()? as usize) < n ||
            (env.get_array_length(&ys).ok()? as usize) < n ||
            env.get_array_length(&token).ok()? != 1 { return None; }
        let mut registry = compact_registry().lock().ok()?;
        let total = registry.bytes.checked_add(len)?;
        if total > COMPACT_TIMING_LIMIT { return None; }
        let handle = registry.serial.checked_add(1)?;
        registry.positions.try_reserve(1).ok()?;
        let packet = Arc::new(CompactCoordinates::from_reader(n, |start, x, y| {
            env.get_float_array_region(&xs, start as i32, x).ok()?;
            env.get_float_array_region(&ys, start as i32, y).ok()
        })?);
        // SAFETY: same immutable, private, reference-queue-owned lifetime
        // as CompactTimes. Java scalar reads fence their owner, JNI uses Arc.
        let buffer = unsafe { env.new_direct_byte_buffer(packet.bytes().as_ptr() as *mut u8, len).ok()? };
        env.set_long_array_region(&token, 0, &[handle]).ok()?;
        registry.serial = handle;
        registry.bytes = total;
        registry.positions.insert(handle, packet);
        Some(buffer.into_raw())
    }));
    match result { Ok(Some(buffer)) => buffer, _ => std::ptr::null_mut() }
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeCreateCompactTelemetry(
    mut env: JNIEnv<'_>, _class: JClass<'_>, source: JShortArray<'_>,
    count: jint, bits: jint, token: JLongArray<'_>,
) -> jobject {
    let result = catch_unwind(AssertUnwindSafe(|| -> Option<jobject> {
        let n = usize::try_from(count).ok()?;
        let width = usize::try_from(bits).ok()?;
        let len = CompactTelemetry::storage_len(n, width)?;
        if (env.get_array_length(&source).ok()? as usize) < n ||
            env.get_array_length(&token).ok()? != 1 { return None; }
        let mut registry = compact_registry().lock().ok()?;
        let total = registry.bytes.checked_add(len)?;
        if total > COMPACT_TIMING_LIMIT { return None; }
        let handle = registry.serial.checked_add(1)?;
        registry.telemetry.try_reserve(1).ok()?;
        let packet = Arc::new(CompactTelemetry::from_reader(n, width, |start, out| {
            env.get_short_array_region(&source, start as i32, out).ok()
        })?);
        // SAFETY: immutable native backing, shared reference-queue retirement,
        // private Java read-only view and reachability fence for each read.
        let buffer = unsafe { env.new_direct_byte_buffer(packet.bytes().as_ptr() as *mut u8, len).ok()? };
        env.set_long_array_region(&token, 0, &[handle]).ok()?;
        registry.serial = handle;
        registry.bytes = total;
        registry.telemetry.insert(handle, packet);
        Some(buffer.into_raw())
    }));
    match result { Ok(Some(buffer)) => buffer, _ => std::ptr::null_mut() }
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeCreateCompactSnapshotDeltas(
    env: JNIEnv<'_>, _class: JClass<'_>, source: JShortArray<'_>, count: jint,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| -> Option<jlong> {
        let n = usize::try_from(count).ok()?;
        let fields = n.checked_mul(CompactSnapshotDeltas::FIELDS)?;
        if fields > MAX_HISTORY || fields != env.get_array_length(&source).ok()? as usize { return None; }
        let mut registry = compact_registry().lock().ok()?;
        // Admit worst-case encoder scratch against the existing cap before
        // allocating, rather than checking only the smaller finished packet.
        if registry.bytes.checked_add(fields.checked_mul(2)?)? > COMPACT_TIMING_LIMIT { return None; }
        let packet = Arc::new(CompactSnapshotDeltas::from_reader(n, |first, out| {
            env.get_short_array_region(&source, first as i32, out).ok()
        })?);
        let total = registry.bytes.checked_add(packet.bytes().len())?;
        if total > COMPACT_TIMING_LIMIT { return None; }
        let handle = registry.serial.checked_add(1)?;
        registry.snapshot_deltas.try_reserve(1).ok()?;
        registry.serial = handle;
        registry.bytes = total;
        registry.snapshot_deltas.insert(handle, packet);
        Some(handle)
    })).ok().flatten().unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeReadCompactSnapshotDelta(
    env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong, index: jint, out: JIntArray<'_>,
) -> jint {
    let result = catch_unwind(AssertUnwindSafe(|| -> Option<()> {
        if env.get_array_length(&out).ok()? as usize != CompactSnapshotDeltas::FIELDS { return None; }
        let packet = compact_registry().lock().ok()?.snapshot_deltas.get(&handle)?.clone();
        let row = packet.row(usize::try_from(index).ok()?)?;
        env.set_int_array_region(&out, 0, &row).ok()?;
        Some(())
    }));
    match result { Ok(Some(())) => 1, Ok(None) => INVALID, Err(_) => PANIC }
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeCompactTimingSnapshot(
    env: JNIEnv<'_>, _class: JClass<'_>, out: JLongArray<'_>,
) -> jint {
    let result = catch_unwind(AssertUnwindSafe(|| -> Option<()> {
        let n=env.get_array_length(&out).ok()?;
        if n!=9&&n!=20&&n!=24{return None;}
        let mut words=[0i64;24];
        {
            let registry=compact_registry().lock().ok()?;
            let samples=registry.entries.values().try_fold(0usize,|total,p|total.checked_add(p.len()))?;
            let time_bytes=registry.entries.values().try_fold(0usize,|total,p|total.checked_add(p.bytes().len()))?;
            let position_bytes=registry.positions.values().try_fold(0usize,|total,p|total.checked_add(p.bytes().len()))?;
            let position_samples=registry.positions.values().try_fold(0usize,|total,p|total.checked_add(p.len()))?;
            let telemetry_bytes=registry.telemetry.values().try_fold(0usize,|total,p|total.checked_add(p.bytes().len()))?;
            let telemetry_samples=registry.telemetry.values().try_fold(0usize,|total,p|total.checked_add(p.len()))?;
            let window_bytes=registry.windows.values().try_fold(0usize,|total,p|total.checked_add(p.index_bytes()))?;
            let window_samples=registry.windows.values().try_fold(0usize,|total,p|total.checked_add(p.len()))?;
            let window_spans=registry.windows.values().try_fold(0usize,|total,p|total.checked_add(p.span_count()))?;
            let delta_bytes=registry.snapshot_deltas.values().try_fold(0usize,|total,p|total.checked_add(p.bytes().len()))?;
            let delta_rows=registry.snapshot_deltas.values().try_fold(0usize,|total,p|total.checked_add(p.len()))?;
            let point_window_bytes=registry.position_windows.values().try_fold(0usize,|total,p|total.checked_add(p.index_bytes()))?;
            let point_window_samples=registry.position_windows.values().try_fold(0usize,|total,p|total.checked_add(p.len()))?;
            let point_window_spans=registry.position_windows.values().try_fold(0usize,|total,p|total.checked_add(p.span_count()))?;
            if n<24&&!registry.position_windows.is_empty(){return None;}
            if time_bytes.checked_add(position_bytes)?.checked_add(telemetry_bytes)?.checked_add(window_bytes)?.checked_add(delta_bytes)?.checked_add(point_window_bytes)?!=registry.bytes{return None;}
            for(i,value)in [registry.position_windows.len(),point_window_bytes,point_window_samples,point_window_spans].into_iter().enumerate(){
                words[20+i]=i64::try_from(value).ok()?;
            }
            let packed=[registry.entries.len(),time_bytes,samples,registry.positions.len(),position_bytes,position_samples,
                registry.telemetry.len(),telemetry_bytes,telemetry_samples,registry.windows.len(),window_bytes,window_samples,window_spans,
                registry.snapshot_deltas.len(),delta_bytes,delta_rows];
            for(i,value)in packed.into_iter().enumerate(){words[i]=i64::try_from(value).ok()?;}
            if n==9{
                // Preserve the historical aggregate ABI for old callers.
                words[0]+=words[9];words[1]+=words[10];words[6]+=words[13];words[7]+=words[14];
                words[8]=words[8].checked_add(words[15].checked_mul(CompactSnapshotDeltas::FIELDS as i64)?)?;
            }
        }
        if n>=20{
            // Separately measured binding-owned vectors, not duplicate timing
            // payload and not an estimate of allocator/registry/PSS overhead.
            let position_snapshot=(||->Option<(i64,i64)>{
                let owners=position_bindings().try_lock().ok()?.owners.values().cloned().collect::<Vec<_>>();
                let count=owners.len() as i64;
                let bytes=owners.iter().try_fold(0i64,|total,owner|{
                    let drivers=owner.try_lock().ok()?;
                    let cursors=drivers.iter().filter(|d|d.prediction_cursors.is_some()).count().checked_mul(std::mem::size_of::<[PositionCursor;6]>())?;
                    let bytes=drivers.capacity().checked_mul(std::mem::size_of::<BoundDriver>())?.checked_add(cursors)?;
                    total.checked_add(i64::try_from(bytes).ok()?)
                })?;Some((count,bytes))
            })().unwrap_or((-1,-1));
            words[16]=position_snapshot.0;words[17]=position_snapshot.1;
            let floor_snapshot=(||->Option<(i64,i64)>{
                let owners=floor_bindings().try_lock().ok()?.owners.values().cloned().collect::<Vec<_>>();
                let count=owners.len() as i64;
                let bytes=owners.iter().try_fold(0i64,|total,binding|{
                    let owner=binding.try_lock().ok()?;
                    let bytes=owner.histories.capacity().checked_mul(std::mem::size_of::<Option<CompactHistory>>())?
                        .checked_add(owner.hints.capacity().checked_mul(std::mem::size_of::<i32>())?)?;
                    total.checked_add(i64::try_from(bytes).ok()?)
                })?;Some((count,bytes))
            })().unwrap_or((-1,-1));
            words[18]=floor_snapshot.0;words[19]=floor_snapshot.1;
        }
        env.set_long_array_region(&out,0,&words[..n as usize]).ok()?;
        Some(())
    }));
    match result { Ok(Some(())) => 1, Ok(None) => INVALID, Err(_) => PANIC }
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeReleaseCompactTimes(
    _env: JNIEnv<'_>, _class: JClass<'_>, token: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Ok(mut registry) = compact_registry().lock() {
            if let Some(packet) = registry.entries.remove(&token) {
                registry.bytes = registry.bytes.saturating_sub(packet.bytes().len());
            } else if let Some(window) = registry.windows.remove(&token) {
                registry.bytes = registry.bytes.saturating_sub(window.index_bytes());
            } else if let Some(packet) = registry.positions.remove(&token) {
                registry.bytes = registry.bytes.saturating_sub(packet.bytes().len());
            } else if let Some(window) = registry.position_windows.remove(&token) {
                registry.bytes = registry.bytes.saturating_sub(window.index_bytes());
            } else if let Some(packet) = registry.telemetry.remove(&token) {
                registry.bytes = registry.bytes.saturating_sub(packet.bytes().len());
            } else if let Some(packet) = registry.snapshot_deltas.remove(&token) {
                registry.bytes = registry.bytes.saturating_sub(packet.bytes().len());
            }
        }
    }));
}


#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeSamplePositionsPacked(
    mut env:JNIEnv<'_>,_class:JClass<'_>,times:JObjectArray<'_>,
    xs:JObjectArray<'_>,ys:JObjectArray<'_>,counts:JIntArray<'_>,compact:JLongArray<'_>,position_handles:JLongArray<'_>,
    now:jlong,state:JLongArray<'_>,xy:JFloatArray<'_>,active:JIntArray<'_>,
)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        let n=usize::try_from(env.get_array_length(&counts).ok()?).ok()?;
        if n>MAX_DRIVERS || env.get_array_length(&times).ok()? as usize!=n ||
            env.get_array_length(&xs).ok()? as usize!=n || env.get_array_length(&ys).ok()? as usize!=n ||
            env.get_array_length(&state).ok()? as usize!=3*n ||
            env.get_array_length(&xy).ok()? as usize!=2*n ||
            env.get_array_length(&active).ok()? as usize!=n{return None;}
        let mut sizes=[0i32;MAX_DRIVERS];
        let mut handles=[0i64;MAX_DRIVERS];
        if !compact.is_null() {
            if env.get_array_length(&compact).ok()? as usize != n { return None; }
            env.get_long_array_region(&compact,0,&mut handles[..n]).ok()?;
        }
        let mut packed_points=[0i64;MAX_DRIVERS];
        if !position_handles.is_null() {
            if env.get_array_length(&position_handles).ok()? as usize != n { return None; }
            env.get_long_array_region(&position_handles,0,&mut packed_points[..n]).ok()?;
        }
        let mut cursors=[0i64;3*MAX_DRIVERS];
        let mut coords=[0f32;2*MAX_DRIVERS];
        let mut visible=[0i32;MAX_DRIVERS];
        env.get_int_array_region(&counts,0,&mut sizes[..n]).ok()?;
        env.get_long_array_region(&state,0,&mut cursors[..3*n]).ok()?;
        for i in 0..n{
            let count=usize::try_from(sizes[i]).ok()?;
            if count>MAX_HISTORY{return None;}
            let ts=JLongArray::from(env.get_object_array_element(&times,i as i32).ok()?);
            let x=JFloatArray::from(env.get_object_array_element(&xs,i as i32).ok()?);
            let y=JFloatArray::from(env.get_object_array_element(&ys,i as i32).ok()?);
            let packed = if handles[i] == 0 { None } else { Some(compact_history(handles[i])?) };
            if let Some(ref packet) = packed {
                if packet.len() != count { return None; }
            } else if ts.is_null() || (env.get_array_length(&ts).ok()? as usize)<count { return None; }
            let positions = if packed_points[i] == 0 { None } else { Some(compact_coordinates(packed_points[i])?) };
            if let Some(ref packet) = positions {
                if packet.len() != count { return None; }
            } else if x.is_null() || y.is_null() ||
                (env.get_array_length(&x).ok()? as usize)<count ||
                (env.get_array_length(&y).ok()? as usize)<count{return None;}
            let mut cursor=PositionCursor{lower:i32::try_from(cursors[3*i]).ok()?,
                previous:cursors[3*i+1],seeks:cursors[3*i+2]};
            let sample=hot_path::position_at(count,now,&mut cursor,
                hot_path::adjacent_times(count, |start, out| {
                    if let Some(ref packet) = packed {
                        for (i, value) in out.iter_mut().enumerate() { *value = packet.at(start + i)?; }
                        Some(())
                    } else { env.get_long_array_region(&ts, start as i32, out).ok() }
                }),
                hot_path::adjacent_points(count, |at,xx,yy|{
                    if let Some(ref packet) = positions {
                        for (i, (out_x, out_y)) in xx.iter_mut().zip(yy.iter_mut()).enumerate() {
                            (*out_x, *out_y) = packet.at(at + i)?;
                        }
                    } else {
                        env.get_float_array_region(&x,at as i32,xx).ok()?;
                        env.get_float_array_region(&y,at as i32,yy).ok()?;
                    }
                    Some(())
                }))?;
            if let Some((xx,yy))=sample{
                if !xx.is_finite()||!yy.is_finite(){return None;}
                visible[i]=1;coords[2*i]=xx;coords[2*i+1]=yy;
            }
            cursors[3*i]=cursor.lower as i64;cursors[3*i+1]=cursor.previous;cursors[3*i+2]=cursor.seeks;
            env.delete_local_ref(ts).ok()?;
            env.delete_local_ref(x).ok()?;
            env.delete_local_ref(y).ok()?;
        }
        env.set_long_array_region(&state,0,&cursors[..3*n]).ok()?;
        env.set_float_array_region(&xy,0,&coords[..2*n]).ok()?;
        env.set_int_array_region(&active,0,&visible[..n]).ok()?;
        Some(())
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}

// Immutable exact histories retain shared native backing. Java's scoped
// PositionSampler retains the original owner graph until binding retirement,
// so compact registry accounting remains authoritative.
struct BoundDriver {
    times: CompactHistory,
    points: CompactCoordinateHistory,
    time_cache: [(usize,i64);6],
    point_cache: [(usize,(f32,f32));2],
    time_next:usize,
    point_next:usize,
    prediction_cursors:Option<Box<[PositionCursor;6]>>,
}
impl BoundDriver {
    fn sample(&mut self,now:i64,cursor:&mut PositionCursor)->Option<Option<(f32,f32)>>{
        let count=self.times.len();
        let times=&self.times;
        let points=&self.points;
        let time_cache=&mut self.time_cache;
        let point_cache=&mut self.point_cache;
        let time_next=&mut self.time_next;
        let point_next=&mut self.point_next;
        hot_path::position_at(count,now,cursor,|index|{
            if let Some((_,v))=time_cache.iter().find(|(i,_)|*i==index){return Some(*v);}
            let v=times.at(index)?;
            time_cache[*time_next]=(index,v);
            *time_next=(*time_next+1)%time_cache.len();
            Some(v)
        },|index|{
            if let Some((_,v))=point_cache.iter().find(|(i,_)|*i==index){return Some(*v);}
            let v=points.at(index)?;
            point_cache[*point_next]=(index,v);
            *point_next=(*point_next+1)%point_cache.len();
            Some(v)
        })
    }
}
type PositionBinding=Arc<Mutex<Vec<BoundDriver>>>;
#[derive(Default)]
struct PositionBindings { serial:i64, owners:HashMap<i64,PositionBinding> }
static POSITION_BINDINGS:OnceLock<Mutex<PositionBindings>>=OnceLock::new();
fn position_bindings()->&'static Mutex<PositionBindings>{
    POSITION_BINDINGS.get_or_init(||Mutex::new(PositionBindings::default()))
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeBindPositionSampler(
    env:JNIEnv<'_>,_class:JClass<'_>,times:JLongArray<'_>,points:JLongArray<'_>,counts:JIntArray<'_>)->jlong {
    catch_unwind(AssertUnwindSafe(||->Option<i64>{
        let n=usize::try_from(env.get_array_length(&counts).ok()?).ok()?;
        if n==0 || n>MAX_DRIVERS || env.get_array_length(&times).ok()? as usize!=n ||
            env.get_array_length(&points).ok()? as usize!=n{return None;}
        let mut t=[0i64;MAX_DRIVERS];let mut p=[0i64;MAX_DRIVERS];let mut sizes=[0i32;MAX_DRIVERS];
        env.get_long_array_region(&times,0,&mut t[..n]).ok()?;
        env.get_long_array_region(&points,0,&mut p[..n]).ok()?;
        env.get_int_array_region(&counts,0,&mut sizes[..n]).ok()?;
        let mut drivers=Vec::new();drivers.try_reserve_exact(n).ok()?;
        {
            let registry=compact_registry().lock().ok()?;
            for i in 0..n {
                let count=usize::try_from(sizes[i]).ok()?;
                let time=if let Some(packet)=registry.entries.get(&t[i]){
                    CompactHistory::Direct(packet.clone())
                }else{CompactHistory::Window(registry.windows.get(&t[i])?.clone())};
                let point=compact_coordinates_from(&registry,p[i])?;
                if count>MAX_HISTORY || time.len()!=count || point.len()!=count{return None;}
                drivers.push(BoundDriver{times:time,points:point,time_cache:[(usize::MAX,0);6],
                    point_cache:[(usize::MAX,(0.0,0.0));2],time_next:0,point_next:0,prediction_cursors:None});
            }
        }
        let mut bindings=position_bindings().lock().ok()?;
        // Bounded optional fast path. The ordinary mixed sampler is the
        // correctness fallback at capacity; no extra copy of the histories.
        if bindings.owners.len()>=64{return None;}
        let token=bindings.serial.checked_add(1)?;
        bindings.owners.try_reserve(1).ok()?;
        bindings.owners.insert(token,Arc::new(Mutex::new(drivers)));
        bindings.serial=token;
        Some(token)
    })).ok().flatten().unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeSampleBoundPositions(
    env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,now:jlong,state:JLongArray<'_>,
    xy:JFloatArray<'_>,active:JIntArray<'_>)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        let binding=position_bindings().lock().ok()?.owners.get(&handle)?.clone();
        let mut drivers=binding.lock().ok()?;
        let n=drivers.len();
        if env.get_array_length(&state).ok()? as usize!=3*n ||
           env.get_array_length(&xy).ok()? as usize!=2*n ||
           env.get_array_length(&active).ok()? as usize!=n{return None;}
        let mut cursors=[0i64;3*MAX_DRIVERS];
        let mut coords=[0f32;2*MAX_DRIVERS];let mut visible=[0i32;MAX_DRIVERS];
        env.get_long_array_region(&state,0,&mut cursors[..3*n]).ok()?;
        for (i,driver) in drivers.iter_mut().enumerate(){
            let mut cursor=PositionCursor{lower:i32::try_from(cursors[3*i]).ok()?,
                previous:cursors[3*i+1],seeks:cursors[3*i+2]};
            if let Some((x,y))=driver.sample(now,&mut cursor)? {
                if !x.is_finite()||!y.is_finite(){return None;}
                coords[2*i]=x;coords[2*i+1]=y;visible[i]=1;
            }
            cursors[3*i]=cursor.lower as i64;cursors[3*i+1]=cursor.previous;cursors[3*i+2]=cursor.seeks;
        }
        env.set_long_array_region(&state,0,&cursors[..3*n]).ok()?;
        env.set_float_array_region(&xy,0,&coords[..2*n]).ok()?;
        env.set_int_array_region(&active,0,&visible[..n]).ok()?;Some(())
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}

/// All receiver prediction endpoints share one immutable bound history
/// owner. Cursor hints are independent by step and remain entirely Rust-owned.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeA3BoundaryProbeBegin(
    _env:JNIEnv<'_>,_class:JClass<'_>)->jlong{
    catch_unwind(AssertUnwindSafe(||crate::a3_boundary_metrics::begin().unwrap_or(0))).unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeA3BoundaryProbeFinish(
    env:JNIEnv<'_>,_class:JClass<'_>,token:jlong,out:JLongArray<'_>)->jint{
    catch_unwind(AssertUnwindSafe(||->Option<jint>{
        if env.get_array_length(&out).ok()? as usize!=crate::a3_boundary_metrics::WORDS{return None;}
        let values=crate::a3_boundary_metrics::finish(token)?;
        env.set_long_array_region(&out,0,&values).ok()?;Some(1)
    })).ok().flatten().unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeSampleBoundPrediction(
    env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,now:jlong,step_ms:jlong,steps:jint,
    xy:JFloatArray<'_>,active:JIntArray<'_>)->jint{
    let mut probe=crate::a3_boundary_metrics::Scope::new(crate::a3_boundary_metrics::Op::CastPrediction);
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        let steps=usize::try_from(steps).ok()?;
        if !(1..=6).contains(&steps)||!(1..=1000).contains(&step_ms){return None;}
        let binding=probe.lock(position_bindings()).ok()?.owners.get(&handle)?.clone();
        let mut drivers=probe.lock(&binding).ok()?;
        let n=drivers.len();let used=n.checked_mul(steps)?;
        let xy_len=env.get_array_length(&xy).ok()? as usize;let active_len=env.get_array_length(&active).ok()? as usize;
        if xy_len<2*used||xy_len>12*n||active_len<used||active_len>6*n{return None;}
        let mut times=[0i64;6];
        for(step,time)in times[..steps].iter_mut().enumerate(){*time=now.checked_add(step_ms.checked_mul((step+1) as i64)?)?;}
        let mut coords=[0f32;12*MAX_DRIVERS];let mut visible=[0i32;6*MAX_DRIVERS];
        for(i,driver)in drivers.iter_mut().enumerate(){
            let mut cursors=driver.prediction_cursors.take().unwrap_or_else(||{probe.alloc(std::mem::size_of::<[PositionCursor;6]>());Box::new([PositionCursor::default();6])});
            for (step,&time) in times[..steps].iter().enumerate(){
                let index=step*n+i;
                if let Some((x,y))=driver.sample(time,&mut cursors[step])?{
                    if !x.is_finite()||!y.is_finite(){return None;}
                    coords[2*index]=x;coords[2*index+1]=y;visible[index]=1;
                }
            }
            driver.prediction_cursors=Some(cursors);
        }
        env.set_float_array_region(&xy,0,&coords[..2*used]).ok()?;probe.write(8*used);
        env.set_int_array_region(&active,0,&visible[..used]).ok()?;probe.write(4*used);probe.accept();Some(())
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}

/// Fused compact-history sampling and retained map projection. The accepted
/// route keeps position interpolation and pose projection in one JNI call;
/// Kotlin receives only the raw draw coordinates plus the already projected
/// positions needed by the existing Android marker scene.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeSampleBoundMapPose(
    env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,pose:jlong,now:jlong,epoch:jlong,lag:f32,
    state:jni::objects::JLongArray<'_>,slots:jni::objects::JIntArray<'_>,
    eligibility:jni::objects::JIntArray<'_>,
    xy:jni::objects::JFloatArray<'_>,active:jni::objects::JIntArray<'_>,
    projected:jni::objects::JFloatArray<'_>,
)->jint{
    use crate::map_pose::{Command,Input,MAX_DRIVERS};
    use crate::hot_path::PositionCursor;
    let mut probe=crate::a3_boundary_metrics::Scope::new(crate::a3_boundary_metrics::Op::MapFused);
    let result=catch_unwind(AssertUnwindSafe(||->Option<()> {
        let binding=probe.lock(position_bindings()).ok()?.owners.get(&handle)?.clone();
        let mut drivers=probe.lock(&binding).ok()?;
        let n=drivers.len();
        if n==0||n>MAX_DRIVERS||pose<=0||now<0||epoch<0||!lag.is_finite()||lag<0.0||
            env.get_array_length(&state).ok()? as usize!=3*n||
            env.get_array_length(&slots).ok()? as usize!=n||
            env.get_array_length(&eligibility).ok()? as usize!=n||
            env.get_array_length(&xy).ok()? as usize!=2*n||
            env.get_array_length(&active).ok()? as usize!=n||
            env.get_array_length(&projected).ok()? as usize!=2*n||
            env.is_same_object(&xy,&projected).ok()?||
            env.is_same_object(&slots,&active).ok()?||
            env.is_same_object(&eligibility,&active).ok()?{return None;}
        let mut cursors=[0i64;3*MAX_DRIVERS];
        let mut slot_values=[0i32;MAX_DRIVERS];
        let mut eligible=[0i32;MAX_DRIVERS];
        env.get_long_array_region(&state,0,&mut cursors[..3*n]).ok()?;probe.read(24*n);
        env.get_int_array_region(&slots,0,&mut slot_values[..n]).ok()?;probe.read(4*n);
        env.get_int_array_region(&eligibility,0,&mut eligible[..n]).ok()?;probe.read(4*n);
        let mut seen=0u32;
        let mut source_by_slot=[usize::MAX;MAX_DRIVERS];
        let mut coords=[0f32;2*MAX_DRIVERS];
        let mut visible=[0i32;MAX_DRIVERS];
        let mut inputs=[Input{slot:0,active:false,x:0.0,y:0.0};MAX_DRIVERS];
        for (i,driver) in drivers.iter_mut().enumerate(){
            if eligible[i]!=0&&eligible[i]!=1{return None;}
            let slot=u8::try_from(slot_values[i]).ok()?;
            let mask=1u32.checked_shl(u32::from(slot))?;
            if seen&mask!=0{return None;}
            seen|=mask;
            source_by_slot[usize::from(slot)]=i;
            let mut cursor=PositionCursor{lower:i32::try_from(cursors[3*i]).ok()?,
                previous:cursors[3*i+1],seeks:cursors[3*i+2]};
            let point=driver.sample(now,&mut cursor)?;
            if let Some((x,y))=point{
                if !x.is_finite()||!y.is_finite(){return None;}
                coords[2*i]=x;coords[2*i+1]=y;visible[i]=1;
                inputs[i]=Input{slot,active:eligible[i]!=0,x,y};
            }else{inputs[i]=Input{slot,active:false,x:0.0,y:0.0};}
            cursors[3*i]=cursor.lower as i64;cursors[3*i+1]=cursor.previous;cursors[3*i+2]=cursor.seeks;
        }
        let mut commands=[Command::default();MAX_DRIVERS];
        let command_count=crate::hud_jni::retained_pose_frame(pose,now,epoch as u64,lag,
            &inputs[..n],&mut commands[..n],&mut probe)?;
        let mut projected_values=[0f32;2*MAX_DRIVERS];
        for command in &commands[..command_count]{
            let source=*source_by_slot.get(usize::from(command.slot))?;
            if source>=n{return None;}
            projected_values[2*source]=command.x;projected_values[2*source+1]=command.y;
        }
        env.set_long_array_region(&state,0,&cursors[..3*n]).ok()?;probe.write(24*n);
        env.set_float_array_region(&xy,0,&coords[..2*n]).ok()?;probe.write(8*n);
        env.set_int_array_region(&active,0,&visible[..n]).ok()?;probe.write(4*n);
        env.set_float_array_region(&projected,0,&projected_values[..2*n]).ok()?;probe.write(8*n);
        probe.accept();Some(())
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeReleasePositionSampler(
    _env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong){
    let _=catch_unwind(AssertUnwindSafe(||{
        if let Ok(mut bindings)=position_bindings().lock(){bindings.owners.remove(&handle);}
    }));
}

// Compact histories are immutable and shared with the existing timing registry;
// each bound consumer owns only its search hints and an exact roster.
const MAX_FLOOR_HISTORIES:usize=5*MAX_DRIVERS+1;
struct BoundFloor { histories:Vec<Option<CompactHistory>>, hints:Vec<i32> }
#[derive(Default)]
struct FloorBindings { serial:i64, owners:HashMap<i64,Arc<Mutex<BoundFloor>>> }
static FLOOR_BINDINGS:OnceLock<Mutex<FloorBindings>>=OnceLock::new();
fn floor_bindings()->&'static Mutex<FloorBindings>{
    FLOOR_BINDINGS.get_or_init(||Mutex::new(FloorBindings::default()))
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeBindFloorSampler(
    env:JNIEnv<'_>,_class:JClass<'_>,handles:JLongArray<'_>,counts:JIntArray<'_>)->jlong{
    catch_unwind(AssertUnwindSafe(||->Option<i64>{
        let n=usize::try_from(env.get_array_length(&counts).ok()?).ok()?;
        if n==0||n>MAX_FLOOR_HISTORIES||env.get_array_length(&handles).ok()? as usize!=n{return None;}
        let mut ids=[0i64;MAX_FLOOR_HISTORIES];let mut sizes=[0i32;MAX_FLOOR_HISTORIES];
        env.get_long_array_region(&handles,0,&mut ids[..n]).ok()?;
        env.get_int_array_region(&counts,0,&mut sizes[..n]).ok()?;
        let mut histories=Vec::new();histories.try_reserve_exact(n).ok()?;
        {
            let registry=compact_registry().lock().ok()?;
            for i in 0..n{
                let count=usize::try_from(sizes[i]).ok()?;
                if count==0{if ids[i]!=0{return None;}histories.push(None);continue;}
                if count>MAX_HISTORY{return None;}
                let history=if let Some(packet)=registry.entries.get(&ids[i]){
                    CompactHistory::Direct(packet.clone())
                }else{CompactHistory::Window(registry.windows.get(&ids[i])?.clone())};
                if history.len()!=count{return None;}
                histories.push(Some(history));
            }
        }
        let mut owners=floor_bindings().lock().ok()?;
        if owners.owners.len()>=64{return None;}
        let token=owners.serial.checked_add(1)?;
        owners.owners.try_reserve(1).ok()?;
        owners.owners.insert(token,Arc::new(Mutex::new(BoundFloor{histories,hints:vec![-1;n]})));
        owners.serial=token;Some(token)
    })).ok().flatten().unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeSampleBoundFloor(
    env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,now:jlong,indices:JIntArray<'_>,validity:JLongArray<'_>)->jint{
    let mut probe=crate::a3_boundary_metrics::Scope::new(crate::a3_boundary_metrics::Op::BoundFloor);
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        let binding=probe.lock(floor_bindings()).ok()?.owners.get(&handle)?.clone();
        let mut owner=probe.lock(&binding).ok()?;
        let n=owner.histories.len();
        if env.get_array_length(&indices).ok()? as usize!=n||env.get_array_length(&validity).ok()?!=3{return None;}
        let mut out=[-1i32;MAX_FLOOR_HISTORIES];let mut low=i64::MIN;let mut high:Option<i64>=None;
        for (i,history) in owner.histories.iter().enumerate(){
            let Some(packet)=history else{continue;};
            let count=packet.len();
            out[i]=hot_path::floor_index_hint(count,now,owner.hints[i],hot_path::adjacent_times(count,|first,values|{
                for (offset,value) in values.iter_mut().enumerate(){*value=packet.at(first+offset)?;}Some(())
            }))?;
            if out[i]>=0{low=low.max(packet.at(out[i] as usize)?);}
            let next=(out[i]+1) as usize;
            if next<count{let upper=packet.at(next)?;high=Some(high.map_or(upper,|h|h.min(upper)));}
        }
        env.set_long_array_region(&validity,0,&[low,high.unwrap_or(i64::MAX),i64::from(high.is_none())]).ok()?;probe.write(24);
        env.set_int_array_region(&indices,0,&out[..n]).ok()?;probe.write(4*n);
        owner.hints.copy_from_slice(&out[..n]);probe.accept();Some(())
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeReleaseFloorSampler(
    _env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong){
    let _=catch_unwind(AssertUnwindSafe(||{if let Ok(mut bindings)=floor_bindings().lock(){bindings.owners.remove(&handle);}}));
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeFloorIndices(
    env:JNIEnv<'_>,_class:JClass<'_>,times:JObjectArray<'_>,
    counts:JIntArray<'_>,compact:JLongArray<'_>,now:jlong,indices:JIntArray<'_>,
)->jint{
    floor_indices(env,times,counts,compact,now,indices,None)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeFloorIndicesWithWindow(
    env:JNIEnv<'_>,_class:JClass<'_>,times:JObjectArray<'_>,
    counts:JIntArray<'_>,compact:JLongArray<'_>,now:jlong,indices:JIntArray<'_>,validity:JLongArray<'_>,
)->jint{
    floor_indices(env,times,counts,compact,now,indices,Some(validity))
}

fn floor_indices(mut env:JNIEnv<'_>,times:JObjectArray<'_>,counts:JIntArray<'_>,
    compact:JLongArray<'_>,now:jlong,indices:JIntArray<'_>,validity:Option<JLongArray<'_>>)->jint {
    // Each driver can contribute lap state, tyre, lap count, speed and gear.
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        let n=usize::try_from(env.get_array_length(&counts).ok()?).ok()?;
        if n>MAX_FLOOR_HISTORIES||env.get_array_length(&times).ok()? as usize!=n||
            env.get_array_length(&indices).ok()? as usize!=n{return None;}
        let mut sizes=[0i32;MAX_FLOOR_HISTORIES];let mut out=[-1i32;MAX_FLOOR_HISTORIES];
        let mut handles=[0i64;MAX_FLOOR_HISTORIES];
        let mut low=i64::MIN;
        let mut high:Option<i64>=None;
        if let Some(v)=validity.as_ref() {
            if env.get_array_length(v).ok()? !=3{return None;}
        }
        if !compact.is_null() {
            if env.get_array_length(&compact).ok()? as usize != n { return None; }
            env.get_long_array_region(&compact,0,&mut handles[..n]).ok()?;
        }
        env.get_int_array_region(&counts,0,&mut sizes[..n]).ok()?;
        // Output is an existing per-owner scratch array. Previous contents are
        // untrusted hints; the Rust kernel verifies them against this history.
        env.get_int_array_region(&indices,0,&mut out[..n]).ok()?;
        for i in 0..n{
            let count=usize::try_from(sizes[i]).ok()?;
            let ts=JLongArray::from(env.get_object_array_element(&times,i as i32).ok()?);
            let packed = if handles[i] == 0 { None } else { Some(compact_history(handles[i])?) };
            if let Some(ref packet) = packed {
                if packet.len() != count { return None; }
            } else if ts.is_null() || (env.get_array_length(&ts).ok()? as usize)<count { return None; }
            out[i]=hot_path::floor_index_hint(count,now,out[i],hot_path::adjacent_times(count, |start, out| {
                    if let Some(ref packet) = packed {
                        for (i, value) in out.iter_mut().enumerate() { *value = packet.at(start + i)?; }
                        Some(())
                    } else { env.get_long_array_region(&ts, start as i32, out).ok() }
                }))?;
            if validity.is_some(){
                let at=|index:usize|->Option<i64>{
                    if let Some(ref packet)=packed {packet.at(index)}
                    else {
                        let mut value=[0i64;1];
                        env.get_long_array_region(&ts,index as i32,&mut value).ok()?;
                        Some(value[0])
                    }
                };
                if out[i]>=0 {low=low.max(at(out[i] as usize)?);}
                let next=(out[i]+1) as usize;
                if next<count {
                    let upper=at(next)?;
                    high=Some(high.map_or(upper,|h|h.min(upper)));
                }
            }
            env.delete_local_ref(ts).ok()?;
        }
        if let Some(v)=validity.as_ref(){
            env.set_long_array_region(v,0,&[low,high.unwrap_or(i64::MAX),i64::from(high.is_none())]).ok()?;
        }
        env.set_int_array_region(&indices,0,&out[..n]).ok()?;Some(())
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeRowOrder(
    env:JNIEnv<'_>,_class:JClass<'_>,positions:JIntArray<'_>,count:jint,order:JIntArray<'_>,
)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        let n=usize::try_from(count).ok()?;
        if n>MAX_DRIVERS||(env.get_array_length(&positions).ok()? as usize)<n||
            (env.get_array_length(&order).ok()? as usize)<n{return None;}
        let mut input=[0i32;MAX_DRIVERS];let mut out=[0i32;MAX_DRIVERS];
        env.get_int_array_region(&positions,0,&mut input[..n]).ok()?;
        hot_path::row_order(&input[..n],&mut out[..n])?;
        env.set_int_array_region(&order,0,&out[..n]).ok()?;Some(())
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeRetainedTowerOrder(
    env:JNIEnv<'_>,_class:JClass<'_>,slots:JIntArray<'_>,positions:JIntArray<'_>,count:jint,state:JIntArray<'_>,order:JIntArray<'_>,
)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<jint>{
        let n=usize::try_from(count).ok()?;
        if n>MAX_DRIVERS || (env.get_array_length(&slots).ok()? as usize)<n ||
            (env.get_array_length(&positions).ok()? as usize)<n ||
            env.get_array_length(&state).ok()? as usize!=hot_path::ROW_ORDER_STATE_WORDS ||
            (env.get_array_length(&order).ok()? as usize)<n {return None;}
        if env.is_same_object(&state,&order).ok()? || env.is_same_object(&state,&slots).ok()? ||
            env.is_same_object(&state,&positions).ok()? || env.is_same_object(&order,&slots).ok()? ||
            env.is_same_object(&order,&positions).ok()? {return None;}
        let mut ids=[0i32;MAX_DRIVERS];let mut ranks=[0i32;MAX_DRIVERS];
        let mut cache=[0i32;hot_path::ROW_ORDER_STATE_WORDS];let mut out=[0i32;MAX_DRIVERS];
        env.get_int_array_region(&slots,0,&mut ids[..n]).ok()?;
        env.get_int_array_region(&positions,0,&mut ranks[..n]).ok()?;
        env.get_int_array_region(&state,0,&mut cache).ok()?;
        let changed=hot_path::retained_row_order(&ids[..n],&ranks[..n],&mut cache,&mut out[..n])?;
        env.set_int_array_region(&order,0,&out[..n]).ok()?;
        if changed {env.set_int_array_region(&state,0,&cache).ok()?;}
        Some(if changed {2} else {1})
    }));
    match result{Ok(Some(v))=>v,Ok(None)=>INVALID,Err(_)=>PANIC}
}

// A native generation owns the rank cache; the Kotlin adapter never
// uploads or downloads the 193-word state. A bounded registry and explicit
// worker retirement ensure old timing revisions cannot advance a new owner.
#[derive(Default)]
struct TowerOrderOwners {
    serial:i64,
    owners:HashMap<i64,[i32;hot_path::ROW_ORDER_STATE_WORDS]>,
}
static TOWER_ORDER_OWNERS:OnceLock<Mutex<TowerOrderOwners>>=OnceLock::new();
fn tower_order_owners()->&'static Mutex<TowerOrderOwners>{
    TOWER_ORDER_OWNERS.get_or_init(||Mutex::new(TowerOrderOwners::default()))
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeTowerOrderOwnerOpen(
    _env:JNIEnv<'_>,_class:JClass<'_>)->jlong{
    catch_unwind(AssertUnwindSafe(||->Option<i64>{
        let mut registry=tower_order_owners().lock().ok()?;
        if registry.owners.len()>=64{return None;}
        let id=registry.serial.checked_add(1)?;
        registry.owners.try_reserve(1).ok()?;
        let mut state=[0;hot_path::ROW_ORDER_STATE_WORDS];state[0]=-1;
        registry.owners.insert(id,state);registry.serial=id;Some(id)
    })).ok().flatten().unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeTowerOrderOwnerFrame(
    env:JNIEnv<'_>,_class:JClass<'_>,owner:jlong,slots:JIntArray<'_>,positions:JIntArray<'_>,count:jint,order:JIntArray<'_>,
)->jint{
    let mut probe=crate::a3_boundary_metrics::Scope::new(crate::a3_boundary_metrics::Op::TowerOrder);
    let result=catch_unwind(AssertUnwindSafe(||->Option<jint>{
        let n=usize::try_from(count).ok()?;
        if n>MAX_DRIVERS || (env.get_array_length(&slots).ok()? as usize)<n ||
            (env.get_array_length(&positions).ok()? as usize)<n ||
            (env.get_array_length(&order).ok()? as usize)<n ||
            env.is_same_object(&order,&slots).ok()? || env.is_same_object(&order,&positions).ok()? {return None;}
        let mut ids=[0i32;MAX_DRIVERS];let mut ranks=[0i32;MAX_DRIVERS];let mut out=[0i32;MAX_DRIVERS];
        env.get_int_array_region(&slots,0,&mut ids[..n]).ok()?;probe.read(4*n);
        env.get_int_array_region(&positions,0,&mut ranks[..n]).ok()?;probe.read(4*n);
        let changed={
            let mut registry=probe.lock(tower_order_owners()).ok()?;
            let state=registry.owners.get_mut(&owner)?;
            hot_path::retained_row_order(&ids[..n],&ranks[..n],state,&mut out[..n])?
        };
        env.set_int_array_region(&order,0,&out[..n]).ok()?;probe.write(4*n);
        probe.accept();Some(if changed{2}else{1})
    }));
    match result{Ok(Some(v))=>v,Ok(None)=>INVALID,Err(_)=>PANIC}
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeTowerOrderOwnerClose(
    _env:JNIEnv<'_>,_class:JClass<'_>,owner:jlong)->jint{
    catch_unwind(AssertUnwindSafe(||->Option<jint>{
        Some(if tower_order_owners().lock().ok()?.owners.remove(&owner).is_some(){1}else{0})
    })).ok().flatten().unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeAvcAnnexB(
    env:JNIEnv<'_>,_class:JClass<'_>,input:JByteBuffer<'_>,offset:jint,len:jint,
    output:JByteArray<'_>,prefix_len:jint,framing:jint,
)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<jint>{
        let start=usize::try_from(offset).ok()?;
        let size=usize::try_from(len).ok()?;
        let prefix=usize::try_from(prefix_len).ok()?;
        if size==0||size>48*1024*1024||
            start.checked_add(size)?>env.get_direct_buffer_capacity(&input).ok()?||
            prefix.checked_add(size)?!=env.get_array_length(&output).ok()? as usize{return None;}
        let ptr=env.get_direct_buffer_address(&input).ok()?;
        if ptr.is_null(){return None;}
        // SAFETY: MediaCodec owns the immutable output until the synchronous
        // encoder callback releases it; range checked against direct capacity.
        let source=unsafe{slice::from_raw_parts(ptr.add(start),size)};
        // Validate the entire unit before modifying the final Java array.
        hot_path::visit_avc_annex_b(source,framing,|at,bytes|{
            let data=unsafe{slice::from_raw_parts(bytes.as_ptr().cast::<i8>(),bytes.len())};
            env.set_byte_array_region(&output,(prefix+at) as jint,data).ok()
        })
    }));
    match result{Ok(Some(actual))=>actual,Ok(None)=>INVALID,Err(_)=>PANIC}
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeAdts(
    env:JNIEnv<'_>,_class:JClass<'_>,input:JByteBuffer<'_>,len:jint,
    rate:jint,channels:jint,output:JByteArray<'_>,
)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        let size=usize::try_from(len).ok()?;
        let header=hot_path::adts_header(size,rate,channels)?;
        if env.get_direct_buffer_capacity(&input).ok()?<size||
            env.get_array_length(&output).ok()? as usize!=size+7{return None;}
        let ptr=env.get_direct_buffer_address(&input).ok()?;
        if ptr.is_null(){return None;}
        // SAFETY: synchronous private caller retains the direct buffer and
        // does not mutate it during this call. Only checked bytes are read.
        let source=unsafe{slice::from_raw_parts(ptr.cast::<i8>(),size)};
        let header=header.map(|b|b as i8);
        env.set_byte_array_region(&output,0,&header).ok()?;
        env.set_byte_array_region(&output,7,source).ok()?;Some(())
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeScaleUs(
    env:JNIEnv<'_>,_class:JClass<'_>,us:jlong,timescale:jlong,out:JLongArray<'_>,
)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        if env.get_array_length(&out).ok()?!=1{return None;}
        env.set_long_array_region(&out,0,&[hot_path::scale_us(us,timescale)?]).ok()?;Some(())
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}


#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeMapPoseFrame(
    mut env:JNIEnv<'_>,_class:JClass<'_>,packet:JByteBuffer<'_>,time:jlong,epoch:jlong,lag:jni::sys::jfloat,count:jint,
)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        let length=env.get_direct_buffer_capacity(&packet).ok()?;
        if length!=crate::map_pose::PACKET_SIZE||env.call_method(&packet,"isReadOnly","()Z",&[]).ok()?.z().ok()?{return None;}
        let ptr=env.get_direct_buffer_address(&packet).ok()?;
        if ptr.is_null(){return None;}
        // SAFETY: one private synchronized JVM draw owner, exact capacity;
        // no native reference, pointer or lease survives this synchronous call.
        crate::map_pose::packet_frame(unsafe{slice::from_raw_parts_mut(ptr,length)},time,epoch,lag,usize::try_from(count).ok()?)
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeCircuitOwnerOpen(
    env:JNIEnv<'_>,_class:JClass<'_>,outline:JFloatArray<'_>)->jlong{
    catch_unwind(AssertUnwindSafe(||->Option<i64>{
        let n=usize::try_from(env.get_array_length(&outline).ok()?).ok()?;
        if !n.is_multiple_of(2)||n>crate::overlay_geometry::MAX_VERTICES*2{return None;}
        let mut points=Vec::new();points.try_reserve_exact(n).ok()?;points.resize(n,0f32);
        env.get_float_array_region(&outline,0,&mut points).ok()?;
        crate::overlay_geometry::open(&points)
    })).ok().flatten().unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeCircuitOwnerClose(
    _env:JNIEnv<'_>,_class:JClass<'_>,owner:jlong)->jint{
    catch_unwind(AssertUnwindSafe(||i32::from(crate::overlay_geometry::close(owner)))).unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeCircuitOwnerSnapshot(
    env:JNIEnv<'_>,_class:JClass<'_>,out:JLongArray<'_>)->jint{
    catch_unwind(AssertUnwindSafe(||->Option<()>{
        if env.get_array_length(&out).ok()?!=2{return None;}
        let (count,bytes)=crate::overlay_geometry::snapshot()?;
        env.set_long_array_region(&out,0,&[count as i64,bytes as i64]).ok()?;Some(())
    })).ok().flatten().map_or(0,|_|1)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeCircuitOwnerProject(
    env:JNIEnv<'_>,_class:JClass<'_>,owner:jlong,xy:JFloatArray<'_>,count:jint,fractions:JFloatArray<'_>,order:JIntArray<'_>)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        let packet=crate::overlay_geometry::get(owner)?;
        project_geometry_output(&env,&packet,xy,count,fractions,order)
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeCircuitOwnerOutline(
    env:JNIEnv<'_>,_class:JClass<'_>,owner:jlong,projection:JFloatArray<'_>,out:JFloatArray<'_>)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        let packet=crate::overlay_geometry::get(owner)?;
        project_outline_output(&env,&packet,projection,out)
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeCircuitOwnerPoint(
    env:JNIEnv<'_>,_class:JClass<'_>,owner:jlong,f:jni::sys::jfloat,out:JFloatArray<'_>)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        if env.get_array_length(&out).ok()?!=4{return None;}
        let packet=crate::overlay_geometry::get(owner)?;
        let point=crate::overlay_geometry::Geometry::new(&packet)?.point_at(f)?;
        env.set_float_array_region(&out,0,&point).ok()?;Some(())
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}
fn project_geometry_output(env:&JNIEnv<'_>,bytes:&[u8],xy:JFloatArray<'_>,count:jint,fractions:JFloatArray<'_>,order:JIntArray<'_>)->Option<()>{
    let n=usize::try_from(count).ok()?;
    if n>MAX_DRIVERS||(env.get_array_length(&xy).ok()? as usize)<2*n||
        (env.get_array_length(&fractions).ok()? as usize)<n||(env.get_array_length(&order).ok()? as usize)<n||env.is_same_object(&xy,&fractions).ok()?{return None;}
    let geometry=crate::overlay_geometry::Geometry::new(bytes)?;
    let mut coords=[0f32;2*MAX_DRIVERS];let mut out=[0f32;MAX_DRIVERS];let mut indices=[0i32;MAX_DRIVERS];
    env.get_float_array_region(&xy,0,&mut coords[..2*n]).ok()?;
    for i in 0..n{out[i]=geometry.progress(coords[2*i],coords[2*i+1])?;indices[i]=i as i32;}
    for i in 1..n{let id=indices[i];let mut j=i;while j>0&&out[indices[j-1] as usize]>out[id as usize]{indices[j]=indices[j-1];j-=1;}indices[j]=id;}
    env.set_float_array_region(&fractions,0,&out[..n]).ok()?;env.set_int_array_region(&order,0,&indices[..n]).ok()?;Some(())
}
fn project_outline_output(env:&JNIEnv<'_>,bytes:&[u8],projection:JFloatArray<'_>,out:JFloatArray<'_>)->Option<()>{
    let n=usize::try_from(env.get_array_length(&out).ok()?).ok()?;
    if n>2*crate::overlay_geometry::MAX_VERTICES||!n.is_multiple_of(2)||env.get_array_length(&projection).ok()?!=7||
        env.is_same_object(&projection,&out).ok()?||bytes.len()!=crate::overlay_geometry::packet_size(n/2)?{return None;}
    let mut values=[0f32;7];env.get_float_array_region(&projection,0,&mut values).ok()?;
    let transform=crate::map_pose::Projection{cos:values[0],sin:values[1],scale:values[2],left:values[3],top:values[4],min_x:values[5],max_y:values[6]};
    let geometry=crate::overlay_geometry::Geometry::new(bytes)?;
    let mut projected=Vec::new();projected.try_reserve_exact(n).ok()?;projected.resize(n,0f32);
    geometry.projected_outline(transform,&mut projected)?;
    env.set_float_array_region(&out,0,&projected).ok()?;Some(())
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativePrepareGeometry(
    mut env:JNIEnv<'_>,_class:JClass<'_>,outline:JFloatArray<'_>,output:JByteBuffer<'_>,
)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        let n=usize::try_from(env.get_array_length(&outline).ok()?).ok()?;
        if !n.is_multiple_of(2){return None;}
        let length=crate::overlay_geometry::packet_size(n/2)?;
        if env.get_direct_buffer_capacity(&output).ok()?!=length||
            env.call_method(&output,"isReadOnly","()Z",&[]).ok()?.z().ok()?{return None;}
        let ptr=env.get_direct_buffer_address(&output).ok()?;
        if ptr.is_null(){return None;}
        let mut points=Vec::new();points.try_reserve_exact(n).ok()?;points.resize(n,0f32);
        env.get_float_array_region(&outline,0,&mut points).ok()?;
        // SAFETY: private output buffer, exact checked capacity, synchronous
        // preparation before any immutable packet view becomes visible.
        let bytes=unsafe{slice::from_raw_parts_mut(ptr,length)};
        crate::overlay_geometry::prepare(&points,bytes)
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeProjectGeometry(
    env:JNIEnv<'_>,_class:JClass<'_>,packet:JByteBuffer<'_>,xy:JFloatArray<'_>,count:jint,
    fractions:JFloatArray<'_>,order:JIntArray<'_>,
)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        let length=env.get_direct_buffer_capacity(&packet).ok()?;
        if length>crate::overlay_geometry::packet_size(crate::overlay_geometry::MAX_VERTICES)?{return None;}
        let ptr=env.get_direct_buffer_address(&packet).ok()?;
        if ptr.is_null()||length==0{return None;}
        // SAFETY: private immutable direct packet retained for this call.
        project_geometry_output(&env,unsafe{slice::from_raw_parts(ptr.cast_const(),length)},xy,count,fractions,order)
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeProjectCircuitOutline(
    env:JNIEnv<'_>,_class:JClass<'_>,packet:JByteBuffer<'_>,projection:JFloatArray<'_>,out:JFloatArray<'_>,
)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        let length=env.get_direct_buffer_capacity(&packet).ok()?;
        if length>crate::overlay_geometry::packet_size(crate::overlay_geometry::MAX_VERTICES)?{return None;}
        let ptr=env.get_direct_buffer_address(&packet).ok()?;
        if ptr.is_null(){return None;}
        // SAFETY: private immutable direct packet retained for this revision.
        project_outline_output(&env,unsafe{slice::from_raw_parts(ptr.cast_const(),length)},projection,out)
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeInterpolateMotion(
    env:JNIEnv<'_>,_class:JClass<'_>,points:JFloatArray<'_>,counts:JIntArray<'_>,
    steps:jni::sys::jfloat,xy:JFloatArray<'_>,
)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        let n=usize::try_from(env.get_array_length(&counts).ok()?).ok()?;
        if n>MAX_DRIVERS||env.get_array_length(&points).ok()? as usize!=14*n||
            env.get_array_length(&xy).ok()? as usize!=2*n{return None;}
        let mut input=[0f32;14*MAX_DRIVERS];let mut sizes=[0i32;MAX_DRIVERS];
        let mut out=[0f32;2*MAX_DRIVERS];
        env.get_float_array_region(&points,0,&mut input[..14*n]).ok()?;
        env.get_int_array_region(&counts,0,&mut sizes[..n]).ok()?;
        for i in 0..n{
            let count=usize::try_from(sizes[i]).ok()?;
            if !(2..=7).contains(&count){return None;}
            let (x,y)=hot_path::interpolate_motion(&input[14*i..14*i+2*count],steps)?;
            out[2*i]=x;out[2*i+1]=y;
        }
        env.set_float_array_region(&xy,0,&out[..2*n]).ok()?;Some(())
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}


#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativePointAt(
    env:JNIEnv<'_>,_class:JClass<'_>,packet:JByteBuffer<'_>,f:jni::sys::jfloat,out:JFloatArray<'_>,
)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        if env.get_array_length(&out).ok()?!=4{return None;}
        let len=env.get_direct_buffer_capacity(&packet).ok()?;
        if len==0||len>crate::overlay_geometry::packet_size(crate::overlay_geometry::MAX_VERTICES)?{return None;}
        let ptr=env.get_direct_buffer_address(&packet).ok()?;
        if ptr.is_null(){return None;}
        // SAFETY: caller owns the immutable packet for this synchronous call.
        let bytes=unsafe{slice::from_raw_parts(ptr.cast_const(),len)};
        let result=crate::overlay_geometry::Geometry::new(bytes)?.point_at(f)?;
        env.set_float_array_region(&out,0,&result).ok()?;Some(())
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}


#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeFlags(
    env:JNIEnv<'_>,_class:JClass<'_>,history:JByteBuffer<'_>,now:jlong,out:JLongArray<'_>,
)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        if env.get_array_length(&out).ok()?!=67{return None;}
        let len=env.get_direct_buffer_capacity(&history).ok()?;
        if !(40..=327720).contains(&len)||!len.is_multiple_of(8){return None;}
        let ptr=env.get_direct_buffer_address(&history).ok()?;
        if ptr.is_null()||!ptr.cast::<i64>().is_aligned(){return None;}
        // SAFETY: immutable native-order direct buffer is fully initialized
        // by the caller; capacity/alignment checked. No retained references.
        let words=unsafe{slice::from_raw_parts(ptr.cast::<i64>(),len/8)};
        let mut at=5usize;
        let mut sections=[&[][..];5];
        for (i,section) in sections.iter_mut().enumerate(){
            let n=usize::try_from(words[i]).ok()?;
            if n>8192{return None;}
            let end=at.checked_add(n)?;
            *section=words.get(at..end)?;at=end;
        }
        if at!=words.len(){return None;}
        let mut values=[0i64;67];
        hot_path::flag_picture(sections[0],sections[1],sections[2],sections[3],sections[4],now,&mut values)?;
        env.set_long_array_region(&out,0,&values).ok()?;Some(())
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeAudioAdmit(
    env:JNIEnv<'_>,_class:JClass<'_>,metadata:JLongArray<'_>,count:jint,last:jlong,
    remaining:jlong,slots:jint,
)->jlong {
    let result=catch_unwind(AssertUnwindSafe(||->Option<i64>{
        let count=usize::try_from(count).ok()?;
        let slots=usize::try_from(slots).ok()?;
        if count>2048||usize::try_from(env.get_array_length(&metadata).ok()?).ok()?<2*count{return None;}
        let mut scratch=[0i64;4096];
        env.get_long_array_region(&metadata,0,&mut scratch[..2*count]).ok()?;
        hot_path::audio_admit(&scratch[..2*count],last,remaining,slots)
    }));
    match result{Ok(Some(bytes))=>bytes,Ok(None)=>i64::from(INVALID),Err(_)=>i64::from(PANIC)}
}


#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeAudioMetadata(
    mut env:JNIEnv<'_>,_class:JClass<'_>,parts:JObjectArray<'_>,defaults:JLongArray<'_>,
    out:JLongArray<'_>,
)->jint {
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        let count=usize::try_from(env.get_array_length(&parts).ok()?).ok()?;
        if !(3..=66).contains(&count)||env.get_array_length(&defaults).ok()?!=3||
            env.get_array_length(&out).ok()?!=4{return None;}
        let mut values=[0i64;3];env.get_long_array_region(&defaults,0,&mut values).ok()?;
        let optional=|v:i64|if v<0{Some(None)}else{Some(Some(u32::try_from(v).ok()?))};
        let defaults=crate::audio_metadata::Defaults{duration:optional(values[0])?,size:optional(values[1])?,flags:optional(values[2])?};
        let mut parsed_header=None;
        let mut start=0i64;let mut end=0i64;let mut samples=0u32;
        // Only bounded metadata extents are copied, one scratch allocation
        // reused for all box payloads in this fragment.
        let mut scratch:Vec<i8>=Vec::new();
        for i in 0..count{
            let array=JByteArray::from(env.get_object_array_element(&parts,i as i32).ok()?);
            let n=usize::try_from(env.get_array_length(&array).ok()?).ok()?;
            if !(8..=2*1024*1024).contains(&n){return None;}
            scratch.try_reserve(n.saturating_sub(scratch.len())).ok()?;scratch.resize(n,0);
            env.get_byte_array_region(&array,0,&mut scratch).ok()?;
            env.delete_local_ref(array).ok()?;
            // SAFETY: i8 and u8 have identical size and alignment; immutable
            // view of initialized scratch, confined to the synchronous call.
            let bytes=unsafe{slice::from_raw_parts(scratch.as_ptr().cast::<u8>(),n)};
            match i{
                0=>{parsed_header=Some(crate::audio_metadata::header(bytes,defaults).ok()?);}
                1=>{start=crate::audio_metadata::decode_time(bytes).ok()?;end=start;}
                _=>{
                    let (number,next)=crate::audio_metadata::run(bytes,parsed_header?.defaults,end).ok()?;
                    samples=samples.checked_add(number)?;if samples>100_000{return None;}end=next;
                }
            }
        }
        let h=parsed_header?;
        if h.empty||samples==0{return None;}
        env.set_long_array_region(&out,0,&[i64::from(h.track),start,end.checked_sub(start)?,i64::from(samples)]).ok()?;
        Some(())
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}


#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeTransport(
    mut env:JNIEnv<'_>,_class:JClass<'_>,parts:JObjectArray<'_>,metadata:JLongArray<'_>,
    continuity:JIntArray<'_>,output:JByteBuffer<'_>,
)->jint {
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        let n=usize::try_from(env.get_array_length(&parts).ok()?).ok()?;
        if !(2..=2397).contains(&n)||env.get_array_length(&metadata).ok()? as usize!=3*n||
            env.get_array_length(&continuity).ok()?!=4{return None;}
        let len=env.get_direct_buffer_capacity(&output).ok()?;
        if len==0||len>64*1024*1024||env.call_method(&output,"isReadOnly","()Z",&[]).ok()?.z().ok()?{return None;}
        let ptr=env.get_direct_buffer_address(&output).ok()?;
        if ptr.is_null(){return None;}
        let mut initial=[0i32;4];env.get_int_array_region(&continuity,0,&mut initial).ok()?;
        if initial.iter().any(|v|!(0..=15).contains(v)){return None;}
        // SAFETY: unpublished private lease, checked extent. Caller will
        // expose only after successful complete writing and continuity update.
        let bytes=unsafe{slice::from_raw_parts_mut(ptr,len)};
        let mut writer=crate::ts_mux::Writer::new(bytes,initial.map(|v|v as u8))?;
        writer.tables()?;
        let mut prior_pts=-1i64;let mut previous_video=true;
        let mut cache=[0i8;32*1024];
        for i in 0..n{
            let mut meta=[0i64;3];env.get_long_array_region(&metadata,(3*i)as i32,&mut meta).ok()?;
            let video=meta[2]&1!=0;let key=meta[2]&2!=0;
            if !(0..=3).contains(&meta[2])||meta[0]<prior_pts||
                meta[0]==prior_pts&&video&&!previous_video{return None;}
            prior_pts=meta[0];previous_video=video;
            let array=JByteArray::from(env.get_object_array_element(&parts,i as i32).ok()?);
            let size=usize::try_from(meta[1]).ok()?;
            if env.get_array_length(&array).ok()? as usize!=size{return None;}
            if !video{
                if size<7||key{return None;}
                let mut header=[0i8;7];
                env.get_byte_array_region(&array,0,&mut header).ok()?;
                if !crate::ts_mux::valid_adts(&header.map(|v|v as u8),size){return None;}
            }
            let mut cache_start=0usize;let mut cache_end=0usize;
            writer.sample(meta[0],size,video,key,|mut offset,mut dst|{
                while !dst.is_empty(){
                    if offset<cache_start||offset>=cache_end{
                        cache_start=offset;cache_end=offset.checked_add((size.checked_sub(offset)?).min(cache.len()))?;
                        if cache_end==cache_start{return None;}
                        env.get_byte_array_region(&array,offset as i32,&mut cache[..cache_end-cache_start]).ok()?;
                    }
                    let count=dst.len().min(cache_end-offset);
                    let source=&cache[offset-cache_start..offset-cache_start+count];
                    // SAFETY: i8/u8 same extent and alignment, private initialized cache.
                    let source=unsafe{slice::from_raw_parts(source.as_ptr().cast::<u8>(),count)};
                    dst[..count].copy_from_slice(source);
                    offset+=count;dst=&mut dst[count..];
                }
                Some(())
            })?;
            env.delete_local_ref(array).ok()?;
        }
        let final_counts=writer.finish()?;
        if crate::ts_mux::verify_packets(bytes,initial.map(|v|v as u8))?!=final_counts{return None;}
        env.set_int_array_region(&continuity,0,&final_counts.map(i32::from)).ok()?;Some(())
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeRetirementState(
    _env:JNIEnv<'_>,_class:JClass<'_>,flags:jint,
)->jint{
    hot_path::retirement_state(flags).unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeNormalizeSectors(
    env:JNIEnv<'_>,_class:JClass<'_>,input:JIntArray<'_>,counts:JIntArray<'_>,output:JIntArray<'_>,
)->jint {
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        if env.get_array_length(&input).ok()?!=192||env.get_array_length(&counts).ok()?!=6||
            env.get_array_length(&output).ok()?!=192{return None;}
        let mut values=[0i32;192];let mut sizes=[0i32;6];let mut out=[0i32;192];
        env.get_int_array_region(&input,0,&mut values).ok()?;
        env.get_int_array_region(&counts,0,&mut sizes).ok()?;
        hot_path::normalize_sectors(&values,&sizes,&mut out)?;
        env.set_int_array_region(&output,0,&out).ok()?;Some(())
    }));
    match result{Ok(Some(()))=>1,Ok(None)=>INVALID,Err(_)=>PANIC}
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeReplayPositions(
    mut env:JNIEnv<'_>,_class:JClass<'_>,source:jni::objects::JString<'_>,out:JLongArray<'_>,
)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        if env.get_array_length(&out).ok()? as usize != crate::replay_positions::WORDS{return None;}
        let mut scratch=[0i64;crate::replay_positions::WORDS];
        let text=env.get_string(&source).ok()?;
        let used=crate::replay_positions::parse(text.to_bytes(),&mut scratch)?;
        drop(text);
        env.set_long_array_region(&out,0,&scratch[..used]).ok()?;
        Some(())
    }));
    if matches!(result,Ok(Some(()))){1}else{0}
}


type ReplayIndexRegistry = (i64, std::collections::BTreeMap<i64,crate::replay_positions::SpoolIndex>);
static REPLAY_INDICES: std::sync::OnceLock<std::sync::Mutex<ReplayIndexRegistry>>=std::sync::OnceLock::new();
fn replay_indices()-> &'static std::sync::Mutex<ReplayIndexRegistry> {
    REPLAY_INDICES.get_or_init(||std::sync::Mutex::new((0,std::collections::BTreeMap::new())))
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeReplayIndexCreate(
    _env:JNIEnv<'_>,_class:JClass<'_>,
)->i64 {
    catch_unwind(AssertUnwindSafe(||->Option<i64>{
        let mut registry=replay_indices().lock().ok()?;
        if registry.1.len()>=8{return None;}
        let handle=registry.0.checked_add(1)?;
        registry.0=handle;
        registry.1.insert(handle,crate::replay_positions::SpoolIndex::default());
        Some(handle)
    })).ok().flatten().unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeReplayIndexMark(
    _env:JNIEnv<'_>,_class:JClass<'_>,handle:i64,time:i64,offset:i64,
)->jint {
    if matches!(catch_unwind(AssertUnwindSafe(||->Option<()>{
        replay_indices().lock().ok()?.1.get_mut(&handle)?.mark(time,offset)
    })),Ok(Some(()))){1}else{0}
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeReplayIndexOffset(
    _env:JNIEnv<'_>,_class:JClass<'_>,handle:i64,from:i64,
)->i64 {
    catch_unwind(AssertUnwindSafe(||->Option<i64>{
        Some(replay_indices().lock().ok()?.1.get(&handle)?.start_offset(from))
    })).ok().flatten().unwrap_or(-1)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeReplayIndexClose(
    _env:JNIEnv<'_>,_class:JClass<'_>,handle:i64,
){
    let _=catch_unwind(AssertUnwindSafe(||{
        if let Ok(mut registry)=replay_indices().lock(){registry.1.remove(&handle);}
    }));
}


#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeReplayTowerSimple(
    mut env:JNIEnv<'_>,_class:JClass<'_>,source:jni::objects::JString<'_>,out:JLongArray<'_>,
)->jint {
    let result=catch_unwind(AssertUnwindSafe(||->Option<()>{
        if env.get_array_length(&out).ok()? as usize != crate::replay_positions::TOWER_WORDS{return None;}
        let mut scratch=[0i64;crate::replay_positions::TOWER_WORDS];
        let text=env.get_string(&source).ok()?;
        let used=crate::replay_positions::tower_simple(text.to_bytes(),&mut scratch)?;
        drop(text);
        env.set_long_array_region(&out,0,&scratch[..used]).ok()?;
        Some(())
    }));
    if matches!(result,Ok(Some(()))){1}else{0}
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeMiniSectorDelta(
    env: JNIEnv<'_>, _class: JClass<'_>, previous: JIntArray<'_>, count: jint,
    updates: JIntArray<'_>, keep_cleared: jboolean, output: JIntArray<'_>,
) -> jint {
    let result = catch_unwind(AssertUnwindSafe(|| -> Option<i32> {
        let n = usize::try_from(count).ok()?;
        let limit = hot_path::MINI_SECTORS;
        if n > limit || env.get_array_length(&previous).ok()? as usize != limit ||
            env.get_array_length(&updates).ok()? as usize != limit ||
            env.get_array_length(&output).ok()? as usize != limit { return None; }
        let mut old = [0; hot_path::MINI_SECTORS];
        let mut delta = [-1; hot_path::MINI_SECTORS];
        let mut out = [0; hot_path::MINI_SECTORS];
        env.get_int_array_region(&previous, 0, &mut old[..n]).ok()?;
        env.get_int_array_region(&updates, 0, &mut delta).ok()?;
        let flags = hot_path::mini_sector_delta(&old[..n], &delta, keep_cleared != 0, &mut out)?;
        env.set_int_array_region(&output, 0, &out).ok()?;
        Some(flags)
    }));
    match result { Ok(Some(v)) => v, Ok(None) => INVALID, Err(_) => PANIC }
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeTowerLifecycle(
    _env: JNIEnv<'_>, _class: JClass<'_>, raw: jint, previous: jint, flags: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| hot_path::tower_lifecycle(raw, previous, flags)))
        .ok().flatten().unwrap_or(INVALID)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeLapStateTransition(
    _env: JNIEnv<'_>, _class: JClass<'_>, state: jint, raw: jint, previous: jint, flags: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| hot_path::lap_state_transition(state, raw, previous, flags)))
        .ok().flatten().unwrap_or(INVALID)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeReplayComplexFields(
    mut env: JNIEnv<'_>, _class: JClass<'_>, source: jni::objects::JString<'_>,
    output: JLongArray<'_>, offset: jint,
) -> jint {
    let result=catch_unwind(AssertUnwindSafe(||->Option<jint>{
        use crate::replay_positions::{complex_fields,COMPLEX_FIELDS,COMPLEX_MAX_WORDS};
        let start=usize::try_from(offset).ok()?;
        let capacity=env.get_array_length(&output).ok()? as usize;
        if capacity>2048*COMPLEX_FIELDS || !start.is_multiple_of(COMPLEX_FIELDS) || start>=capacity {return None;}
        let mut scratch=[0i64;COMPLEX_MAX_WORDS];
        let text=env.get_string(&source).ok()?;
        let count=complex_fields(text.to_bytes(),&mut scratch)?;
        drop(text);
        let words=count.checked_mul(COMPLEX_FIELDS)?;
        if start.checked_add(words)?>capacity{return None;}
        env.set_long_array_region(&output,offset,&scratch[..words]).ok()?;
        jint::try_from(count).ok()
    }));
    result.ok().flatten().unwrap_or(0)
}

// The clear-overlay GL owner calls on its current EGL thread, never with a
// Java-supplied pointer. No persistent native object or video access.
#[link(name="EGL")]
unsafe extern "C" {
    fn eglGetCurrentDisplay() -> *mut std::ffi::c_void;
    fn eglGetCurrentContext() -> *mut std::ffi::c_void;
    fn eglGetError() -> i32;
    fn eglGetCurrentSurface(which: i32) -> *mut std::ffi::c_void;
    fn eglGetProcAddress(name: *const std::ffi::c_char) -> Option<unsafe extern "C" fn()>;
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeOverlayDamage(
    _env:JNIEnv<'_>, _class:JClass<'_>, swap:jboolean, x:jint,y:jint,w:jint,h:jint,
)->jint {
    if x<0 || y<0 || w<=0 || h<=0 || x.checked_add(w).is_none() || y.checked_add(h).is_none() {return -1;}
    // SAFETY: EGL returns the calling thread's live current handles. No pointer
    // enters or leaves JNI. The four coordinates are stack-owned until the
    // synchronous extension returns. Both KHR/EXT functions have this ABI.
    unsafe {
        let display=eglGetCurrentDisplay();
        let surface=eglGetCurrentSurface(0x3059); // EGL_DRAW
        if display.is_null() || surface.is_null() {return 0;}
        let proc=if swap!=0 {
            eglGetProcAddress(c"eglSwapBuffersWithDamageKHR".as_ptr())
                .or_else(|| eglGetProcAddress(c"eglSwapBuffersWithDamageEXT".as_ptr()))
        } else {eglGetProcAddress(c"eglSetDamageRegionKHR".as_ptr())};
        let Some(proc)=proc else {return 0;};
        type Damage=unsafe extern "C" fn(*mut std::ffi::c_void,*mut std::ffi::c_void,*const i32,i32)->u32;
        let call:Damage=std::mem::transmute(proc);
        let rect=[x,y,w,h];
        if call(display,surface,rect.as_ptr(),1)!=0 {1} else {-1}
    }
}


// EGL_ANDROID_get_frame_timestamps; use only current owner-thread handles.
// No stored EGL object, blocking fence wait, protected pixel readback or
// inferred physical timestamp. The caller explicitly enables timestamps on
// its independently hosted clear HUD window before requesting capability.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeOverlayPresentation(
    _env:JNIEnv<'_>,_class:JClass<'_>,op:jint,frame_id:jni::sys::jlong,
)->jni::sys::jlong {
    const UNSUPPORTED:i64=-4;
    const NO_CURRENT_EGL_CONTEXT:i64=-8;
    const FAILED:i64=-3;
    const PRESENT:i32=0x343A;
    fn typed_error(error:i32,otherwise:i64)->i64{
        if error==0x3000 {otherwise} else {-(0x10000+i64::from(error))}
    }
    type Handle=*mut std::ffi::c_void;
    type Supported=unsafe extern "C" fn(Handle,Handle,i32)->u32;
    type Next=unsafe extern "C" fn(Handle,Handle,*mut u64)->u32;
    type Query=unsafe extern "C" fn(Handle,Handle,u64,i32,*const i32,*mut i64)->u32;
    // SAFETY: EGL provides current thread handles; extension signatures match
    // Khronos EGL_ANDROID_get_frame_timestamps and NDK eglext.h.
    unsafe {
        let display=eglGetCurrentDisplay();
        let surface=eglGetCurrentSurface(0x3059);
        if display.is_null()||surface.is_null()||eglGetCurrentContext().is_null(){return NO_CURRENT_EGL_CONTEXT;}
        match op {
            0=>{
                let Some(s)=eglGetProcAddress(c"eglGetFrameTimestampSupportedANDROID".as_ptr()) else{return UNSUPPORTED;};
                if eglGetProcAddress(c"eglGetNextFrameIdANDROID".as_ptr()).is_none()||
                    eglGetProcAddress(c"eglGetFrameTimestampsANDROID".as_ptr()).is_none(){return UNSUPPORTED;}
                let call:Supported=std::mem::transmute(s);
                if call(display,surface,PRESENT)!=0 {1} else {typed_error(eglGetError(),UNSUPPORTED)}
            }
            1=>{
                let Some(s)=eglGetProcAddress(c"eglGetNextFrameIdANDROID".as_ptr()) else{return UNSUPPORTED;};
                let call:Next=std::mem::transmute(s);
                let mut id=0u64;
                if call(display,surface,&mut id)!=0 {i64::try_from(id).unwrap_or(FAILED)}
                else {typed_error(eglGetError(),FAILED)}
            }
            2 if frame_id>=0=>{
                let Some(s)=eglGetProcAddress(c"eglGetFrameTimestampsANDROID".as_ptr()) else{return UNSUPPORTED;};
                let call:Query=std::mem::transmute(s);
                let mut value=-1i64;
                if call(display,surface,frame_id as u64,1,&PRESENT,&mut value)!=0 {
                    if value>=0||value==-1||value==-2 {value} else {FAILED}
                } else {typed_error(eglGetError(),FAILED)}
            }
            _=>FAILED,
        }
    }
}

// One additional clear-only streaming session, explicitly charged to the
// Android media admission ledger before open. No Java reference survives JNI.
enum Download {
    Staged(crate::progressive_network::StagedNetworkProgressive),
    Active(crate::progressive_network::NetworkProgressive),
}
type DownloadPin=Arc<Mutex<Option<Download>>>;
struct DownloadEntry {
    id:i64, staged:bool, binding:bool, closing:bool, pin:DownloadPin,
}
static PROGRESSIVE:Mutex<Vec<DownloadEntry>>=Mutex::new(Vec::new());
fn progressive_registry()->&'static Mutex<Vec<DownloadEntry>> { &PROGRESSIVE }
fn download_pin(id:i64)->Option<DownloadPin>{
    let table=progressive_registry().lock().ok()?;
    Some(table.iter().find(|e|e.id==id && !e.closing)?.pin.clone())
}
// No registry operation waits on a download. A pin can outlive removal,
// but its payload is taken under that handle before returning its permit.
// Ownership transfers to Java only after descriptor creation succeeds and
// the download is still current. Drop rolls back a failed JNI allocation,
// concurrent close or panic without leaking an unpublished fragment.
struct PendingFragment(i64);
impl Drop for PendingFragment {
    fn drop(&mut self){
        if self.0>0 {crate::fragment_storage::release(self.0);}
    }
}
impl PendingFragment {
    fn publish(mut self,handle:i64,confirm:impl FnOnce()->bool)->Option<()> {
        let table=progressive_registry().lock().ok()?;
        if !table.iter().any(|e|e.id==handle && !e.staged && !e.closing) || !confirm(){return None;}
        self.0=0;
        Some(())
    }
}
struct DownloadClaim(i64);
impl Drop for DownloadClaim {
    fn drop(&mut self) {
        if self.0<=0 {return;}
        let mut table=progressive_registry().lock().unwrap_or_else(|e|e.into_inner());
        if let Some(i)=table.iter().position(|e|e.id==self.0) {
            let retired=table.swap_remove(i);
            drop(table);
            drop(retired);
        }
    }
}
fn prune_staged() {
    let candidates:Vec<_>={
        let Ok(table)=progressive_registry().lock() else {return;};
        table.iter().filter(|e|e.staged && !e.binding && !e.closing).map(|e|(e.id,e.pin.clone())).collect()
    };
    for (id,pin) in candidates {
        let Ok(mut slot)=pin.try_lock() else {continue;};
        if matches!(slot.as_ref(),Some(Download::Staged(stage)) if stage.expired()) {
            drop(slot.take());
            drop(DownloadClaim(id));
        }
    }
}
fn create_download(staged:bool,open:impl FnOnce()->Option<Download>)->i64 {
    if staged {prune_staged();}
    let Some(id)=next_progressive_handle() else {return i64::from(INVALID);};
    let pin=Arc::new(Mutex::new(None));
    let mut slot=pin.lock().expect("private download");
    {
        let Ok(mut table)=progressive_registry().lock() else {return i64::from(PANIC);};
        if (staged && table.iter().filter(|e|e.staged).count()>=2) ||
            (!staged && table.iter().any(|e|!e.staged || e.binding)) {return BACKPRESSURE;}
        table.push(DownloadEntry{id,staged,binding:false,closing:false,pin:pin.clone()});
    }
    let mut claim=DownloadClaim(id);
    let Some(download)=open() else {return i64::from(INVALID);};
    let Ok(table)=progressive_registry().lock() else {return i64::from(PANIC);};
    if !table.iter().any(|e|e.id==id && !e.closing) {return STALE;}
    *slot=Some(download);
    claim.0=0;
    id
}
static PROGRESSIVE_SERIAL:std::sync::atomic::AtomicI64=std::sync::atomic::AtomicI64::new(0);
fn next_progressive_handle()->Option<i64>{
    use std::sync::atomic::Ordering::Relaxed;
    PROGRESSIVE_SERIAL.fetch_update(Relaxed,Relaxed,|id|id.checked_add(1))
        .ok().and_then(|id|id.checked_add(1))
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeProgressiveDownload_open(
    env:JNIEnv<'_>,_class:JClass<'_>,config:jni::objects::JByteArray<'_>,input_limit:jint,output_limit:jint)->jlong {
    guarded(||{
        let (Ok(input),Ok(output))=(usize::try_from(input_limit),usize::try_from(output_limit))else{return i64::from(INVALID);};
        let Ok(len)=env.get_array_length(&config)else{return i64::from(INVALID);};
        if len<=0||len as usize>crate::bmff::MAX_ATLAS_BYTES{return i64::from(INVALID);}
        create_download(false,||{
            let mut packet=env.convert_byte_array(&config).ok()?;
            let result=crate::progressive_network::NetworkProgressive::open(&packet,input,output);
            packet.fill(0);
            Some(Download::Active(result.ok()?))
        })
    })
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeProgressiveDownload_openStaged(
    env:JNIEnv<'_>,_class:JClass<'_>,config:jni::objects::JByteArray<'_>,
    input_limit:jint,output_limit:jint,owner:jlong,start_us:jlong,duration_us:jlong)->jlong {
    use crate::progressive_network::{MAX_STAGED_CONFIG,StagedNetworkProgressive,StagedWindow};
    guarded(||{
        let (Ok(input),Ok(output))=(usize::try_from(input_limit),usize::try_from(output_limit))
            else{return i64::from(INVALID);};
        let Ok(len)=env.get_array_length(&config)else{return i64::from(INVALID);};
        if len<=0 || len as usize>MAX_STAGED_CONFIG {return i64::from(INVALID);}
        create_download(true,||{
            let packet=env.convert_byte_array(&config).ok()?;
            let window=StagedWindow{owner,start_us,duration_us};
            Some(Download::Staged(StagedNetworkProgressive::open(packet,input,output,window).ok()?))
        })
    })
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeProgressiveDownload_bindStaged(
    env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,config:jni::objects::JByteArray<'_>,
    input_limit:jint,output_limit:jint,owner:jlong,start_us:jlong,duration_us:jlong)->jboolean {
    use crate::progressive_network::{MAX_STAGED_CONFIG,StagedWindow};
    match catch_unwind(AssertUnwindSafe(||->Option<()>{
        let input=usize::try_from(input_limit).ok()?;
        let output=usize::try_from(output_limit).ok()?;
        let len=env.get_array_length(&config).ok()?;
        if len<=0 || len as usize>MAX_STAGED_CONFIG{return None;}
        let pin=download_pin(handle)?;
        let mut slot=pin.lock().ok()?;
        if !matches!(slot.as_ref(),Some(Download::Staged(_))) {return None;}
        {
            let mut table=progressive_registry().lock().ok()?;
            if table.iter().any(|e|!e.staged || e.binding) {return None;}
            table.iter_mut().find(|e|e.id==handle && !e.closing)?.binding=true;
        }
        // Binding consumes both permits until commit, or until the last
        // private allocation is disposed on cancellation or parser failure.
        let mut claim=DownloadClaim(handle);
        let Download::Staged(stage)=slot.take()? else {return None;};
        let mut packet=env.convert_byte_array(&config).ok()?;
        let bound=stage.bind(&packet,input,output,StagedWindow{owner,start_us,duration_us});
        packet.fill(0);
        let bound=bound.ok()?;
        let mut table=progressive_registry().lock().ok()?;
        let entry=table.iter_mut().find(|e|e.id==handle && e.binding && !e.closing)?;
        *slot=Some(Download::Active(bound));
        entry.binding=false;
        entry.staged=false;
        claim.0=0;
        Some(())
    })){Ok(Some(()))=>1,_=>0}
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeProgressiveDownload_push(
    env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,feed:jint,data:jni::objects::JByteArray<'_>,offset:jint,count:jint)->jint {
    let result=catch_unwind(AssertUnwindSafe(||->Option<jint>{
        if offset<0||!(1..=65536).contains(&count)||feed<0{return None;}
        let length=env.get_array_length(&data).ok()?;
        if offset.checked_add(count)?>length{return None;}
        let fill=|destination:&mut [u8]|{
            // SAFETY: exclusive, initialized, uncommitted native input tail.
            // u8 and i8 have identical layout; JNI borrows only for this call.
            let dst=unsafe{slice::from_raw_parts_mut(destination.as_mut_ptr().cast::<i8>(),destination.len())};
            env.get_byte_array_region(&data,offset,dst).is_ok()
        };
        let pin=download_pin(handle)?;
        let mut slot=pin.lock().ok()?;
        let rows=match slot.as_mut()? {
            Download::Active(stream)=>stream.push_with(feed as usize,count as usize,fill).ok()?,
            Download::Staged(stage)=>stage.push_body(feed as usize,offset as usize,count as usize,length as usize,fill).ok()?,
        };
        jint::try_from(rows).ok()
    }));
    match result{Ok(Some(value))=>value,Ok(None)=>INVALID,Err(_)=>PANIC}
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeProgressiveDownload_incumbentRows(
    _env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong)->jint {
    let result=catch_unwind(AssertUnwindSafe(||->Option<jint>{
        let pin=download_pin(handle)?;
        let slot=pin.lock().ok()?;
        let rows=match slot.as_ref()? {
            Download::Active(stream)=>stream.incumbent_rows(),
            Download::Staged(stage) if !stage.expired()=>stage.incumbent_rows(),
            _=>return None,
        };
        jint::try_from(rows).ok()
    }));
    match result{Ok(Some(value))=>value,Ok(None)=>INVALID,Err(_)=>PANIC}
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeProgressiveDownload_singleBody(
    _env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,feed:jint,end:jint)->jint {
    let result=catch_unwind(AssertUnwindSafe(||->Option<jint>{
        let pin=download_pin(handle)?;
        let mut slot=pin.lock().ok()?;
        let Download::Active(stream)=slot.as_mut()? else {return None;};
        stream.single_body(usize::try_from(feed).ok()?,usize::try_from(end).ok()?).ok()?;
        Some(1)
    }));
    match result{Ok(Some(value))=>value,Ok(None)=>INVALID,Err(_)=>PANIC}
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeProgressiveDownload_attestTail(
    env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,feed:jint,data:jni::objects::JByteArray<'_>)->jint {
    let result=catch_unwind(AssertUnwindSafe(||->Option<jint>{
        if feed<0 || !(8..=4096).contains(&env.get_array_length(&data).ok()?) {return None;}
        let tail=env.convert_byte_array(&data).ok()?;
        let pin=download_pin(handle)?;
        let mut slot=pin.lock().ok()?;
        let Download::Active(stream)=slot.as_mut()? else {return None;};
        stream.attest_tail(feed as usize,tail).ok()?;
        Some(1)
    }));
    match result{Ok(Some(value))=>value,Ok(None)=>INVALID,Err(_)=>PANIC}
}
/// Returns only the byte count of a separately packaged and reparsed
/// first-picture unit; never transfers incomplete parent media to Java.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeProgressiveDownload_proveFirstIndependentUnit(
    _env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,max_bytes:jint)->jint{
    let result=catch_unwind(AssertUnwindSafe(||->Option<jint>{
        let cap=usize::try_from(max_bytes).ok()?;
        if cap==0 || cap>1024*1024{return None;}
        let pin=download_pin(handle)?;
        let mut slot=pin.lock().ok()?;
        let Download::Active(stream)=slot.as_mut()? else {return None;};
        jint::try_from(stream.prove_first_independent_unit(cap).ok()?).ok()
    }));
    match result{Ok(Some(value))=>value,Ok(None)=>0,Err(_)=>PANIC}
}
/// Transfers bounded, ordered native-owned units. JNI carries only the
/// lease descriptor and (for the first cold unit) the output initialization.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeProgressiveDownload_deliveryUnitOwned(
    env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,ordinal:jint,max_bytes:jint,
    start:jlong,duration:jlong,step:jlong,incremental:jlong
)->jni::sys::jbyteArray {
    let result=catch_unwind(AssertUnwindSafe(||->Option<jni::sys::jbyteArray>{
        let cap=usize::try_from(max_bytes).ok()?;
        let ordinal=usize::try_from(ordinal).ok()?;
        let incremental=usize::try_from(incremental).ok()?;
        if cap==0 || cap>2*1024*1024 || incremental==0{return None;}
        let pin=download_pin(handle)?;
        let mut slot=pin.lock().ok()?;
        let Download::Active(stream)=slot.as_mut()? else {return None;};
        // Single-byte results are typed declines and never carry a lease.
        // Keep the existing >=20-byte success descriptor stable.
        let (unit,clock,init)=match stream.delivery_unit(ordinal,cap,start,duration,step) {
            Ok(unit)=>unit,
            Err(error)=>{
                let code=error.diagnostic_code();
                return env.byte_array_from_slice(&[code]).ok().map(|array|array.into_raw());
            }
        };
        if init.len()>2*1024*1024{return None;}
        let mut descriptor=Vec::new();
        descriptor.try_reserve_exact(20usize.checked_add(init.len())?).ok()?;
        descriptor.extend_from_slice(&0i64.to_be_bytes());
        descriptor.extend_from_slice(&u32::try_from(unit.len()).ok()?.to_be_bytes());
        descriptor.extend_from_slice(&clock.to_be_bytes());
        descriptor.extend_from_slice(init);
        let adopted={
            match Admission::reserve() {
                Some((_permit,committed))=>crate::fragment_storage::adopt_progressive(unit,0,incremental.saturating_sub(committed)),
                None=>Err(crate::fragment_storage::AdoptionError::Unavailable),
            }
        };
        let id=match adopted {
            Ok(id) => id,
            Err(error) => {
                descriptor.fill(0);
                return env.byte_array_from_slice(&[error as u8]).ok().map(|array| array.into_raw());
            }
        };
        let lease=PendingFragment(id);
        descriptor[..8].copy_from_slice(&id.to_be_bytes());
        let result=env.byte_array_from_slice(&descriptor);
        descriptor.fill(0);
        let value=result.ok()?;
        lease.publish(handle,||stream.confirm_delivery(ordinal))?;
        Some(value.into_raw())
    }));
    match result{Ok(Some(array))=>array,_=>std::ptr::null_mut()}
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeProgressiveDownload_splitParentHeaders(
    env:JNIEnv<'_>,_class:JClass<'_>,init:jni::objects::JByteArray<'_>,
    header:jni::objects::JByteArray<'_>,total:jint,sequence:jint
)->jni::sys::jbyteArray {
    let result=catch_unwind(AssertUnwindSafe(||->Option<jni::sys::jbyteArray>{
        let total=usize::try_from(total).ok()?;
        let sequence=u32::try_from(sequence).ok()?;
        let init_len=env.get_array_length(&init).ok()?;
        let header_len=env.get_array_length(&header).ok()?;
        if !(1..=2*1024*1024).contains(&init_len) || !(1..=100+16*4096).contains(&header_len){return None;}
        let init=env.convert_byte_array(&init).ok()?;
        let header=env.convert_byte_array(&header).ok()?;
        let result=crate::clear_cmaf::split_parent_headers(&init,&header,total,sequence)?;
        Some(env.byte_array_from_slice(&result).ok()?.into_raw())
    }));
    match result{Ok(Some(array))=>array,_=>std::ptr::null_mut()}
}
/// Complete the same full-input proof, then transfer the immutable native
/// packet backing. JNI returns only an opaque lease id, media extent and init.
/// On admission refusal the stream is consumed; normal Rust composition
/// remains the recovery path, never reference/JVM stitching.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_NativeProgressiveDownload_finishOwned(
    env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong,incremental:jlong)->jni::sys::jbyteArray {
    let result=catch_unwind(AssertUnwindSafe(||->Option<jni::sys::jbyteArray>{
        let incremental=usize::try_from(incremental).ok()?;
        let pin=download_pin(handle)?;
        let mut slot=pin.lock().ok()?;
        if !matches!(slot.as_ref(),Some(Download::Active(_))) {return None;}
        let _retire=DownloadClaim(handle);
        let Download::Active(stream)=slot.take()? else {return None;};
        if incremental==0{return None;}
        // Preserve the parser's reason separately from lease pressure. A
        // single-byte decline never owns media or an arena handle.
        let packet=match stream.finish() {
            Ok(packet) => packet,
            Err(error) => {
                let code=crate::clear_atlas::DeliveryError::General(error).diagnostic_code();
                return env.byte_array_from_slice(&[code]).ok().map(|array| array.into_raw());
            }
        };
        let init_size=u32::from_be_bytes(packet.get(..4)?.try_into().ok()?) as usize;
        let offset=4usize.checked_add(init_size)?;
        let media_size=packet.len().checked_sub(offset)?;
        if init_size==0 || init_size>2*1024*1024 || media_size==0{return None;}
        let mut descriptor=Vec::new();
        descriptor.try_reserve_exact(12usize.checked_add(init_size)?).ok()?;
        descriptor.extend_from_slice(&0i64.to_be_bytes());
        descriptor.extend_from_slice(&u32::try_from(media_size).ok()?.to_be_bytes());
        descriptor.extend_from_slice(packet.get(4..offset)?);
        // The existing engine may have committed capacity not yet resident.
        // Keep exactly the same headroom fence as ordinary output adoption.
        let adopted={
            match Admission::reserve() {
                Some((_permit,committed))=>crate::fragment_storage::adopt_progressive(packet,offset,incremental.saturating_sub(committed)),
                None=>Err(crate::fragment_storage::AdoptionError::Unavailable),
            }
        };
        let id=match adopted {
            Ok(id) => id,
            Err(error) => {
                descriptor.fill(0);
                return env.byte_array_from_slice(&[error as u8]).ok().map(|array| array.into_raw());
            }
        };
        let lease=PendingFragment(id);
        descriptor[..8].copy_from_slice(&id.to_be_bytes());
        let result=env.byte_array_from_slice(&descriptor);
        descriptor.fill(0);
        let value=result.ok()?;
        lease.publish(handle,||true)?;
        Some(value.into_raw())
    }));
    match result{Ok(Some(array))=>array,_=>std::ptr::null_mut()}
}
#[no_mangle]
/// Idempotent close: absent/stale ids confirm this owner is already gone;
/// a successor with a different serial is never removed.
pub extern "system" fn Java_app_grandvisor_tiled_NativeProgressiveDownload_close(
    _env:JNIEnv<'_>,_class:JClass<'_>,handle:jlong)->jboolean{
    match catch_unwind(AssertUnwindSafe(||{
        let pin={
            let mut table=progressive_registry().lock().ok()?;
            let Some(entry)=table.iter_mut().find(|e|
                crate::progressive_network::progressive_handle_is_active(Some(e.id),handle))
                else {return Some(true);};
            entry.closing=true;
            entry.pin.clone()
        };
        let mut slot=pin.lock().unwrap_or_else(|e|e.into_inner());
        drop(slot.take());
        drop(DownloadClaim(handle));
        Some(true)
    })){Ok(Some(true))=>1,_=>0}
}

// Rust reqwest transport is restricted to explicit authorized media trials.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativePlanRHttp_prepare(
    env:JNIEnv<'_>,_class:JClass<'_>,mode:jint,roots:jni::objects::JByteArray<'_>)->jboolean{
    let result=guarded(||{
        let Ok(n)=env.get_array_length(&roots)else{return -1;};
        if n<=0||n>1024*1024{return -1;}
        let Ok(packet)=env.convert_byte_array(&roots)else{return -1;};
        crate::media_http::prepare(mode,&packet).map(|_|1).unwrap_or_else(|e|e)
    });
    if result==1{1}else{0}
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativePlanRHttp_metrics(
    env:JNIEnv<'_>,_class:JClass<'_>,mode:jint)->jni::sys::jlongArray{
    let result=catch_unwind(AssertUnwindSafe(||{
        let values=crate::media_http::metrics(mode)?;
        let array=env.new_long_array(values.len() as jint).ok()?;
        env.set_long_array_region(&array,0,&values).ok()?;
        Some(array.into_raw())
    }));
    match result{Ok(Some(array))=>array,_=>std::ptr::null_mut()}
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativePlanRHttp_retire(_env:JNIEnv<'_>,_class:JClass<'_>){
    guarded(||{crate::media_http::retire();1});
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativePlanRHttp_open(
    env:JNIEnv<'_>,_class:JClass<'_>,mode:jint,request:jni::objects::JByteArray<'_>,head:jboolean,start:jlong,length:jlong)->jlong{
    media_http_open_jni(env,mode,request,head,start,length,false,None)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativePlanRHttp_openWithRole(
    env:JNIEnv<'_>,_class:JClass<'_>,mode:jint,request:jni::objects::JByteArray<'_>,head:jboolean,start:jlong,length:jlong,speculative:jboolean)->jlong{
    media_http_open_jni(env,mode,request,head,start,length,speculative!=0,None)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativePlanRHttp_openTimed(
    env:JNIEnv<'_>,_class:JClass<'_>,mode:jint,request:jni::objects::JByteArray<'_>,head:jboolean,start:jlong,length:jlong,
    speculative:jboolean,out:JLongArray<'_>)->jlong{
    media_http_open_jni(env,mode,request,head,start,length,speculative!=0,Some(out))
}
fn media_http_open_jni(mut env:JNIEnv<'_>,mode:jint,request:jni::objects::JByteArray<'_>,head:jboolean,start:jlong,length:jlong,
    speculative:bool,out:Option<JLongArray<'_>>)->jlong{
    guarded(||{
        if let Some(array)=out.as_ref(){
            if array.is_null() || env.get_array_length(array).ok()!=Some(10){return -1;}
        }
        let Ok(n)=env.get_array_length(&request)else{return -1;};
        if n<=0||n>128*1024{return -1;}
        let Ok(mut packet)=env.convert_byte_array(&request)else{return -1;};
        let Ok(thread)=env.call_static_method("java/lang/Thread","currentThread","()Ljava/lang/Thread;",&[]).and_then(|v|v.l())else{packet.fill(0);return -1;};
        let mut cancelled=||env.call_method(&thread,"isInterrupted","()Z",&[]).and_then(|v|v.z()).unwrap_or(true);
        let mut spans=[-1;6];
        let result=if out.is_some(){
            crate::media_http::open_timed(mode,&packet,head!=0,start,length,speculative,&mut cancelled,&mut spans,true)
        }else{
            crate::media_http::open(mode,&packet,head!=0,start,length,speculative,&mut cancelled)
        };
        packet.fill(0);
        if let Some(array)=out{
            if env.set_long_array_region(&array,0,&spans).is_err(){
                if let Ok(id)=result{crate::media_http::close(id);}
                return -9;
            }
        }
        result.unwrap_or_else(|e|e)
    })
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativePlanRHttp_metadata(
    env:JNIEnv<'_>,_class:JClass<'_>,id:jlong)->jni::sys::jbyteArray{
    let result=catch_unwind(AssertUnwindSafe(||->Option<jni::sys::jbyteArray>{
        let mut metadata=crate::media_http::metadata(id).ok()?;
        let output=env.byte_array_from_slice(&metadata);
        metadata.fill(0);Some(output.ok()?.into_raw())
    }));
    match result{Ok(Some(bytes))=>bytes,_=>std::ptr::null_mut()}
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativePlanRHttp_read(
    mut env:JNIEnv<'_>,_class:JClass<'_>,id:jlong,data:jni::objects::JByteArray<'_>,offset:jint,count:jint)->jint{
    let result=guarded(||{
        let Ok(n)=env.get_array_length(&data)else{return -1;};
        if offset<0||!(1..=65536).contains(&count)||offset.checked_add(count).is_none_or(|end|end>n){return -1;}
        let Ok(thread)=env.call_static_method("java/lang/Thread","currentThread","()Ljava/lang/Thread;",&[]).and_then(|v|v.l())else{return -1;};
        let result=crate::media_http::read(id,count as usize,&mut env,|env|
            env.call_method(&thread,"isInterrupted","()Z",&[]).and_then(|v|v.z()).unwrap_or(true),
            |env,bytes|{
                // SAFETY: borrowed native storage is held by the body mutex
                // until this synchronous copy completes. Same byte alignment
                // and layout; Java never retains the address or pins its array.
                let src=unsafe{slice::from_raw_parts(bytes.as_ptr().cast::<i8>(),bytes.len())};
                env.set_byte_array_region(&data,offset,src).map_err(|_|-1i64)
            });
        match result{Ok(n)=>n as i64,Err(e)=>e}
    });
    result as jint
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativePlanRHttp_closeTimed(
    env:JNIEnv<'_>,_class:JClass<'_>,id:jlong,out:JLongArray<'_>)->jboolean{
    if guarded(||{
        let mut waits=[-1;4];
        if !crate::media_http::close_timed(id,&mut waits){return 0;}
        // A missing diagnostic destination never strands a response or
        // changes the true retirement result.
        if !out.is_null() && env.get_array_length(&out).ok()==Some(10){
            let _=env.set_long_array_region(&out,6,&waits);
        }
        1
    })==1{1}else{0}
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativePlanRHttp_close(
    _env:JNIEnv<'_>,_class:JClass<'_>,id:jlong)->jboolean{
    if guarded(||if crate::media_http::close(id){1}else{0})==1{1}else{0}
}

// A2 shadow-only channel. Fixed primitive snapshots, no retained Java
// references or raw addresses. Real media ownership stays with Kotlin/Media3.
fn a2_session_channel() -> &'static crate::session_channel::SessionChannel {
    static CHANNEL: std::sync::OnceLock<crate::session_channel::SessionChannel> = std::sync::OnceLock::new();
    CHANNEL.get_or_init(crate::session_channel::SessionChannel::default)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeOpen(
    _env: JNIEnv<'_>, _class: JClass<'_>, version: jint,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| a2_session_channel().open(version).unwrap_or(0))).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeCommand(
    env: JNIEnv<'_>, _class: JClass<'_>, version: jint, handle: jlong,
    opcode: jint, argument: jlong, request: jlong, out: JLongArray<'_>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        use crate::session_channel::OUT_WORDS;
        if out.is_null() || env.get_array_length(&out).ok() != Some(OUT_WORDS as jint) {
            return 0;
        }
        let Ok(snapshot) = a2_session_channel().command(version, handle, opcode, argument, request) else {
            return 0;
        };
        if env.set_long_array_region(&out, 0, &snapshot).is_ok() { 1 } else { 0 }
    })).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeClose(
    _env: JNIEnv<'_>, _class: JClass<'_>, version: jint, handle: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        i32::from(a2_session_channel().close(version, handle).is_ok())
    })).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeSessionControl(
    _env: JNIEnv<'_>, _class: JClass<'_>, version: jint, handle: jlong, epoch: jlong,
    sequence: jlong, op: jint, a: jint, b: jint, flags: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        a2_session_channel().control_command(version, handle, epoch, sequence, [op, a, b, flags]).unwrap_or(0)
    })).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeControlDecision(
    _env:JNIEnv<'_>,_class:JClass<'_>,version:jint,op:jint,a:jint,b:jint,flags:jint,
)->jint{
    catch_unwind(AssertUnwindSafe(||crate::control_policy::wire_decision(version,op,a,b,flags).unwrap_or(0))).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeRetireAfterDrain(
    _env:JNIEnv<'_>,_class:JClass<'_>,version:jint,handle:jlong,
)->jint{
    catch_unwind(AssertUnwindSafe(||i32::from(a2_session_channel().retire_after_drain(version,handle).is_ok()))).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeSeekCommand(
    env:JNIEnv<'_>,_class:JClass<'_>,version:jint,handle:jlong,op:jint,target:jlong,out:JLongArray<'_>,
)->jint{
    catch_unwind(AssertUnwindSafe(||{
        if out.is_null()||env.get_array_length(&out).ok()!=Some(3){return 0;}
        let Ok(snapshot)=a2_session_channel().seek_command(version,handle,op,target)else{return 0;};
        i32::from(env.set_long_array_region(&out,0,&snapshot).is_ok())
    })).unwrap_or(0)
}

fn a2_scheduler_channel()->&'static crate::demand_scheduler::ShadowChannel {
    static CHANNEL:std::sync::OnceLock<crate::demand_scheduler::ShadowChannel>=std::sync::OnceLock::new();
    CHANNEL.get_or_init(crate::demand_scheduler::ShadowChannel::default)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeSchedulerOpen(
    _env:JNIEnv<'_>,_class:JClass<'_>,version:jint,epoch:jlong)->jlong {
    catch_unwind(AssertUnwindSafe(||if version==1{a2_scheduler_channel().open(epoch).unwrap_or(0)}else{0})).unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeSchedulerAdmit(
    _env:JNIEnv<'_>,_class:JClass<'_>,version:jint,handle:jlong,epoch:jlong,number:jint,optional:jboolean,
    now:jlong,deadline:jlong,charge:jlong)->jlong {
    catch_unwind(AssertUnwindSafe(||if version==1{a2_scheduler_channel().admit(handle,epoch,number,optional!=0,now,deadline,charge).unwrap_or(0)}else{0})).unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeSchedulerEvent(
    _env:JNIEnv<'_>,_class:JClass<'_>,version:jint,handle:jlong,op:jint,ticket:jlong,arg:jlong)->jint {
    catch_unwind(AssertUnwindSafe(||if version!=1{0}else{i32::from(match op{
        1=>a2_scheduler_channel().start(handle,ticket,arg),
        2=>a2_scheduler_channel().finish(handle,ticket,arg!=0),
        3=>a2_scheduler_channel().close(handle),
        _=>false,
    })})).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeSchedulerOpenMetadata(
    _env:JNIEnv<'_>,_class:JClass<'_>,version:jint,epoch:jlong,workers:jint)->jlong {
    catch_unwind(AssertUnwindSafe(||if version==1&&(1..=8).contains(&workers){
        a2_scheduler_channel().open_with_lanes(epoch,workers as usize).unwrap_or(0)
    }else{0})).unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeSchedulerAdmitMetadata(
    _env:JNIEnv<'_>,_class:JClass<'_>,version:jint,handle:jlong,epoch:jlong,kind:jint,source:jlong,
    optional:jboolean,now:jlong,charge:jlong)->jlong {
    catch_unwind(AssertUnwindSafe(||if version==1{a2_scheduler_channel().admit_metadata(handle,epoch,kind,source,optional!=0,now,charge).unwrap_or(0)}else{0})).unwrap_or(0)
}

fn a2_metadata_index()->&'static crate::metadata_index::MetadataIndexChannel {
    static CHANNEL:std::sync::OnceLock<crate::metadata_index::MetadataIndexChannel>=std::sync::OnceLock::new();
    CHANNEL.get_or_init(crate::metadata_index::MetadataIndexChannel::default)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeMetadataIndexOpen(
    _env:JNIEnv<'_>,_class:JClass<'_>,version:jint)->jlong{
    catch_unwind(AssertUnwindSafe(||if version==1{a2_metadata_index().open().unwrap_or(0)}else{0})).unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeMetadataIndexCommand(
    env:JNIEnv<'_>,_class:JClass<'_>,version:jint,h:jlong,op:jint,kind:jint,key:jlong,
    scope:jlong,at:jlong,weight:jlong,flags:jint,keys:JLongArray<'_>)->jint{
    catch_unwind(AssertUnwindSafe(||{
        if version!=1||keys.is_null(){return 0;}
        let Ok(count)=env.get_array_length(&keys)else{return 0;};
        if !(0..=crate::metadata_index::MAX as i32).contains(&count){return 0;}
        let mut ids=[0i64;crate::metadata_index::MAX];
        if env.get_long_array_region(&keys,0,&mut ids[..count as usize]).is_err(){return 0;}
        a2_metadata_index().command(h,op,kind,key,scope,at,weight,flags,&ids[..count as usize]).unwrap_or(0)
    })).unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeMetadataIndexMutate(
    env:JNIEnv<'_>,_class:JClass<'_>,version:jint,handle:jlong,op:jint,kind:jint,key:jlong,scope:jlong,
    at:jlong,weight:jlong,flags:jint,out:JLongArray<'_>)->jint{
    catch_unwind(AssertUnwindSafe(||{
        if version!=1||env.get_array_length(&out).ok()!=Some(crate::metadata_index::RECEIPT_WORDS as i32){return 0;}
        let Some(receipt)=a2_metadata_index().mutate(handle,op,kind,key,scope,at,weight,flags)else{return 0;};
        i32::from(env.set_long_array_region(&out,0,&receipt).is_ok())
    })).unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeMetadataIndexClose(
    _env:JNIEnv<'_>,_class:JClass<'_>,version:jint,h:jlong)->jint{
    catch_unwind(AssertUnwindSafe(||i32::from(version==1&&a2_metadata_index().close(h)))).unwrap_or(0)
}

fn a2_lane_channel()->&'static crate::lane_candidate::LaneChannel {
    static CHANNEL:std::sync::OnceLock<crate::lane_candidate::LaneChannel>=std::sync::OnceLock::new();
    CHANNEL.get_or_init(crate::lane_candidate::LaneChannel::default)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeLaneOpen(
    _env:JNIEnv<'_>,_class:JClass<'_>,version:jint,max_waiters:jint)->jlong{
    catch_unwind(AssertUnwindSafe(||if version==1{a2_lane_channel().open(max_waiters).unwrap_or(0)}else{0})).unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeLaneEvent(
    _env:JNIEnv<'_>,_class:JClass<'_>,version:jint,h:jlong,op:jint,ticket:jlong)->jint{
    catch_unwind(AssertUnwindSafe(||if version==1{a2_lane_channel().event(h,op,ticket).unwrap_or(0)}else{0})).unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeLaneRetire(
    _env:JNIEnv<'_>,_class:JClass<'_>,version:jint,h:jlong)->jint{
    catch_unwind(AssertUnwindSafe(||i32::from(version==1&&a2_lane_channel().retire(h)))).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeArchiveWarmLimit(
    _env:JNIEnv<'_>,_class:JClass<'_>,version:jint,op:jint,limit:jint,local:jboolean,advancing:jboolean,
    now:jlong,observed:jlong,buffered:jlong,speed:jni::sys::jfloat,high:jlong,allocator:jlong,budget:jlong,cache:jlong,forecast:jlong)->jint{
    catch_unwind(AssertUnwindSafe(||if version==1{crate::demand_scheduler::warm_limit(op,limit,local!=0,advancing!=0,
        now,observed,buffered,speed,high,allocator,budget,cache,forecast).unwrap_or(-1)}else{-1})).unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeArchiveForegroundWorkers(
    _env:JNIEnv<'_>,_class:JClass<'_>,version:jint,feeds:jint,cores:jint,low_ram:jboolean,low_memory:jboolean,
    thermal:jint,os_surplus:jlong,jvm_headroom:jlong)->jint{
    catch_unwind(AssertUnwindSafe(||if version==1{crate::demand_scheduler::foreground_workers(
        feeds,cores,low_ram!=0,low_memory!=0,thermal,os_surplus,jvm_headroom).unwrap_or(-1)}else{-1})).unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeRecoveryAdmission(
    env: JNIEnv<'_>, _class: JClass<'_>, version: jint, id: jlong, deadline: jlong,
    now: jlong, next_probe: jlong, busy: jboolean, limit: jint, waiters: JLongArray<'_>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let mut rows = [0_i64; 32];
        let size = usize::try_from(env.get_array_length(&waiters).ok()?).ok()?;
        if version != 1 || size > rows.len() { return None; }
        if size > 0 { env.get_long_array_region(&waiters, 0, &mut rows[..size]).ok()?; }
        crate::demand_scheduler::recovery_admission(id, deadline, now, next_probe, busy != 0, limit, &rows[..size])
    })).ok().flatten().unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeRankedRecoveryAdmission(
    env: JNIEnv<'_>, _class: JClass<'_>, version: jint, id: jlong, deadline: jlong,
    now: jlong, next_probe: jlong, busy: jboolean, limit: jint, priority: jint, waiters: JLongArray<'_>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let mut rows = [0_i64; 48];
        let size = usize::try_from(env.get_array_length(&waiters).ok()?).ok()?;
        if version != 1 || size > rows.len() { return None; }
        if size > 0 { env.get_long_array_region(&waiters, 0, &mut rows[..size]).ok()?; }
        crate::demand_scheduler::ranked_recovery_admission(
            id, deadline, now, next_probe, busy != 0, limit, i64::from(priority), &rows[..size],
        )
    })).ok().flatten().unwrap_or(0)
}

// Keep the JNI export in the existing Android boundary. AVC packing is safe Rust.
#[path = "avc_jni.rs"]
mod avc_jni;

/// Clear, already-composed ArchiveGop only. No decoder I/O, retained input,
/// credential, protected payload or DRM session crosses this boundary.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_tiled_HevcCatchUpProof_nativePlan(
    env: JNIEnv<'_>, _class: JClass<'_>, source: JByteArray<'_>, reveal: jint, init: JByteArray<'_>,
) -> jni::sys::jintArray {
    catch_unwind(AssertUnwindSafe(|| {
        let tick = usize::try_from(reveal).ok()?;
        if !(1..=crate::bmff::MAX_ATLAS_BYTES as jint).contains(&env.get_array_length(&source).ok()?)
            || !(1..=2*1024*1024).contains(&env.get_array_length(&init).ok()?) {
            return None;
        }
        let config = env.convert_byte_array(&init).ok()?;
        let mut fragment = env.convert_byte_array(&source).ok()?;
        let words = crate::clear_atlas::catch_up::inspect(&mut fragment, tick, &config);
        fragment.fill(0);
        let out = env.new_int_array(words.len() as jint).ok()?;
        env.set_int_array_region(&out, 0, &words).ok()?;
        Some(out.into_raw())
    })).ok().flatten().unwrap_or(std::ptr::null_mut())
}

// A12: caller owns both fixed-size arrays. Do not hold JNI references
// beyond this call, retain a player pointer, or wait for an edit lock.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeCameraStep(
    env:JNIEnv<'_>, _class:JClass<'_>, version:jint, state:JLongArray<'_>, event:JLongArray<'_>
)->jint{
    use crate::camera_coordinator::{apply,WORDS,EVENT};
    catch_unwind(AssertUnwindSafe(|| -> Option<jint> {
        if version!=1 || env.get_array_length(&state).ok()? != WORDS as jint ||
            env.get_array_length(&event).ok()? != EVENT as jint {return None;}
        let mut snapshot=[0;WORDS];
        let mut input=[0;EVENT];
        env.get_long_array_region(&state,0,&mut snapshot).ok()?;
        env.get_long_array_region(&event,0,&mut input).ok()?;
        let result=apply(&mut snapshot,&input);
        if result==0 {env.set_long_array_region(&state,0,&snapshot).ok()?;}
        Some(result)
    })).ok().flatten().unwrap_or(-1)
}

// A12: caller owns the immutable decision input and separate output.
// Copy only the supplied words. A rejected decision cannot publish a result.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeCameraDecision(
    env: JNIEnv<'_>, _class: JClass<'_>, version: jint, input: JLongArray<'_>, output: JLongArray<'_>,
) -> jint {
    use crate::camera_coordinator::{decision, DECISION_MAX, DECISION_MIN, DECISION_OUT};
    catch_unwind(AssertUnwindSafe(|| -> Option<jint> {
        if version != 1 || input.is_null() || output.is_null() {
            return None;
        }
        let len = usize::try_from(env.get_array_length(&input).ok()?).ok()?;
        if !(DECISION_MIN..=DECISION_MAX).contains(&len)
            || env.get_array_length(&output).ok()? != DECISION_OUT as jint
        {
            return None;
        }
        let mut snapshot = [0; DECISION_MAX];
        let mut result = [0; DECISION_OUT];
        env.get_long_array_region(&input, 0, &mut snapshot[..len]).ok()?;
        let status = decision(&snapshot[..len], &mut result);
        if status == 0 {
            env.set_long_array_region(&output, 0, &result).ok()?;
        }
        Some(status)
    })).ok().flatten().unwrap_or(-1)
}

// A12: caller owns the bounded proof list.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeCameraEntries(
    env: JNIEnv<'_>, _class: JClass<'_>, version: jint, fence: jlong, end: jlong, times: JLongArray<'_>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| -> Option<jint> {
        if version != 1 || times.is_null() || fence < 0 || end <= 0 { return None; }
        let len = usize::try_from(env.get_array_length(&times).ok()?).ok()?;
        if !(2..=64).contains(&len) { return None; }
        let mut entries = [0; 64];
        env.get_long_array_region(&times, 0, &mut entries[..len]).ok()?;
        let ranked = crate::camera_coordinator::entries(&entries[..len], fence, end);
        env.set_long_array_region(&times, 0, &ranked).ok()?;
        Some(0)
    })).ok().flatten().unwrap_or(-1)
}

// A12: caller owns the programme resource snapshot.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeCameraSlots(
    _env: JNIEnv<'_>, _class: JClass<'_>, version: jint, reserve: jlong, floor: jlong,
    constrained: jint, preparing: jint,
) -> jint {
    if version != 1 || !(0..=1).contains(&constrained) { return -1; }
    crate::camera_coordinator::slots(reserve, floor, constrained == 1, preparing)
}

// A12: caller owns platform observations, no buffer references cross this boundary.
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeCameraPolicy(
    _env: JNIEnv<'_>, _class: JClass<'_>, version: jint, op: jint,
    a: jlong, b: jlong, c: jlong, d: jlong, e: jlong,
) -> jlong {
    if version != 1 { return -1; }
    crate::camera_coordinator::policy(op,a,b,c,d,e)
}
