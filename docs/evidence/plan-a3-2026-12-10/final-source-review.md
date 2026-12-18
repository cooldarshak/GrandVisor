# Active-route source verification receipt (sole implementation review)

The anchors below identify the actual production owner boundaries in the coding commit that contains this document. They are a scoped verification receipt, not an independent reviewer or full-tree audit claim. The user instructed a single implementation with no delegated/specialist agents; historical critical reviews are documented in the earlier continuation. **A3-46 independently reviewed promotion remains pending.** No protected-media authorization, DRM route or platform-effect owner is replaced by an unqualified challenger.

Review focus: exact inactive fallback, no duplicate accepted reducer/draw/payload ownership, acquisition/retirement, bounded diagnostics, platform authorization and receipt checks. Detailed owner/fallback and test mapping: [authority manifest](authority-manifest.md), [lifecycle matrix](lifecycle-matrix.md), [coding ledger](../../PLAN_A3_CODING_STATUS.json).

## Exact active-source anchor inventory

The following line numbers are for the code in the containing commit; use `git show <coding-commit>:<path>` to reproduce. This is not a claim to review unrelated entire Kotlin/Rust/C++ or web trees.

### `app/src/main/java/app/grandvisor/LiveFeed.kt`
- `63: private val nativePositionDecoderHolder=lazy{LiveTimingArchive.NativePositionRecordDecoder()}`
- `251: private class StreamText {`
- `365: private fun snapshot(): SessionTiming? {`
- `544: Log.i(TAG,"A3_LIVE_TIMING_ACTIVE requested=${if(native)"RUST" else "JVM"} " +`

### `app/src/main/java/app/grandvisor/DriverTiming.kt`
- `532: private class SimpleTowerDecoder(val nativeRequested: Boolean) {`
- `626: internal class RetainedLiveHistory(private val streamStart: Long, private val nativeRequested: Boolean) {`
- `643: fun append(primary: String, supplement: String): Map<String, DriverLaps>? {`
- `677: private fun consumeRecord(event: TimedLine, drivers: MutableMap<String, Live>,`

### `app/src/main/java/app/grandvisor/LiveTiming.kt`
- `483: class SpeedBuilder(nativeRolling:Boolean=false) {`
- `2527: internal class NativePositionRecordDecoder {`
- `2731: internal class RetainedLiveStates(private val streamStart: Long, private val nativeRequested: Boolean) {`
- `2939: class TrackBuilder(nativeRolling:Boolean=false) {`

### `app/src/main/java/app/grandvisor/RollingLivePositions.kt`
- `8: internal class RollingLivePositions {`
- `89: fun snapshotWithPrefix(earlier:RollingLivePositions,prefix:Int):DriverTrack? {`
- `96: fun copyTo(t:LongArray,x:FloatArray,y:FloatArray){`

### `app/src/main/java/app/grandvisor/RollingLiveTelemetry.kt`
- `7: internal class RollingLiveTelemetry {`
- `41: fun snapshot():Block?{`
- `52: fun copyTo(t:LongArray,v:ShortArray){`
- `68: fun snapshot():SpeedLog?{`
- `74: fun copyTo(t:LongArray,v:ShortArray,gt:LongArray,gv:ShortArray){`

### `app/src/main/java/app/grandvisor/OverlayPositionSampler.kt`
- `114: internal class NativePositionBatch(timing: SessionTiming) : AutoCloseable {`
- `218: fun sampleMapPose(now:Long,poseOwner:Long,epoch:Long,lag:Float,slots:IntArray):Boolean {`
- `248: fun prepareMapMetadata(now:Long):Boolean {`

### `app/src/main/java/app/grandvisor/NativeMapPoseCandidate.kt`
- `81: @Synchronized fun drawFused(cars:List<OverlayDrawCar>,projectedBySource:FloatArray,`

### `app/src/main/java/app/grandvisor/NativeCircuitProjection.kt`
- `8: internal object NativeCircuitOwners {`
- `20: internal class NativeCircuitProjection(geometry: TrackGeometry) {`
- `40: fun projectOutline(projection: FloatArray): FloatArray? {`

### `app/src/main/java/app/grandvisor/OverlayTowerSampler.kt`
- `61: fun sample(now: Long, speedSource: Map<String, SpeedLog> = timing.speeds): TowerSample {`
- `76: PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_ROW_INTERVAL_REUSE)`
- `100: nativeLookup!!.retainedOrder(scratchRows, scratchSlots)`
- `230: private var retainedOrderFailed = retainNativeOrder && orderOwner==null`
- `257: fun sample(now: Long, source: Map<String, SpeedLog>): Boolean {`
- `318: fun retainedOrder(rows: List<Pair<String, CardState>>, slots: IntArray): Boolean {`
- `319: if (failed || retainedOrderFailed || rows.size > 64) return false`
- `326: if(result==0){retainedOrderFailed=true;close();return false}`

