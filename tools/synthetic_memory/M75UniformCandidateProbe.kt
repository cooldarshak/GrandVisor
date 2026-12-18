package app.grandvisor.tiled
fun main() {
    var cases=0; var smaller=0
    // Independent brute-force oracle over every bounded uniform rectangle;
    // reject a deterministic subset to exercise capability-aware enumeration.
    for (n in 1..24) for ((w,h) in listOf(960 to 544,960 to 512,480 to 272,1920 to 1088,128 to 64))
        for ((mw,mh) in listOf(1920 to 1632,4096 to 2176,3840 to 2048,960 to 3072,4096 to 4096))
            for (mode in 0..2) {
                val base=HevcArchiveAtlasPlan.choose(n,w,h,mw,mh)
                fun admitted(c:Int,r:Int):Boolean=when(mode){0->true;1->(c+r)%2==0;else->c%2==0}
                val expected=if(base==null) null else (1..n).flatMap { c -> (1..n).map{r->c to r} }
                    .filter{(c,r)->c*r>=n && c*r<base.columns*base.rows && c.toLong()*w<=mw && r.toLong()*h<=mh && admitted(c,r)}
                    .minOfOrNull{it.first*it.second}
                val actual=HevcArchiveAtlasPlan.smallerCandidate(n,w,h,mw,mh){plan,cw,ch->
                    check(cw==w*plan.columns && ch==h*plan.rows)
                    check(cw<=mw && ch<=mh)
                    admitted(plan.columns,plan.rows)
                }
                check(actual?.let{it.columns*it.rows}==expected){"$n $w $h $mw $mh mode=$mode expected=$expected actual=$actual"}
                if(actual!=null) smaller++
                cases++
            }
    check(HevcArchiveAtlasPlan.smallerCandidate(3,960,512,1920,1536){p,_,_->p.columns==1 && p.rows==3}==HevcArchiveAtlasPlan(1,3))
    check(HevcArchiveAtlasPlan.smallerCandidate(3,960,544,1920,1632){_,_,_->false}==null)
    check(HevcArchiveAtlasPlan.smallerCandidate(4,960,544,1920,1632){_,_,_->error("equal-area must not evaluate") }==null)
    check(HevcArchiveAtlasPlan.smallerCandidate(24,Int.MAX_VALUE,Int.MAX_VALUE,Int.MAX_VALUE,Int.MAX_VALUE){_,_,_->error("invalid geometry") }==null)
    check(HevcArchiveAtlasPlan.smallerCandidate(Int.MAX_VALUE,1,1,Int.MAX_VALUE,Int.MAX_VALUE){_,_,_->error("unsupported domain") }==null)
    check(HevcArchiveAtlasPlan.smallerCandidate(0,1,1,1,1){_,_,_->error("invalid input") }==null)
    println("PASS: $cases bounded uniform geometry/eligibility oracle cases; $smaller strictly smaller candidates; six explicit fallback/boundary checks; no production integration")
}
