package app.grandvisor
import app.grandvisor.tiled.HevcArchiveAtlasPlan
import kotlin.math.*
private const val M = 1048576L
private fun areaFirst(n:Int,w:Int,h:Int,mw:Int,mh:Int):Pair<Int,Int>? = (1..n).map { it to (n+it-1)/it }.filter { it.first*w<=mw && it.second*h<=mh }.minWithOrNull(compareBy<Pair<Int,Int>> { it.first*it.second }.thenBy { if(it.first==1 || it.second==1) 1 else 0 }.thenBy { abs(ln((w.toDouble()*it.first/(h.toDouble()*it.second))/(16.0/9))) })
private fun atlas() {
    var cases=0; var improvements=0; var maxSaving=0.0
    for(n in 1..8) for((w,h) in listOf(480 to 272,960 to 544,1920 to 1088)) for(mw in listOf(1920,2880,4096)) for(mh in listOf(1088,1632,2176)) {
        val old=HevcArchiveAtlasPlan.choose(n,w,h,mw,mh); val best=areaFirst(n,w,h,mw,mh)
        check((old==null)==(best==null)); cases++
        if(old!=null && best!=null) { val a=old.columns*old.rows; val b=best.first*best.second; check(b<=a); if(b<a){ improvements++; maxSaving=max(maxSaving,100.0*(a-b)/a) }; if(n==3 && w==960 && mw==1920 && mh==2176) println("atlas example ${old.columns}x${old.rows} -> ${best.first}x${best.second}") }
    }
    println("atlas cases=$cases improvements=$improvements maxSavingPct=$maxSaving")
}
private fun policy():Pair<ArchiveForwardBufferPolicy,ArchiveForwardBufferPolicy.ProductionWindow> { val p=ArchiveForwardBufferPolicy(); val w=ArchiveForwardBufferPolicy.ProductionWindow(); p.bindProduction(w);p.select(true,1,2);return p to w }
private fun sample(p:ArchiveForwardBufferPolicy,w:ArchiveForwardBufferPolicy.ProductionWindow,i:Long,now:Long,prod:Long,caption:Boolean=true) { w.record(prod,5760,now); for(c in 0..2){ if(c==2&&!caption)continue;val id=i*3+c;p.startChild(id,c);p.complete(id,if(c==0) 500 else 100,5760,now) } }
private fun safety(){ val(p,w)=policy(); for(i in 0L..5L)sample(p,w,i,i*1000,800,false);check(p.target(5000,1f)==null);for(i in 6L..11L)sample(p,w,i,i*1000,800);val t=checkNotNull(p.target(11000,1f));check(t.highUs==25000000L);check(p.target(132000,1f)==null);for(b in listOf(36,48,55)){ val h=ArchiveBufferHold(b);check(!h.hold(t,t.lowUs-1,200*M));check(h.hold(t,t.lowUs,200*M));check(!h.hold(null,0,200*M)); };p.startChild(999,0,1);check(p.target(11001,1f)==null);println("policy safety: selected caption missing, stale, retry, floor and null reset PASS; floorUs=${t.lowUs} highUs=${t.highUs}") }
// Discrete deterministic fluid-byte model; not Media3 SampleQueue or actual network.
private fun sim(feeds:Int,scenario:String,budget:Int,speed:Float){
    val(p,w)=policy();val hold=ArchiveBufferHold(if(budget==0)55 else budget);var buffered=0.0; var pending=-1L;var duration=0L;var seq=0L;var started=false;var stalls=0;var stallMs=0L;var rebuffer=false;var lastRebuffer=-999999L;var peak=0.0;var sum=0.0;var ticks=0;var qualified=0;var bytesPerSegment=if(feeds==4) 8.0*M else 15.5*1000000;var queuedBytes=0.0
    for(now in 0L..600000L step 100){
        if(pending>=0 && now>=pending){ buffered+=5760;queuedBytes+=bytesPerSegment;sample(p,w,seq++,now,duration);pending=-1 }
        if(!started && buffered>=2000){started=true;rebuffer=false}
        if(started){ val used=min(buffered,100.0*speed);buffered-=used;queuedBytes=(queuedBytes-used*bytesPerSegment/5760).coerceAtLeast(0.0);if(used<100*speed){started=false;stalls++;rebuffer=true;lastRebuffer=now} };if(rebuffer)stallMs+=100
        val target=if(budget==0||rebuffer||now-lastRebuffer<120000)null else p.target(now,speed)
        if(target!=null)qualified++
        if(pending<0 && buffered<50000 && !hold.hold(target,(buffered*1000).toLong(),queuedBytes.toLong())){duration=when(scenario){"fast"->800;"variable"->if(seq%9==8L) 5200 else 1400;else->if(now in 180000..210000) 12000 else 1400}; pending=now+duration }
        if(now>=60000){peak=max(peak,queuedBytes/M);sum+=queuedBytes/M;ticks++}
    }
    println("buffer feeds=$feeds scenario=$scenario speed=$speed budget=$budget meanMiB=${"%.2f".format(java.util.Locale.US,sum/ticks)} peakMiB=${"%.2f".format(java.util.Locale.US,peak)} stalls=$stalls stallMs=$stallMs qualifiedTicks=$qualified")
}
private fun trim(){for(feeds in listOf(4,8))for(enabled in listOf(false,true)){val p=SteadyArchiveFreeTrimPolicy();var active=0;var free=0;var newBlocks=0;var trimmed=0;var maxTotal=0;var sum=0L;var count=0;var trimEvents=0;for(s in 0..120){val target=when{s<10->feeds*16;s<30->feeds*4;s<38->feeds*16;s<80->feeds*5;s<90->feeds*16;else->feeds*5};if(target>active){val need=target-active;val reuse=min(free,need);free-=reuse;newBlocks+=need-reuse}else free+=active-target;active=target;maxTotal=max(maxTotal,active+free);if(enabled&&p.observe(s*1000L,s !in 30..37 && s !in 80..89,free*M.toInt())){val drop=(free-2).coerceAtLeast(0);free-=drop;trimmed+=drop;trimEvents++};sum+=active+free;count++};check(active+free==newBlocks-trimmed);println("trim feeds=$feeds enabled=$enabled peakMiB=$maxTotal meanMiB=${"%.2f".format(java.util.Locale.US,sum.toDouble()/count)} finalFreeMiB=$free allocatedCumulativeMiB=$newBlocks trimmedMiB=$trimmed events=$trimEvents")}}
fun main(){atlas();safety();for(n in listOf(4,8))for(s in listOf("fast","variable","outage"))for(speed in listOf(1f,1.5f))for(b in listOf(0,36,48,55))sim(n,s,b,speed);trim()}
