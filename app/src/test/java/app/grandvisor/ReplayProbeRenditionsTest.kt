package app.grandvisor

import org.junit.Test

class ReplayProbeRenditionsTest {
    @Test fun adaptiveCaptureReusesOnlyExactOwnerAndGroupAndSurvivesRawDeletion() {
        val dir=java.nio.file.Files.createTempDirectory("replay-inputs").toFile()
        try {
            val a=Any()
            val b=Any()
            fun file(name:String)=dir.resolve(name).apply { writeText(name) }
            val primary=file("primary")
            val inputs=AdaptiveReplayInputs(a,b,8,primary,file("forced"),10,file("extra"))
            val target=dir.resolve("high-0")
            check(!inputs.reuse(b,8,target,10))
            check(!inputs.reuse(a,9,target,10))
            check(!inputs.reuse(Any(),8,target,10))
            check(!inputs.reuse(a,8,target,6))
            check(inputs.reuse(a,8,target,10))
            check(!inputs.reuse(b,9,target,10))
            check(inputs.reuse(b,9,dir.resolve("low-1"),10))
            check(inputs.reuse(a,10,dir.resolve("high-2"),10))
            check(primary.delete())
            check(target.readText()=="primary")
            check(dir.resolve("low-1").readText()=="forced")
            check(dir.resolve("high-2").readText()=="extra")
        } finally { dir.deleteRecursively() }
    }

    @Test fun mixedAtlasKeepsEverySlotHeight() {
        val sizes = mapOf("main" to (1920 to 1080), "a" to (960 to 540), "b" to (960 to 540))
        val labels = sizes.keys.toList()
        check(ReplayProbeRenditions.replacement(labels, sizes, 2, "c") ==
            mapOf("main" to 1080, "a" to 540, "c" to 540))
        check(ReplayProbeRenditions.replacement(labels, sizes, 2, "a") == null)
        check(ReplayProbeRenditions.replacement(labels, sizes - "a", 2, "c") == null)
    }

    @Test fun alternateRequiresConsistentDirectionAcrossAllSlots() {
        check(ReplayProbeRenditions.alternate(listOf(1080,540,540), setOf(540,720,1080)) == 540)
        check(ReplayProbeRenditions.alternate(listOf(540,1080), setOf(720)) == null)
        check(ReplayProbeRenditions.alternate(listOf(540,540), setOf(540,1080)) == 1080)
        check(ReplayProbeRenditions.alternate(listOf(540), setOf(540)) == null)
    }
}