### `app/src/main/java/app/grandvisor/OverlaySpriteRenderer.kt`
- `176: val combinedProofRoles: Int = 0)`
- `748: internal object OverlayRendererProofWindows {`
- `752: const val RUST_HUD=128`
- `753: const val FEATURE_MASK=ATLAS or INSTANCING or FINE or RUST_HUD`
- `816: if(flags and RUST_HUD!=0)native++`
- `832: internal class OverlayGlWorker(context: Context, private val surface: Any, private val role: String,`
- `1000: (if(renderer.lastUsedNativeHud)OverlayRendererProofWindows.RUST_HUD else 0)`
- `1007: if(frame.combinedProofRoles and OverlayRendererProofWindows.COMBINED_MAP!=0)`
- `1009: if(frame.combinedProofRoles and OverlayRendererProofWindows.COMBINED_TOWER!=0)`
- `1016: notify(next and 1!=0,next and 2!=0,next and 4!=0,next and 8!=0,next and 16!=0,next and 32!=0,next and OverlayRendererProofWindows.RUST_HUD!=0)}`

### `app/src/main/java/app/grandvisor/HudCombinedRawSurface.kt`
- `24: internal class HudCombinedRawCoordinator(private val requiredRoles:Set<String> = setOf("map","tower")) {`
- `128: OverlaySpriteFrame(width,height,out,ready=out.isNotEmpty(),combinedProofRoles=proofRoles)`

### `app/src/main/java/app/grandvisor/SelectionTransitionCoordinator.kt`
- `84: internal var referenceDecisions=0L`
- `92: @Synchronized fun begin(actual: Installed?, request: Request): Long {`
- `103: referenceDecisions++`
- `116: @Synchronized fun accept(token: Long): Boolean {`
- `127: val accepted=if(active&&agreement)expected&&valid?.effect==2 else {referenceDecisions++;expected}`
- `133: @Synchronized fun cancel(token: Long) {`
- `144: val cancelled=if(active&&agreement)expected&&valid?.effect==3 else {referenceDecisions++;expected}`
- `153: @Synchronized fun publishInstalled(actual: Installed?) {`
- `161: if(!active||!valid)referenceDecisions++`

### `app/src/main/java/app/grandvisor/AppState.kt`
- `136: private fun nativeSelectionCandidateEligible():Boolean = clearSceneBinding!=null &&`
- `243: private fun controlDecision(op:Int,a:Int=0,b:Int=0,flags:Int,`

### `app/src/main/java/app/grandvisor/ControlSeekBatch.kt`
- `20: internal class ControlSeekBatch {`
- `27: internal var referenceDecisions=0L`
- `35: fun setAuthority(value:((Int,Long)->NativeSeekResult?)?,onRejected:(()->Unit)?=null) {`
- `50: fun fallback():NativeSeekResult { referenceDecisions++;return reference() }`

### `app/src/main/java/app/grandvisor/tiled/ArchiveForegroundWorkerPolicy.kt`
- `10: internal object ArchiveForegroundWorkerPolicy {`
- `19: fun decide(feeds:Int,cores:Int,lowRam:Boolean,lowMemory:Boolean,thermal:Int,`

### `app/src/main/java/app/grandvisor/tiled/ArchiveBufferPolicy.kt`
- `413: internal class ArchiveWorkAdmission(`
- `639: fun demandWarmLimit(op:Int,limit:Int,demand:NativeDemand?,nowMs:Long,localOnly:Boolean,`

### `app/src/main/java/app/grandvisor/tiled/FiniteArchiveMetadataReuse.kt`
- `165: private fun ownedMutation(operation:(MetadataIndexShadow)->MetadataIndexShadow.Mutation?,`
- `228: @Synchronized fun discardUnusedPickerWarmups() {`

### `app/src/main/java/app/grandvisor/tiled/MetadataIndexShadow.kt`
- `14: fun mutate(handle:Long,op:Int,kind:Int,key:Long,scope:Long,at:Long,weight:Long,flags:Int,out:LongArray):Boolean=false`
- `27: override fun mutate(handle:Long,op:Int,kind:Int,key:Long,scope:Long,at:Long,weight:Long,flags:Int,out:LongArray):Boolean{`
- `63: private fun mutate(op:Int,kind:Int,key:Long,scope:Long,at:Long,weight:Long,flags:Int):Mutation? {`

