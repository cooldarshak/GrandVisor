package app.grandvisor

import org.json.JSONObject

/** Device-local persistence; the experimental registry and codec stay intact. */
internal object PlanJDevicePolicy {
    const val MOBILE_DEFAULT="J-MOB-03"
    fun key(base:String,tv:Boolean)=base+(if(tv)"TvV2" else "MobileV2")
    fun startup(tv:Boolean,saved:PlanJSelection):PlanJSelection =
        if(tv)saved else PlanJSelection(MOBILE_DEFAULT,saved.custom)
}

/** One local role selection; aliases do not share persisted device state. */
internal data class PlanJSelection(val id: String = "J-MOB-00",
    val custom: PlanJProfileRegistry.Vector = PlanJProfileRegistry.Vector()) {
    // The immutable registry and custom vector cannot change during this selection.
    private val requestedEntry = PlanJProfileRegistry.find(id)
    val entry = requestedEntry ?: PlanJProfileRegistry.mobile.first()
    val vector = if (entry.kind == PlanJProfileRegistry.Kind.CUSTOM) custom else entry.vector
    /** Alias IDs persist as one representative so selecting another menu name
     * for the same vector does not create another engine or scene. */
    fun canonicalized():PlanJSelection {
        val representative=(PlanJProfileRegistry.mobile+PlanJProfileRegistry.tv).firstOrNull{it.canonical==entry.canonical}
        return if(representative==null)this else copy(id=representative.id)
    }
    fun errors(): List<String> = when {
        requestedEntry == null -> listOf("UNKNOWN_PROFILE")
        entry.kind == PlanJProfileRegistry.Kind.DESIGN_PENDING -> listOf("DESIGN_PENDING")
        else -> vector?.productionErrors().orEmpty()
    }
}

internal object PlanJSelectionCodec {
    fun encode(s: PlanJSelection): String {
        val v=s.custom
        return JSONObject().put("version",PlanJProfileRegistry.VERSION).put("id",s.id)
            .put("custom",JSONObject().put("map",v.map.name).put("tower",v.tower.name).put("panel",v.panel.name)
                .put("atlas",v.atlas).put("instancing",v.instancing).put("coordinated",v.coordinated)
                .put("fineTower",v.fineTower).put("plainMap",v.plainMap).put("plainTower",v.plainTower)
                .put("fullTowerRedraw",v.fullTowerRedraw).put("rowOffscreen",v.rowOffscreen)
                .put("raw",v.raw).put("fullRawMap",v.fullRawMap).put("fullRawTower",v.fullRawTower)
                .put("combinedRaw",v.combinedRaw).put("damage",v.damage).put("swappy",v.swappy).put("adpf",v.adpf)
                .put("retainCircuit",v.retainCircuit).put("retainMapEvents",v.retainMapEvents)
                .put("motionAdmission",v.motionAdmission).put("nativeRetainedHudCandidate",v.nativeRetainedHudCandidate)
                .put("nativeRetainedTowerCandidate",v.nativeRetainedTowerCandidate))
            .toString()
    }
    fun decode(value: String?): PlanJSelection {
        if(value==null)return PlanJSelection()
        return runCatching {
            val o=JSONObject(value)
            require(o.getInt("version")==PlanJProfileRegistry.VERSION)
            val c=o.getJSONObject("custom")
            val v=PlanJProfileRegistry.Vector(
                map=PlanJProfileRegistry.MapBackend.valueOf(c.getString("map")),
                tower=PlanJProfileRegistry.TowerBackend.valueOf(c.getString("tower")),
                panel=PlanJProfileRegistry.PanelStrategy.valueOf(c.getString("panel")),
                atlas=c.getBoolean("atlas"),instancing=c.getBoolean("instancing"),
                coordinated=c.getBoolean("coordinated"),fineTower=c.getBoolean("fineTower"),
                plainMap=c.getBoolean("plainMap"),plainTower=c.getBoolean("plainTower"),
                fullTowerRedraw=c.getBoolean("fullTowerRedraw"),rowOffscreen=c.getBoolean("rowOffscreen"),
                raw=c.getBoolean("raw"),fullRawMap=c.getBoolean("fullRawMap"),
                fullRawTower=c.getBoolean("fullRawTower"),combinedRaw=c.getBoolean("combinedRaw"),
                damage=c.getBoolean("damage"),swappy=c.getBoolean("swappy"),adpf=c.getBoolean("adpf"),
                retainCircuit=c.optBoolean("retainCircuit",true),retainMapEvents=c.optBoolean("retainMapEvents",true),
                motionAdmission=c.optBoolean("motionAdmission",false),
                nativeRetainedHudCandidate=c.optBoolean("nativeRetainedHudCandidate",false),
                nativeRetainedTowerCandidate=c.optBoolean("nativeRetainedTowerCandidate",false))
            val s=PlanJSelection(o.getString("id"),v)
            require(s.errors().isEmpty())
            s.canonicalized()
        }.getOrElse { PlanJSelection() }
    }
}
