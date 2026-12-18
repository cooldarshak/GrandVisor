//! Bounded NDK comparison. HTTP is restricted to the isolated loopback fixture.

#[cfg(target_os = "android")]
#[path = "player_probe/loopback.rs"]
mod loopback;

#[cfg(target_os = "android")]
#[path = "player_probe/resize.rs"]
mod resize;

#[cfg(target_os = "android")]
#[path = "player_probe/rapid.rs"]
mod rapid;

#[cfg(target_os = "android")]
#[path = "player_probe/queue.rs"]
mod queue;

#[cfg(target_os = "android")]
mod android {
    #[cfg(feature = "programme-audio-probe")]
    mod audio;
    use super::loopback::LoopbackReader;
    use jni::{
        objects::{JByteArray, JClass, JObject, JString},
        sys::{jint, jlong, jlongArray},
        JNIEnv,
    };
    use std::{
        collections::HashMap,
        ffi::{c_char, c_int, c_long, c_void, CStr, CString},
        fs::OpenOptions,
        io::Write,
        ptr,
        sync::{atomic::{AtomicBool, AtomicI64, Ordering}, Arc, Mutex, OnceLock},
        time::{Duration, Instant},
    };
    #[no_mangle]
    pub extern "system" fn Java_app_grandvisor_PlanA23ReplayProbeActivity_nativeStabilizeDates(
        _env: JNIEnv, _class: JClass, fd: jint,
    ) -> jint {
        use std::os::fd::BorrowedFd;
        if fd < 0 { return -1; }
        // SAFETY: the caller holds its private temporary-file descriptor
        // open until this synchronous call returns. Only close our duplicate.
        let borrowed = unsafe { BorrowedFd::borrow_raw(fd) };
        let Ok(owned) = borrowed.try_clone_to_owned() else { return -1 };
        let mut file = std::fs::File::from(owned);
        match super::super::probe_dates::stabilize(&mut file) {
            Ok(true) => 1,
            Ok(false) => 0,
            Err(_) => -1,
        }
    }

