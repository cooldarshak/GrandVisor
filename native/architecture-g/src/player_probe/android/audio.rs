//! A matched, bounded clear AAC arm for the isolated replay comparison.
use super::*;
use crate::audio_seek::AudioSeek;
use crate::av_probe_clock::AudioClockSample;
use crate::av_probe_trace::{pcm_lead_frames, SinkTrace, Timeline};
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Mutex,
};

const EOS: u32 = 4;
const PCM_I16: i32 = 1;
const CLOCK_MONOTONIC: i32 = 1;

#[link(name = "mediandk")]
extern "C" {
    fn AMediaCodec_getOutputFormat(codec: Handle) -> Handle;
    fn AMediaCodec_getOutputBuffer(codec: Handle, index: usize, size: *mut usize) -> *mut u8;
    fn AMediaFormat_getInt32(format: Handle, key: *const c_char, value: *mut i32) -> bool;
}

#[link(name = "aaudio")]
extern "C" {
    fn AAudio_createStreamBuilder(builder: *mut Handle) -> i32;
    fn AAudioStreamBuilder_delete(builder: Handle) -> i32;
    fn AAudioStreamBuilder_setSampleRate(builder: Handle, rate: i32);
    fn AAudioStreamBuilder_setChannelCount(builder: Handle, count: i32);
    fn AAudioStreamBuilder_setFormat(builder: Handle, format: i32);
    fn AAudioStreamBuilder_setBufferCapacityInFrames(builder: Handle, frames: i32);
    fn AAudioStreamBuilder_openStream(builder: Handle, stream: *mut Handle) -> i32;
    fn AAudioStream_getFormat(stream: Handle) -> i32;
    fn AAudioStream_getChannelCount(stream: Handle) -> i32;
    fn AAudioStream_getSampleRate(stream: Handle) -> i32;
    fn AAudioStream_requestStart(stream: Handle) -> i32;
    fn AAudioStream_requestStop(stream: Handle) -> i32;
    fn AAudioStream_close(stream: Handle) -> i32;
    fn AAudioStream_write(stream: Handle, pcm: *const c_void, frames: i32, timeout_ns: i64) -> i32;
    fn AAudioStream_getTimestamp(
        stream: Handle, clock: i32, position: *mut i64, timestamp_ns: *mut i64,
    ) -> i32;
    fn AAudioStream_getXRunCount(stream: Handle) -> i32;
    fn AAudioStream_getFramesPerBurst(stream: Handle) -> i32;
    fn AAudioStream_setBufferSizeInFrames(stream: Handle, frames: i32) -> i32;
}

#[repr(C)]
struct Timespec {
    seconds: c_long,
    nanos: c_long,
}

extern "C" {
    fn clock_gettime(clock: c_int, time: *mut Timespec) -> c_int;
}

fn monotonic_ns() -> Option<i64> {
    let mut value = Timespec { seconds: 0, nanos: 0 };
    if unsafe { clock_gettime(CLOCK_MONOTONIC, &mut value) } != 0 {
        return None;
    }
    (value.seconds as i64).checked_mul(1_000_000_000)?.checked_add(value.nanos as i64)
}

#[derive(Default)]
struct ProgrammeClock {
    streaming: bool,
    sample: Mutex<Option<(usize,AudioClockSample)>>,
    cue: SeekCue,
    ready_generation: std::sync::atomic::AtomicUsize,
    stopped: AtomicBool,
    failed: AtomicBool,
}

impl ProgrammeClock {
    fn time_us(&self,epoch:usize) -> Option<i64> {
        let (generation,sample) = (*self.sample.lock().ok()?)?;
        if generation!=epoch { return None; }
        sample.programme_time_us(monotonic_ns()?)
    }
}

struct Output(Handle);

impl Drop for Output {
    fn drop(&mut self) {
        if !self.0.is_null() {
            unsafe {
                AAudioStream_requestStop(self.0);
                AAudioStream_close(self.0);
            }
        }
    }
}