### `app/src/main/java/app/grandvisor/ProcessMemoryDiagnostic.kt`
- `58: internal fun forecastBudgetFields(snapshot:SpeculativeMemoryAdmission.BudgetSnapshot,`
- `96: fun compactTimingFields(values: LongArray?): String {`
- `165: fun nativeHudFields(values:LongArray?):String {`

### `app/src/main/java/app/grandvisor/NativeA3BoundaryReceipt.kt`
- `9: internal object NativeA3BoundaryReceipt {`
- `22: internal fun fields(token:Long,start:Long,end:Long,raw:LongArray?):JSONObject {`

### `app/src/main/java/app/grandvisor/PlanRProductionBenchmark.kt`
- `734: private suspend fun observeOverlayWithCpu(app:AppState,view:View,context:Context,trial:PlanRProduction.Trial,`
- `802: var nativeBoundaryProbe=if(nativeActivationWindow!=null)NativeA3BoundaryReceipt.begin()else null`
- `803: if(nativeActivationWindow!=null&&nativeBoundaryProbe==null)`
- `821: nativeBoundaryProbe=null`
- `865: nativeBoundaryProbe=null`

### `app/src/main/java/app/grandvisor/PlanA2AutomaticRunner.kt`
- `74: PlanA2AutomaticSchedule.Factor.METADATA_INDEX,PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD->Flags(metadata=true)`
- `144: if(pair.factor==PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD){`
- `215: internal fun activation(row:JSONObject,factor:PlanA2AutomaticSchedule.Factor,candidate:Boolean):String {`
- `259: PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD ->`

### `app/src/main/java/app/grandvisor/cast/NativeCastPrediction.kt`
- `11: internal class NativeCastPrediction(private val timing: SessionTiming) : AutoCloseable {`
- `25: override fun close(){`
- `31: fun sample(now:Long,steps:Int):NativeCastPrediction?{`

### `native/architecture-g/src/compact_timing.rs`
- `372: pub struct CompactTimeWindow {`
- `419: pub struct CompactCoordinateWindow {`

### `native/architecture-g/src/jni_bridge.rs`
- `821: pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeCreateCompactCoordinateWindow(`
- `1241: pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeA3BoundaryProbeBegin(`
- `1246: pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeA3BoundaryProbeFinish(`
- `1255: pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeSampleBoundPrediction(`
- `1292: pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeSampleBoundMapPose(`
- `1411: pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeSampleBoundFloor(`
- `2675: pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeMetadataIndexMutate(`
- `2719: pub extern "system" fn Java_app_grandvisor_NativeSessionShadow_nativeArchiveForegroundWorkers(`

### `native/architecture-g/src/a3_boundary_metrics.rs`
- `22: pub(crate) fn begin()->Option<i64>{`
- `31: pub(crate) fn finish(token:i64)->Option<[i64;WORDS]>{`
- `54: pub(crate) fn lock<'a,T>(&mut self,mutex:&'a Mutex<T>)->LockResult<MutexGuard<'a,T>>{`
- `73: impl Drop for Scope{`

### `native/architecture-g/src/hud_gl_jni.rs`
- `789: fn upload_texture(mut env:JNIEnv<'_>,id:jlong,asset:jlong,width:jint,height:jint,pixels:JIntArray<'_>,premultiply:bool)->jint{`
- `811: pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeHudGlDraw(`
- `836: pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeHudGlDrawPoses(`
- `897: pub extern "system" fn Java_app_grandvisor_tiled_NativeHotPath_nativeHudGlMemorySnapshot(`

### `native/architecture-g/src/media_http.rs`
- `93: fn known_transport_source(mut cause:&(dyn std::error::Error+'static))->bool{`
- `155: .retry(reqwest::retry::never())`
- `308: pub(crate) fn open(mode:i32,packet:&[u8],head:bool,start:i64,length:i64,speculative:bool,mut cancelled:impl FnMut()->bool)->Result<i64>{`

## Scope disposition

Actual host Rust/JNI and synthetic GLES tests verify eligible active routes and negative reference work. Android instrumentation source compiles; physical Samsung/TCL, full real decoder/surface/DRM product behavior and independent benefit/observer noise are separate qualification gates. Native HTTP uses existing authorized inputs and official trust; no credentials or protected capture introduced. No new dependency manifests relative to the A3 plan commit. The existing Cast receiver modules remain platform/protocol owners and their module, layout, overtake and package tests run in the local exact-source integration. No APK dispatch until all available local checks pass.
