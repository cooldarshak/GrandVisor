package app.grandvisor.tiled;

import androidx.annotation.Keep;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.lang.ref.PhantomReference;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Synchronous, bounded processing on caller-owned primitive storage.
 * Completed archive timestamps may use the separately bounded, immutable
 * Rust store; live histories and result scratch remain caller-owned.
 */
@Keep
public final class NativeHotPath {
    private NativeHotPath() {}
    private static volatile boolean loadAttempted;
    private static volatile boolean available;

    public static boolean available() {
        return loadAttempted ? available : loadOnce();
    }

    /** Diagnostic-only endpoint, no extra calls on default hot paths. */
    public static long beginA3BoundaryProbe(){
        if(!available())return 0;
        try{return nativeA3BoundaryProbeBegin();}catch(LinkageError|RuntimeException unavailable){return 0;}
    }
    public static long[] finishA3BoundaryProbe(long token){
        if(token<=0)return null;
        long[] out=new long[82];
        try{return nativeA3BoundaryProbeFinish(token,out)==1?out:null;}
        catch(LinkageError|RuntimeException unavailable){return null;}
    }
    private static native long nativeA3BoundaryProbeBegin();
    private static native int nativeA3BoundaryProbeFinish(long token,long[] out);

    private static synchronized boolean loadOnce() {
        if (!loadAttempted) {
            try {
                NativeStitchingEngine.ensureLibraryLoaded();
                available = NativeStitchingEngine.isLibraryReady();
            } catch (LinkageError | RuntimeException unavailable) {
                available = false;
            } finally { loadAttempted = true; }
        }
        return available;
    }
    public static boolean samplePositions(long[][] times, float[][] x, float[][] y, int[] counts,
                                          long now, long[] state, float[] xy, int[] active) {
        if (!available()) return false;
        return samplePositionsWithCompactTimes(times,x,y,counts,null,now,state,xy,active);
    }
    public static boolean samplePositionsWithCompactTimes(long[][] times, float[][] x, float[][] y,
            int[] counts, long[] handles, long now, long[] state, float[] xy, int[] active) {
        return samplePositionsPacked(times,x,y,counts,handles,null,now,state,xy,active);
    }
    public static boolean samplePositionsPacked(long[][] times, float[][] x, float[][] y,
            int[] counts, long[] timeHandles, long[] positionHandles, long now, long[] state, float[] xy, int[] active) {
        if (!available()) return false;
        try { return nativeSamplePositionsPacked(times,x,y,counts,timeHandles,positionHandles,now,state,xy,active)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    public static boolean floorIndices(long[][] times, int[] counts, long now, int[] indices) {
        return floorIndicesWithCompactTimes(times,counts,null,now,indices);
    }
    public static boolean floorIndicesWithCompactTimes(long[][] times, int[] counts, long[] handles,
            long now, int[] indices) {
        if (!available()) return false;
        try { return nativeFloorIndices(times,counts,handles,now,indices)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }

    /** Exact common floor validity: [inclusive lower, exclusive upper,
     * upperAbsent]. An actual Long.MAX_VALUE timestamp is not an absent upper.
     * Indices and validity are valid only on a successful return. */
    public static boolean floorIndicesWithCompactWindow(long[][] times, int[] counts,
            long[] handles, long now, int[] indices, long[] validity) {
        if (!available() || validity.length != 3) return false;
        try { return nativeFloorIndicesWithWindow(times,counts,handles,now,indices,validity)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }

    /** Immutable compact history roster with native-owned floor search hints. */
    public static final class FloorSampler implements AutoCloseable {
        private long handle;
        private CompactRef ref;
        private FloorSampler(long handle){this.handle=handle;}
        public synchronized boolean sample(long now,int[] indices,long[] validity){
            if(handle==0)return false;
            try{return nativeSampleBoundFloor(handle,now,indices,validity)==1;}
            catch(LinkageError|RuntimeException failed){return false;}
            finally{Reference.reachabilityFence(this);}
        }
        @Override public synchronized void close(){
            if(handle==0)return;
            long token=handle;handle=0;
            try{nativeReleaseFloorSampler(token);}
            catch(LinkageError|RuntimeException ignored){}
            finally{if(ref!=null){compactRefs.remove(ref);ref.retained=null;ref.clear();ref=null;}}
        }
    }
    public static FloorSampler bindFloorSampler(long[] handles,int[] counts,Object owner){
        if(owner==null||!available())return null;
        long handle=0;boolean registered=false;
        try{
            handle=nativeBindFloorSampler(handles,counts);
            if(handle<=0)return null;
            FloorSampler sampler=new FloorSampler(handle);
            ensureCompactReaper();
            sampler.ref=new CompactRef(sampler,handle,owner,2);
            compactRefs.add(sampler.ref);registered=true;return sampler;
        }catch(LinkageError|RuntimeException failed){return null;}
        finally{
            if(!registered&&handle>0)try{nativeReleaseFloorSampler(handle);}catch(LinkageError|RuntimeException ignored){}
            Reference.reachabilityFence(owner);
        }
    }
    private static native long nativeBindFloorSampler(long[] handles,int[] counts);
    private static native int nativeSampleBoundFloor(long handle,long now,int[] indices,long[] validity);
    private static native void nativeReleaseFloorSampler(long handle);

    /** Scoped native binding for fully packed immutable position histories.
     * The retaining graph MUST contain the original CompactTimes and
     * CompactCoordinates owners, not this sampler or a mutable UI owner. */
    public static final class PositionSampler implements AutoCloseable {
        private long handle;
        private CompactRef ref;
        private PositionSampler(long handle) { this.handle=handle; }
        public synchronized boolean sample(long now,long[] state,float[] xy,int[] active) {
            if (handle==0) return false;
            try { return nativeSampleBoundPositions(handle,now,state,xy,active)==1; }
            catch (LinkageError | RuntimeException failed) { return false; }
            finally { Reference.reachabilityFence(this); }
        }
        public synchronized boolean samplePrediction(long now,long stepMs,int steps,float[] xy,int[] active){
            if(handle==0)return false;
            try{return nativeSampleBoundPrediction(handle,now,stepMs,steps,xy,active)==1;}
            catch(LinkageError|RuntimeException failed){return false;}
            finally{Reference.reachabilityFence(this);}
        }
        /** One native frame samples compact histories and applies the retained
         * map pose owner. Kotlin receives both raw draw coordinates and the
         * projected output for the current indexed roster. */
        public synchronized boolean sampleMapPose(long pose,long now,long epoch,float lag,
                long[] state,int[] slots,int[] poseEligible,float[] xy,int[] active,float[] projected) {
            if(handle==0)return false;
            try { return nativeSampleBoundMapPose(handle,pose,now,epoch,lag,state,slots,poseEligible,xy,active,projected)==1; }
            catch(LinkageError|RuntimeException failed){return false;}
            finally { Reference.reachabilityFence(this); }
        }
        @Override public synchronized void close() {
            if(handle==0)return;
            long token=handle;handle=0;
            try { nativeReleasePositionSampler(token); }
            catch (LinkageError | RuntimeException ignored) {}
            finally {
                if(ref!=null){
                    compactRefs.remove(ref);ref.retained=null;ref.clear();ref=null;
                }
            }
        }
    }
    public static PositionSampler bindPositionSampler(long[] timesHandles,long[] coordinateHandles,
            int[] counts,Object owner) {
        if(owner==null||!available())return null;
        long handle=0;boolean registered=false;
        try {
            handle=nativeBindPositionSampler(timesHandles,coordinateHandles,counts);
            if(handle<=0)return null;
            PositionSampler sampler=new PositionSampler(handle);
            ensureCompactReaper();
            sampler.ref=new CompactRef(sampler,handle,owner,1);
            compactRefs.add(sampler.ref);
            registered=true;
            return sampler;
        }catch(LinkageError | RuntimeException failed){return null;}
        finally {
            if(!registered&&handle>0) {
                try { nativeReleasePositionSampler(handle); }
                catch(LinkageError|RuntimeException ignored){}
            }
            Reference.reachabilityFence(owner);
        }
    }
    private static native long nativeBindPositionSampler(long[] times,long[] coordinates,int[] counts);
    private static native int nativeSampleBoundPositions(long handle,long now,long[] state,float[] xy,int[] active);
    private static native int nativeSampleBoundPrediction(long handle,long now,long stepMs,int steps,float[] xy,int[] active);
    private static native int nativeSampleBoundMapPose(long handle,long pose,long now,long epoch,float lag,
            long[] state,int[] slots,int[] poseEligible,float[] xy,int[] active,float[] projected);
    private static native void nativeReleasePositionSampler(long handle);
    private static native int nativeFloorIndicesWithWindow(long[][] times,int[] counts,long[] handles,long now,int[] indices,long[] validity);

    /** Immutable view of Rust-owned memory. No raw buffer escapes this holder.
     * The reference queue retires only the final shared owner, not an individual
     * map/tower sampler or a previous replay publication. */
    public static final class CompactTimes {
        private final long handle;
        private final ByteBuffer data;
        private final int count;
        private final CompactTimes[] parents;
        private final int[] starts;
        private final int[] ends;
        private CompactTimes(long handle, ByteBuffer data, int count) {
            this.handle = handle;
            this.data = data.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);
            this.count = count;
            parents = null; starts = null; ends = null;
        }
        private CompactTimes(long handle, CompactTimes[] parents, int[] starts, int[] ends, int count) {
            this.handle = handle; this.count = count; this.data = null;
            this.parents = parents; this.starts = starts; this.ends = ends;
        }
        public long handle() { return handle; }
        public int count() { return count; }
        /** Compare a hash candidate exactly, scanning each packed span once. */
        public boolean matches(long[] values, int length) {
            if (length != count || length > values.length) return false;
            try {
                if (data != null) return matchesBlock(values, 0, 0, length);
                int first = 0;
                for (int i = 0; i < parents.length; i++) {
                    if (!parents[i].matchesBlock(values, first, starts[i], ends[i] - first)) return false;
                    first = ends[i];
                }
                return true;
            } finally {
                Reference.reachabilityFence(this);
            }
        }

        private boolean matchesBlock(long[] values, int offset, int start, int length) {
            long base = data.getLong(0);
            int cursor = 8 + start * Integer.BYTES;
            for (int i = 0; i < length; i++, cursor += Integer.BYTES) {
                if (base + Integer.toUnsignedLong(data.getInt(cursor)) != values[offset + i]) return false;
            }
            return true;
        }
        public long at(int index) {
            if (index < 0 || index >= count) throw new IndexOutOfBoundsException();
            try {
                if (data != null) return data.getLong(0) + Integer.toUnsignedLong(data.getInt(8 + index * 4));
                int low = 0, high = ends.length;
                while (low < high) {
                    int mid = (low + high) >>> 1;
                    if (ends[mid] <= index) low = mid + 1; else high = mid;
                }
                int base = low == 0 ? 0 : ends[low - 1];
                return parents[low].at(starts[low] + index - base);
            } finally { Reference.reachabilityFence(this); }
        }
    }
    private static final ReferenceQueue<Object> compactQueue = new ReferenceQueue<>();
    private static final Set<CompactRef> compactRefs = ConcurrentHashMap.newKeySet();
    private static boolean compactReaperStarted;
    private static final class CompactRef extends PhantomReference<Object> {
        final long token;
        final int bindingKind;
        // Keep direct parent owners reachable until native window retirement,
        // not merely until its Java referent is enqueued. Registry bytes thus
        // cannot stop accounting a backing while an alias still owns it.
        Object retained;
        CompactRef(Object value, long handle) { this(value, handle, null); }
        CompactRef(Object value, long handle, Object retained) {
            this(value,handle,retained,0);
        }
        CompactRef(Object value,long handle,Object retained,int bindingKind) {
            super(value, compactQueue); token = handle; this.retained = retained;
            this.bindingKind=bindingKind;
        }
    }
    private static synchronized void ensureCompactReaper() {
        if (compactReaperStarted) return;
        Thread worker = new Thread(() -> {
            for (;;) {
                try {
                    CompactRef ref = (CompactRef) compactQueue.remove();
                    try { if(ref.bindingKind==1) nativeReleasePositionSampler(ref.token); else if(ref.bindingKind==2) nativeReleaseFloorSampler(ref.token); else if(ref.bindingKind==3) nativeCircuitOwnerClose(ref.token); else nativeReleaseCompactTimes(ref.token); }
                    catch (LinkageError | RuntimeException unavailable) { /* process teardown */ }
                    finally { compactRefs.remove(ref); ref.retained = null; ref.clear(); }
                } catch (InterruptedException ignored) { /* process lifetime owner */ }
            }
        }, "PitwallCompactTimingReaper");
        worker.setDaemon(true);
        worker.start();
        compactReaperStarted = true;
    }
    public static CompactTimes compactTimes(long[] source, int count) {
        return count < 64 ? null : compactTimesBlock(source, count);
    }
    /** Small immutable tail allowed only by rolling-history publication. */
    public static CompactTimes compactTimesBlock(long[] source, int count) {
        if (count <= 0 || count > source.length || !available()) return null;
        long[] token = new long[1];
        boolean registered = false;
        try {
            ByteBuffer raw = nativeCreateCompactTimes(source,count,token);
            if (raw == null || token[0] <= 0 || raw.capacity() != 8L + count * 4L) return null;
            CompactTimes owner = new CompactTimes(token[0],raw,count);
            ensureCompactReaper();
            compactRefs.add(new CompactRef(owner, token[0]));
            registered = true;
            return owner;
        } catch (LinkageError | RuntimeException unavailable) { return null; }
        finally {
            if (!registered && token[0] > 0) {
                try { nativeReleaseCompactTimes(token[0]); }
                catch (LinkageError | RuntimeException ignored) { }
            }
        }
    }
    public static CompactTimes compactTimeWindow(CompactTimes[] source, int[] first, int[] lengths) {
        int n = source.length;
        if (n == 0 || n > 1024 || first.length != n || lengths.length != n || !available()) return null;
        CompactTimes[] parents = source.clone();
        int[] starts = first.clone();
        int[] ends = new int[n];
        long[] handles = new long[n];
        int total = 0;
        long handle = 0;
        boolean registered = false;
        try {
            for (int i = 0; i < n; i++) {
                CompactTimes parent = parents[i];
                int length = lengths[i];
                if (parent == null || parent.data == null || starts[i] < 0 ||
                        length <= 0 || length > parent.count - starts[i]) return null;
                total = Math.addExact(total, length);
                ends[i] = total;
                handles[i] = parent.handle;
            }
            handle = nativeCreateCompactTimeWindow(handles, starts, lengths);
            if (handle <= 0) return null;
            CompactTimes owner = new CompactTimes(handle, parents, starts, ends, total);
            ensureCompactReaper();
            compactRefs.add(new CompactRef(owner, handle, parents));
            registered = true;
            return owner;
        } catch (LinkageError | RuntimeException unavailable) { return null; }
        finally {
            if (!registered && handle > 0) {
                try { nativeReleaseCompactTimes(handle); }
                catch (LinkageError | RuntimeException ignored) { }
            }
            Reference.reachabilityFence(parents);
        }
    }
    private static native long nativeCreateCompactTimeWindow(long[] parents, int[] starts, int[] lengths);

    public static final class CompactCoordinates {
        private final long handle;
        private final ByteBuffer data;
        private final int count;
        private final CompactCoordinates[] parents;
        private final int[] starts,ends;
        private CompactCoordinates(long handle, ByteBuffer raw, int count) {
            this.handle = handle;
            this.data = raw.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);
            this.count = count;
            this.parents=null; this.starts=null; this.ends=null;
        }
        private CompactCoordinates(long handle,CompactCoordinates[] parents,int[] starts,int[] ends,int count) {
            this.handle=handle;this.data=null;this.count=count;
            this.parents=parents;this.starts=starts;this.ends=ends;
        }
        public long handle() { return handle; }
        public int count() { return count; }
        private float at(int index, int axis) {
            if (index < 0 || index >= count) throw new IndexOutOfBoundsException();
            if(parents!=null){
                int low=0,high=ends.length;
                while(low<high){int mid=(low+high)>>>1;if(ends[mid]<=index)low=mid+1;else high=mid;}
                try{return parents[low].at(starts[low]+index-(low==0?0:ends[low-1]),axis);}
                finally{Reference.reachabilityFence(this);}
            }
            int start = (index / 256) * (8 + 256 * 4);
            int offset = start + 8 + (index % 256) * 4 + axis * 2;
            try { return (float) (data.getInt(start + axis * 4) + Short.toUnsignedInt(data.getShort(offset))); }
            finally { Reference.reachabilityFence(this); }
        }
        public float xAt(int index) { return at(index, 0); }
        public float yAt(int index) { return at(index, 1); }
    }
    public static CompactCoordinates compactCoordinates(float[] xs, float[] ys, int count) {
        return count<64?null:compactCoordinatesBlock(xs,ys,count);
    }
    /** Exact rolling tail, irrespective of archive packet threshold. */
    public static CompactCoordinates compactCoordinatesBlock(float[] xs,float[] ys,int count){
        if (count <= 0 || count > xs.length || count > ys.length || !available()) return null;
        long[] token = new long[1];
        boolean registered = false;
        try {
            ByteBuffer raw = nativeCreateCompactCoordinates(xs,ys,count,token);
            long expected = count * 4L + ((count + 255L) / 256L) * 8L;
            if (raw == null || token[0] <= 0 || raw.capacity() != expected) return null;
            CompactCoordinates owner = new CompactCoordinates(token[0],raw,count);
            ensureCompactReaper();
            compactRefs.add(new CompactRef(owner,token[0]));
            registered = true;
            return owner;
        } catch (LinkageError | RuntimeException unavailable) { return null; }
        finally {
            if (!registered && token[0] > 0) {
                try { nativeReleaseCompactTimes(token[0]); }
                catch (LinkageError | RuntimeException ignored) { }
            }
        }
    }
    private static native ByteBuffer nativeCreateCompactCoordinates(float[] xs,float[] ys,int count,long[] token);
    public static CompactCoordinates compactCoordinateWindow(CompactCoordinates[] source,int[] first,int[] lengths){
        int n=source.length;
        if(n==0||n>1024||first.length!=n||lengths.length!=n||!available())return null;
        CompactCoordinates[] parents=source.clone();
        int[] starts=first.clone(),ends=new int[n];
        long[] handles=new long[n];
        int total=0;
        long handle=0;
        boolean registered=false;
        try{
            for(int i=0;i<n;i++){
                CompactCoordinates parent=parents[i];
                int length=lengths[i];
                if(parent==null||parent.data==null||starts[i]<0||length<=0||length>parent.count-starts[i])return null;
                total=Math.addExact(total,length);ends[i]=total;handles[i]=parent.handle;
            }
            handle=nativeCreateCompactCoordinateWindow(handles,starts,lengths);
            if(handle<=0)return null;
            CompactCoordinates owner=new CompactCoordinates(handle,parents,starts,ends,total);
            ensureCompactReaper();
            compactRefs.add(new CompactRef(owner,handle,parents));
            registered=true;
            return owner;
        }catch(LinkageError|RuntimeException unavailable){return null;}
        finally{
            if(!registered&&handle>0)try{nativeReleaseCompactTimes(handle);}catch(LinkageError|RuntimeException ignored){}
            Reference.reachabilityFence(parents);
        }
    }
    private static native long nativeCreateCompactCoordinateWindow(long[] parents,int[] starts,int[] lengths);

    public static final class CompactTelemetry {
        private final ByteBuffer data;
        private final int count, bits;
        private CompactTelemetry(ByteBuffer raw, int count, int bits) {
            this.data = raw.asReadOnlyBuffer();
            this.count = count; this.bits = bits;
        }
        public int at(int index) {
            if (index < 0 || index >= count) throw new IndexOutOfBoundsException();
            int bit = index * bits, offset = bit / 8, shift = bit % 8;
            try {
                int word = Byte.toUnsignedInt(data.get(offset));
                if (shift + bits > 8) word |= Byte.toUnsignedInt(data.get(offset + 1)) << 8;
                int value = (word >>> shift) & ((1 << bits) - 1);
                return bits == 4 && value == 15 ? -1 : value;
            } finally { Reference.reachabilityFence(this); }
        }
    }
    public static CompactTelemetry compactTelemetry(short[] source, int count, int bits) {
        return count<64?null:compactTelemetryBlock(source,count,bits);
    }
    public static CompactTelemetry compactTelemetryBlock(short[] source,int count,int bits){
        if (count <= 0 || count > source.length || (bits != 4 && bits != 9 && bits != 16) || !available()) return null;
        long[] token = new long[1];
        boolean registered = false;
        try {
            ByteBuffer raw = nativeCreateCompactTelemetry(source,count,bits,token);
            long expected = (count * (long)bits + 7L) / 8L;
            if (raw == null || token[0] <= 0 || raw.capacity() != expected) return null;
            CompactTelemetry owner = new CompactTelemetry(raw,count,bits);
            ensureCompactReaper();
            compactRefs.add(new CompactRef(owner,token[0]));
            registered = true;
            return owner;
        } catch (LinkageError | RuntimeException unavailable) { return null; }
        finally {
            if (!registered && token[0] > 0) {
                try { nativeReleaseCompactTimes(token[0]); }
                catch (LinkageError | RuntimeException ignored) { }
            }
        }
    }
    private static native ByteBuffer nativeCreateCompactTelemetry(short[] source,int count,int bits,long[] token);

    /** Immutable Rust-owned indexed deltas. No mutable Java view or raw
     * native address is exposed. The shared reaper retires the handle only
     * after the last Java history reader becomes unreachable. */
    public static final class CompactSnapshotDeltas {
        private final long handle;
        private final int rows;
        private CompactSnapshotDeltas(long handle, int rows) {
            this.handle = handle;
            this.rows = rows;
        }
        public void read(int index, int[] output) {
            if (index < 0 || index >= rows || output.length != 9) throw new IndexOutOfBoundsException();
            try {
                if (nativeReadCompactSnapshotDelta(handle, index, output) != 1)
                    throw new IllegalStateException("Native snapshot delta unavailable");
            } finally { Reference.reachabilityFence(this); }
        }
    }
    public static CompactSnapshotDeltas compactSnapshotDeltas(short[] source, int rows) {
        if (rows < 64 || source.length != (long)rows * 9L || !available()) return null;
        long handle = 0;
        boolean registered = false;
        try {
            handle = nativeCreateCompactSnapshotDeltas(source, rows);
            if (handle <= 0) return null;
            CompactSnapshotDeltas owner = new CompactSnapshotDeltas(handle, rows);
            ensureCompactReaper();
            compactRefs.add(new CompactRef(owner, handle));
            registered = true;
            return owner;
        } catch (LinkageError | RuntimeException unavailable) { return null; }
        finally {
            if (!registered && handle > 0) {
                try { nativeReleaseCompactTimes(handle); }
                catch (LinkageError | RuntimeException ignored) { }
            }
        }
    }
    private static native long nativeCreateCompactSnapshotDeltas(short[] source, int rows);
    private static native int nativeReadCompactSnapshotDelta(long handle, int index, int[] output);

    public static long[] compactTimingSnapshot() {
        if (!available()) return null;
        long[] out = new long[24];
        try { if(nativeCompactTimingSnapshot(out)==1)return out;
            // Older signed fallback APKs expose only the legacy aggregate.
            out=new long[20];if(nativeCompactTimingSnapshot(out)==1)return out;
            out=new long[9];return nativeCompactTimingSnapshot(out)==1?out:null; }
        catch (LinkageError | RuntimeException unavailable) { return null; }
    }
    private static native int nativeCompactTimingSnapshot(long[] out);
    private static native ByteBuffer nativeCreateCompactTimes(long[] source,int count,long[] token);
    private static native void nativeReleaseCompactTimes(long token);
    /** Owner must close this handle; native registry retains no Java references. */
    public static long replayIndexCreate() {
        if (!available()) return 0;
        try { return nativeReplayIndexCreate(); }
        catch (LinkageError | RuntimeException unavailable) { return 0; }
    }
    public static boolean replayIndexMark(long handle, long time, long offset) {
        try { return nativeReplayIndexMark(handle, time, offset) == 1; }
        catch (LinkageError | RuntimeException unavailable) { return false; }
    }
    public static long replayIndexOffset(long handle, long from) {
        try { return nativeReplayIndexOffset(handle, from); }
        catch (LinkageError | RuntimeException unavailable) { return -1; }
    }
    public static void replayIndexClose(long handle) {
        if (handle == 0) return;
        try { nativeReplayIndexClose(handle); }
        catch (LinkageError | RuntimeException unavailable) { }
    }
    private static native long nativeReplayIndexCreate();
    private static native int nativeReplayIndexMark(long handle, long time, long offset);
    private static native long nativeReplayIndexOffset(long handle, long from);
    private static native void nativeReplayIndexClose(long handle);
    public static int replayComplexFields(String row, long[] output, int offset) {
        if (!available() || row.length() > 512 * 1024 || offset < 0 || offset >= output.length) return 0;
        try { return nativeReplayComplexFields(row,output,offset); }
        catch (LinkageError | RuntimeException failed) { return 0; }
    }
    private static native int nativeReplayComplexFields(String row,long[] output,int offset);
    public static final int REPLAY_TOWER_WORDS = 1 + 128 * 6;
    public static boolean replayTowerSimple(String json, long[] output) {
        if (output.length != REPLAY_TOWER_WORDS || json.length() > 512 * 1024 || !available()) return false;
        try { return nativeReplayTowerSimple(json, output) == 1; }
        catch (LinkageError | RuntimeException unavailable) { return false; }
    }
    private static native int nativeReplayTowerSimple(String json, long[] output);
    public static final int REPLAY_POSITION_WORDS = 3 + 512 * 4;
    public static boolean replayPositions(String json, long[] output) {
        if (output.length != REPLAY_POSITION_WORDS || json.length() > 512 * 1024 || !available()) return false;
        try { return nativeReplayPositions(json, output) == 1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    private static native int nativeReplayPositions(String json, long[] output);
    public static boolean rowOrder(int[] positions, int count, int[] order) {
        if (!available()) return false;
        try { return nativeRowOrder(positions,count,order)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    public static boolean avcAnnexB(ByteBuffer input,int offset,int size,byte[] output,int prefixSize) {
        return avcAnnexB(input,offset,size,output,prefixSize,0)>0;
    }
    /** Framing of this encoder's picture buffers: 0 unknown, 1 Annex B, 2 AVCC.
     * -2 means ambiguous with no writes. Other non-positive results leave framing unconfirmed. */
    public static int avcAnnexB(ByteBuffer input,int offset,int size,byte[] output,int prefixSize,int framing) {
        if (!available() || !input.isDirect()) return 0;
        try { return nativeAvcAnnexB(input,offset,size,output,prefixSize,framing); }
        catch (LinkageError | RuntimeException failed) { return 0; }
    }
    private static native int nativeAvcAnnexB(ByteBuffer input,int offset,int size,byte[] output,int prefixSize,int framing);
    public static boolean adts(ByteBuffer input, int size, int rate, int channels, byte[] output) {
        if (!available()) return false;
        try { return nativeAdts(input,size,rate,channels,output)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    public static boolean scaleUs(long us, long timescale, long[] result) {
        if (!available()) return false;
        try { return nativeScaleUs(us,timescale,result)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    public static boolean mapPoseFrame(ByteBuffer packet,long time,long epoch,float lag,int count) {
        if (!available() || !packet.isDirect() || packet.isReadOnly()) return false;
        try { return nativeMapPoseFrame(packet,time,epoch,lag,count)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    private static native int nativeMapPoseFrame(ByteBuffer packet,long time,long epoch,float lag,int count);
    public static long createRetainedMapPose(float[] projection) {
        if (!available() || projection.length != 7) return 0;
        try { return nativeCreateRetainedMapPose(projection); }
        catch (LinkageError | RuntimeException failed) { return 0; }
    }
    private static native long nativeCreateRetainedMapPose(float[] projection);
    public static boolean retainedMapPoseFrame(long owner,long time,long epoch,float lag,int count,
            ByteBuffer input,ByteBuffer output) {
        if (!available() || owner <= 0 || !input.isDirect() || !output.isDirect() ||
                input.isReadOnly() || output.isReadOnly()) return false;
        try { return nativeRetainedMapPoseFrame(owner,time,epoch,lag,count,input,output)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    private static native int nativeRetainedMapPoseFrame(long owner,long time,long epoch,float lag,int count,
            ByteBuffer input,ByteBuffer output);
    public static boolean resetRetainedMapPose(long owner) {
        if (!available() || owner <= 0) return false;
        try { return nativeResetRetainedMapPose(owner)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    private static native int nativeResetRetainedMapPose(long owner);
    public static boolean destroyRetainedMapPose(long owner) {
        if (!available() || owner <= 0) return false;
        try { return nativeDestroyRetainedMapPose(owner)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    private static native int nativeDestroyRetainedMapPose(long owner);
    public static long createHudGl(int width,int height) {
        if (!available() || width<=0 || height<=0) return 0;
        try { return nativeHudGlCreate(width,height); }
        catch (LinkageError | RuntimeException failed) { return 0; }
    }
    private static native long nativeHudGlCreate(int width,int height);
    public static boolean hudGlTexturePresence(long owner,ByteBuffer assetIds,int count,ByteBuffer output) {
        if (!available() || owner<=0 || count<0 || !assetIds.isDirect() || !output.isDirect() ||
                count>1024 || assetIds.isReadOnly() || output.isReadOnly() ||
                (long)assetIds.capacity()<(long)count*8L || (long)output.capacity()<(long)count*4L) return false;
        try { return nativeHudGlTexturePresence(owner,assetIds,count,output)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    private static native int nativeHudGlTexturePresence(long owner,ByteBuffer assetIds,int count,ByteBuffer output);
    public static boolean hudGlUploadTexture(long owner,long assetId,int width,int height,int[] pixels) {
        if (!available() || owner<=0 || assetId<=0 || pixels.length!=width*height) return false;
        try { return nativeHudGlUploadTexture(owner,assetId,width,height,pixels)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    private static native int nativeHudGlUploadTexture(long owner,long assetId,int width,int height,int[] pixels);
    public static boolean hudGlUploadBitmap(long owner,long assetId,android.graphics.Bitmap bitmap) {
        if (!available() || owner<=0 || assetId<=0 || bitmap==null) return false;
        try { return nativeHudGlUploadBitmap(owner,assetId,bitmap)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    private static native int nativeHudGlUploadBitmap(long owner,long assetId,android.graphics.Bitmap bitmap);
    /** Android Bitmap.getPixels returns straight ARGB. Rust performs the
     * exact premultiplication in its existing RGBA conversion pass. */
    public static boolean hudGlUploadUnpremultipliedTexture(long owner,long assetId,int width,int height,int[] pixels){
        if(!available()||owner<=0||assetId<=0||width<=0||height<=0||width>1024||height>1024||pixels.length!=width*height)return false;
        try{return nativeHudGlUploadUnpremultipliedTexture(owner,assetId,width,height,pixels)==1;}
        catch(LinkageError|RuntimeException failed){return false;}
    }
    private static native int nativeHudGlUploadUnpremultipliedTexture(long owner,long assetId,int width,int height,int[] pixels);
    /** Returns draw-call count, or a negative value when this owner cannot draw. */
    public static int hudGlDraw(long owner,int width,int height,ByteBuffer packet,int count) {
        if (!available() || owner<=0 || !packet.isDirect() || packet.isReadOnly()) return -1;
        try { return nativeHudGlDraw(owner,width,height,packet,count); }
        catch (LinkageError | RuntimeException failed) { return -1; }
    }
    private static native int nativeHudGlDraw(long owner,int width,int height,ByteBuffer packet,int count);
    public static int hudGlDrawPoses(long owner,int width,int height,ByteBuffer poses,int count) {
        if (!available() || owner<=0 || !poses.isDirect() || poses.isReadOnly()) return -1;
        try { return nativeHudGlDrawPoses(owner,width,height,poses,count); }
        catch (LinkageError | RuntimeException failed) { return -1; }
    }
    private static native int nativeHudGlDrawPoses(long owner,int width,int height,ByteBuffer poses,int count);
    public static int hudGlDrawLanes(long owner,int width,int height,ByteBuffer poses,int count,int markers) {
        if (!available() || owner<=0 || width<=0 || height<=0 || poses==null || !poses.isDirect() ||
                poses.isReadOnly() || poses.capacity()!=1024*8 || markers<0 || markers>count || count>1024) return -1;
        try { return nativeHudGlDrawLanes(owner,width,height,poses,count,markers); }
        catch (LinkageError | RuntimeException failed) { return -1; }
    }
    private static native int nativeHudGlDrawLanes(long owner,int width,int height,ByteBuffer poses,int count,int markers);
    public static boolean hudGlTrim(long owner) {
        if (!available() || owner<=0) return false;
        try { return nativeHudGlTrim(owner)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    private static native int nativeHudGlTrim(long owner);
    public static long[] hudGlMemorySnapshot(){
        if(!available())return null;
        long[] out=new long[5];try{return nativeHudGlMemorySnapshot(out)==1?out:null;}
        catch(LinkageError|RuntimeException unavailable){return null;}
    }
    private static native int nativeHudGlMemorySnapshot(long[] out);
    public static boolean hudGlMetrics(long owner,long[] output) {
        if (!available() || owner<=0 || output.length!=5) return false;
        try { return nativeHudGlMetrics(owner,output)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    private static native int nativeHudGlMetrics(long owner,long[] output);
    public static boolean destroyHudGl(long owner) {
        if (!available() || owner<=0) return false;
        try { return nativeHudGlDestroy(owner)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    private static native int nativeHudGlDestroy(long owner);
    public static boolean abandonHudGlAfterContextDestroyed(long owner) {
        if (!available() || owner<=0) return false;
        try { return nativeHudGlAbandon(owner,1)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    private static native int nativeHudGlAbandon(long owner,int contextDestroyed);
    /** Immutable, shared native circuit owner. Each projection has its own
     * result scratch; the final live Java reference retires the Rust packet. */
    public static final class CircuitGeometry {
        private final long token;
        private CircuitGeometry(long token){this.token=token;}
        public boolean project(float[] xy,int count,float[] fractions,int[] order){
            try{return nativeCircuitOwnerProject(token,xy,count,fractions,order)==1;}
            catch(LinkageError|RuntimeException unavailable){return false;}
            finally{Reference.reachabilityFence(this);}
        }
        public boolean outline(float[] projection,float[] out){
            try{return nativeCircuitOwnerOutline(token,projection,out)==1;}
            catch(LinkageError|RuntimeException unavailable){return false;}
            finally{Reference.reachabilityFence(this);}
        }
        public boolean point(float fraction,float[] out){
            try{return nativeCircuitOwnerPoint(token,fraction,out)==1;}
            catch(LinkageError|RuntimeException unavailable){return false;}
            finally{Reference.reachabilityFence(this);}
        }
    }
    public static CircuitGeometry createCircuitGeometry(float[] outline){
        if(!available()||outline.length%2!=0||outline.length>32768)return null;
        long token=0;boolean registered=false;
        try{
            token=nativeCircuitOwnerOpen(outline);if(token<=0)return null;
            CircuitGeometry owner=new CircuitGeometry(token);
            ensureCompactReaper();compactRefs.add(new CompactRef(owner,token,null,3));registered=true;return owner;
        }catch(LinkageError|RuntimeException unavailable){return null;}
        finally{if(!registered&&token>0)try{nativeCircuitOwnerClose(token);}catch(LinkageError|RuntimeException ignored){}}
    }
    public static long[] circuitOwnerSnapshot(){
        if(!available())return null;
        long[] out=new long[2];try{return nativeCircuitOwnerSnapshot(out)==1?out:null;}
        catch(LinkageError|RuntimeException unavailable){return null;}
    }
    private static native long nativeCircuitOwnerOpen(float[] outline);
    private static native int nativeCircuitOwnerClose(long owner);
    private static native int nativeCircuitOwnerSnapshot(long[] out);
    private static native int nativeCircuitOwnerProject(long owner,float[] xy,int count,float[] fractions,int[] order);
    private static native int nativeCircuitOwnerOutline(long owner,float[] projection,float[] out);
    private static native int nativeCircuitOwnerPoint(long owner,float fraction,float[] out);

    public static boolean prepareGeometry(float[] outline, ByteBuffer packet) {
        if (!available()) return false;
        try { return nativePrepareGeometry(outline,packet)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    public static boolean projectGeometry(ByteBuffer packet,float[] xy,int count,float[] fractions,int[] order) {
        if (!available()) return false;
        try { return nativeProjectGeometry(packet,xy,count,fractions,order)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    public static boolean projectCircuitOutline(ByteBuffer packet,float[] projection,float[] out) {
        if (!available()) return false;
        try { return nativeProjectCircuitOutline(packet,projection,out)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    private static native int nativeProjectCircuitOutline(ByteBuffer packet,float[] projection,float[] out);
    public static boolean interpolateMotion(float[] points,int[] counts,float steps,float[] xy) {
        if (!available()) return false;
        try { return nativeInterpolateMotion(points,counts,steps,xy)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    public static boolean pointAt(ByteBuffer packet,float fraction,float[] output) {
        if (!available()) return false;
        try { return nativePointAt(packet,fraction,output)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    public static boolean flags(ByteBuffer histories,long now,long[] out) {
        if (!available()) return false;
        try { return nativeFlags(histories,now,out)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    private static native int nativeFlags(ByteBuffer histories,long now,long[] out);
    public static Long audioAdmit(long[] metadata,int count,long last,long remaining,int slots) {
        if (!available()) return null;
        try { return nativeAudioAdmit(metadata,count,last,remaining,slots); }
        catch (LinkageError | RuntimeException failed) { return null; }
    }
    private static native long nativeAudioAdmit(long[] metadata,int count,long last,long remaining,int slots);
    public static boolean audioMetadata(byte[][] parts,long[] defaults,long[] out) {
        if (!available()) return false;
        try { return nativeAudioMetadata(parts,defaults,out)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    private static native int nativeAudioMetadata(byte[][] parts,long[] defaults,long[] out);
    public static boolean transport(byte[][] parts,long[] metadata,int[] continuity,ByteBuffer output) {
        if (!available()) return false;
        try { return nativeTransport(parts,metadata,continuity,output)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    private static native int nativeTransport(byte[][] parts,long[] metadata,int[] continuity,ByteBuffer output);
    /** Low two bits are reconciled status; negative means unavailable/invalid. */
    public static int miniSectorDelta(int[] previous, int count, int[] updates, boolean keepCleared, int[] output) {
        if (!available()) return -1;
        try { return nativeMiniSectorDelta(previous,count,updates,keepCleared,output); }
        catch (LinkageError | RuntimeException failed) { return -1; }
    }
    public static int towerLifecycle(int raw, int previous, int flags) {
        if (!available()) return -1;
        try { return nativeTowerLifecycle(raw,previous,flags); }
        catch (LinkageError | RuntimeException failed) { return -1; }
    }
    public static int lapStateTransition(int state, int raw, int previous, int flags) {
        if (!available()) return -1;
        try { return nativeLapStateTransition(state,raw,previous,flags); }
        catch (LinkageError | RuntimeException failed) { return -1; }
    }
    private static native int nativeMiniSectorDelta(int[] previous,int count,int[] updates,boolean keepCleared,int[] output);
    private static native int nativeTowerLifecycle(int raw,int previous,int flags);
    private static native int nativeLapStateTransition(int state,int raw,int previous,int flags);

    public static int retirementState(int flags) {
        if (!available()) return -1;
        try { return nativeRetirementState(flags); }
        catch (LinkageError | RuntimeException failed) { return -1; }
    }
    private static native int nativeRetirementState(int flags);
    public static boolean normalizeSectors(int[] input,int[] counts,int[] output) {
        if (!available()) return false;
        try { return nativeNormalizeSectors(input,counts,output)==1; }
        catch (LinkageError | RuntimeException failed) { return false; }
    }
    private static native int nativeNormalizeSectors(int[] input,int[] counts,int[] output);
    private static native int nativePointAt(ByteBuffer packet,float fraction,float[] output);
    private static native int nativePrepareGeometry(float[] outline,ByteBuffer packet);
    private static native int nativeProjectGeometry(ByteBuffer packet,float[] xy,int count,float[] fractions,int[] order);
    private static native int nativeInterpolateMotion(float[] points,int[] counts,float steps,float[] xy);
    private static native int nativeSamplePositionsPacked(long[][] times,float[][] x,float[][] y,int[] counts,
                                                    long[] handles,long[] positionHandles,long now,long[] state,float[] xy,int[] active);
    private static native int nativeFloorIndices(long[][] times,int[] counts,long[] handles,long now,int[] indices);
    private static native int nativeRowOrder(int[] positions,int count,int[] order);
    /** Returns 2 on recompute, 1 on exact retained reuse, 0 on fallback. */
    public static int retainedTowerOrder(int[] slots,int[] positions,int count,int[] state,int[] order) {
        if (!available() || slots == null || positions == null || state == null || order == null ||
                count < 0 || count > 64 || slots.length < count || positions.length < count ||
                state.length != 193 || order.length < count || state == order || state == slots ||
                state == positions || order == slots || order == positions) return 0;
        try { int result=nativeRetainedTowerOrder(slots,positions,count,state,order); return result==1||result==2 ? result : 0; }
        catch (LinkageError | RuntimeException failed) { return 0; }
    }
    private static native int nativeRetainedTowerOrder(int[] slots,int[] positions,int count,int[] state,int[] order);
    /** Generation-scoped rank authority. The native cache is never copied across JNI. */
    public static final class TowerOrderOwner implements AutoCloseable {
        private long handle;
        private TowerOrderOwner(long handle){this.handle=handle;}
        public synchronized int order(int[] slots,int[] positions,int count,int[] order){
            if(handle<=0 || slots==null || positions==null || order==null ||
               count<0 || count>64 || slots.length<count || positions.length<count || order.length<count ||
               order==slots || order==positions) return 0;
            try { int result=nativeTowerOrderOwnerFrame(handle,slots,positions,count,order); return result==1||result==2?result:0; }
            catch(LinkageError|RuntimeException failed){return 0;}
        }
        @Override public synchronized void close(){
            if(handle<=0)return;
            long retired=handle;handle=0;
            try { if(nativeTowerOrderOwnerClose(retired)!=1) android.util.Log.w("GrandVisorA3HUD","TOWER_ORDER retirement=UNVERIFIED"); }
            catch(LinkageError|RuntimeException failed){android.util.Log.w("GrandVisorA3HUD","TOWER_ORDER retirement=UNVERIFIED");}
        }
    }
    public static TowerOrderOwner openTowerOrderOwner(){
        if(!available())return null;
        try {long handle=nativeTowerOrderOwnerOpen();return handle>0?new TowerOrderOwner(handle):null;}
        catch(LinkageError|RuntimeException failed){return null;}
    }
    private static native long nativeTowerOrderOwnerOpen();
    private static native int nativeTowerOrderOwnerFrame(long owner,int[] slots,int[] positions,int count,int[] order);
    private static native int nativeTowerOrderOwnerClose(long owner);
    private static native int nativeAdts(ByteBuffer input,int size,int rate,int channels,byte[] output);
    private static native int nativeScaleUs(long us,long timescale,long[] result);
    /** Only for an opt-in clear overlay EGL owner. 0=unsupported, -1=call failed, 1=success.
     * No video surface handle is passed or acquired. */
    public static int overlayDamage(boolean swap,int x,int y,int width,int height) {
        if (!available()) return 0;
        try { return nativeOverlayDamage(swap,x,y,width,height); }
        catch (LinkageError | RuntimeException unavailable) { return 0; }
    }
    private static native int nativeOverlayDamage(boolean swap,int x,int y,int width,int height);
    /** Proof-only current clear-window compositor timestamps.
     * op 0 capability (1 supported), op 1 next frame ID, op 2 present time.
     * -1 invalid, -2 pending, -3 generic failure, -4 unsupported, -8 no current EGL context (retryable).
     * EGL call failures with a real error encode -(65536 + EGL error). */
    public static long overlayPresentation(int op,long frameId) {
        if (!available()) return -4;
        try { return nativeOverlayPresentation(op,frameId); }
        catch (LinkageError | RuntimeException unavailable) { return -4; }
    }
    private static native long nativeOverlayPresentation(int op,long frameId);
}