impl Output {
    unsafe fn open(rate: i32, channels: i32, streaming: bool, trace: &Timeline) -> Result<(Self, i32, i32), i64> {
        let mut builder = ptr::null_mut();
        if AAudio_createStreamBuilder(&mut builder) != 0 || builder.is_null() {
            return Err(-11);
        }
        AAudioStreamBuilder_setSampleRate(builder, rate);
        AAudioStreamBuilder_setChannelCount(builder, channels);
        AAudioStreamBuilder_setFormat(builder, PCM_I16);
        // A device default of two bursts can be smaller than the requested local lead.
        AAudioStreamBuilder_setBufferCapacityInFrames(builder, pcm_lead_frames(rate, 2_048, streaming));
        let mut stream = ptr::null_mut();
        let result = AAudioStreamBuilder_openStream(builder, &mut stream);
        AAudioStreamBuilder_delete(builder);
        if result != 0 || stream.is_null() {
            return Err(-12);
        }
        let output = Self(stream);
        if AAudioStream_getFormat(stream) != PCM_I16
            || AAudioStream_getSampleRate(stream) != rate
            || AAudioStream_getChannelCount(stream) != channels
        {
            return Err(-13);
        }
        let burst = AAudioStream_getFramesPerBurst(stream).clamp(1, 2_048);
        let desired = pcm_lead_frames(rate, burst, streaming);
        let accepted = AAudioStream_setBufferSizeInFrames(stream, desired);
        if accepted <= 0 { return Err(-32); }
        let lead = accepted.min(desired);
        trace.record("AAC", &format!("SINK rate={rate} burst={burst} desired={desired} accepted={accepted} lead={lead} streaming={streaming}"));
        Ok((output, burst, lead))
    }

    unsafe fn stop_and_close(mut self) -> bool {
        let stop = AAudioStream_requestStop(self.0);
        let close = AAudioStream_close(self.0);
        self.0 = ptr::null_mut();
        stop == 0 && close == 0
    }

    unsafe fn timestamp(&self) -> Option<(i64, i64)> {
        let mut frames = 0;
        let mut timestamp = 0;
        (AAudioStream_getTimestamp(self.0, CLOCK_MONOTONIC, &mut frames, &mut timestamp) == 0)
            .then_some((frames, timestamp))
    }
}

