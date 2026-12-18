package app.grandvisor

// Minimal host-only stand-ins for platform logging and the production
// OverlayMotionCar interface. Actual adapter, damping and JNI are compiled
// directly from their production source, not reimplemented here.
internal enum class LapState { UNKNOWN }
internal class TrackGeometry(val outline:FloatArray){fun retainedNativeCircuit():app.grandvisor.tiled.NativeHotPath.CircuitGeometry?=null}
internal interface OverlayMotionCar { val number:String; val x:Float; val y:Float; val state:LapState }
internal class OverlayDrawCar(override val number:String):OverlayMotionCar {
    override var x=0f
    override var y=0f
    override var state=LapState.UNKNOWN
    internal var sourceIndex=-1
}
internal data class ProbeCar(override val number:String,override val x:Float,override val y:Float):OverlayMotionCar {
    override val state=LapState.UNKNOWN
}
internal object PlanIHudTrace {
    fun enabled()=false
    @Suppress("UNUSED_PARAMETER") fun quality(name:String,value:Double,bad:Boolean=false) {}
}
fun main(){
    val projection=floatArrayOf(0f,1f,2f,10f,20f,-5f,30f)
    val roster=(1..32).map{it.toString()}
    for((number,index) in listOf("1" to 1,"2" to 0,"2" to 32)){
        val rejected=NativeMapPoseCandidate(projection,roster)
        check(rejected.nativeOwner>0)
        val first=OverlayDrawCar("1").apply{sourceIndex=0}
        val second=OverlayDrawCar(number).apply{sourceIndex=index}
        val inputs=listOf(first,second)
        var fallbacks=0
        val ref=dispatchMapPose(
            fused={ if(rejected.drawFused(inputs,FloatArray(66)){_,_,_->error("invalid marker placed")})inputs else null },
            sample={ listOf(first) },
            packet={ rejected.draw(it,100,0,1f){_,_,_->error("failed owner reused")} },
            reference={ fallbacks++ })
        check(fallbacks==1 && ref==listOf(first) && rejected.nativeOwner==0L)
        rejected.close()
        rejected.close()
    }
    println("A31_MAP_FUSED_REJECTION_PASS duplicateDriver=ZERO duplicateSource=ZERO referenceConsumers=1")
    val aliasOwner=app.grandvisor.tiled.NativeHotPath.createRetainedMapPose(projection)
    check(aliasOwner>0L)
    val shared=java.nio.ByteBuffer.allocateDirect(32*12).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    val overlappingOutput=shared.duplicate().apply { position(0); limit(32*8) }.slice()
    check(!app.grandvisor.tiled.NativeHotPath.retainedMapPoseFrame(aliasOwner,100,1,1.5f,1,shared,overlappingOutput))
    check(app.grandvisor.tiled.NativeHotPath.destroyRetainedMapPose(aliasOwner))
    val candidate=NativeMapPoseCandidate(projection,roster)
    val slotByNumber=roster.withIndex().associate{it.value to it.index}
    val projectedBySource=FloatArray(roster.size*2)
    val fusedCars=ArrayList<OverlayDrawCar>(roster.size)
    var reference=MapDotMotion()
    val rng=java.util.Random(172)
    var commands=0L
    var fusedAdapterCommands=0L
    var maxError=0f
    var time=100L
    var epoch=1L
    repeat(1200){frame->
        if(frame%93==0){epoch++;time=100}
        else time+=when(frame%7){0->0;1->16;2->17;3->351;else->8}
        if(frame==600){candidate.qualityTraceControl();reference=MapDotMotion()}
        val cars=roster.shuffled(kotlin.random.Random(frame)).take(frame%33).map { id ->
            ProbeCar(id,rng.nextFloat()*500f-200f,rng.nextFloat()*400f-100f)
        }
        val lag=if(frame%11==0)0f else 1.5f
        reference.beginFrame(time,epoch)
        var count=0
        check(candidate.draw(cars,time,epoch,lag){car,x,y->
            val expected=reference.sample(car.number,10f+(-car.y+5f)*2f,20f+(30f-car.x)*2f,lag)
            val error=maxOf(kotlin.math.abs(expected.x-x),kotlin.math.abs(expected.y-y))
            check(error<=0.001f){"frame=$frame driver=${car.number} error=$error"}
            check(car===cars[count++]);commands++;maxError=maxOf(maxError,error)
            val source=slotByNumber.getValue(car.number)*2
            projectedBySource[source]=x;projectedBySource[source+1]=y
        }){"valid frame rejected $frame"}
        check(count==cars.size)
        fusedCars.clear()
        for(car in cars)fusedCars.add(OverlayDrawCar(car.number).also{
            it.x=car.x;it.y=car.y;it.sourceIndex=slotByNumber.getValue(car.number)
        })
        var fusedCount=0
        check(candidate.drawFused(fusedCars,projectedBySource){car,x,y->
            val at=slotByNumber.getValue(car.number)*2
            check(x==projectedBySource[at]&&y==projectedBySource[at+1])
            fusedCount++;fusedAdapterCommands++
        }){"fused projected adapter rejected $frame"}
        check(fusedCount==cars.size)
    }
    val a=ProbeCar("1",1f,2f)
    check(!candidate.draw(listOf(a,a),time+16,epoch,1.5f){_,_,_->error("duplicate produced a command")})
    check(!candidate.draw(listOf(a),time+32,epoch,1.5f){_,_,_->error("failed owner reentered")})
    val invalid=NativeMapPoseCandidate(floatArrayOf(Float.NaN,1f,2f,10f,20f,-5f,30f),roster)
    check(!invalid.draw(listOf(a),time,epoch,1.5f){_,_,_->error("invalid projection drew")})
    println("A2_MAP_POSE_HOST_JNI_PASS frames=1200 commands=$commands fusedAdapterFrames=1200 fusedAdapterCommands=$fusedAdapterCommands maxErrorPx=$maxError duplicate=REJECTED invalid=REJECTED scope=JNI_POSE_AND_FUSED_CONSUMER_ADAPTER_NOT_ANDROID_DISPLAY")
    candidate.close()
    invalid.close()
    val probe=app.grandvisor.tiled.NativeHotPath.beginA3BoundaryProbe()
    check(probe>0)
    boundFusedProbe(projection)
    circuitProjectionProbe(projection)
    towerOrderProbe()
    boundFloorProbe()
    coordinateWindowProbe()
    castPredictionProbe()
    val actual=checkNotNull(app.grandvisor.tiled.NativeHotPath.finishA3BoundaryProbe(probe))
    check(actual.size==82&&actual[0]==probe&&actual[1]==0L)
    val mapAt=2
    check(actual[mapAt+1]>0&&actual[mapAt+2]>0&&actual[mapAt+3]>0&&actual[mapAt+6]>=actual[mapAt+1]*3)
    val floorAt=2+10
    check(actual[floorAt+1]>0&&actual[floorAt+2]==0L&&actual[floorAt+3]==actual[floorAt+1]*36)
    check(actual[floorAt+6]>=actual[floorAt+1]*2)
    val towerAt=2+20
    check(actual[towerAt+1]>0&&actual[towerAt+2]>=2*actual[towerAt+3])
    val castAt=2+30
    check(actual[castAt+1]>0&&actual[castAt+2]==0L&&actual[castAt+3]>0&&actual[castAt+8]>0)
    check(app.grandvisor.tiled.NativeHotPath.finishA3BoundaryProbe(probe)==null)
    println("A3_NATIVE_BOUNDARY_HOST_JNI_PASS floor_copied_bytes=EXACT map_locks=MEASURED tower_regions=EXACT prediction_allocations=MEASURED")
}

