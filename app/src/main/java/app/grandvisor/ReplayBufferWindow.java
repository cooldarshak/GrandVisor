package app.grandvisor;

import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.DiscardingTrackOutput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ForwardingTrackOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.mp4.Mp4Extractor;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.TreeMap;
import org.json.JSONException;
import org.json.JSONObject;

/** Isolated moving HTTP fault only. Count complete samples returned to the
 * client, before the decoder. Server writes, a requested range and cached
 * bytes in a transport are not evidence of delivery to the extractor. */
@androidx.annotation.OptIn(markerClass=UnstableApi.class)
final class ReplayBufferWindow {
    static final String SCOPE = "CONTIGUOUS_CLIENT_SAMPLE_HIGH_WATER_MINUS_CODEC_INPUT";
    record Index(long size, long start, long[] ends, long[] times) {}
    private final Index index;
    private final TreeMap<Long, Long> ranges = new TreeMap<>();
    private boolean invalid;
    private int count;
    private long highUs = -1, prefix = -1;
    private boolean frozen;

    ReplayBufferWindow(Index index) { this.index = index; }

    // Android MediaMuxer output is bounded, clear and single-track. Use
    // actual container offsets, including NAL length fields and B-frame order.
    // Do this once outside both measured arms. Reject fragmented/multi-mdat files.
    static Index inspect(File file, int samples) throws IOException {
        if (samples < 1 || samples > 1200) throw new IOException("Sample count");
        try (RandomAccessFile source = new RandomAccessFile(file, "r")) {
            long size = source.length(), start = -1, end = -1;
            if (size < 8 || size > 32_000_000L) throw new IOException("Clip size");
            int boxes = 0;
            for (long pos = 0; pos < size; ) {
                if (++boxes > 128) throw new IOException("Box count");
                source.seek(pos);
                long bytes = Integer.toUnsignedLong(source.readInt());
                int type = source.readInt();
                if (bytes == 1) bytes = source.readLong();
                else if (bytes == 0) bytes = size - pos;
                if (bytes < source.getFilePointer() - pos || bytes > size - pos)
                    throw new IOException("Invalid box");
                if (type == 0x6d646174) {
                    if (start >= 0) throw new IOException("Multiple data boxes");
                    start = source.getFilePointer();
                    end = pos + bytes;
                }
                pos += bytes;
            }
            if (start < 0 || end <= start) throw new IOException("Missing data box");
            Index index = new Index(size, start, new long[samples], new long[samples]);
            SampleOffsets output = new SampleOffsets(index, end);
            source.seek(0);
            Mp4Extractor extractor = new Mp4Extractor();
            PositionHolder seek = new PositionHolder();
            try {
                extractor.init(output);
                output.input = new DefaultExtractorInput(source::read, 0, size);
                for (int i = 0; i < samples * 3 + 100; i++) {
                    int result = extractor.read(output.input, seek);
                    if (result == Extractor.RESULT_END_OF_INPUT) {
                        if (output.count != samples) throw new IOException("Sample count mismatch");
                        return index;
                    }
                    if (result == Extractor.RESULT_SEEK) {
                        if (seek.position < 0 || seek.position > size) throw new IOException("Bad seek");
                        source.seek(seek.position);
                        output.input = new DefaultExtractorInput(source::read, seek.position, size);
                    }
                }
                throw new IOException("Index read limit");
            } finally { extractor.release(); }
        }
    }

    private static final class SampleOffsets implements ExtractorOutput {
        final Index index;
        final long end;
        DefaultExtractorInput input;
        boolean opened;
        int count;
        SampleOffsets(Index index, long end) { this.index = index; this.end = end; }
        @Override public void endTracks() {}
        @Override public void seekMap(SeekMap map) {}
        @Override public TrackOutput track(int id, int type) {
            if (opened || type != C.TRACK_TYPE_VIDEO) throw new IllegalArgumentException("Expected one video");
            opened = true;
            return new ForwardingTrackOutput(new DiscardingTrackOutput()) {
                @Override public void sampleMetadata(long timeUs, int flags, int size, int offset, CryptoData crypto) {
                    long at = input.getPosition();
                    if (crypto != null || size <= 0 || offset != 0 || timeUs < 0 || timeUs > 10_000_000L ||
                        count >= index.ends.length || at > end ||
                        at <= (count == 0 ? index.start : index.ends[count-1]))
                        throw new IllegalArgumentException("Invalid sample");
                    index.ends[count] = at;
                    index.times[count++] = timeUs;
                }
            };
        }
    }

    // Range requests can repeat or arrive out of order. Merge overlaps
    // without filling a missing byte or counting retransmitted data twice.
    synchronized void returned(long offset, int bytes) {
        if (frozen || invalid || bytes == 0) return;
        if (offset < 0 || bytes < 0 || offset > index.size - bytes) { invalid = true; return; }
        long end = offset + bytes;
        var previous = ranges.floorEntry(offset);
        if (previous != null && previous.getValue() >= offset) {
            offset = previous.getKey();
            end = Math.max(end, previous.getValue());
            ranges.remove(offset);
        }
        for (var next = ranges.ceilingEntry(offset); next != null && next.getKey() <= end;
                next = ranges.ceilingEntry(offset)) {
            end = Math.max(end, next.getValue());
            ranges.remove(next.getKey());
        }
        if (ranges.size() >= 128) { invalid = true; return; }
        ranges.put(offset, end);
    }

    long payloadStart() { return index.start; }

    // The custom AMediaDataSource reports the exclusive end of successful
    // reads. A descriptor reader must have no custom range, and vice versa.
    synchronized void freezeNative(long end) {
        if (frozen) return;
        if (end != -1) {
            if (!ranges.isEmpty() || end <= index.start || end > index.size) invalid = true;
            else returned(index.start, (int)(end-index.start));
        }
        freeze();
    }

    synchronized void freeze() {
        if (frozen) return;
        frozen = true;
        var first = ranges.floorEntry(index.start);
        if (invalid || first == null) return;
        prefix = first.getValue();
        while (count < index.ends.length && index.ends[count] <= prefix)
            highUs = Math.max(highUs, index.times[count++]);
    }

    synchronized void write(JSONObject row) throws JSONException {
        if (!frozen || highUs < 0 || count == 0) return;
        row.put("httpClientSamples", count).put("httpClientPrefixEnd", prefix)
            .put("httpClientLastSampleEnd", index.ends[count-1])
            .put("httpClientHighUs", highUs - index.times[0]).put("httpClientScope", SCOPE);
    }

    // The private loopback origin honours ranges. Each listener belongs to a
    // single DataSource and resets its offset on every open.
    TransferListener listener() {
        return new TransferListener() {
            long next;
            @Override public void onTransferInitializing(DataSource source, DataSpec spec, boolean network) {}
            @Override public void onTransferStart(DataSource source, DataSpec spec, boolean network) { next = spec.position; }
            @Override public void onBytesTransferred(DataSource source, DataSpec spec, boolean network, int bytes) {
                returned(next, bytes);
                next += bytes;
            }
            @Override public void onTransferEnd(DataSource source, DataSpec spec, boolean network) {}
        };
    }
}
