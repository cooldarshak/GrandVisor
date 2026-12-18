package app.grandvisor

/**
 * Canonical requested vectors, not activation proof. Keep the legacy resolver
 * separate, since existing overlayRendererMode preferences and layout admission
 * must survive. No process-wide experiment flags are changed by this registry.
 */
internal object PlanJProfileRegistry {
    const val VERSION = 1
    enum class MapBackend { COMPOSE, RETAINED_COMPOSE, NATIVE, GLES }
    enum class TowerBackend { COMPOSE, HWUI, NATIVE, GLES }
    enum class PanelStrategy(val researchId: Int) { INLINE(0), SEPARATE(1), COMBINED(2), MAP_ONLY(3), TOWER_ONLY(4) }
    data class Vector(
        val map: MapBackend = MapBackend.COMPOSE,
        val tower: TowerBackend = TowerBackend.COMPOSE,
        val panel: PanelStrategy = PanelStrategy.INLINE,
        val atlas: Boolean = false,
        val instancing: Boolean = false,
        val coordinated: Boolean = false,
        val fineTower: Boolean = false,
        val plainMap: Boolean = false,
        val plainTower: Boolean = false,
        val fullTowerRedraw: Boolean = false,
        val rowOffscreen: Boolean = true,
        val raw: Boolean = false,
        val fullRawMap: Boolean = false,
        val fullRawTower: Boolean = false,
        val combinedRaw: Boolean = false,
        val damage: Boolean = false,
        val swappy: Boolean = false,
        val adpf: Boolean = false,
        val retainCircuit: Boolean = true,
        val retainMapEvents: Boolean = true,
        val motionAdmission: Boolean = false,
        val nativeRetainedHudCandidate: Boolean = false,
        val nativeRetainedTowerCandidate: Boolean = false,
    ) {
        val mapHosted get()=panel==PanelStrategy.MAP_ONLY || panel==PanelStrategy.SEPARATE || panel==PanelStrategy.COMBINED
        fun rawFor(role:String)=raw && if(role=="map")map==MapBackend.GLES else tower==TowerBackend.GLES
        fun dependencyErrors(): List<String> = buildList {
            if (instancing && !atlas) add("INSTANCING_REQUIRES_ATLAS")
            if (plainMap && map != MapBackend.NATIVE) add("PLAIN_MAP_REQUIRES_NATIVE")
            if (plainTower && tower != TowerBackend.NATIVE) add("PLAIN_TOWER_REQUIRES_NATIVE")
            if (fullRawMap && (!retainCircuit || !retainMapEvents)) add("FULL_RAW_MAP_REQUIRES_RETAINED_RASTER_LAYERS")
            if (fullRawMap && (!raw || map != MapBackend.GLES)) add("FULL_RAW_MAP_REQUIRES_RAW_GLES")
            if (fullRawTower && (!raw || tower != TowerBackend.GLES)) add("FULL_RAW_TOWER_REQUIRES_RAW_GLES")
            if (combinedRaw && (!fullRawMap || !fullRawTower)) add("COMBINED_RAW_REQUIRES_BOTH_FULL_RAW")
            if (tower == TowerBackend.HWUI && panel == PanelStrategy.INLINE) add("HWUI_REQUIRES_HOST")
            if (tower == TowerBackend.HWUI && panel == PanelStrategy.MAP_ONLY) add("HWUI_REQUIRES_TOWER_HOST")
        }
        /** Unsupported proof-only paths are rejected, never silently applied. */
        fun productionErrors(): List<String> = dependencyErrors() + buildList {
            if (raw && map!=MapBackend.GLES && tower!=TowerBackend.GLES) add("RAW_REQUIRES_GLES")
            // Isolation is a per-role contract. A raw GLES map and an HWUI
            // tower (or the reverse) own disjoint panels and are valid.
            // Only competing ownership of the SAME role is invalid.
            if (rawFor("map") && mapHosted) add("RAW_AND_HWUI_MAP_CANNOT_SHARE_PANEL")
            if (rawFor("tower") && panel in setOf(PanelStrategy.TOWER_ONLY,PanelStrategy.SEPARATE,PanelStrategy.COMBINED)) add("RAW_AND_HWUI_TOWER_CANNOT_SHARE_PANEL")
            if (combinedRaw && panel!=PanelStrategy.INLINE) add("COMBINED_RAW_REQUIRES_RAW_PANEL_STRATEGY")
            if (mapHosted && map !in setOf(MapBackend.COMPOSE,MapBackend.RETAINED_COMPOSE)) add("MAP_HOST_REQUIRES_COMPOSE_PAINTER")
            if (panel in setOf(PanelStrategy.TOWER_ONLY,PanelStrategy.SEPARATE,PanelStrategy.COMBINED) && tower != TowerBackend.HWUI) add("TOWER_HOST_REQUIRES_HWUI")
            val hasGles = map == MapBackend.GLES || tower == TowerBackend.GLES
            if (motionAdmission && (!hasGles || raw || damage)) add("MOTION_ADMISSION_REQUIRES_GLES_WITHOUT_RAW_OR_DAMAGE")
            if (nativeRetainedHudCandidate && map != MapBackend.GLES) add("RUST_HUD_REQUIRES_GLES_MAP")
            if (nativeRetainedTowerCandidate && tower != TowerBackend.GLES) add("RUST_TOWER_REQUIRES_GLES_TOWER")
            if ((nativeRetainedHudCandidate || nativeRetainedTowerCandidate) && (raw || atlas || instancing || damage || swappy)) add("RUST_HUD_REQUIRES_BASELINE_GLES2")
            if ((atlas || instancing || damage || swappy || adpf) && !hasGles) add("GL_FLAGS_REQUIRE_GLES")
            if (fullTowerRedraw && tower !in setOf(TowerBackend.COMPOSE,TowerBackend.HWUI)) add("FULL_TOWER_REDRAW_REQUIRES_COMPOSE_ROWS")
            if (fineTower && tower==TowerBackend.COMPOSE) add("FINE_SPRITE_TOWER_REQUIRES_SPRITE_BACKEND")
        }
    }
    enum class Kind { LEGACY, FIXED, DESIGN_PENDING, CUSTOM }
    data class Entry(val id: String, val label: String, val canonical: String, val kind: Kind,
        val vector: Vector? = null, val researchId: String? = null)
    // Shared clock is now part of the hardened standard profile; the former
    // independent-clock configuration remains available through Custom.
    private val independentGlesHwui = Vector(map=MapBackend.GLES,tower=TowerBackend.HWUI,panel=PanelStrategy.TOWER_ONLY)
    private val glesHwui = independentGlesHwui.copy(coordinated=true)
    private val engineHwui = glesHwui.copy(atlas=true,instancing=true,coordinated=true,fineTower=true)
    // Proposed, unmeasured: shared media clock, GLES moving markers over the
    // existing retained circuit, independently hosted dirty rows without the
    // per-row offscreen layer. Not an alias of the plain GLES/HWUI profile.
    private val granular = glesHwui.copy(coordinated=true,rowOffscreen=false)
    private val composeHwui = independentGlesHwui.copy(map=MapBackend.COMPOSE)
    private val atlasPlain = Vector(map=MapBackend.GLES,tower=TowerBackend.NATIVE,atlas=true,plainTower=true)
    private val atlasNative = atlasPlain.copy(instancing=true,plainTower=false)
    private val nativeHwui = independentGlesHwui.copy(map=MapBackend.NATIVE)
    private val rustHud = glesHwui.copy(nativeRetainedHudCandidate=true)
    private val towerBaseline = Vector(map=MapBackend.GLES,tower=TowerBackend.GLES,coordinated=true)
    private val rustTower = towerBaseline.copy(nativeRetainedTowerCandidate=true)