/** Execute the actual fused native JNI with non-roster source order, retirement,
 * seeks, gaps and compact histories; a separate pose reference sees the same active cars. */
private fun boundFusedProbe(projection:FloatArray){
    val ids=listOf("2","1","10")
    val moments=LongArray(64){if(it<32)1000L+it*20 else 7000L+(it-32)*20}
    val xs=ids.mapIndexed { i,_->FloatArray(moments.size){(it*10+i*100).toFloat()} }
    val ys=ids.mapIndexed { i,_->FloatArray(moments.size){(it*4+i*20).toFloat()} }
    val times=ids.map{requireNotNull(app.grandvisor.tiled.NativeHotPath.compactTimes(moments,moments.size))}
    val points=ids.indices.map{i->requireNotNull(app.grandvisor.tiled.NativeHotPath.compactCoordinates(xs[i],ys[i],moments.size))}
    val bound=requireNotNull(app.grandvisor.tiled.NativeHotPath.bindPositionSampler(times.map{it.handle()}.toLongArray(),points.map{it.handle()}.toLongArray(),IntArray(ids.size){moments.size},listOf(times,points)))
    val candidate=NativeMapPoseCandidate(projection,ids)
    val reference=MapDotMotion()
    val cursor=LongArray(3*ids.size){when(it%3){0->-1L;1->Long.MIN_VALUE;else->0L}}
    val raw=FloatArray(ids.size*2);val active=IntArray(ids.size);val projected=FloatArray(raw.size)
    val retired=IntArray(ids.size){1};val slots=IntArray(ids.size){candidate.slotFor(ids[it])}
    var count=0L
    try{
        repeat(1200){frame->
            val time=800L+(frame%500)*16
            val epoch=1L+frame/200
            retired[1]=if(frame%17 in 0..4)0 else 1
            val lag=1.5f
            check(bound.sampleMapPose(candidate.nativeOwner,time,epoch,lag,cursor,slots,retired,raw,active,projected))
            val cars=ArrayList<OverlayDrawCar>()
            val lo=(moments.indexOfLast{it<=time}).coerceIn(0,moments.size-2)
            val visible=time<=moments.last()&&(time<moments.first()||moments[lo+1]-moments[lo]<=5000)
            reference.beginFrame(time,epoch)
            for(i in ids.indices){
                check(active[i]==if(visible)1 else 0){"visibility frame=$frame id=${ids[i]} time=$time"}
                if(!visible||retired[i]==0)continue
                val f=((time-moments[lo]).coerceAtLeast(0)).toFloat()/(moments[lo+1]-moments[lo])
                val ex=xs[i][lo]+(xs[i][lo+1]-xs[i][lo])*f
                val ey=ys[i][lo]+(ys[i][lo+1]-ys[i][lo])*f
                check(kotlin.math.abs(ex-raw[2*i])<0.0001f&&kotlin.math.abs(ey-raw[2*i+1])<0.0001f)
                cars.add(OverlayDrawCar(ids[i]).also{it.sourceIndex=i;it.x=raw[2*i];it.y=raw[2*i+1]})
            }
            val submitted=dispatchMapPose<List<OverlayDrawCar>>(
                fused={
                    val accepted=candidate.drawFused(cars,projected){car,x,y->
                        val expected=reference.sample(car.number,10f+(-car.y+5f)*2f,20f+(30f-car.x)*2f,lag)
                        check(kotlin.math.abs(expected.x-x)<0.001f&&kotlin.math.abs(expected.y-y)<0.001f)
                        count++
                    }
                    if(accepted) cars else null
                },
                sample={error("second interpolation after native pose")},
                packet={error("second pose packet after native pose")},
                reference={error("second projection after native pose")})
            check(submitted===cars)
        }
        check(candidate.kotlinPacketCallsForDiagnostics==0L)
        check(!bound.sampleMapPose(candidate.nativeOwner,1000,8,1.5f,cursor,slots,retired,raw,active,raw))
        check(!bound.sampleMapPose(candidate.nativeOwner,1000,8,1.5f,cursor,slots,retired,raw,slots,projected))
        check(!bound.sampleMapPose(candidate.nativeOwner,1000,8,1.5f,cursor,slots,retired,raw,retired,projected))
        check(!bound.sampleMapPose(candidate.nativeOwner,1000,8,1.5f,cursor,intArrayOf(0,0,2),retired,raw,active,projected))
        val oldOwner=candidate.nativeOwner
        candidate.close()
        check(candidate.nativeOwner==0L)
        check(!bound.sampleMapPose(oldOwner,1000,8,1.5f,cursor,slots,retired,raw,active,projected))
    }finally{bound.close();candidate.close()}
    check(!bound.sampleMapPose(candidate.nativeOwner,1000,8,1.5f,cursor,slots,retired,raw,active,projected))
    println("A3_BOUND_MAP_FUSED_HOST_JNI_PASS frames=1200 commands=$count kotlin_pose_packet_calls=0 duplicate=REJECTED alias=REJECTED retired=REJECTED scope=ACTUAL_FUSED_JNI_NOT_ANDROID_DISPLAY")
}

