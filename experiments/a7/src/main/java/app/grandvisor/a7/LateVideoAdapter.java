package app.grandvisor.a7;

import android.media.MediaCodec;
import android.os.Trace;
import androidx.media3.exoplayer.mediacodec.ForwardingMediaCodecAdapter;
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter;
import java.nio.ByteBuffer;
import static app.grandvisor.a7.PreviewStage.check;

/**
 * Only for the verified, clear, closed-group A7 fixtures. Keep the regular extractor
 * and independent PCM reserve. Make a single, irreversible selection for each group
 * just before the actual codec input. Never edit a buffer owned by the decoder.
 */
final class LateVideoAdapter extends ForwardingMediaCodecAdapter {
    private final PreviewSource source;
    private long originUs;
    private String selected;
    private int index = -1;
    private ByteBuffer input;
    private long waitStartNs;

    LateVideoAdapter(MediaCodecAdapter codec, PreviewSource source) {
        super(codec);
        this.source = source;
    }

    @Override public int dequeueInputBufferIndex() {
        int next = source.queued + 1;
        // A progressively delivered group may have more pictures in flight.
        // Never cross to another stream mid-group. The cell watchdog counts
        // a failed transfer instead of submitting an incomplete picture.
        if (source.late && selected!=null && next%source.interval!=0 &&
                source.packet(selected,next)==null) return MediaCodec.INFO_TRY_AGAIN_LATER;
        // Only defer the entry itself. Never sleep on the playback thread or
        // gate audio. A stalled clock, stall recovery, or recent pressure disables it.
        // Give only a pending delivery more time. Return to the original
        // reserve immediately on arrival, pressure, expiry or non-entry input.
        boolean pending=source.awaitingPackets && next==source.measureEntry;
        long reserveUs=pending ? 40_000L : 145_000L;
        if (source.late && next > 0 && next % source.interval == 0 && !source.pressure
                && next * PreviewSource.STEP > source.clock + reserveUs) {
            long now = System.nanoTime();
            if (waitStartNs == 0) waitStartNs = now;
            if (now - waitStartNs < (pending ? 280_000_000L : 145_000_000L)) return MediaCodec.INFO_TRY_AGAIN_LATER;
        }
        return super.dequeueInputBufferIndex();
    }

    @Override public ByteBuffer getInputBuffer(int i) {
        index = i;
        input = super.getInputBuffer(i);
        return input;
    }

    @Override public void flush() {
        if (source.queued >= 0 && !source.stopped) source.flushes++;
        index = -1;
        input = null;
        super.flush();
    }

    @Override public void queueInputBuffer(int i, int offset, int size, long pts, int flags) {
        if (size == 0 || (flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
            super.queueInputBuffer(i,offset,size,pts,flags);
            return;
        }
        int n = source.queued + 1;
        if (n == 0) originUs = pts;
        check(pts - originUs == n * PreviewSource.STEP, "nonconsecutive codec input");
        if (source.late) {
            check(input != null && index == i && offset == 0, "codec input ownership");
            if (n % source.interval == 0) {
                String desired = source.next;
                if (n==source.measureEntry) {
                    source.decisionPressure=source.pressure;
                    source.leadAtDecision=n*PreviewSource.STEP-source.clock;
                    source.decidedAt=PreviewScreen.us();
                }
                if (!desired.equals(selected)) {
                    selected = desired;
                    source.cut = n;
                    Trace.setCounter("A7 selected entry", n);
                }
            }
            byte[] packet = source.packet(selected,n);
            check(packet.length <= input.capacity(), "insufficient input capacity");
            input.clear();
            input.put(packet);
            input.flip();
            size = packet.length;
        }
        input = null;
        index = -1;
        waitStartNs = 0;
        super.queueInputBuffer(i,offset,size,pts,flags);
        source.queued = n;
        source.codecBytes += size;
    }
}
