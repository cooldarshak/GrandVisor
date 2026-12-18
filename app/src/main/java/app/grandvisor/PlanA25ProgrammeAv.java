package app.grandvisor;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.SystemClock;
import android.view.Surface;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.ForwardingAudioSink;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Same clear HEVC and programme AAC on both engines, in one bounded media item. */
@androidx.annotation.OptIn(markerClass=UnstableApi.class)
final class PlanA25ProgrammeAv {
    private static final String AUDIO = "audio/mp4a-latm";
    private static final String VIDEO = "video/hevc";
    private static final int MAX_BYTES = ReplayProbeWindow.SEQUENCE_BYTES;

    record Fixture(int frames, long videoEndUs, long audioStartsUs, long audioEndsUs) {}

    private PlanA25ProgrammeAv() {}

    static Fixture mux(File videoFile, File audioFile, File output, long programmeOffsetUs) throws IOException {
        if (!videoFile.isFile() || !audioFile.isFile() || videoFile.length() + audioFile.length() > MAX_BYTES
            || programmeOffsetUs < -10_000_000L || programmeOffsetUs > 0)
            throw new IOException("Programme A/V fixture unavailable");
        MediaExtractor video = new MediaExtractor();
        MediaExtractor audio = new MediaExtractor();
        try {
            MediaFormat videoFormat = track(video, videoFile, VIDEO);
            MediaFormat audioFormat = track(audio, audioFile, AUDIO);
            long videoOriginUs = video.getSampleTime();
            long audioOriginUs = audio.getSampleTime();
            long videoDurationUs = videoFormat.getLong(MediaFormat.KEY_DURATION);
            long audioLimitUs = Math.min(10_000_000L, videoDurationUs + 150_000L);
            if (videoOriginUs < 0 || audioOriginUs < 0 || videoDurationUs < 500_000L || videoDurationUs > 10_000_000L)
                throw new IOException("Invalid programme A/V timeline");
            while (audio.getSampleTime() >= 0 &&
                samplePts(audio, audioOriginUs, programmeOffsetUs) < 0 && audio.advance()) { }
            long audioFirstUs = samplePts(audio, audioOriginUs, programmeOffsetUs);
            if (audioFirstUs < 0 || audioFirstUs > 60_000L) throw new IOException("Programme audio start outside first frame window");
            if ((video.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) == 0) throw new IOException("Video needs a sync frame");

            MediaMuxer mux = new MediaMuxer(output.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            boolean started = false;
            try {
                int videoTrack = mux.addTrack(videoFormat);
                int audioTrack = mux.addTrack(audioFormat);
                mux.start();
                started = true;
                int videoFrames = 0;
                int audioFrames = 0;
                long lastVideo = -1;
                long lastAudio = -1;
                ByteBuffer buffer = ByteBuffer.allocateDirect(8_000_000);
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                while (true) {
                    long v = samplePts(video, videoOriginUs, 0);
                    long a = samplePts(audio, audioOriginUs, programmeOffsetUs);
                    if (v < 0 && (a < 0 || a > audioLimitUs)) break;
                    if (v >= 0 && (a < 0 || a > audioLimitUs || v <= a)) {
                        writeSample(video, mux, videoTrack, v, buffer, info);
                        lastVideo = Math.max(lastVideo, v);
                        if (++videoFrames > 1200) throw new IOException("Too many video samples");
                        video.advance();
                    } else {
                        writeSample(audio, mux, audioTrack, a, buffer, info);
                        lastAudio = Math.max(lastAudio, a);
                        if (++audioFrames > 1200) throw new IOException("Too many audio samples");
                        audio.advance();
                    }
                    if (output.length() > MAX_BYTES) throw new IOException("Programme A/V fixture exceeds budget");
                }
                mux.stop();
                started = false;
                if (!PlanA25PlayerComparison.avFixtureCovered(videoFrames, audioFrames, lastVideo, audioFirstUs, lastAudio)
                    || output.length() > MAX_BYTES) throw new IOException("Programme audio does not cover the video sample");
                return new Fixture(videoFrames, lastVideo, audioFirstUs, lastAudio);
            } finally {
                if (started) try { mux.stop(); } catch (IllegalStateException ignored) {}
                mux.release();
            }
        } finally {
            video.release();
            audio.release();
        }
    }

    private static MediaFormat track(MediaExtractor ex, File file, String mime) throws IOException {
        ex.setDataSource(file.getAbsolutePath());
        if (ex.getTrackCount() != 1) throw new IOException("One track per source required");
        MediaFormat format = ex.getTrackFormat(0);
        if (!mime.equals(format.getString(MediaFormat.KEY_MIME)) || format.containsKey("drm-init-data"))
            throw new IOException("Clear programme track required");
        ex.selectTrack(0);
        return format;
    }

    private static long samplePts(MediaExtractor ex, long origin, long offset) {
        long pts = ex.getSampleTime();
        return pts < 0 ? -1 : pts - origin + offset;
    }

    private static void writeSample(MediaExtractor ex, MediaMuxer mux, int track, long ptsUs,
                                    ByteBuffer data, MediaCodec.BufferInfo info) throws IOException {
        int flags = ex.getSampleFlags();
        if (ptsUs < 0 || ptsUs > 10_000_000L ||
            (flags & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0 || ex.getSampleSize() > data.capacity())
            throw new IOException("Invalid programme sample");
        data.clear();
        int bytes = ex.readSampleData(data, 0);
        if (bytes <= 0 || bytes > data.capacity()) throw new IOException("Programme sample missing");
        info.set(0, bytes, ptsUs, (flags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
        mux.writeSampleData(track, data, info);
    }

    static JSONObject media3(PlanA23ReplayProbeActivity activity, Surface surface, android.net.Uri input,
                             String videoCodec, String audioCodec, long startedAtMs, long cutoverUs,
                             long[] cutReceipt, ProgrammeSeekTrace seek) throws Exception {
        CountDownLatch ended = new CountDownLatch(1);
        class Observation {
            volatile AudioSink sink;
            volatile long streamOffsetUs = androidx.media3.common.C.TIME_UNSET;
            String video = "", audio = "";
            int videoStarts, audioStarts, sampleRate, channels;
            long firstSinkMs = -1, underruns;
            long timedVideoFrames, worstSkewUs;
            long lastOldReleaseNs = -1;
            boolean pcmSink;
            PlaybackException failure;
        }
        Observation evidence = new Observation();
        ExoPlayer player = activity.onMain(() -> {
            DefaultRenderersFactory factory = new DefaultRenderersFactory(activity) {
                @Override protected androidx.media3.exoplayer.mediacodec.MediaCodecAdapter.Factory getCodecAdapterFactory() {
                    var adapters = super.getCodecAdapterFactory();
                    if (seek == null) return adapters;
                    var videoAdapters = new DecoderQueueWindow(seek.textures).wrap(adapters);
                    return configuration -> VIDEO.equals(configuration.format.sampleMimeType)
                        ? videoAdapters.createAdapter(configuration) : adapters.createAdapter(configuration);
                }
                @Override protected AudioSink buildAudioSink(Context context, boolean floatOutput, boolean trackParams) {
                    AudioSink sink = super.buildAudioSink(context, false, false);
                    if (sink == null) return null;
                    evidence.sink = sink;
                    return new ForwardingAudioSink(sink) {
                        @Override public void setOutputStreamOffsetUs(long offsetUs) {
                            super.setOutputStreamOffsetUs(offsetUs);
                            evidence.streamOffsetUs = offsetUs;
                        }
                        @Override public void flush() {
                            super.flush();
                            if (seek!=null) seek.flush();
                        }
                        @Override public boolean handleBuffer(ByteBuffer data,long pts,int count)
                                throws AudioSink.InitializationException,AudioSink.WriteException {
                            int before=data.position();
                            boolean accepted=super.handleBuffer(data,pts,count);
                            if (seek!=null && data.position()>before)
                                seek.accepted(PlanA25PlayerComparison.audioStreamUs(pts,evidence.streamOffsetUs));
                            return accepted;
                        }
                        @Override public long getCurrentPositionUs(boolean ended) {
                            long position=super.getCurrentPositionUs(ended);
                            if (seek!=null) seek.position(PlanA25PlayerComparison.audioStreamUs(position,evidence.streamOffsetUs),
                                SystemClock.elapsedRealtime());
                            return position;
                        }
                    };
                }
            };
            factory.setMediaCodecSelector((mime, secure, tunneling) -> {
                String name = VIDEO.equals(mime) ? videoCodec : AUDIO.equals(mime) ? audioCodec : null;
                ArrayList<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> matches = new ArrayList<>();
                if (name != null && !secure && !tunneling) {
                    for (var info : MediaCodecSelector.DEFAULT.getDecoderInfos(mime, false, false))
                        if (info.name.equals(name)) matches.add(info);
                }
                return matches;
            });
            ExoPlayer playback = new ExoPlayer.Builder(activity, factory).build();
            try {
                playback.addAnalyticsListener(new AnalyticsListener() {
                    @Override public void onVideoDecoderInitialized(EventTime time, String codec, long at, long took) {
                        evidence.video = codec;
                        evidence.videoStarts++;
                    }

                    @Override public void onAudioDecoderInitialized(EventTime time, String codec, long at, long took) {
                        evidence.audio = codec;
                        evidence.audioStarts++;
                    }

                    @Override public void onAudioInputFormatChanged(EventTime time, androidx.media3.common.Format format,
                        androidx.media3.exoplayer.DecoderReuseEvaluation evaluation) {
                        evidence.sampleRate = format.sampleRate;
                        evidence.channels = format.channelCount;
                    }

                    @Override public void onAudioTrackInitialized(EventTime time, AudioSink.AudioTrackConfig config) {
                        evidence.pcmSink = config.encoding == androidx.media3.common.C.ENCODING_PCM_16BIT &&
                            !config.offload && !config.tunneling;
                    }

                    @Override public void onAudioPositionAdvancing(EventTime time, long audioStart) {
                        if (evidence.firstSinkMs < 0) evidence.firstSinkMs = time.realtimeMs - startedAtMs;
                    }

                    @Override public void onAudioUnderrun(EventTime time, int size, long bufferedMs, long elapsedMs) {
                        evidence.underruns++;
                    }
                });
                playback.setVideoFrameMetadataListener((ptsUs, releaseNs, format, mediaFormat) -> {
                    if (seek!=null) {
                        seek.textures.scheduled(releaseNs,ptsUs);
                        seek.video(ptsUs,SystemClock.elapsedRealtime());
                    }
                    if (cutoverUs >= 0 && ptsUs < cutoverUs) {
                        cutReceipt[0] = ptsUs;
                        evidence.lastOldReleaseNs = System.nanoTime();
                    } else if (cutoverUs >= 0 && cutReceipt[1] < 0 && evidence.lastOldReleaseNs >= 0) {
                        cutReceipt[1] = ptsUs;
                        cutReceipt[2] = (System.nanoTime() - evidence.lastOldReleaseNs) / 1000L;
                        cutReceipt[3] = SystemClock.elapsedRealtime() - startedAtMs;
                    }
                    AudioSink sink = evidence.sink;
                    if (sink == null) return;
                    long offsetUs = evidence.streamOffsetUs;
                    if (offsetUs == androidx.media3.common.C.TIME_UNSET) return;
                    long rendererUs = sink.getCurrentPositionUs(false);
                    if (rendererUs == AudioSink.CURRENT_POSITION_NOT_SET || rendererUs < offsetUs ||
                            evidence.streamOffsetUs != offsetUs) return;
                    long audioUs = PlanA25PlayerComparison.audioStreamUs(rendererUs, offsetUs);
                    if (audioUs < 0L) return;
                    long leadUs = (releaseNs - System.nanoTime()) / 1000L;
                    if (leadUs < -20_000L || leadUs > 120_000L) return;
                    evidence.timedVideoFrames++;
                    evidence.worstSkewUs = Math.max(evidence.worstSkewUs, Math.abs(audioUs + leadUs - ptsUs));
                });
                playback.addListener(new Player.Listener() {
                    @Override public void onPlaybackStateChanged(int state) { if (state == Player.STATE_ENDED) ended.countDown(); }
                    @Override public void onPlayerError(PlaybackException error) { evidence.failure = error; ended.countDown(); }
                });
                playback.setVideoSurface(surface);
                playback.setMediaItem(MediaItem.fromUri(input));
                playback.prepare();
                playback.play();
                return playback;
            } catch (RuntimeException error) {
                playback.release();
                throw error;
            }
        });
        try {
            long stopAt=SystemClock.elapsedRealtime()+18_000;
            while (seek!=null && !seek.complete() && SystemClock.elapsedRealtime()<stopAt &&
                    !ended.await(10,TimeUnit.MILLISECONDS)) {
                activity.onMain(()->{
                    if (player.getPlaybackState()!=Player.STATE_ENDED) {
                        long target=seek.dispatch(SystemClock.elapsedRealtime());
                        if (target>=0) {
                            player.seekTo(seek.obsolete()/1000);
                            player.seekTo(target/1000);
                        }
                    }
                    return null;
                });
            }
            boolean terminal = ended.await(Math.max(0,stopAt-SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS);
            return activity.onMain(() -> {
                var counters = player.getVideoDecoderCounters();
                if (counters != null) counters.ensureUpdated();
                return new JSONObject().put("codecActual", evidence.video).put("audioCodecActual", evidence.audio)
                    .put("videoDecoderInitializations", evidence.videoStarts).put("audioDecoderInitializations", evidence.audioStarts)
                    .put("sampleRate", evidence.sampleRate).put("channels", evidence.channels)
                    .put("decodedFrames", counters == null ? -1 : counters.renderedOutputBufferCount)
                    .put("audioStreamOffsetUs", evidence.streamOffsetUs)
                    .put("clockedFrames", evidence.timedVideoFrames).put("worstVideoToAudioSkewUs", evidence.worstSkewUs)
                    .put("firstSinkProgressMs", evidence.firstSinkMs).put("sinkUnderruns", evidence.underruns)
                    .put("pcmSink", evidence.pcmSink)
                    .put("ended", terminal && player.getPlaybackState() == Player.STATE_ENDED)
                    .put("reason", evidence.failure != null ? evidence.failure.getErrorCodeName() :
                        terminal ? JSONObject.NULL : "PROGRAMME_AV_TIMEOUT")
                    .put("syncEvidence", "MEDIA3_AUDIO_SINK_AND_VIDEO_RELEASE_CLOCKS");
            });
        } finally {
            activity.onMain(() -> { player.release(); return null; });
        }
    }
}