private fun circuitProjectionProbe(projection:FloatArray){
    val outline=floatArrayOf(0f,0f,10f,0f,10f,20f,-5f,15f)
    val packet=java.nio.ByteBuffer.allocateDirect(8+8*outline.size)
    check(app.grandvisor.tiled.NativeHotPath.prepareGeometry(outline,packet))
    val out=FloatArray(outline.size)
    check(app.grandvisor.tiled.NativeHotPath.projectCircuitOutline(packet.asReadOnlyBuffer(),projection,out))
    check(out.contentEquals(floatArrayOf(20f,80f,20f,60f,-20f,60f,-10f,90f)))
    check(!app.grandvisor.tiled.NativeHotPath.projectCircuitOutline(packet,projection,FloatArray(6)))
    check(!app.grandvisor.tiled.NativeHotPath.projectCircuitOutline(packet,projection.copyOf().also{it[2]=0f},out))
    val owner=checkNotNull(app.grandvisor.tiled.NativeHotPath.createCircuitGeometry(outline))
    val nativeOut=FloatArray(outline.size)
    check(owner.outline(projection,nativeOut));check(nativeOut.contentEquals(out))
    val coords=floatArrayOf(1f,0f,10f,10f,0f,15f);val fractions=FloatArray(3);val ranks=IntArray(3)
    val reference=FloatArray(3);val refOrder=IntArray(3)
    check(owner.project(coords,3,fractions,ranks))
    check(app.grandvisor.tiled.NativeHotPath.projectGeometry(packet.asReadOnlyBuffer(),coords,3,reference,refOrder))
    check(fractions.contentEquals(reference)&&ranks.contentEquals(refOrder))
    check(!owner.project(coords,3,coords,ranks))
    val point=FloatArray(4);check(owner.point(0.5f,point));check(point.all{it.isFinite()})
    val ledger=checkNotNull(app.grandvisor.tiled.NativeHotPath.circuitOwnerSnapshot())
    check(ledger[0]>=1&&ledger[1]>=8+outline.size*8L)
    val geometry=TrackGeometry(outline)
    val sharedBefore=checkNotNull(app.grandvisor.tiled.NativeHotPath.circuitOwnerSnapshot())
    val first=NativeCircuitProjection(geometry);val second=NativeCircuitProjection(geometry)
    val sharedAfter=checkNotNull(app.grandvisor.tiled.NativeHotPath.circuitOwnerSnapshot())
    check(sharedAfter[0]==sharedBefore[0]+1&&sharedAfter[1]==sharedBefore[1]+8+outline.size*8L)
    check(first.projectOutline(projection)!!.contentEquals(out))
    check(second.projectOutline(projection)!!.contentEquals(out))
    java.lang.ref.Reference.reachabilityFence(arrayOf(owner,first,second))
    println("A3_CIRCUIT_NATIVE_OWNER_HOST_JNI_PASS projection=EXACT progress=EXACT alias=REJECTED geometry_jvm_direct_packets=0")
    println("A3_CIRCUIT_OUTLINE_HOST_JNI_PASS vertices=4 projection=EXACT invalid=REJECTED scope=STRUCTURAL_REVISION")
}