unsafe fn decode(fd: i32, length: i64, name: &CStr, programme: Option<&ProgrammeClock>,
                 loopback: Option<HttpReader>, trace: &Timeline, mut seek:Option<&mut AudioSeek>) -> Result<[i64; 9], i64> {
    let (tracks, audio_index, max_bytes) = if programme.is_some() { (2, 1, 64_000_000) } else { (1, 0, 2_000_000) };
    if fd < 0 || !(1..=max_bytes).contains(&length) {
        return Err(-1);
    }
    let started = Instant::now();
    let deadline = started + Duration::from_secs(15);
    let http = loopback.map(|reader| HttpDataSource::new(reader, length as usize)).transpose()?;
    let raw = AMediaExtractor_new();
    if raw.is_null() {
        return Err(-2);
    }
    let extractor = Extractor(raw);
    let opened = if let Some(source) = &http {
        AMediaExtractor_setDataSourceCustom(extractor.0, source.0)
    } else { AMediaExtractor_setDataSourceFd(extractor.0, fd, 0, length) };
    check_extractor(extractor.0, opened, tracks, http.as_ref(), &|s| trace.record("AAC",s))?;
    let raw = AMediaExtractor_getTrackFormat(extractor.0, audio_index);
    if raw.is_null() {
        return Err(-4);
    }
    let format = Format(raw);
    let mut mime = ptr::null();
    if !AMediaFormat_getString(format.0, c"mime".as_ptr(), &mut mime)
        || mime.is_null() || CStr::from_ptr(mime) != c"audio/mp4a-latm"
        || AMediaExtractor_selectTrack(extractor.0, audio_index) != 0
    {
        return Err(-5);
    }
    let raw = AMediaCodec_createCodecByName(name.as_ptr());
    if raw.is_null() {
        return Err(-6);
    }
    let mut codec = Codec(raw, false, 0);
    let mut actual = ptr::null_mut();
    if AMediaCodec_getName(codec.0, &mut actual) != 0 || actual.is_null() {
        return Err(-6);
    }
    let same_codec = CStr::from_ptr(actual) == name;
    AMediaCodec_releaseName(codec.0, actual);
    if !same_codec || AMediaCodec_configure(codec.0, format.0, ptr::null_mut(), ptr::null_mut(), 0) != 0
        || !codec.start()
    {
        return Err(-7);
    }

    let mut prior_xruns = 0i64;
    let mut input_ended = false;
    let mut output: Option<Output> = None;
    let mut channels = 0;
    let mut rate = 0;
    let mut written = 0i64;
    let mut sink_started = false;
    let mut lead_frames = 0i32;
    let mut burst_frames = 0i32;
    let mut first_progress = -1i64;
    let mut last_decoded_pts = -1i64;
    let mut first_decoded_pts = None;
    let cancelled = || programme.is_some_and(|clock| clock.stopped.load(Ordering::Acquire));
    let streaming = programme.is_some_and(|clock| clock.streaming);
    let mut samples = SinkTrace::default();
    // Decode and prefill while the first picture is being prepared. Never
    // start the sink before video is ready, including short clips at EOS.
    let mut generation=0usize;
    let start_sink = |sink: &Output, written: i64, epoch:usize| -> Result<(),i64> {
        if written == 0 { return Err(-16); }
        trace.record("AAC", &format!("PREFILLED written={written}"));
        if let Some(clock) = programme {
            while clock.ready_generation.load(Ordering::Acquire)!=epoch+1 {
                if cancelled() || Instant::now() >= deadline { return Err(-29); }
                std::thread::sleep(Duration::from_millis(2));
            }
        }
        if cancelled() || Instant::now() >= deadline { return Err(-29); }
        if AAudioStream_requestStart(sink.0) != 0 { return Err(-16); }
        trace.record("AAC", "START_REQUESTED");
        Ok(())
    };
    let publish = |sink: &Output, pts: i64, rate: i32, written: i64, epoch:usize| unsafe {
        let (frames, timestamp) = sink.timestamp()?;
        if let Some(clock) = programme {
            *clock.sample.lock().ok()? = Some((epoch,AudioClockSample {
                start_pts_us: pts,
                rate: i64::from(rate),
                presented_frames: frames.min(written),
                written_frames: written,
                timestamp_ns: timestamp,
            }));
        }
        Some(frames)
    };
    let queue_input = |input_ended: &mut bool, output: Option<&Output>, written: i64| -> Result<(), i64> {
        if *input_ended { return Ok(()); }
        let index = AMediaCodec_dequeueInputBuffer(codec.0, 2_000);
        if index == -1 { return Ok(()); }
        if index < 0 { return Err(-8); }
        let pts = AMediaExtractor_getSampleTime(extractor.0);
        let (size, time, flags) = if pts < 0 {
            *input_ended = true;
            (0, 0, EOS)
        } else {
            let mut capacity = 0;
            let buffer = AMediaCodec_getInputBuffer(codec.0, index as usize, &mut capacity);
            if buffer.is_null() || pts > 10_000_000 || AMediaExtractor_getSampleFlags(extractor.0) & 2 != 0 {
                return Err(-8);
            }
            let read_started = Instant::now();
            let size = AMediaExtractor_readSampleData(extractor.0, buffer, capacity);
            if size <= 0 || size as usize > capacity { return Err(-8); }
            AMediaExtractor_advance(extractor.0);
            let read_ms = read_started.elapsed().as_millis();
            if streaming && read_ms >= 20 {
                let presented = output.and_then(|sink| sink.timestamp()).map_or(-1, |p| p.0);
                trace.record("AAC", &format!("SLOW_INPUT ptsUs={pts} readMs={read_ms} written={written} presented={presented}"));
            }
            (size as usize, pts as u64, 0)
        };
        if AMediaCodec_queueInputBuffer(codec.0, index as usize, 0, size, time, flags) != 0 {
            return Err(-8);
        }
        Ok(())
    };
    while !cancelled() && Instant::now() < deadline {
        if let (Some(probe),Some(sink)) = (seek.as_deref_mut(),output.as_ref()) {
            let played=sink.timestamp().map(|p|p.0.min(written)).unwrap_or(0);
            let command=if let Some(clock)=programme {
                let cue=*clock.cue.lock().map_err(|_|-45i64)?;
                match cue {
                    Some((epoch,at)) => {
                        let now=Instant::now();
                        probe.on_video_cue(epoch,played,rate,now.duration_since(started).as_millis() as i64,
                            now.duration_since(at).as_millis() as i64)?
                    }
                    None => None,
                }
            } else { probe.dispatch(played,rate,started.elapsed().as_millis() as i64) };
            if let Some((obsolete,target))=command {
                generation=probe.generation();
                let runs=AAudioStream_getXRunCount(sink.0);
                if runs<0 { return Err(-42); }
                prior_xruns+=i64::from(runs);
                // Close before repositioning. Neither queued audio nor an old
                // timestamp can be accepted by the next playback generation.
                if !output.take().ok_or(-19i64)?.stop_and_close() { return Err(-19); }
                for pts in [obsolete,target] {
                    if AMediaCodec_flush(codec.0)!=0 || AMediaExtractor_seekTo(extractor.0,pts,0)!=0 {
                        return Err(-43);
                    }
                }
                let (sink, burst, lead)=Output::open(rate,channels,streaming,trace)?;
                burst_frames=burst;
                lead_frames=lead;
                output=Some(sink);
                written=0;
                last_decoded_pts=-1;
                first_decoded_pts=None;
                input_ended=false;
                sink_started=false;
                trace.record("AAC",&format!("SEEK obsoleteUs={obsolete} targetUs={target}"));
            }
        }
        let mut info = Info::default();
        // Drain available PCM before an HTTP extractor calls into a blocking read.
        let ready = if streaming { AMediaCodec_dequeueOutputBuffer(codec.0, &mut info, 0) } else { -1 };
        let index = if ready != -1 {
            ready
        } else {
            queue_input(&mut input_ended, output.as_ref(), written)?;
            AMediaCodec_dequeueOutputBuffer(codec.0, &mut info, 2_000)
        };
        if index == -2 {
            let raw_format = AMediaCodec_getOutputFormat(codec.0);
            if raw_format.is_null() {
                return Err(-9);
            }
            let pcm = Format(raw_format);
            let prior_format=(rate,channels);
            let mut encoding = 2; // MediaFormat.ENCODING_PCM_16BIT is the default.
            AMediaFormat_getInt32(pcm.0, c"pcm-encoding".as_ptr(), &mut encoding);
            if encoding != 2 || !AMediaFormat_getInt32(pcm.0, c"sample-rate".as_ptr(), &mut rate)
                || !AMediaFormat_getInt32(pcm.0, c"channel-count".as_ptr(), &mut channels)
                || !(8_000..=48_000).contains(&rate) || !(1..=2).contains(&channels)
            {
                return Err(-10);
            }
            if output.is_some() {
                if seek.is_none() || prior_format!=(rate,channels) || written!=0 { return Err(-9); }
                continue;
            }
            let (sink, burst, lead) = Output::open(rate, channels, streaming, trace)?;
            burst_frames = burst;
            lead_frames = lead;
            output = Some(sink);
            continue;
        }
        if index < 0 {
            if index == -1 || index == -3 {
                continue;
            }
            return Err(-9);
        }
        if info.size > 0 && info.flags & 2 == 0 {
            let sink = output.as_ref().ok_or(-10i64)?;
            let mut capacity = 0;
            let buffer = AMediaCodec_getOutputBuffer(codec.0, index as usize, &mut capacity);
            let offset = usize::try_from(info.offset).map_err(|_| -14i64)?;
            let bytes = info.size as usize;
            let frame_bytes = channels as usize * 2;
            if buffer.is_null() || offset.checked_add(bytes).is_none_or(|end| end > capacity)
                || bytes % frame_bytes != 0 || bytes > 64_000
            {
                return Err(-14);
            }
            let frames = (bytes / frame_bytes) as i32;
            let skip=match seek.as_deref() {
                Some(probe) if first_decoded_pts.is_none() => probe.trim(info.pts,rate,frames)?,
                _ => 0,
            };
            if skip==frames {
                if AMediaCodec_releaseOutputBuffer(codec.0,index as usize,false)!=0 || info.flags&EOS!=0 {
                    return Err(-41);
                }
                continue;
            }
            let pts_origin = *first_decoded_pts.get_or_insert(info.pts+i64::from(skip)*1_000_000/i64::from(rate));
            if programme.is_some() && (info.pts - pts_origin - written * 1_000_000 / i64::from(rate)).abs() > 60_000 {
                return Err(-30);
            }
            let mut consumed = skip;
            while consumed < frames && !cancelled() && Instant::now() < deadline {
                let prefill = !sink_started;
                let result = AAudioStream_write(
                    sink.0, buffer.add(offset + consumed as usize * frame_bytes).cast(),
                    frames - consumed, if prefill { 0 } else { 20_000_000 },
                );
                if result < 0 || result > frames - consumed {
                    return Err(-15);
                }
                consumed += result;
                written += i64::from(result);
                let runs = AAudioStream_getXRunCount(sink.0);
                if samples.observe(started.elapsed().as_micros(), runs, false) {
                    let (presented, timestamp_ns) = sink.timestamp().unwrap_or((-1,-1));
                    trace.record("AAC", &format!("PCM ptsUs={} requested={} accepted={result} written={written} presented={presented} timestampNs={timestamp_ns} xruns={runs}",info.pts, frames-consumed+result));
                }
                if prefill && (result == 0 || written >= i64::from(lead_frames)) {
                    start_sink(sink,written,generation)?;
                    sink_started = true;
                }
                if publish(sink, pts_origin, rate, written,generation).is_some_and(|count| count > 0) {
                    let now=started.elapsed().as_millis() as i64;
                    if first_progress < 0 { first_progress=now; }
                    if let Some(probe)=seek.as_deref_mut() { probe.progressed(pts_origin,now)?; }
                }
            }
            if consumed != frames || info.pts < last_decoded_pts {
                return Err(-17);
            }
            last_decoded_pts = info.pts;
        }
        if AMediaCodec_releaseOutputBuffer(codec.0, index as usize, false) != 0 {
            return Err(-17);
        }
        if info.flags & EOS != 0 {
            let sink = output.as_ref().ok_or(-17i64)?;
            if !sink_started { start_sink(sink,written,generation)?; }
            trace.record("AAC",&format!("EOS written={written} xruns={}",AAudioStream_getXRunCount(sink.0)));
            // Keep the sink fed until its hardware timestamp crosses the last real frame.
            // A fixed silent tail can drain before a delayed timestamp arrives. Padding
            // never advances the programme clock and every xrun still counts.
            let silence = vec![0i16; (burst_frames * channels) as usize];
            let mut padding = 0i64;
            let mut played = 0;
            let drain_deadline = deadline.min(Instant::now() + Duration::from_secs(2));
            let pts_origin = first_decoded_pts.ok_or(-17i64)?;
            while !cancelled() && Instant::now() < drain_deadline {
                if let Some(frames) = publish(sink, pts_origin, rate, written,generation) {
                    played = played.max(frames).min(written);
                    if first_progress < 0 && played > 0 {
                        first_progress = started.elapsed().as_millis() as i64;
                    }
                    if played >= written {
                        break;
                    }
                }
                let result = AAudioStream_write(
                    sink.0, silence.as_ptr().cast(), burst_frames, 5_000_000,
                );
                if result < 0 || result > burst_frames {
                    return Err(-15);
                }
                padding += i64::from(result);
            }
            let xruns = AAudioStream_getXRunCount(sink.0);
            trace.record("AAC",&format!("DRAIN written={written} presented={played} padding={padding} xruns={xruns}"));
            let audio_closed = output.take().ok_or(-19i64)?.stop_and_close();
            let stopped = AMediaCodec_stop(codec.0);
            codec.1 = false;
            let deleted = AMediaCodec_delete(codec.0);
            codec.0 = ptr::null_mut();
            if !audio_closed || stopped != 0 || deleted != 0 {
                return Err(-19);
            }
            if http.as_ref().is_some_and(|source| source.1.failed.load(Ordering::Acquire)) { return Err(-27); }
            if seek.as_deref().is_some_and(|s| !s.complete() || xruns<0) { return Err(-44); }
            return Ok([0, written, played, i64::from(rate), i64::from(channels),
                prior_xruns+i64::from(xruns), first_progress, last_decoded_pts, codec.2]);
        }
    }
    Err(-18)
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_PlanA23ReplayProbeActivity_nativeProgrammeAudio(
    mut env: JNIEnv, _class: JClass, fd: jint, length: jlong, codec: JString, log_path: JString,
) -> jlongArray {
    let trace = Timeline::new();
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let name: String = env.get_string(&codec).map_err(|_| -20i64)?.into();
        let name = CString::new(name).map_err(|_| -20i64)?;
        unsafe { decode(fd, length, &name, None, None, &trace, None) }
    })).unwrap_or(Err(-21));
    let values = result.unwrap_or_else(|code| [code, 0, 0, 0, 0, -1, -1, -1, -1]);
    trace.record("AAC", &format!("STATUS {}",values[0]));
    if let Ok(path) = env.get_string(&log_path) { trace.flush(&String::from(path)); }
    match env.new_long_array(values.len() as jint) {
        Ok(array) if env.set_long_array_region(&array, 0, &values).is_ok() => array.into_raw(),
        _ => ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_PlanA23ReplayProbeActivity_nativeProgrammeSeek(
    mut env: JNIEnv, _class: JClass, fd: jint, length: jlong, codec: JString, log_path: JString, duration: jlong,
) -> jlongArray {
    let trace = Timeline::new();
    let mut values = [-1i64;13];
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let name: String = env.get_string(&codec).map_err(|_| -20i64)?.into();
        let name = CString::new(name).map_err(|_| -20i64)?;
        let mut seek=AudioSeek::new(duration)?;
        let receipt=unsafe { decode(fd,length,&name,None,None,&trace,Some(&mut seek)) };
        values[8..12].copy_from_slice(&seek.receipt);
        receipt
    })).unwrap_or(Err(-21));
    match result {
        Ok(row)=>{ values[..8].copy_from_slice(&row[..8]); values[12]=row[8]; },
        Err(code)=>values[0]=code,
    }
    trace.record("AAC",&format!("REBASE status={} steps={:?}",values[0],&values[8..12]));
    if let Ok(path) = env.get_string(&log_path) { trace.flush(&String::from(path)); }
    match env.new_long_array(values.len() as jint) {
        Ok(array) if env.set_long_array_region(&array, 0, &values).is_ok() => array.into_raw(),
        _=>ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grandvisor_PlanA23ReplayProbeActivity_nativeProgrammeAvV3(
    mut env: JNIEnv, _class: JClass, fd: jint, length: jlong, surface: JObject,
    video_codec: JString, audio_codec: JString, cutover_us: jlong, url: JString, log_path: JString, seek_duration: jlong,
    streaming: jni::sys::jboolean,
) -> jlongArray {
    let trace = Timeline::new();
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let video: String = env.get_string(&video_codec).map_err(|_| -20i64)?.into();
        let audio: String = env.get_string(&audio_codec).map_err(|_| -20i64)?.into();
        let video = CString::new(video).map_err(|_| -20i64)?;
        let audio = CString::new(audio).map_err(|_| -20i64)?;
        let loopback = if url.as_raw().is_null() { None } else {
            let value: String = env.get_string(&url).map_err(|_| -27i64)?.into();
            // The audio and video extractors share one bounded range cache.
            // Each extractor independently owns its callback lifetime.
            Some(HttpDataSource::reader(&value, length as usize)?)
        };
        let cutover = match cutover_us {
            -1 => None,
            1..=9_500_000 => Some(cutover_us),
            _ => return Err(-25),
        };
        let window = unsafe { ANativeWindow_fromSurface(env.get_raw(), surface.as_raw()) };
        if window.is_null() { return Err(-20); }
        let window = Window(window);
        let programme = ProgrammeClock { streaming: streaming != 0, ..Default::default() };
        let mut seek=AudioSeek::programme(seek_duration,cutover.is_some(),loopback.is_some(),programme.streaming)?;
        let script=seek.as_ref().map(|probe|SeekScript{
            cue:Some(programme.cue.clone()),applied:0,pending:None,elapsed_ms:[-1;2],first_pts_us:[-1;2],
            steps:probe.av_steps().map(|[trigger_us,obsolete,target_us]|SeekStep{
                trigger_us,superseded_us:Some(obsolete),target_us,
            }),
        });
        let (video, audio, observed, worst_skew) = std::thread::scope(|scope| {
            let audio_input = loopback.clone();
            let audio_task = scope.spawn(|| {
                let result = unsafe { decode(fd, length, &audio, Some(&programme), audio_input, &trace, seek.as_mut()) };
                if result.is_err() { programme.failed.store(true, Ordering::Release); }
                result
            });
            let stage = |message: &str| trace.record("VIDEO",message);
            let mut observed = 0;
            let mut worst_skew = 0;
            let mut pace = |video_pts| {
                // Wait until the codec has an actual picture before starting PCM.
                let epoch=programme.cue.lock().map_err(|_|-45i64)?.map_or(0,|cue|cue.0);
                let fresh=programme.ready_generation.swap(epoch+1,Ordering::AcqRel)!=epoch+1;
                let deadline = Instant::now() + Duration::from_secs(if fresh { 4 } else { 1 });
                while Instant::now() < deadline && !programme.failed.load(Ordering::Acquire) {
                    if let Some(audio_pts) = programme.time_us(epoch) {
                        if audio_pts >= video_pts {
                            observed += 1;
                            let skew = audio_pts - video_pts;
                            if observed == 1 || (skew > 20_000 && skew > worst_skew + 10_000) {
                                trace.record("VIDEO",&format!("CLOCK videoUs={video_pts} audioUs={audio_pts} skewUs={skew}"));
                            }
                            worst_skew = worst_skew.max(skew);
                            return Ok(());
                        }
                    }
                    std::thread::sleep(Duration::from_millis(2));
                }
                Err(-31)
            };
            let input = Input { fd, length, replay_sample: true, observe_resize: false, loopback };
            let video_result = unsafe { run(input, &window, &video, &stage, script, cutover, Some(&mut pace)) };
            if video_result.is_err() { programme.stopped.store(true, Ordering::Release); }
            let audio_result = audio_task.join().unwrap_or(Err(-21));
            (video_result, audio_result, observed, worst_skew)
        });
        trace.record("VIDEO", &format!("STATUS {}",video.as_ref().err().copied().unwrap_or(0)));
        trace.record("AAC", &format!("STATUS {}",audio.as_ref().err().copied().unwrap_or(0)));
        // A clock wait aborted by the audio worker must retain the worker's
        // own error. Preserve a real video failure when it cancelled the audio.
        if matches!(video, Err(-31)) && programme.failed.load(Ordering::Acquire) {
            if let Err(code) = &audio {
                if !matches!(*code, -18 | -29) { return Err(*code); }
            }
        }
        let video = video?;
        let audio = audio?;
        let pcm=seek.map_or([-1;4],|probe|probe.receipt);
        Ok([0, video[1], video[2], observed, worst_skew, audio[1], audio[2], audio[3],
            audio[4], audio[5], audio[6], audio[7], video[4], video[5], video[6], video[7],pcm[0],pcm[1],pcm[2],pcm[3],video[8],audio[8]])
    })).unwrap_or(Err(-21));
    let values = result.unwrap_or_else(|code| [code, -1, 0, 0, -1, 0, 0, 0, 0, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1]);
    if let Ok(path) = env.get_string(&log_path) { trace.flush(&String::from(path)); }
    match env.new_long_array(values.len() as jint) {
        Ok(array) if env.set_long_array_region(&array, 0, &values).is_ok() => array.into_raw(),
        _ => ptr::null_mut(),
    }
}
