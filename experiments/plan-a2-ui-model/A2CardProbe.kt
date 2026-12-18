package app.grandvisor

/** Isolated synthetic host probe. Actual Kotlin layout policy is the control. */
object A2CardProbe {
    @JvmStatic private external fun nativeWidth(width:Float,posters:Boolean,scale:Float,portrait:Boolean):Float
    private data class Input(val width:Float,val posters:Boolean,val scale:Float,val portrait:Boolean)
    @Volatile private var witness=0f

    @JvmStatic fun main(args:Array<String>) {
        System.load(args.single())
        val widths=listOf(Float.NaN,Float.POSITIVE_INFINITY,Float.NEGATIVE_INFINITY,-1f,0f,0.1f,1f,239f,
            319.999f,320f,360f,412f,499.999f,500f,719.999f,720f,960f,1200f,1920f,Float.MAX_VALUE)
        val scales=listOf(Float.NaN, Float.POSITIVE_INFINITY,-1f,1f,1.3f,1.749f,1.75f,2f,3f)
        val boundary=widths.flatMap{w->scales.flatMap{s->listOf(false,true).flatMap{p->
            listOf(false,true).map{portrait->Input(w,p,s,portrait)}
        }}}
        val rng=java.util.Random(2151)
        val inputs=(boundary+List(4096){Input(rng.nextFloat()*1920f,rng.nextBoolean(),rng.nextFloat()*3,rng.nextBoolean())}).toTypedArray()
        for(i in inputs){
            val reference=BrowseLayoutPolicy.cardWidthDp(i.width,i.posters,i.scale,i.portrait)
            val native=nativeWidth(i.width,i.posters,i.scale,i.portrait)
            check(reference.toRawBits()==native.toRawBits()){"Parity mismatch: $i kotlin=$reference native=$native"}
        }
        fun run(native:Boolean,iterations:Int):Long {
            var sum=0f
            val start=System.nanoTime()
            repeat(iterations){index->
                val i=inputs[index%inputs.size]
                val v=if(native)nativeWidth(i.width,i.posters,i.scale,i.portrait)
                    else BrowseLayoutPolicy.cardWidthDp(i.width,i.posters,i.scale,i.portrait)
                // Prevent an unused result or a constant-folded input shortcut.
                sum+=v
            }
            witness=sum
            return System.nanoTime()-start
        }
        repeat(6){run(false,200_000);run(true,200_000)}
        val count=1_000_000
        val kotlin=mutableListOf<Long>();val rust=mutableListOf<Long>()
        repeat(8){pair->
            if(pair%2==0){kotlin+=run(false,count);rust+=run(true,count)}
            else{rust+=run(true,count);kotlin+=run(false,count)}
        }
        fun median(rows:List<Long>)=rows.sorted().let{(it[3].toDouble()+it[4])/2/count}
        println("A2_UI_MODEL_HOST_ONLY parity=${inputs.size} exactBits=true iterationsPerArm=$count pairs=8")
        println("kotlinNs=${kotlin.map{it.toDouble()/count}} rustJniNs=${rust.map{it.toDouble()/count}}")
        println("kotlinMedianNs=${median(kotlin)} rustJniMedianNs=${median(rust)}")
        println("scope=HOST_JVM_SCALAR_ONLY noAndroidPssOrDpadEvidence=true")
    }
}