private fun towerOrderProbe(){
    val owner=checkNotNull(app.grandvisor.tiled.NativeHotPath.openTowerOrderOwner())
    val second=checkNotNull(app.grandvisor.tiled.NativeHotPath.openTowerOrderOwner())
    val ids=intArrayOf(4,1,7,2);val ranks=intArrayOf(2,1,1,99); val out=IntArray(4)
    try {
        check(owner.order(ids,ranks,4,out)==2);check(out.contentEquals(intArrayOf(1,2,0,3)))
        check(owner.order(ids,ranks,4,out)==1)
        check(second.order(ids,ranks,4,out)==2)
        check(owner.order(intArrayOf(7,4,2),intArrayOf(1,2,99),3,out)==2)
        check(out.take(3)==listOf(0,1,2))
        check(owner.order(intArrayOf(4,4),intArrayOf(1,2),2,out)==0)
        val packet=TowerRankPacket(4)
        packet.begin()
        val packed=packet.prepare(4){ranks[it]}
        check(owner.order(intArrayOf(4,4,7,2),packed,4,out)==0)
        val fallback=packet.prepare(4){error("repacked rejected ranks")}
        check(packed===fallback && app.grandvisor.tiled.NativeHotPath.rowOrder(fallback,4,out))
        packet.accept()
        check(out.contentEquals(intArrayOf(1,2,0,3)))
        check(runCatching{packet.beforeReference()}.isFailure)
        packet.begin()
        check(second.order(ids,packet.prepare(4){ranks[it]},4,out)==1)
        packet.accept()
        check(runCatching{packet.prepare(4){ranks[it]}}.isFailure)
        check(runCatching{packet.beforeReference()}.isFailure)
        println("A31_TOWER_DISPATCH_JNI_PASS retry=SAME_PACKET accepted=EXCLUSIVE")
        check(owner.order(ids,ranks,4,ids)==0)
        check(owner.order(ids,ranks,4,out)==2)
    }finally{owner.close();second.close()}
    check(owner.order(ids,ranks,4,out)==0)
    val owners=ArrayList<app.grandvisor.tiled.NativeHotPath.TowerOrderOwner>()
    try {
        repeat(64){owners.add(checkNotNull(app.grandvisor.tiled.NativeHotPath.openTowerOrderOwner()))}
        check(app.grandvisor.tiled.NativeHotPath.openTowerOrderOwner()==null)
        owners.removeAt(0).close()
        owners.add(checkNotNull(app.grandvisor.tiled.NativeHotPath.openTowerOrderOwner()))
    }finally{owners.forEach{it.close()}}
    println("A3_TOWER_ORDER_HOST_JNI_PASS stable_ties=EXACT reuse=EXACT generation=ISOLATED duplicate=REJECTED alias=REJECTED retired=REJECTED capacity=RETIRES kotlin_state_words=0")
}