    val mobile = listOf(
        Entry("J-MOB-00","Current / Original / Standard","legacy",Kind.LEGACY),
        Entry("J-MOB-01","Granular Hybrid","granular",Kind.FIXED,granular),
        Entry("J-MOB-02","Retained Compose","retained-compose",Kind.FIXED,
            Vector(map=MapBackend.RETAINED_COMPOSE),"plan_map_retained"),
        Entry("J-MOB-03","GLES + HWUI","gles-hwui",Kind.FIXED,glesHwui,"plan_pair_gles_hwui"),
        Entry("J-MOB-04","Game Engine + HWUI","engine-hwui",Kind.FIXED,engineHwui,"plan_pair_engine_hwui"),
        Entry("J-MOB-05","Compose + HWUI","compose-hwui",Kind.FIXED,composeHwui,"plan_pair_compose_hwui"),
        Entry("J-MOB-06","GLES + Atlas + Plain Native","atlas-plain-native",Kind.FIXED,atlasPlain,"plan_pair_atlas_plain"),
        Entry("J-MOB-07","Custom Configuration","custom",Kind.CUSTOM),
        Entry("J-MOB-08","Rust retained GLES2 map candidate","rust-gles2-map",Kind.FIXED,rustHud),
    )
    val tv = listOf(
        Entry("J-TV-00","Current / Original / Standard","legacy",Kind.LEGACY),
        Entry("J-TV-01","Preferred Granular Hybrid","granular",Kind.FIXED,granular),
        Entry("J-TV-02","GLES + HWUI","gles-hwui",Kind.FIXED,glesHwui,"plan_pair_gles_hwui"),
        Entry("J-TV-03","GLES + Atlas + Instancing + Native","atlas-instanced-native",Kind.FIXED,atlasNative,"hybrid_gles_native"),
        Entry("J-TV-04","Optimized Game Engine + HWUI","engine-hwui",Kind.FIXED,engineHwui,"plan_pair_engine_hwui"),
        Entry("J-TV-05","Native + HWUI","native-hwui",Kind.FIXED,nativeHwui,"plan_pair_native_hwui"),
        Entry("J-TV-07","Custom Configuration","custom",Kind.CUSTOM),
        Entry("J-TV-08","Rust retained GLES2 map candidate","rust-gles2-map",Kind.FIXED,rustHud),
    )
    // A2 intentionally changes one renderer feature at a time. Keep these
    // experiments separate from the existing automatic named-profile inventory.
    val atlasQualification:List<Pair<String,Vector>> = listOf(
        "a2-gles-reference" to glesHwui,
        "a2-gles-atlas-only" to glesHwui.copy(atlas=true),
        "a2-gles-atlas-instancing" to glesHwui.copy(atlas=true,instancing=true)
    )
    // Independent tower comparisons use fixed reference vectors; changing
    // HWUI offscreen layers never changes the map. Fine region comparison
    // uses GLES for BOTH arms, because HWUI cannot emit tower sprites.
    private val towerGles = Vector(map=MapBackend.GLES,tower=TowerBackend.GLES,coordinated=true,atlas=true)
    private val fullRawHud = Vector(map=MapBackend.GLES,tower=TowerBackend.GLES,raw=true,fullRawMap=true,fullRawTower=true)
    val rendererQualification = atlasQualification + listOf(
        "a2-hwui-no-row-offscreen" to glesHwui.copy(rowOffscreen=false),
        "a2-gles-tower-whole-row" to towerGles,
        "a2-gles-tower-fine-regions" to towerGles.copy(fineTower=true),
        "a3-gles2-marker-reference" to glesHwui,
        "a3-rust-retained-marker-layer" to rustHud,
        "a3-gles2-tower-reference" to towerBaseline,
        "a3-rust-retained-tower-sprite-layer" to rustTower,
        "a3-separated-hud-surfaces" to fullRawHud,
        "a3-shared-hud-surface" to fullRawHud.copy(combinedRaw=true)
    )
    /** Finite representative dependency/feature coverage, not an infinite Custom Cartesian product. */
    val representativeCustom:List<Pair<String,Vector>> = listOf(
        "explicit-compose" to Vector(),
        "direct-circuit-events" to Vector(retainCircuit=false,retainMapEvents=false,fullTowerRedraw=true,rowOffscreen=false),
        "native-native" to Vector(map=MapBackend.NATIVE,tower=TowerBackend.NATIVE),
        "retained-native" to Vector(map=MapBackend.RETAINED_COMPOSE,tower=TowerBackend.NATIVE),
        "retained-hwui" to independentGlesHwui.copy(map=MapBackend.RETAINED_COMPOSE),
        "map-host" to Vector(panel=PanelStrategy.MAP_ONLY),
        "separate-hwui" to composeHwui.copy(panel=PanelStrategy.SEPARATE),
        "combined-hwui" to composeHwui.copy(panel=PanelStrategy.COMBINED),
        "raw-markers" to Vector(map=MapBackend.GLES,tower=TowerBackend.GLES,raw=true),
        "full-raw" to Vector(map=MapBackend.GLES,tower=TowerBackend.GLES,raw=true,fullRawMap=true,fullRawTower=true),
        "combined-raw" to Vector(map=MapBackend.GLES,tower=TowerBackend.GLES,raw=true,fullRawMap=true,fullRawTower=true,combinedRaw=true),
        "gl-extras" to Vector(map=MapBackend.GLES,tower=TowerBackend.GLES,atlas=true,instancing=true,coordinated=true,fineTower=true,damage=true,swappy=true,adpf=true),
        "raw-map-hwui-tower" to independentGlesHwui.copy(raw=true),
        "hwui-map-raw-tower" to Vector(map=MapBackend.RETAINED_COMPOSE,tower=TowerBackend.GLES,panel=PanelStrategy.MAP_ONLY,raw=true)
    // The A3 marker reference is the same exact vector as the A2 GLES/HWUI
    // reference above. Keep it in rendererQualification for its paired study,
    // but list the vector once in this distinct-vector coverage set.
    ) + rendererQualification.filterNot { it.first in setOf("a3-gles2-marker-reference","a3-separated-hud-surfaces","a3-shared-hud-surface") }
    // Historical explicit Compose is deliberately not the saved legacy choice.
    private val oldCompose = Entry("J-TV-06","Explicit Compose reference","explicit-compose",Kind.FIXED,Vector())
    fun find(id: String?): Entry? = (mobile + tv + oldCompose).firstOrNull { it.id == id }
}
