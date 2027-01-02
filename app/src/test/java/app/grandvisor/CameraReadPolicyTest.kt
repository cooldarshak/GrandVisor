package app.grandvisor

import app.grandvisor.tiled.F1HlsFeedCapture.PickerMediaWindow
import org.junit.Assert.*
import org.junit.Test

class CameraReadPolicyTest {
    @Test fun a13Prefers270ThenLowestCompatibleOffer() {
        assertEquals(270, CameraReadPolicy.a13InitialHeight(listOf(180, 540, 270)))
        assertEquals(360, CameraReadPolicy.a13InitialHeight(listOf(540, -1, 360, 720)))
        assertEquals(180, CameraReadPolicy.a13InitialHeight(listOf(720, 180, 0)))
        assertNull(CameraReadPolicy.a13InitialHeight(listOf(0, -1, 2160)))
    }

    @Test fun explicit1080IsRestoredAfterTheInitialOnboardRequest() {
        val explicit = CameraReadPolicy.quality(VideoQuality.P1080, driver = true, explicit = true)
        val inherited = CameraReadPolicy.quality(VideoQuality.P1080, driver = true, explicit = false)
        assertEquals(VideoQuality.P270, CameraReadPolicy.initialOnboardQuality(explicit, 270))
        assertEquals(VideoQuality.P1080, explicit)
        assertEquals(VideoQuality.P540, inherited)
        assertEquals(VideoQuality.P540, CameraReadPolicy.initialOnboardQuality(inherited, 720))
        assertEquals(VideoQuality.P360, CameraReadPolicy.initialOnboardQuality(VideoQuality.P360, 540))
        assertEquals(VideoQuality.P270, CameraReadPolicy.initialOnboardQuality(explicit, null))
    }

    @Test fun driverQualityDoesNotChangeProgrammeOrOverrides() {
        for (q in VideoQuality.entries) {
            assertEquals(q,CameraReadPolicy.quality(q,false,false))
            assertEquals(q,CameraReadPolicy.quality(q,true,true))
            val expected = if (q == VideoQuality.AUTO || q.targetHeight > 540) VideoQuality.P540 else q
            assertEquals(expected,CameraReadPolicy.quality(q,true,false))
        }
        for (cap in listOf(540,720,1080)) assertEquals(cap, CameraReadPolicy.mixedCeiling(
            listOf(VideoQuality.AUTO,VideoQuality.P540),cap))
        assertEquals(1080,CameraReadPolicy.mixedCeiling(listOf(VideoQuality.P1080,VideoQuality.P540),720))
    }

    @Test fun stableViewportCanStartTwoButMayOnlyExpandOnMotionEvidence() {
        val budget = CameraPreparationBudget()
        val owner = Any()
        fun limit(spare: Int, stable: Boolean = true, pressure: Boolean = false, tv: Boolean = false,
                  grow: Boolean = true) = budget.viewport(owner,3,250,tv,false,stable,pressure,1,spare,9,grow)
        assertEquals(0,limit(0,grow=false))
        assertEquals(0,limit(0,tv=true))
        assertEquals(0,limit(3,stable=false))
        assertEquals(2,limit(0))
        assertEquals(2,limit(4))
        budget.observed(Any(),3,2,250)
        assertEquals(2,limit(4))
        budget.observed(owner,3,2,200)
        assertEquals(2,limit(4))
        budget.observed(owner,3,2,250)
        assertEquals(3,limit(4))
        assertEquals(0,limit(4,pressure=true))
        assertEquals(2,limit(4))
        assertEquals(1,limit(4,tv=true))
    }

    @Test fun reserveBothSidesBeforeAnotherForecast() {
        val roster = (1..4).associate { it.toString() to listOf(Channel("Car",it,racingNumber=it)) }
        val first = DirectorShot(DirectorView.OVERTAKES,listOf("1","2"),2100)
        val second = DirectorShot(DirectorView.OVERTAKES,listOf("3","4"),2200)
        val shots = listOf(second,first)
        fun ranked(room: Int) = CameraReadPolicy.participants(shots,roster,room).keys.map { it.racingNumber }
        assertEquals(emptyList<Int>(),ranked(0))
        assertEquals(listOf(1),ranked(1))
        assertEquals(listOf(1,2),ranked(2))
        assertEquals(listOf(1,2),ranked(3))
        assertEquals(listOf(1,2,3,4),ranked(4))
        val overlap = second.copy(drivers=listOf("1","3"))
        val due = CameraReadPolicy.participants(listOf(first,overlap),roster,3)
        assertEquals(3,due.size)
        assertSame(first,due[roster.getValue("1").single()])
    }

    @Test fun forecastChoosesTheReconstructableParentWithEnoughTime() {
        val event = PickerMediaWindow(0,1000,1_920_000,400)
        val successor = PickerMediaWindow(1920,1_921_000,1_920_000)
        assertEquals(event,forecastVideoParent(event,event,successor,400))
        assertEquals(successor,forecastVideoParent(event,event,successor,1710))
        assertNull(forecastVideoParent(event,successor.copy(programmeStartUs=5000000),successor,4000))
        assertNull(forecastVideoParent(event,null,successor,1800))
    }

    @Test fun markerPressureDoesNotChangeTheVideoClockOrSpeedUpConstrainedTv() {
        assertEquals(15_000_000L,thermalMarkerInterval(2,15_000_000L))
        assertEquals(32_000_000L,thermalMarkerInterval(3,15_000_000L))
        assertEquals(48_000_000L,thermalMarkerInterval(3,48_000_000L))
        assertEquals(64_000_000L,thermalMarkerInterval(4,15_000_000L))
    }
}