    fn decoder_queue() -> &'static Mutex<super::queue::Queue> {
        static TRACE: OnceLock<Mutex<super::queue::Queue>> = OnceLock::new();
        TRACE.get_or_init(Mutex::default)
    }

    // Zero starts a lease. Positive reads its timestamp window and negative
    // ends it. The isolation process runs at most one codec at a time.
    #[no_mangle]
    pub extern "system" fn Java_app_grandvisor_PlanA23ReplayProbeActivity_nativeQueueWindow(
        env: JNIEnv, _class: JClass, op: jlong, out: jni::objects::JLongArray,
    ) -> jlong {
        let Ok(mut queue) = decoder_queue().lock() else { return 0 };
        if op == 0 { return queue.begin().unwrap_or(0); }
        if op < 0 { return op.checked_neg().is_some_and(|id| queue.end(id)) as i64; }
        let Some(values) = queue.snapshot(op) else { return 0 };
        let Ok(length) = env.get_array_length(&out) else { return 0 };
        if length == 3 {
            drop(queue);
            return env.set_long_array_region(&out, 0, &values).is_ok() as i64;
        }
        // Optional fourth word is the start of the normalized mdat payload
        // on input and the contiguous end of completed custom reads on output.
        let mut start = [-1];
        if length != 4 || env.get_long_array_region(&out, 3, &mut start).is_err() { return 0; }
        let end = queue.extent_end(op, start[0]).unwrap_or(-1);
        drop(queue);
        env.set_long_array_region(&out, 0, &[values[0],values[1],values[2],end]).is_ok() as i64
    }

    type Handle = *mut c_void;
    #[cfg(feature = "programme-audio-probe")]
    #[no_mangle]
    pub extern "system" fn Java_app_grandvisor_PlanA23ReplayProbeActivity_nativeHigherRendition(
        _env: JNIEnv, _class: JClass, estimate_bps: jlong, demand_bps: jlong, already_high: jni::sys::jboolean,
    ) -> jni::sys::jboolean {
        jni::sys::jboolean::from(crate::adaptive_replay::higher_rendition(estimate_bps, demand_bps, already_high != 0))
    }
    #[repr(C)]
    #[derive(Default)]
    struct Info {
        offset: i32,
        size: i32,
        pts: i64,
        flags: u32,
    }
    #[link(name = "mediandk")]
    extern "C" {
        fn AMediaExtractor_new() -> Handle;
        fn AMediaExtractor_delete(h: Handle) -> i32;
        fn AMediaExtractor_setDataSourceCustom(h: Handle, source: Handle) -> i32;
        fn AMediaExtractor_setDataSourceFd(h: Handle, fd: c_int, offset: i64, size: i64) -> i32;
        fn AMediaDataSource_new() -> Handle;
        fn AMediaDataSource_setUserdata(h: Handle, data: Handle);
        fn AMediaDataSource_setReadAt(h: Handle, read: extern "C" fn(Handle, i64, Handle, usize) -> isize);
        fn AMediaDataSource_setGetSize(h: Handle, size: extern "C" fn(Handle) -> isize);
        fn AMediaDataSource_setGetAvailableSize(h: Handle, size: extern "C" fn(Handle, i64) -> isize);
        fn AMediaDataSource_setClose(h: Handle, close: extern "C" fn(Handle));
        fn AMediaDataSource_close(h: Handle);
        fn AMediaDataSource_delete(h: Handle);
        fn AMediaExtractor_getTrackCount(h: Handle) -> usize;
        fn AMediaExtractor_getTrackFormat(h: Handle, i: usize) -> Handle;
        fn AMediaExtractor_selectTrack(h: Handle, i: usize) -> i32;
        fn AMediaExtractor_readSampleData(h: Handle, buf: *mut u8, size: usize) -> isize;
        fn AMediaExtractor_getSampleFlags(h: Handle) -> u32;
        fn AMediaExtractor_getSampleTime(h: Handle) -> i64;
        fn AMediaExtractor_advance(h: Handle) -> bool;
        fn AMediaExtractor_seekTo(h: Handle, seek_pos_us: i64, mode: c_int) -> i32;
        fn AMediaFormat_delete(h: Handle) -> i32;
        fn AMediaCodec_getOutputFormat(codec: Handle) -> Handle;
        fn AMediaFormat_getInt32(format: Handle, key: *const c_char, value: *mut i32) -> bool;
        fn AMediaFormat_setInt32(format: Handle, key: *const c_char, value: i32);
        fn AMediaFormat_getString(h: Handle, key: *const c_char, out: *mut *const c_char) -> bool;
        fn AMediaCodec_createCodecByName(name: *const c_char) -> Handle;
        fn AMediaCodec_getName(h: Handle, name: *mut *mut c_char) -> i32;
        fn AMediaCodec_releaseName(h: Handle, name: *mut c_char);
        fn AMediaCodec_configure(
            h: Handle,
            format: Handle,
            window: Handle,
            crypto: Handle,
            flags: u32,
        ) -> i32;
        fn AMediaCodec_start(h: Handle) -> i32;
        fn AMediaCodec_stop(h: Handle) -> i32;
        fn AMediaCodec_flush(h: Handle) -> i32;
        fn AMediaCodec_delete(h: Handle) -> i32;
        fn AMediaCodec_dequeueInputBuffer(h: Handle, timeout: i64) -> isize;
        fn AMediaCodec_getInputBuffer(h: Handle, i: usize, size: *mut usize) -> *mut u8;
        fn AMediaCodec_queueInputBuffer(
            h: Handle,
            i: usize,
            offset: c_long,
            size: usize,
            pts: u64,
            flags: u32,
        ) -> i32;
        fn AMediaCodec_dequeueOutputBuffer(h: Handle, info: *mut Info, timeout: i64) -> isize;
        fn AMediaCodec_releaseOutputBufferAtTime(h: Handle, i: usize, timestamp_ns: i64) -> i32;
        fn AMediaCodec_releaseOutputBuffer(h: Handle, i: usize, render: bool) -> i32;
    }
    #[link(name = "android")]
    extern "C" {
        fn ANativeWindow_fromSurface(
            env: *mut jni::sys::JNIEnv,
            surface: jni::sys::jobject,
        ) -> Handle;
        fn ANativeWindow_release(h: Handle);
    }
    struct Extractor(Handle);
    impl Drop for Extractor {
        fn drop(&mut self) {
            unsafe {
                AMediaExtractor_delete(self.0);
            }
        }
    }

    type HttpReader = Arc<Mutex<LoopbackReader>>;

    struct ProxyReader {
        input: Mutex<LoopbackReader>,
        closed: AtomicBool,
    }

    fn proxy_readers() -> &'static Mutex<HashMap<i64, Arc<ProxyReader>>> {
        static READERS: OnceLock<Mutex<HashMap<i64, Arc<ProxyReader>>>> = OnceLock::new();
        READERS.get_or_init(|| Mutex::new(HashMap::new()))
    }

    #[no_mangle]
    pub extern "system" fn Java_app_grandvisor_PlanA25RustStream_nativeOpen(
        mut env: JNIEnv, _class: JClass, url: JString, size: jlong,
    ) -> jlong {
        static NEXT: AtomicI64 = AtomicI64::new(1);
        let open = || -> Option<i64> {
            let url = env.get_string(&url).ok()?;
            let reader = LoopbackReader::new(url.to_str().ok()?, usize::try_from(size).ok()?)?;
            let mut readers = proxy_readers().lock().ok()?;
            if readers.len() >= 2 { return None; }
            let id = NEXT.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |n| n.checked_add(1)).ok()?;
            readers.insert(id, Arc::new(ProxyReader { input: Mutex::new(reader), closed: AtomicBool::new(false) }));
            Some(id)
        };
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(open)).ok().flatten().unwrap_or(-1)
    }

    #[no_mangle]
    pub extern "system" fn Java_app_grandvisor_PlanA25RustStream_nativeRead(
        env: JNIEnv, _class: JClass, id: jlong, offset: jlong, count: jint, output: JByteArray,
    ) -> jint {
        let read = || -> Option<i32> {
            let size = usize::try_from(count).ok()?;
            let offset = usize::try_from(offset).ok()?;
            if count > env.get_array_length(&output).ok()? || size > 1024 * 1024 { return None; }
            let reader = proxy_readers().lock().ok()?.get(&id)?.clone();
            let mut bytes = vec![0u8; size];
            let length = reader.input.lock().ok()?.read_at(offset, &mut bytes, &reader.closed).ok()?;
            // ByteArray's jbyte has the same 8-bit representation as u8.
            let signed = unsafe { std::slice::from_raw_parts(bytes.as_ptr().cast::<i8>(), length) };
            env.set_byte_array_region(&output, 0, signed).ok()?;
            i32::try_from(length).ok()
        };
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(read)).ok().flatten().unwrap_or(-1)
    }

    #[no_mangle]
    pub extern "system" fn Java_app_grandvisor_PlanA25RustStream_nativeClose(
        _env: JNIEnv, _class: JClass, id: jlong,
    ) {
        if let Ok(mut readers) = proxy_readers().lock() {
            if let Some(reader) = readers.remove(&id) { reader.closed.store(true, Ordering::Release); }
        }
    }

    struct HttpSource {
        queue_owner: Option<i64>,
        reader: HttpReader,
        size: isize,
        closed: AtomicBool,
        failed: AtomicBool,
    }

    struct HttpDataSource(Handle, Box<HttpSource>);

    impl HttpDataSource {
        fn reader(url: &str, size: usize) -> Result<HttpReader, i64> {
            LoopbackReader::new(url, size).map(|reader| Arc::new(Mutex::new(reader))).ok_or(-27)
        }

        unsafe fn new(reader: HttpReader, size: usize) -> Result<Self, i64> {
            let raw = AMediaDataSource_new();
            if raw.is_null() { return Err(-2); }
            let mut state = Box::new(HttpSource {
                queue_owner: decoder_queue().lock().ok().and_then(|queue| queue.owner()),
                reader, size: size as isize,
                closed: AtomicBool::new(false), failed: AtomicBool::new(false),
            });
            AMediaDataSource_setUserdata(raw, (&mut *state as *mut HttpSource).cast());
            AMediaDataSource_setReadAt(raw, http_read);
            AMediaDataSource_setGetSize(raw, http_size);
            AMediaDataSource_setGetAvailableSize(raw, http_available);
            AMediaDataSource_setClose(raw, http_close);
            Ok(Self(raw, state))
        }
    }

    impl Drop for HttpDataSource {
        fn drop(&mut self) {
            // The extractor must drop first. Close prevents additional reads
            // before the callback state owned by this wrapper is destroyed.
            unsafe { AMediaDataSource_close(self.0); AMediaDataSource_delete(self.0); }
        }
    }

    extern "C" fn http_read(data: Handle, offset: i64, buffer: Handle, size: usize) -> isize {
        if size == 0 { return 0; }
        if data.is_null() || buffer.is_null() || offset < 0 { return -1; }
        // NDK supplies this callback context and a writable buffer of at least
        // size bytes. Close can run concurrently but never frees the context.
        let state = unsafe { &*data.cast::<HttpSource>() };
        if offset >= state.size as i64 || state.closed.load(Ordering::Acquire) { return -1; }
        let available = (state.size as usize - offset as usize).min(size);
        let target = unsafe { std::slice::from_raw_parts_mut(buffer.cast::<u8>(), available) };
        if let Ok(mut reader) = state.reader.lock() {
            if let Ok(bytes) = reader.read_at(offset as usize, target, &state.closed) {
                if let Some(id) = state.queue_owner {
                    if let Ok(mut queue) = decoder_queue().lock() {
                        queue.delivered(id, offset, bytes);
                    }
                }
                return bytes as isize;
            }
        }
        state.failed.store(true, Ordering::Release);
        -1
    }

    extern "C" fn http_size(data: Handle) -> isize {
        unsafe { data.cast::<HttpSource>().as_ref() }.map_or(-1, |state| state.size)
    }

    extern "C" fn http_available(data: Handle, offset: i64) -> isize {
        let Some(state) = (unsafe { data.cast::<HttpSource>().as_ref() }) else { return -1; };
        if offset < 0 || state.closed.load(Ordering::Acquire) { return -1; }
        state.reader.try_lock().map_or(-1, |reader| reader.available_at(offset as u64) as isize)
    }

    extern "C" fn http_close(data: Handle) {
        if let Some(state) = unsafe { data.cast::<HttpSource>().as_ref() } {
            state.closed.store(true, Ordering::Release);
        }
    }
    struct Format(Handle);

    unsafe fn check_extractor(
        extractor: Handle, opened: i32, expected_tracks: usize, http: Option<&HttpDataSource>,
        stage: &impl Fn(&str),
    ) -> Result<(), i64> {
        if opened != 0 {
            let read_failed = http.is_some_and(|source| source.1.failed.load(Ordering::Acquire));
            stage(&format!("NATIVE_EXTRACTOR_OPEN_FAILED status={opened} httpReadFailed={read_failed}"));
            return Err(if read_failed { -27 } else { -3 });
        }
        let tracks = AMediaExtractor_getTrackCount(extractor);
        if tracks != expected_tracks {
            stage(&format!("NATIVE_UNEXPECTED_TRACK_COUNT actual={tracks} expected={expected_tracks}"));
            return Err(-33);
        }
        stage("NATIVE_EXTRACTOR_TRACKS_VERIFIED");
        Ok(())
    }
    impl Drop for Format {
        fn drop(&mut self) {
            unsafe {
                AMediaFormat_delete(self.0);
            }
        }
    }
    struct Window(Handle);
    impl Drop for Window {
        fn drop(&mut self) {
            unsafe {
                ANativeWindow_release(self.0);
            }
        }
    }
    struct Codec(Handle, bool, i64);
    impl Codec {
        // The count comes from successful NDK starts on this owned codec.
        // Neither a seek flush nor an output-format change is a new start.
        unsafe fn start(&mut self) -> bool {
            if AMediaCodec_start(self.0) != 0 {
                return false;
            }
            self.1 = true;
            self.2 += 1;
            true
        }
    }
    impl Drop for Codec {
        fn drop(&mut self) {
            unsafe {
                if self.1 {
                    AMediaCodec_stop(self.0);
                }
                if !self.0.is_null() {
                    AMediaCodec_delete(self.0);
                }
            }
        }
    }

    #[derive(Clone, Copy)]
    struct SeekStep {
        superseded_us: Option<i64>,
        trigger_us: i64,
        target_us: i64,
    }

    // The two decoders share a request epoch, never a codec or an extractor.
    type SeekCue = std::sync::Arc<std::sync::Mutex<Option<(usize,Instant)>>>;
    struct SeekScript {
        cue: Option<SeekCue>,
        steps: [SeekStep; 2],
        applied: usize,
        pending: Option<Instant>,
        elapsed_ms: [i64; 2],
        first_pts_us: [i64; 2],
    }

    impl SeekScript {
        fn new(duration_us: i64) -> Result<Self, i64> {
            if !(2_000_000..=10_000_000).contains(&duration_us) {
                return Err(-25);
            }
            let forward = duration_us * 3 / 5;
            Ok(Self {
                cue: None,
                steps: [
                    SeekStep { superseded_us: None, trigger_us: duration_us / 5, target_us: forward },
                    SeekStep { superseded_us: None, trigger_us: forward + duration_us / 8, target_us: duration_us / 4 },
                ],
                applied: 0,
                pending: None,
                elapsed_ms: [-1; 2],
                first_pts_us: [-1; 2],
            })
        }
    }

    use super::resize::record_width;

    struct Input {
        fd: i32,
        length: i64,
        replay_sample: bool,
        observe_resize: bool,
        loopback: Option<HttpReader>,
    }

    enum ProbeMode<'a> {
        Pilot,
        Replay,
        Adaptive,
        Seek(i64),
        Rapid(i64, i64, i64),
        Cutover(i64),
        Loopback(JString<'a>, i64),
    }

    // Only the bundled fixture is supplied by the isolated app. Refuse other
    // track layouts, encrypted samples, out-of-range PTS and oversized input.
    unsafe fn run(
        input: Input,
        window: &Window,
        name: &CStr,
        stage: &impl Fn(&str),
        mut script: Option<SeekScript>,
        cutover_us: Option<i64>,
        mut programme_clock: Option<&mut dyn FnMut(i64) -> Result<(), i64>>,
    ) -> Result<[i64; 9], i64> {
        let Input { fd, length, replay_sample, observe_resize, loopback } = input;
        let started = Instant::now();
        if fd < 0 || !(1..=if replay_sample {64_000_000} else {2_000_000}).contains(&length) {
            return Err(-1);
        }
        let http = loopback.map(|reader| HttpDataSource::new(reader, length as usize)).transpose()?;
        stage("NATIVE_EXTRACTOR_OPEN");
        let raw = AMediaExtractor_new();
        if raw.is_null() {
            return Err(-2);
        }
        let ex = Extractor(raw);
        let opened = if let Some(source) = &http {
            stage("NATIVE_RUST_HTTP_SOURCE");
            AMediaExtractor_setDataSourceCustom(ex.0, source.0)
        } else {
            AMediaExtractor_setDataSourceFd(ex.0, fd, 0, length)
        };
        let expected_tracks = if programme_clock.is_some() { 2 } else { 1 };
        check_extractor(ex.0, opened, expected_tracks, http.as_ref(), stage)?;
        let raw = AMediaExtractor_getTrackFormat(ex.0, 0);
        if raw.is_null() {
            return Err(-4);
        }
        let format = Format(raw);
        let mut mime = ptr::null();
        if !AMediaFormat_getString(format.0, c"mime".as_ptr(), &mut mime)
            || mime.is_null()
            || ![c"video/avc", c"video/hevc"].contains(&CStr::from_ptr(mime))
        {
            return Err(-5);
        }
        if AMediaExtractor_selectTrack(ex.0, 0) != 0 {
            return Err(-6);
        }
        stage("NATIVE_CODEC_CREATE");
        let raw = AMediaCodec_createCodecByName(name.as_ptr());
        if raw.is_null() {
            return Err(-7);
        }
        let mut codec = Codec(raw, false, 0);
        // The Java arm filters the selected decoder by exact hardware name.
        // Verify the native created decoder rather than reporting the request
        // as observed; aliases with different returned names stay unqualified.
        let mut actual_name = ptr::null_mut();
        if AMediaCodec_getName(codec.0, &mut actual_name) != 0 || actual_name.is_null() {
            return Err(-23);
        }
        let matched = CStr::from_ptr(actual_name) == name;
        AMediaCodec_releaseName(codec.0, actual_name);
        if !matched {
            return Err(-24);
        }
        // Only the dedicated high-low-high fixture is eligible. It begins at
        // the largest resolution and includes new VPS/SPS/PPS at each IDR.
        let mut sizes = [0i64; 4];
        let mut output_width = 0;
        if observe_resize {
            let (mut w, mut h) = (0, 0);
            if !AMediaFormat_getInt32(format.0, c"width".as_ptr(), &mut w)
                || !AMediaFormat_getInt32(format.0, c"height".as_ptr(), &mut h)
                || !(1..=4096).contains(&w) || !(1..=2176).contains(&h)
            {
                return Err(-34);
            }
            AMediaFormat_setInt32(format.0, c"max-width".as_ptr(), w);
            AMediaFormat_setInt32(format.0, c"max-height".as_ptr(), h);
        }
        stage("NATIVE_CODEC_CONFIGURE");
        if AMediaCodec_configure(codec.0, format.0, window.0, ptr::null_mut(), 0) != 0 {
            return Err(-8);
        }
        stage("NATIVE_CODEC_START");
        if !codec.start() {
            return Err(-8);
        }
        let mut input_done = false;
        let mut input_origin: Option<i64> = None;
        let mut frames = 0i64;
        let mut first = -1i64;
        let mut clock: Option<(Instant, i64)> = None;
        let mut seek_profile = crate::seek_profile::SeekProfile::default();
        let mut before_cut = None;
        let mut cut_receipt = [-1i64; 4];
        let queue_owner = decoder_queue().lock().ok().and_then(|queue| queue.owner());
        stage("NATIVE_DECODE");
        let timeout = if observe_resize { Duration::from_secs(24) } else { Duration::from_secs(15) };
        let max_pts = if observe_resize { 18_000_000 } else { 10_000_000 };
        while started.elapsed() < timeout {
            let seek_preroll = script.as_ref().is_some_and(|state| state.pending.is_some());
            let mut queued_input = false;
            if !input_done {
                let index = AMediaCodec_dequeueInputBuffer(codec.0, if seek_preroll { 0 } else { 2_000 });
                if index >= 0 {
                    let mut cap = 0;
                    let buf = AMediaCodec_getInputBuffer(codec.0, index as usize, &mut cap);
                    if buf.is_null() || cap == 0 {
                        return Err(-9);
                    }
                    let pts = AMediaExtractor_getSampleTime(ex.0);
                    let (size, time, flags) = if pts < 0 {
                        input_done = true;
                        (0, 0, 4)
                    } else {
                        let relative = if replay_sample && programme_clock.is_none() {
                            pts.saturating_sub(*input_origin.get_or_insert(pts))
                        } else { pts };
                        if !(0..=max_pts).contains(&relative) || AMediaExtractor_getSampleFlags(ex.0) & 2 != 0 {
                            return Err(-10);
                        }
                        let read = AMediaExtractor_readSampleData(ex.0, buf, cap);
                        if read < 0 || read as usize > cap {
                            return Err(-11);
                        }
                        AMediaExtractor_advance(ex.0);
                        (read as usize, relative as u64, 0)
                    };
                    if AMediaCodec_queueInputBuffer(codec.0, index as usize, 0, size, time, flags)
                        != 0
                    {
                        return Err(-12);
                    }
                    if let Some(id) = queue_owner.filter(|_| size > 0 && flags == 0) {
                        if let Ok(mut queue) = decoder_queue().lock() {
                            queue.sample(id, true, time as i64);
                        }
                    }
                    queued_input = true;
                } else if index != -1 {
                    return Err(-13);
                }
            }
            let mut info = Info::default();
            // During seek preroll keep the decoder's input queue filled. A blocking
            // output wait after each access unit throttles decoding of long GOPs.
            let output = AMediaCodec_dequeueOutputBuffer(codec.0, &mut info,
                if !seek_preroll { 2_000 } else if queued_input { 0 } else { 500 });
            if observe_resize && output == -2 {
                let raw = AMediaCodec_getOutputFormat(codec.0);
                if raw.is_null() { return Err(-34); }
                let changed = Format(raw);
                if !AMediaFormat_getInt32(changed.0, c"width".as_ptr(), &mut output_width)
                    || output_width <= 0
                {
                    return Err(-34);
                }
            }
            if output >= 0 {
                let awaiting_target = script.as_ref()
                    .filter(|script| script.pending.is_some())
                    .map(|script| script.steps[script.applied - 1].target_us);
                let render = info.size > 0 && info.flags & 2 == 0
                    && awaiting_target.is_none_or(|target| info.pts >= target);
                if !render && awaiting_target.is_some() && info.size > 0 && info.flags & 2 == 0 {
                    seek_profile.discarded_pictures = seek_profile.discarded_pictures.saturating_add(1);
                }
                if render {
                    if let Some(id) = queue_owner {
                        if let Ok(mut queue) = decoder_queue().lock() {
                            queue.sample(id, false, info.pts);
                        }
                    }
                    if observe_resize {
                        record_width(&mut sizes, output_width);
                    }
                    if let Some(pace_video) = programme_clock.as_mut() {
                        pace_video(info.pts)?;
                    } else {
                        let (base, pts0) = *clock.get_or_insert_with(|| (Instant::now(), info.pts));
                        let delta = info.pts.saturating_sub(pts0);
                        if !(0..=max_pts).contains(&delta) {
                            return Err(-14);
                        }
                        let due = Duration::from_micros(delta as u64);
                        let elapsed = base.elapsed();
                        if let Some(wait) = due.checked_sub(elapsed) {
                            std::thread::sleep(wait);
                        } else if elapsed.saturating_sub(due) >= Duration::from_millis(40) {
                            // This video-only clock has no running audio master.
                            // Preserve the measured stall instead of bursting the
                            // whole backlog into a single TextureView refresh.
                            clock = Some((Instant::now(), info.pts));
                        }
                    }
                    if first < 0 {
                        first = started.elapsed().as_millis() as i64;
                        stage("NATIVE_FIRST_FRAME_RELEASE_REQUEST");
                    }
                    frames += 1;
                }
                // Seek probes target a TextureView. Supply the normalized media
                // timestamp explicitly so the consumer can match the exact frame
                // even on codecs that stamp boolean releases with system time.
                let release = if render && script.is_some() {
                    // Zero can select an automatic surface timestamp. Reserve
                    // one nanosecond exclusively for the opening zero-PTS frame.
                    let stamp = if info.pts == 0 { 1 } else {
                        info.pts.checked_mul(1_000).ok_or(-14i64)?
                    };
                    AMediaCodec_releaseOutputBufferAtTime(codec.0, output as usize, stamp)
                } else {
                    AMediaCodec_releaseOutputBuffer(codec.0, output as usize, render)
                };
                if release != 0 {
                    return Err(-15);
                }
                if render {
                    if let Some(cut) = cutover_us {
                        let at = Instant::now();
                        if info.pts < cut {
                            before_cut = Some((info.pts, at));
                        } else if cut_receipt[1] < 0 {
                            if let Some((before_pts, before_at)) = before_cut {
                                cut_receipt = [before_pts, info.pts,
                                    at.duration_since(before_at).as_micros() as i64,
                                    started.elapsed().as_millis() as i64];
                            }
                        }
                    }
                    if let Some(script) = script.as_mut() {
                        if let Some(dispatched) = script.pending.take() {
                            let elapsed = dispatched.elapsed();
                            let index = script.applied - 1;
                            script.elapsed_ms[index] = elapsed.as_millis() as i64;
                            script.first_pts_us[index] = info.pts;
                            stage(&seek_profile.receipt(index + 1, elapsed.as_micros(), info.pts));
                        }
                        if let Some(step) = script.steps.get(script.applied) {
                            if info.pts >= step.trigger_us {
                                let dispatched = Instant::now();
                                if let Some(cue)=&script.cue {
                                    *cue.lock().map_err(|_|-45i64)?=Some((script.applied+1,dispatched));
                                }
                                // Flush queued output before repositioning to the preceding sync sample.
                                // Suppress preroll until the requested PTS on the new decode epoch.
                                if let Some(target) = step.superseded_us {
                                    let obsolete = input_origin.unwrap_or(0).checked_add(target).ok_or(-26i64)?;
                                    if AMediaCodec_flush(codec.0) != 0 || AMediaExtractor_seekTo(ex.0, obsolete, 0) != 0 {
                                        return Err(-26);
                                    }
                                }
                                let absolute = input_origin.unwrap_or(0).checked_add(step.target_us).ok_or(-26i64)?;
                                let before_flush_us = dispatched.elapsed().as_micros();
                                if AMediaCodec_flush(codec.0) != 0 {
                                    stage("NATIVE_SEEK_FLUSH_FAILED");
                                    return Err(-26);
                                }
                                let after_flush_us = dispatched.elapsed().as_micros();
                                if AMediaExtractor_seekTo(ex.0, absolute, 0) != 0
                                {
                                    stage("NATIVE_SEEK_POSITION_FAILED");
                                    return Err(-26);
                                }
                                let previous_sync = AMediaExtractor_getSampleTime(ex.0);
                                seek_profile = crate::seek_profile::SeekProfile {
                                    before_flush_us,
                                    after_flush_us,
                                    positioned_us: dispatched.elapsed().as_micros(),
                                    previous_sync_us: previous_sync,
                                    absolute_target_us: absolute,
                                    discarded_pictures: 0,
                                };
                                script.applied += 1;
                                script.pending = Some(dispatched);
                                input_done = false;
                                clock = None;
                                continue;
                            }
                        }
                    }
                }
                if info.flags & 4 != 0 {
                    // Require confirmed synchronous codec stop before next arm.
                    stage("NATIVE_CODEC_STOP");
                    let stopped = AMediaCodec_stop(codec.0);
                    codec.1 = false;
                    if stopped != 0 {
                        return Err(-16);
                    }
                    stage("NATIVE_CODEC_DELETE");
                    let deleted = AMediaCodec_delete(codec.0);
                    codec.0 = ptr::null_mut();
                    if deleted != 0 {
                        return Err(-22);
                    }
                    let starts = codec.2;
                    drop(codec);
                    if http.as_ref().is_some_and(|source| source.1.failed.load(Ordering::Acquire)) {
                        return Err(-32);
                    }
                    let mut result = [0, first, frames, started.elapsed().as_millis() as i64, -1, -1, -1, -1, starts];
                    if let Some(script) = script {
                        result[4..6].copy_from_slice(&script.elapsed_ms);
                        result[6..8].copy_from_slice(&script.first_pts_us);
                    } else if observe_resize {
                        result[4..8].copy_from_slice(&sizes);
                    } else if cutover_us.is_some() {
                        result[4..8].copy_from_slice(&cut_receipt);
                    }
                    return Ok(result);
                }
            } else if ![-1, -2, -3].contains(&output) {
                return Err(-17);
            }
        }
        Err(-18)
    }

    #[no_mangle]
    pub extern "system" fn Java_app_grandvisor_playerpilot_PilotActivity_nativePlay(
        env: JNIEnv, _class: JClass, fd: jint, length: jlong, surface: JObject,
        codec: JString, log_path: JString,
    ) -> jlongArray {
        play(env, fd, length, surface, codec, log_path, ProbeMode::Pilot)
    }
    #[no_mangle]
    pub extern "system" fn Java_app_grandvisor_PlanA23ReplayProbeActivity_nativePlay(
        env: JNIEnv, _class: JClass, fd: jint, length: jlong, surface: JObject,
        codec: JString, log_path: JString,
    ) -> jlongArray {
        play(env, fd, length, surface, codec, log_path, ProbeMode::Replay)
    }
    #[no_mangle]
    pub extern "system" fn Java_app_grandvisor_PlanA23ReplayProbeActivity_nativeSeek(
        env: JNIEnv, _class: JClass, fd: jint, length: jlong, surface: JObject,
        codec: JString, log_path: JString, duration_us: jlong,
    ) -> jlongArray {
        play(env, fd, length, surface, codec, log_path, ProbeMode::Seek(duration_us))
    }

    #[no_mangle]
    pub extern "system" fn Java_app_grandvisor_PlanA23ReplayProbeActivity_nativeRapidSeek(
        env: JNIEnv, _class: JClass, fd: jint, length: jlong, surface: JObject,
        codec: JString, log_path: JString, first: jlong, second: jlong, end: jlong,
    ) -> jlongArray {
        play(env, fd, length, surface, codec, log_path, ProbeMode::Rapid(first, second, end))
    }

    #[no_mangle]
    pub extern "system" fn Java_app_grandvisor_PlanA23ReplayProbeActivity_nativeHttp(
        env: JNIEnv, _class: JClass, fd: jint, length: jlong, surface: JObject,
        codec: JString, log_path: JString, url: JString, cutover_us: jlong,
    ) -> jlongArray {
        play(env, fd, length, surface, codec, log_path, ProbeMode::Loopback(url, cutover_us))
    }

    #[no_mangle]
    pub extern "system" fn Java_app_grandvisor_PlanA23ReplayProbeActivity_nativeReplayCutover(
        env: JNIEnv, _class: JClass, fd: jint, length: jlong, surface: JObject,
        codec: JString, log_path: JString, cutover_us: jlong,
    ) -> jlongArray {
        play(env, fd, length, surface, codec, log_path, ProbeMode::Cutover(cutover_us))
    }

    #[no_mangle]
    pub extern "system" fn Java_app_grandvisor_PlanA23ReplayProbeActivity_nativeAdaptive(
        env: JNIEnv, _class: JClass, fd: jint, length: jlong, surface: JObject,
        codec: JString, log_path: JString,
    ) -> jlongArray {
        play(env, fd, length, surface, codec, log_path, ProbeMode::Adaptive)
    }

    fn play(mut env: JNIEnv, fd:jint,length:jlong,surface:JObject,codec:JString,log_path:JString,
            mode:ProbeMode<'_>) -> jlongArray {
        let observe_resize = matches!(mode, ProbeMode::Adaptive | ProbeMode::Rapid(..));
        let extended = observe_resize || matches!(mode, ProbeMode::Seek(_) | ProbeMode::Cutover(_)) ||
            matches!(&mode, ProbeMode::Loopback(_, pts) if *pts >= 0);
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let name: String = env.get_string(&codec).map_err(|_| -19i64)?.into();
            let name = CString::new(name).map_err(|_| -19i64)?;
            let path: String = env.get_string(&log_path).map_err(|_| -19i64)?.into();
            let entered = Instant::now();
            let stage = |message: &str| {
                if let Ok(mut file) = OpenOptions::new().append(true).open(&path) {
                    let _ = writeln!(
                        file,
                        "native elapsedMs={} {message}",
                        entered.elapsed().as_millis()
                    );
                    // The standalone Pilot watchdog needs durable stages.
                    // Keep storage flush latency out of the timed replay seek.
                    if matches!(mode, ProbeMode::Pilot) { let _ = file.sync_data(); }
                }
            };
            stage("NATIVE_SURFACE_ACQUIRE");
            let raw = unsafe { ANativeWindow_fromSurface(env.get_raw(), surface.as_raw()) };
            if raw.is_null() {
                return Err(-20);
            }
            let window = Window(raw);
            let replay_sample = !matches!(mode, ProbeMode::Pilot);
            let (script, loopback) = match &mode {
                ProbeMode::Rapid(first, second, end) => {
                    let bursts = super::rapid::bursts(*first, *second, *end)?;
                    let steps = bursts.map(|[trigger_us, obsolete, target_us]| SeekStep {
                        trigger_us, superseded_us: Some(obsolete), target_us,
                    });
                    (Some(SeekScript {
                        cue: None, steps, applied: 0, pending: None, elapsed_ms: [-1; 2], first_pts_us: [-1; 2],
                    }), None)
                }
                ProbeMode::Seek(duration_us) => (Some(SeekScript::new(*duration_us)?), None),
                ProbeMode::Loopback(value, _) => {
                    let value: String = env.get_string(value).map_err(|_| -27i64)?.into();
                    (None, Some(HttpDataSource::reader(&value, length as usize)?))
                }
                _ => (None, None),
            };
            let cutover_us = match mode {
                ProbeMode::Loopback(_, -1) => None,
                ProbeMode::Cutover(pts) | ProbeMode::Loopback(_, pts)
                    if (200_000..=9_000_000).contains(&pts) => Some(pts),
                ProbeMode::Cutover(_) | ProbeMode::Loopback(_, _) => return Err(-28),
                _ => None,
            };
            let input = Input { fd, length, replay_sample, observe_resize, loopback };
            unsafe { run(input, &window, &name, &stage, script, cutover_us, None) }
        }))
        .unwrap_or(Err(-21));
        let mut values = result.unwrap_or_else(|code| [code, -1, 0, -1, -1, -1, -1, -1, -1]);
        // Keep the standalone synthetic Pilot ABI. All replay modes append
        // the observed decoder starts after the existing payload.
        let length = if matches!(mode, ProbeMode::Pilot) {
            4
        } else if extended {
            9
        } else {
            values[4] = values[8];
            5
        };
        match env.new_long_array(length) {
            Ok(array) if env.set_long_array_region(&array, 0, &values[..length as usize]).is_ok() => array.into_raw(),
            _ => ptr::null_mut(),
        }
    }
}