private fun coordinateWindowProbe(){
    val x=floatArrayOf(1f,2f,3f,4f)
    val y=floatArrayOf(-3f,-4f,-5f,-6f)
    val a=checkNotNull(app.grandvisor.tiled.NativeHotPath.compactCoordinatesBlock(x,y,4))
    val b=checkNotNull(app.grandvisor.tiled.NativeHotPath.compactCoordinatesBlock(floatArrayOf(5f,6f),floatArrayOf(-7f,-8f),2))
    val points=checkNotNull(app.grandvisor.tiled.NativeHotPath.compactCoordinateWindow(arrayOf(a,b),intArrayOf(1,0),intArrayOf(3,2)))
    val times=checkNotNull(app.grandvisor.tiled.NativeHotPath.compactTimesBlock(longArrayOf(100,200,300,400,500),5))
    val binding=checkNotNull(app.grandvisor.tiled.NativeHotPath.bindPositionSampler(longArrayOf(times.handle()),longArrayOf(points.handle()),intArrayOf(5),arrayOf(times,points)))
    try{
        val state=longArrayOf(-1,Long.MIN_VALUE,0)
        val xy=FloatArray(2);val active=IntArray(1)
        check(binding.sample(350,state,xy,active)&&active[0]==1)
        check(xy.contentEquals(floatArrayOf(4.5f,-6.5f)))
        for(i in 0 until 5){check(points.xAt(i)==2f+i&&points.yAt(i)==-4f-i)}
        val memory=checkNotNull(app.grandvisor.tiled.NativeHotPath.compactTimingSnapshot())
        check(memory.size==24&&memory[20]>=1&&memory[21]>=24&&memory[22]>=5&&memory[23]>=2)
        check(app.grandvisor.tiled.NativeHotPath.compactCoordinateWindow(arrayOf(points),intArrayOf(0),intArrayOf(1))==null)
        check(app.grandvisor.tiled.NativeHotPath.compactCoordinateWindow(arrayOf(a),intArrayOf(3),intArrayOf(2))==null)
        println("A3_COORDINATE_WINDOW_HOST_JNI_PASS exact=5 shared_spans=2 bound_interpolation=EXACT invalid=REJECTED ledger=INDEX_ONLY")
    }finally{binding.close()}
}

