package app.grandvisor

/** Compiled against the actual app runtime classes and extracted production
 * JNI symbols. Synthetic records; no live connection or device claim. */
fun main() {
    val start = 1_800_000_000_000L
    fun row(i: Int) = streamLine(i * 100L, """{"Lines":{"16":{"Position":${i % 20 + 1}}}}""")
    val owner = DriverTimingParser.RetainedLiveHistory(start, true)
    val initial = (0 until 2048).joinToString("") { row(it) }
    val first = checkNotNull(owner.append(initial, "")).getValue("16")
    check(first.snapshotTimeline.handle > 0)
    val tail = (2048 until 2080).joinToString("") { row(it) }
    val second = checkNotNull(owner.append(tail, "")).getValue("16")
    val reference = DriverTimingParser.parse(initial + tail, start).getValue("16")
    check(second.snapshotTimeline.handle > 0)
    check(second.times.contentEquals(reference.times))
    check(second.states.size == reference.states.size)
    for (i in reference.states.indices) check(second.atSnapshot(i, second.snapshotTimeline[i]) == reference.atSnapshot(i, reference.snapshotTimeline[i])) { "snapshot mismatch at $i" }
    check(first.snapshotTimeline.size == 2048)
    check(owner.nativeRecords == 2080 && owner.consumedRecords == 2080L)
    check(checkNotNull(owner.append("", "")).getValue("16") === second)
    check(owner.append(row(0), "") == null)
    check(owner.consumedRecords == 2080L)
    fun state(i: Int, fields: String) = streamLine((3000 + i) * 100L, """{"Lines":{"16":{$fields},"44":{"Position":2}}}""")
    val records = listOf(
        state(0, """"InPit":true,"NumberOfLaps":0"""),
        state(1, """"InPit":false,"PitOut":true"""),
        state(2, """"NumberOfLaps":2"""),
        state(3, """"NumberOfLaps":1"""),
        state(4, """"NumberOfLaps":2"""),
    )
    val stateOwner = DriverTimingParser.RetainedLiveHistory(start, true)
    for (record in records) checkNotNull(stateOwner.append(record, ""))
    val stateRef = LiveTimingArchive.RetainedLiveStates(start, false).apply {
        records.forEach(::append)
    }.publish()
    val actual = stateOwner.states()
    check(stateOwner.nativeRecords == records.size)
    check(actual.crossings == stateRef.crossings)
    for ((key, expected) in stateRef.states) {
        val got = actual.states.getValue(key)
        check(got.t.contentEquals(expected.t) && got.s.contentEquals(expected.s))
    }
    println("A3_RETAINED_LIVE_TIMING_HOST_JNI_PASS records=2080 native_records=2080 append_only=EXACT shared_sealed_history=EXACT old_publication=IMMUTABLE late_record=REJECTED live_state_corrections=EXACT")
    val decoder=LiveTimingArchive.NativePositionRecordDecoder()
    val decoded=mutableMapOf<String,TrackBuilder>()
    val position="""{"Position":[{"Entries":{"44":{"Y":-12,"X":100,"Status":"OnTrack","Z":0},"1":{"Status":"OffTrack"}},"Timestamp":"1970-01-01T00:00:01.0010000Z"}]}"""
    val poseReceipt=checkNotNull(decoder.apply(position,decoded,true))
    check(poseReceipt.samples==1&&decoded.keys==setOf("44"))
    check(decoded.getValue("44").build().at(1001L)==(100f to -12f))
    for(value in listOf("100.25","1.000000059604644775390626","-0.125","2.5e+2")){
        val sample=position.replace(":100,",":$value,").replace(":-12,",":-12.75,")
        val actual=mutableMapOf<String,TrackBuilder>()
        val reference=mutableMapOf<String,TrackBuilder>()
        checkNotNull(decoder.apply(sample,actual,true))
        LiveTimingArchive("", "host-probe").addPositions(org.json.JSONObject(sample),reference,true)
        check(actual.getValue("44").build().at(1001L)==reference.getValue("44").build().at(1001L))
    }
    val rejected=mutableMapOf<String,TrackBuilder>()
    check(decoder.apply(position.replace(":100,",":1e900,"),rejected,true)==null && rejected.isEmpty())
    val past=TrackBuilder(true)
    val live=TrackBuilder(true)
    val referencePast=TrackBuilder()
    val referenceLive=TrackBuilder()
    for(i in 0 until 2070){
        past.add(i*100L,i.toFloat(),-i.toFloat()-1f)
        referencePast.add(i*100L,i.toFloat(),-i.toFloat()-1f)
    }
    for(i in 2068 until 2080){
        live.add(i*100L,i.toFloat(),-i.toFloat()-1f)
        referenceLive.add(i*100L,i.toFloat(),-i.toFloat()-1f)
    }
    val old=live.build(past)
    check(old.n==2080&&old.timeline.handle>0&&old.coordinates.handle>0)
    check(old.at(206_850L)==referenceLive.build(referencePast).at(206_850L))
    live.add(208_000L,2080f,-2080f)
    referenceLive.add(208_000L,2080f,-2080f)
    val newer=live.build(past)
    check(newer.n==2081&&newer.timeline.handle>0&&newer.coordinates.handle>0)
    check(live.build(past)===newer)
    check(old.at(208_000L)==null)
    val referenceTrack=referenceLive.build(referencePast)
    for(i in 0 until newer.n){
        check(newer.timeline[i]==referenceTrack.timeline[i])
        check(newer.xAt(i)==referenceTrack.xAt(i)&&newer.yAt(i)==referenceTrack.yAt(i))
    }
    val binding=checkNotNull(app.grandvisor.tiled.NativeHotPath.bindPositionSampler(
        longArrayOf(newer.timeline.handle),longArrayOf(newer.coordinates.handle),intArrayOf(newer.n),arrayOf(newer)))
    try{
        val xy=FloatArray(2);val active=IntArray(1);val cursor=longArrayOf(-1,Long.MIN_VALUE,0)
        for(at in listOf(0L,204_750L,206_850L,208_000L,0L)){
            check(binding.sample(at,cursor,xy,active)&&active[0]==1)
            val exact=checkNotNull(referenceTrack.at(at))
            check(xy[0]==exact.first&&xy[1]==exact.second)
        }
    }finally{binding.close()}
    live.add(208_100L,2080.25f,-2081f)
    val fallback=live.build(past)
    check(fallback.timeline.handle==0L&&fallback.at(208_100L)==(2080.25f to -2081f))
    check(newer.at(208_100L)==null)
    println("A3_RETAINED_LIVE_POSITIONS_HOST_JNI_PASS native_decode=EXACT sealed_blocks=SHARED backfill_overlap=EXACT bound_sampling=EXACT fractional=NATIVE_EXACT overflow=REJECTED old_publication=IMMUTABLE")
    val telemetry=SpeedBuilder(true)
    val telemetryRef=SpeedBuilder()
    for(i in 0 until 2080){
        val time=i*100L
        val gear=if(i%3==0)i%9 else null
        telemetry.add(time,i%501,gear);telemetryRef.add(time,i%501,gear)
    }
    val oldTelemetry=telemetry.build()
    check(oldTelemetry.speedTimeline.handle>0&&oldTelemetry.speedValues.nativeBacked)
    check(oldTelemetry.gearTimeline.handle>0&&oldTelemetry.gearValues.nativeBacked)
    val referenceTelemetry=telemetryRef.build()
    for(i in 0 until 2080){
        val time=i*100L
        check(oldTelemetry.kmhAt(time)==referenceTelemetry.kmhAt(time))
        check(oldTelemetry.gearAt(time)==referenceTelemetry.gearAt(time))
    }
    telemetry.add(208_000L,12,5)
    val nextTelemetry=telemetry.build()
    check(telemetry.build()===nextTelemetry)
    check(oldTelemetry.kmhAt(208_000L)!=12&&nextTelemetry.kmhAt(208_000L)==12)
    check(telemetry.build(false).kmhAt(208_000L)==12)
    println("A3_RETAINED_LIVE_TELEMETRY_HOST_JNI_PASS samples=2080 native_speed_gear=EXACT separate_timestamps=EXACT old_publication=IMMUTABLE disabled=JVM_FALLBACK")
}
