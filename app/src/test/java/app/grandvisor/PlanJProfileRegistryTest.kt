package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanJProfileRegistryTest {
    @Test fun rustTowerCandidateChangesOnlyTowerOwnerAndRejectsUnsupportedVectors() {
        val reference = PlanJProfileRegistry.rendererQualification[8].second
        val candidate = PlanJProfileRegistry.rendererQualification[9].second
        assertEquals(reference.copy(nativeRetainedTowerCandidate=true), candidate)
        assertTrue(candidate.productionErrors().isEmpty())
        assertTrue(candidate.copy(tower=PlanJProfileRegistry.TowerBackend.HWUI).productionErrors().contains("RUST_TOWER_REQUIRES_GLES_TOWER"))
        assertTrue(candidate.copy(atlas=true).productionErrors().contains("RUST_HUD_REQUIRES_BASELINE_GLES2"))
        val decoded = PlanJSelectionCodec.decode(PlanJSelectionCodec.encode(PlanJSelection("J-MOB-07", candidate)))
        assertTrue(decoded.custom.nativeRetainedTowerCandidate)
    }
    @Test fun motionAdmissionIsIndependentAndRejectsUnsupportedOwners() {
        val candidate = PlanJProfileRegistry.Vector(map=PlanJProfileRegistry.MapBackend.GLES, motionAdmission=true)
        assertTrue(candidate.productionErrors().isEmpty())
        assertTrue(candidate.copy(raw=true).productionErrors().contains("MOTION_ADMISSION_REQUIRES_GLES_WITHOUT_RAW_OR_DAMAGE"))
        assertTrue(candidate.copy(damage=true).productionErrors().contains("MOTION_ADMISSION_REQUIRES_GLES_WITHOUT_RAW_OR_DAMAGE"))
        assertTrue(candidate.copy(map=PlanJProfileRegistry.MapBackend.COMPOSE).productionErrors().contains("MOTION_ADMISSION_REQUIRES_GLES_WITHOUT_RAW_OR_DAMAGE"))
        assertTrue(PlanJProfileRegistry.mobile.filter { it.vector != null }.all { it.vector?.motionAdmission == false })
    }
    @Test fun productionMobileDefaultDoesNotChangeTvProfiles(){
        val policy=PlanJDevicePolicy
        val profiles=PlanJProfileRegistry.mobile+PlanJProfileRegistry.tv
        for(profile in profiles){
            val saved=PlanJSelection(profile.id).canonicalized()
            assertEquals("J-MOB-03",policy.startup(false,saved).id)
            assertEquals(saved,policy.startup(true,saved))
            assertEquals(saved.custom,policy.startup(false,saved).custom)
        }
        val actual=policy.startup(false,PlanJSelection()).vector!!
        assertEquals(PlanJProfileRegistry.MapBackend.GLES,actual.map)
        assertEquals(PlanJProfileRegistry.TowerBackend.HWUI,actual.tower)
        assertEquals(PlanJProfileRegistry.PanelStrategy.TOWER_ONLY,actual.panel)
        assertFalse(actual.atlas)
        assertFalse(actual.instancing)
        // Hardened standard uses one clock without enabling atlas/instancing
        // or changing row compositing; Granular retains its separate identity.
        assertTrue(actual.coordinated)
        assertTrue(actual.rowOffscreen)
        for(base in listOf("planJSelection","planJCustom","planJLastWorking","overlayRendererMode",
            "overlayPerformanceHints","clearSceneSurfaceExperiment","independentTextureLatch")){
            assertEquals(base+"MobileV2",policy.key(base,false))
            assertEquals(base+"TvV2",policy.key(base,true))
        }
    }
    @Test fun preservesApprovedMenuCountsAndLegacyIdentity() {
        val r = PlanJProfileRegistry
        assertEquals(9,r.mobile.size)
        assertEquals(8,r.tv.size)
        assertEquals(r.find("J-MOB-00")!!.canonical,r.find("J-TV-00")!!.canonical)
        assertNull(r.find("J-MOB-00")!!.vector)
        assertNotEquals(r.find("J-TV-06")!!.canonical,r.find("J-TV-00")!!.canonical)
        assertNull(r.find("future-unknown"))
    }
    @Test fun rustRetainedHudIsAnExplicitBaselineGles2Candidate(){
        val vector=PlanJProfileRegistry.find("J-MOB-08")!!.vector!!
        assertTrue(vector.nativeRetainedHudCandidate)
        assertTrue(vector.productionErrors().isEmpty())
        assertEquals(PlanJProfileRegistry.find("J-MOB-03")!!.vector!!.copy(nativeRetainedHudCandidate=true),vector)
        assertTrue(vector.copy(map=PlanJProfileRegistry.MapBackend.COMPOSE).productionErrors().contains("RUST_HUD_REQUIRES_GLES_MAP"))
        assertTrue(vector.copy(atlas=true).productionErrors().contains("RUST_HUD_REQUIRES_BASELINE_GLES2"))
        assertTrue(PlanJSelectionCodec.decode(PlanJSelectionCodec.encode(PlanJSelection("J-MOB-08")))
            .vector!!.nativeRetainedHudCandidate)
    }
    @Test fun exactSharedAliasesAndDistinctAtlasProfiles() {
        val r = PlanJProfileRegistry
        assertEquals(r.find("J-MOB-03")!!.vector,r.find("J-TV-02")!!.vector)
        assertEquals(r.find("J-MOB-04")!!.vector,r.find("J-TV-04")!!.vector)
        val mobile = r.find("J-MOB-06")!!.vector!!
        val tv = r.find("J-TV-03")!!.vector!!
        assertTrue(mobile.atlas && mobile.plainTower && !mobile.instancing)
        assertTrue(tv.atlas && tv.instancing && !tv.plainTower)
        assertNotEquals(mobile,tv)
        assertTrue((r.mobile+r.tv).mapNotNull { it.vector }.all { it.dependencyErrors().isEmpty() })
    }
    @Test fun supportedCustomSurfaceStrategiesAreDistinct(){
        val r=PlanJProfileRegistry
        val map=PlanJProfileRegistry.Vector(panel=PlanJProfileRegistry.PanelStrategy.MAP_ONLY)
        val separate=map.copy(panel=PlanJProfileRegistry.PanelStrategy.SEPARATE,tower=PlanJProfileRegistry.TowerBackend.HWUI)
        assertTrue(map.productionErrors().isEmpty())
        assertTrue(r.representativeCustom.all{(_,v)->v.productionErrors().isEmpty()})
        val mixed=r.representativeCustom.filter{it.first in setOf("raw-map-hwui-tower","hwui-map-raw-tower")}
        assertEquals(2,mixed.size)
        assertTrue(mixed.all{(_,v)->v.rawFor("map")!=v.rawFor("tower")})
        assertTrue(mixed.all{(_,v)->v.copy(panel=PlanJProfileRegistry.PanelStrategy.COMBINED).productionErrors().isNotEmpty()})
        assertEquals(r.representativeCustom.size,r.representativeCustom.map{it.second}.distinct().size)
        assertTrue(separate.productionErrors().isEmpty())
        assertTrue(map.copy(map=PlanJProfileRegistry.MapBackend.GLES).productionErrors().isNotEmpty())
        assertTrue(separate.copy(panel=PlanJProfileRegistry.PanelStrategy.COMBINED).productionErrors().isEmpty())
        assertTrue(map.copy(panel=PlanJProfileRegistry.PanelStrategy.COMBINED).productionErrors().isNotEmpty())
        assertTrue(PlanJProfileRegistry.Vector(map=PlanJProfileRegistry.MapBackend.GLES,tower=PlanJProfileRegistry.TowerBackend.GLES,raw=true,fullRawMap=true,fullRawTower=true,combinedRaw=true).productionErrors().isEmpty())
    }
    @Test fun granularIsDistinctAndInvalidVectorsAreRejected() {
        val r = PlanJProfileRegistry
        val granular=r.find("J-MOB-01")!!.vector!!
        assertEquals(granular,r.find("J-TV-01")!!.vector)
        assertNotEquals(granular,r.find("J-MOB-03")!!.vector)
        assertTrue(granular.coordinated && !granular.rowOffscreen && !granular.atlas)
        assertTrue(PlanJProfileRegistry.Vector(raw=true).productionErrors().isNotEmpty())
        assertTrue(PlanJProfileRegistry.Vector(instancing=true).dependencyErrors().isNotEmpty())
        assertTrue(PlanJProfileRegistry.Vector(combinedRaw=true).dependencyErrors().isNotEmpty())
        assertTrue(PlanJProfileRegistry.Vector(plainTower=true).dependencyErrors().isNotEmpty())
        assertTrue(PlanJProfileRegistry.Vector(retainCircuit=false,retainMapEvents=false).productionErrors().isEmpty())
        assertTrue(PlanJProfileRegistry.Vector(map=PlanJProfileRegistry.MapBackend.GLES,raw=true,fullRawMap=true,retainCircuit=false).productionErrors().isNotEmpty())
    }

    @Test fun nativeCastNamedTvProfilesAdmitTrackAndTowerWithoutAliases(){
        val requested=setOf("map","tower")
        val profiles=PlanJAutoSchedule.profilesFor(true)
        assertEquals(10,profiles.size)
        for(profile in profiles){
            assertTrue(app.grandvisor.cast.receiverExcludedRoles(profile.vector,MapMode.TRACK,requested).isEmpty())
            if(profile.vector!=null)
                assertEquals(setOf("map"),app.grandvisor.cast.receiverExcludedRoles(profile.vector,MapMode.PIT,requested))
        }
        for((_,vector) in PlanJProfileRegistry.representativeCustom){
            for(mode in listOf(MapMode.TRACK,MapMode.EDGE)){
                assertTrue(app.grandvisor.cast.receiverExcludedRoles(vector,mode,requested).isEmpty())
                for(role in requested){
                    assertEquals(vector.rawFor(role),app.grandvisor.cast.receiverRawReason(vector,role)==null)
                }
            }
            assertEquals(setOf("map"),app.grandvisor.cast.receiverExcludedRoles(vector,MapMode.PIT,requested))
        }
    }
    @Test fun a2AtlasAndInstancingChangeOnlyOneFeatureAtATime(){
        val cases=PlanJProfileRegistry.atlasQualification
        assertEquals(3,cases.size)
        val baseline=cases[0].second
        val atlas=cases[1].second
        val instance=cases[2].second
        assertFalse(baseline.atlas)
        assertFalse(baseline.instancing)
        assertEquals(baseline.copy(atlas=true),atlas)
        assertEquals(atlas.copy(instancing=true),instance)
        assertTrue(cases.all{it.second.productionErrors().isEmpty()})
        assertTrue(PlanJProfileRegistry.representativeCustom.containsAll(cases))
    }
    @Test fun versionedAutomaticInventoryMatchesCanonicalPhoneAndTvRows(){
        assertEquals(1,PlanJProfileRegistry.VERSION)
        assertEquals(listOf("J-MOB-00","J-MOB-01","J-MOB-02","J-MOB-03","J-MOB-04","J-MOB-05","J-MOB-06","J-MOB-08"),
            PlanJAutoSchedule.profilesFor(false).map{it.id})
        assertEquals(listOf("J-MOB-00","J-MOB-01","J-MOB-03","J-TV-03","J-MOB-04","J-TV-05","J-MOB-08","J-MOB-02","J-MOB-05","J-MOB-06"),
            PlanJAutoSchedule.profilesFor(true).map{it.id})
    }
}