private fun boundFloorProbe(){
    val a=longArrayOf(100L,200L,200L,1000L)
    val b=longArrayOf(Long.MAX_VALUE-4,Long.MAX_VALUE)
    val ta=checkNotNull(app.grandvisor.tiled.NativeHotPath.compactTimesBlock(a,a.size))
    val tb=checkNotNull(app.grandvisor.tiled.NativeHotPath.compactTimesBlock(b,b.size))
    val handles=longArrayOf(ta.handle(),0L,tb.handle());val counts=intArrayOf(a.size,0,b.size)
    val window=checkNotNull(app.grandvisor.tiled.NativeHotPath.compactTimeWindow(arrayOf(ta,tb),intArrayOf(0,0),intArrayOf(a.size,b.size)))
    val telemetry=checkNotNull(app.grandvisor.tiled.NativeHotPath.compactTelemetry(ShortArray(64){it.toShort()},64,16))
    val delta=checkNotNull(app.grandvisor.tiled.NativeHotPath.compactSnapshotDeltas(ShortArray(64*9){(it%9).toShort()},64))
    val graph=arrayOf(ta,tb)
    val sampler=checkNotNull(app.grandvisor.tiled.NativeHotPath.bindFloorSampler(handles,counts,graph))
    val indices=IntArray(3);val validity=LongArray(3)
    val histories=listOf(a,longArrayOf(),b)
    try {
        val memory=checkNotNull(app.grandvisor.tiled.NativeHotPath.compactTimingSnapshot())
        check(memory.size==24&&memory[1]==memory[0]*8+memory[2]*4)
        check(memory[7]>=128&&memory[8]>=64)
        check(memory[9]>=1&&memory[10]>=2*12&&memory[11]>=6&&memory[12]>=2)
        check(memory[13]>=1&&memory[14]>0&&memory[15]>=64)
        check(memory[18]>=1&&memory[19]>0)
        check(memory[1]+memory[4]+memory[7]+memory[10]+memory[14]+memory[21]<=64L*1024*1024)
        java.lang.ref.Reference.reachabilityFence(arrayOf(window,telemetry,delta))
        println("A3_COMPACT_TIMING_LEDGER_HOST_JNI_PASS schema=24 shared_window_index=SEPARATE dense_telemetry=EXACT snapshot_delta=SEPARATE floor_binding=CHARGED")
        for(now in listOf(Long.MIN_VALUE,0L,100L,101L,200L,201L,1000L,Long.MAX_VALUE-4,Long.MAX_VALUE-1,Long.MAX_VALUE,200L,0L)){
            indices.fill(Int.MAX_VALUE) // output is not a cursor input
            check(sampler.sample(now,indices,validity))
            val expected=histories.map{it.indexOfLast{time->time<=now}}.toIntArray()
            check(indices.contentEquals(expected))
            val lower=histories.mapIndexedNotNull{i,row->row.getOrNull(expected[i])}.maxOrNull()?:Long.MIN_VALUE
            val upper=histories.mapIndexedNotNull{i,row->row.getOrNull(expected[i]+1)}.minOrNull()
            check(validity.contentEquals(longArrayOf(lower,upper?:Long.MAX_VALUE,if(upper==null)1 else 0)))
        }
        check(!sampler.sample(100L,IntArray(2),validity))
        check(app.grandvisor.tiled.NativeHotPath.bindFloorSampler(handles,intArrayOf(3,0,2),graph)==null)
    }finally{sampler.close()}
    check(!sampler.sample(100L,indices,validity))
    val owners=ArrayList<app.grandvisor.tiled.NativeHotPath.FloorSampler>()
    try{
        repeat(64){owners.add(checkNotNull(app.grandvisor.tiled.NativeHotPath.bindFloorSampler(handles,counts,graph)))}
        check(app.grandvisor.tiled.NativeHotPath.bindFloorSampler(handles,counts,graph)==null)
        owners.removeAt(0).close()
        owners.add(checkNotNull(app.grandvisor.tiled.NativeHotPath.bindFloorSampler(handles,counts,graph)))
    }finally{owners.forEach{it.close()}}
    println("A3_BOUND_FLOOR_HOST_JNI_PASS parity=EXACT duplicate=EXACT backwards=EXACT max_timestamp=EXACT retired=REJECTED capacity=RETIRES kotlin_hint_words=0")
}

private fun castPredictionProbe(){
    val count=128
    val times=LongArray(count){i->i*100L+if(i>=64)8000L else 0L}
    val t=checkNotNull(app.grandvisor.tiled.NativeHotPath.compactTimes(times,count))
    val a=checkNotNull(app.grandvisor.tiled.NativeHotPath.compactCoordinates(FloatArray(count){it*2f},FloatArray(count){-it*3f},count))
    val b=checkNotNull(app.grandvisor.tiled.NativeHotPath.compactCoordinates(FloatArray(count){it*7f},FloatArray(count){it*5f},count))
    val handles=longArrayOf(t.handle(),t.handle());val points=longArrayOf(a.handle(),b.handle());val sizes=intArrayOf(count,count)
    val graph=arrayOf(t,a,b)
    val owner=checkNotNull(app.grandvisor.tiled.NativeHotPath.bindPositionSampler(handles,points,sizes,graph))
    val ref=checkNotNull(app.grandvisor.tiled.NativeHotPath.bindPositionSampler(handles,points,sizes,graph))
    val xy=FloatArray(24);val active=IntArray(12)
    val refXy=FloatArray(4);val refActive=IntArray(2)
    val states=Array(6){longArrayOf(-1,Long.MIN_VALUE,0,-1,Long.MIN_VALUE,0)}
    try{
        for((index,now)in listOf(-200L,0L,100L,6300L,6500L,14500L,21000L,1000L,1300L).withIndex()){
            val steps=if(index%2==0)3 else 6
            check(owner.samplePrediction(now,200L,steps,xy,active))
            for(step in 0 until steps){
                check(ref.sample(now+(step+1)*200L,states[step],refXy,refActive))
                check(xy.copyOfRange(step*4,step*4+4).contentEquals(refXy))
                check(active.copyOfRange(step*2,step*2+2).contentEquals(refActive))
            }
        }
        check(!owner.samplePrediction(0,200,7,xy,active))
        check(!owner.samplePrediction(Long.MAX_VALUE,200,3,xy,active))
        check(!owner.samplePrediction(0,200,6,FloatArray(1),active))
    }finally{owner.close();ref.close()}
    check(!owner.samplePrediction(0,200,3,xy,active))
    println("A3_CAST_PREDICTION_HOST_JNI_PASS endpoints=EXACT gap_seek=EXACT steps=3,6 kotlin_cursor_words=0 retired=REJECTED")
}
