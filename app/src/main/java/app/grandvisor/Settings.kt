package app.grandvisor

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Requested upper resolution for a feed, subject to the renditions F1 actually offers. */
enum class VideoQuality(
    val label: String,
    val maxWidth: Int,
    val maxHeight: Int,
    val targetHeight: Int,
) {
    AUTO("Auto", Int.MAX_VALUE, Int.MAX_VALUE, 0),
    P270("270p", 480, 270, 270),
    P360("360p", 640, 360, 360),
    P480("480p", 854, 480, 480),
    P540("540p", 960, 540, 540),
    P720("720p", 1280, 720, 720),
    P1080("1080p", 1920, 1080, 1080);

    companion object {
        fun fromPreference(value: String?): VideoQuality =
            values().firstOrNull { it.name == value } ?: AUTO
    }
}

/** Uses the same Leanback/UiMode checks as the viewer and remote-control path. */
internal fun isTvDevice(context: Context): Boolean =
    context.packageManager.hasSystemFeature("android.software.leanback") ||
        context.getSystemService(android.app.UiModeManager::class.java)?.currentModeType ==
        android.content.res.Configuration.UI_MODE_TYPE_TELEVISION

/** User-facing fields already provided by the unified onboard badge.
 * The driver identity is always visible. Existing installs default to all fields. */
internal enum class OnboardMetric(val label: String, val description: String) {
    SPEED("Speed", "Shows the car's speed when telemetry is available."),
    POSITION("Race position", "Shows the driver's current running position."),
    LAP_TIME("Lap time", "Shows the running or last lap time, including pit status."),
    GAP("Gap", "Shows the available timing gap."),
    SECTORS("Sector colours", "Shows the three sector timing indicators and personal/session best colours."),
}

internal val AppState.a13CacheEnabled: Boolean get() = settings.a13CacheEnabled

/** Choices that live one level down, in Settings, and survive restarts. */
enum class AppAppearance(val label: String) {
    DARK("Dark"), LIGHT("Light")
}

/** Names are persisted. A fixed palette never overwrites the user's preferred mode. */
enum class AppStyle(val label: String, val fixedMode: AppAppearance? = null) {
    DEFAULT("Default"), DOT_MATRIX("Dot Matrix"), MERCURY("Mercury"),
    LIQUID_GLASS("Liquid Glass"),
    SOFT_UI("Soft UI · Neumorphism", AppAppearance.LIGHT),
    NEO_BRUTALISM("Neo-Brutalism", AppAppearance.LIGHT),
    CLAY("Claymorphism", AppAppearance.LIGHT),
    PLASMA("Plasma Glow", AppAppearance.DARK),
    HARDWARE("Skeuomorphic Hardware", AppAppearance.LIGHT),
    RETRO("Retro OS · 1-bit"),
    SKETCH("Hand-drawn Sketch", AppAppearance.LIGHT),
    BAUHAUS("Bauhaus Geometric", AppAppearance.LIGHT),
    CRT("CRT Terminal", AppAppearance.DARK),
    SWISS("Swiss Editorial"),
    RISO("Risograph Print", AppAppearance.LIGHT);

    fun resolve(preference: AppAppearance) = fixedMode ?: preference
}

class Settings(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = context.getSharedPreferences(APP_PREFERENCES, Context.MODE_PRIVATE)

    // Separate phone/TV preferences; V1 remains untouched for downgrade.
    private val planJTvDevice = isTvDevice(appContext)
    var style by mutableStateOf(
        AppStyle.entries.firstOrNull { it.name == prefs.getString("appStyle", null) } ?: AppStyle.DEFAULT
    )
        private set

    fun updateStyle(value: AppStyle) {
        style = value
        prefs.edit().putString("appStyle", value.name).apply()
    }

    var appearance by mutableStateOf(
        AppAppearance.entries.firstOrNull { it.name == prefs.getString("appAppearance", null) }
            ?: AppAppearance.DARK,
    )
        private set

    fun updateAppearance(value: AppAppearance) {
        appearance = value
        prefs.edit().putString("appAppearance", value.name).apply()
    }

    private fun planJKey(base:String)=PlanJDevicePolicy.key(base,planJTvDevice)
    private fun planJSaved(base:String)=prefs.getString(planJKey(base),null)
        ?:prefs.getString(base+"V1",null)
    internal var mobileRendererExperiments by mutableStateOf(false)
        private set

    internal var overlayRendererMode by mutableStateOf(
        if(planJTvDevice)OverlayRendererMode.fromPreference(
            prefs.getString(planJKey("overlayRendererMode"),prefs.getString("overlayRendererMode",null)))
        else OverlayRendererMode.COMPOSE)
        private set
    internal fun updateOverlayRendererMode(value: OverlayRendererMode) {
        overlayRendererMode = value
        prefs.edit().putString(planJKey("overlayRendererMode"), value.name).apply()
    }

    internal var planJSelection by mutableStateOf(
        PlanJDevicePolicy.startup(planJTvDevice,PlanJSelectionCodec.decode(planJSaved("planJSelection"))))
        private set
    internal var planJCustom by mutableStateOf(planJSaved("planJCustom")?.let{PlanJSelectionCodec.decode(it).custom} ?: planJSelection.custom)
        private set
    internal var planJLastWorking by mutableStateOf(PlanJSelectionCodec.decode(planJSaved("planJLastWorking")))
        private set
    internal var planJRequestEpoch by mutableStateOf(0L)
        private set
    internal var planJRuntimeStatus by mutableStateOf("No local viewer activation recorded")
        private set
    private var planJDiagnosticOwner:Any?=null
    private var planJDiagnosticPrior:PlanJSelection?=null
    private var planJDiagnosticRestoreEpoch:Long?=null
    internal fun applyDiagnosticPlanJSelection(owner:Any,selection:PlanJSelection):Boolean {
        if(selection.errors().isNotEmpty()||planJDiagnosticOwner!=null&&planJDiagnosticOwner!==owner)return false
        if(planJDiagnosticOwner==null){planJDiagnosticOwner=owner;planJDiagnosticPrior=planJSelection}
        planJSelection=selection.canonicalized()
        planJRequestEpoch++
        planJRuntimeStatus="Requested; diagnostic renderer transition"
        return true
    }
    internal fun ownsDiagnosticPlanJSelection(owner:Any)=planJDiagnosticOwner===owner
    internal fun endDiagnosticPlanJSelection(owner:Any) {
        if(planJDiagnosticOwner!==owner)return
        val prior=planJDiagnosticPrior
        planJDiagnosticOwner=null;planJDiagnosticPrior=null
        if(prior!=null){planJSelection=prior;planJRequestEpoch++;planJDiagnosticRestoreEpoch=planJRequestEpoch;planJRuntimeStatus="Requested; restoring saved renderer"}
    }
    internal fun applyPlanJSelection(selection:PlanJSelection):Boolean {
        if(selection.errors().isNotEmpty())return false
        // A user request supersedes transient diagnostics, never vice versa.
        val wasDiagnostic=planJDiagnosticOwner!=null
        planJDiagnosticOwner=null;planJDiagnosticPrior=null;planJDiagnosticRestoreEpoch=null
        val candidate=selection.canonicalized()
        val canonical=if(candidate.entry.kind==PlanJProfileRegistry.Kind.CUSTOM)candidate else candidate.copy(custom=planJCustom)
        if(!wasDiagnostic&&planJSelection==canonical && (planJRuntimeStatus.startsWith("ACTIVATED") || planJRuntimeStatus.startsWith("ORIGINAL") || planJRuntimeStatus.startsWith("NO_ACTIVE_HUD")))return true
        val editor=prefs.edit().putString(planJKey("planJSelection"),PlanJSelectionCodec.encode(canonical))
        if(canonical.entry.kind==PlanJProfileRegistry.Kind.CUSTOM){
            planJCustom=canonical.custom
            editor.putString(planJKey("planJCustom"),PlanJSelectionCodec.encode(canonical))
        }
        editor.apply()
        planJSelection=canonical
        planJRequestEpoch++
        planJRuntimeStatus="Requested; waiting for local renderer transition"
        return true
    }
    internal fun reopenPlanJHud(){
        planJRequestEpoch++
        planJRuntimeStatus="Requested; reopening HUD owners only"
    }
    internal fun recordPlanJSwitchFailure(selection:PlanJSelection,attempt:Long,reason:String) {
        if(planJSelection==selection&&planJRequestEpoch==attempt)planJRuntimeStatus="Switch blocked: $reason. Safe inline HUD retained. Reopen HUD or restore Original after retirement."
    }
    internal fun recordPlanJRuntime(selection:PlanJSelection,attempt:Long,status:String,working:Boolean) {
        if(planJSelection!=selection||planJRequestEpoch!=attempt)return
        planJRuntimeStatus=status
        // Original remains separately restorable; do not erase the last
        // confirmed candidate when the user chooses the original renderer.
        if(planJDiagnosticOwner==null&&planJDiagnosticRestoreEpoch!=attempt&&working && selection.vector!=null && planJLastWorking!=selection){
            planJLastWorking=selection
            prefs.edit().putString(planJKey("planJLastWorking"),PlanJSelectionCodec.encode(selection)).apply()
        }
    }

    internal var overlayPerformanceHints by mutableStateOf(planJTvDevice &&
        prefs.getBoolean(planJKey("overlayPerformanceHints"),prefs.getBoolean("overlayPerformanceHints",false)))
        private set
    internal fun updateOverlayPerformanceHints(value: Boolean) {
        overlayPerformanceHints = value
        prefs.edit().putBoolean(planJKey("overlayPerformanceHints"), value).apply()
    }

    init {
        // Seal each role's migration independently; preserve old TV choices.
        prefs.edit()
            .putString(planJKey("planJSelection"),PlanJSelectionCodec.encode(planJSelection))
            .putString(planJKey("planJCustom"),PlanJSelectionCodec.encode(PlanJSelection("J-MOB-07",planJCustom)))
            .putString(planJKey("planJLastWorking"),PlanJSelectionCodec.encode(planJLastWorking))
            .putString(planJKey("overlayRendererMode"),overlayRendererMode.name)
            .putBoolean(planJKey("overlayPerformanceHints"),overlayPerformanceHints)
            .remove("nativeRustStitching")
            .apply()
    }

    internal fun updateMobileRendererExperiments(value:Boolean){
        if(planJTvDevice)return
        if(!value){
            if(!applyPlanJSelection(PlanJSelection(PlanJDevicePolicy.MOBILE_DEFAULT)))return
            updateOverlayRendererMode(OverlayRendererMode.COMPOSE)
            updateOverlayPerformanceHints(false)
        }
        mobileRendererExperiments=value
    }

    var diagnosticLogging by mutableStateOf(DiagnosticLogs.isEnabled(appContext))
        private set

    fun updateDiagnosticLogging(value: Boolean) {
        if(!value)PlanRProductionBenchmark.disable()
        diagnosticLogging = value
        DiagnosticLogs.setEnabled(appContext, value)
    }

    /** Which F1 TV player the app asks streams for. The web one is the tested default. */
    private val initialF1PlaybackSettings = readF1PlaybackSettings(prefs)
    var platform by mutableStateOf(initialF1PlaybackSettings.platform)
        private set
    /** Software DRM: what desktop Chrome gets, and what lets four feeds play at once. */
    var softwareDrm by mutableStateOf(initialF1PlaybackSettings.softwareDrm)
        private set
    var subtitles by mutableStateOf(prefs.getBoolean("subtitles", false))
        private set
    /** Auto follows commentary; explicit language only selects real offered F1 text tracks. */
    var captionLanguage by mutableStateOf(CaptionPolicy.normalizeLanguage(prefs.getString("captionLanguage", CaptionPolicy.AUTO)))
        private set
    var captionAppearance by mutableStateOf(CaptionAppearance(
        prefs.getInt("captionTextSize", 100).coerceIn(CaptionAppearance.TEXT_SIZE_RANGE),
        prefs.getInt("captionBackgroundOpacity", -1).takeIf { it in 0..100 },
    ))
        private set

    fun previewCaptionAppearance(value: CaptionAppearance) {
        captionAppearance = value
    }

    fun saveCaptionAppearance() {
        prefs.edit()
            .putInt("captionTextSize", captionAppearance.textSizePercent)
            .putInt("captionBackgroundOpacity", captionAppearance.backgroundOpacityPercent ?: -1)
            .apply()
    }

    var commentary by mutableStateOf(prefs.getString("commentary", "en") ?: "en")
        private set
    var showStats by mutableStateOf(prefs.getBoolean("showStats", false))
        private set

    /** The only production preference. Native admission and automatic safe
     * fallback for unsupported paths remain independently reported. */
    val nativeRustStitching: Boolean = true

    internal val cameraLevel: CameraLevel get() = (cameraTestMode?.let { CameraLevel.MOVING }) ?: storedCameraLevel
    private var storedCameraLevel by mutableStateOf(CameraLevel.entries.firstOrNull {
        it.name == prefs.getString("cameraPreparation",null)
    } ?: CameraLevel.MOVING)
        private set
    internal fun updateCameraLevel(value: CameraLevel) {
        storedCameraLevel = value
        prefs.edit().putString("cameraPreparation",value.name).apply()
    }
    internal var a13CacheEnabled by mutableStateOf(prefs.getBoolean("a13CacheEnabled", false))
        private set
    internal fun updateA13Cache(value: Boolean) {
        a13CacheEnabled = value
        prefs.edit().putBoolean("a13CacheEnabled", value).apply()
    }
    var predictCameras by mutableStateOf(prefs.getBoolean("cameraPrediction",true))
        private set
    fun updateCameraPrediction(value: Boolean) {
        predictCameras = value
        prefs.edit().putBoolean("cameraPrediction",value).apply()
    }
    var previewCameras by mutableStateOf(prefs.getBoolean("cameraSmallPreview",true))
        private set
    fun updateCameraPreviews(value: Boolean) {
        previewCameras = value
        prefs.edit().putBoolean("cameraSmallPreview",value).apply()
    }

    var thermalPlaybackAdaptation by mutableStateOf(prefs.getBoolean("thermalPlaybackAdaptation", true))
        private set

    fun updateThermalPlaybackAdaptation(value: Boolean) {
        thermalPlaybackAdaptation = value
        prefs.edit().putBoolean("thermalPlaybackAdaptation", value).apply()
        VideoThermalBudget.setAdaptation(value)
        val policy = VideoThermalBudget.policy
        appContext.sendBroadcast(android.content.Intent(VideoThermalBudget.POLICY_CHANGED)
            .setPackage(appContext.packageName)
            .putExtra("thermalPlaybackAdaptation", policy.enabled)
            .putExtra("thermalPolicyGenerationNs", policy.generationNs))
    }

    init { VideoThermalBudget.setAdaptation(thermalPlaybackAdaptation) }

    /** Opt-in clear GLES SurfaceView A/B. Never changes Widevine or decoder selection. */
    var clearSceneSurfaceExperiment by mutableStateOf(prefs.getBoolean(planJKey("clearSceneSurfaceExperiment"),prefs.getBoolean("clearSceneSurfaceExperiment", false)))
        private set

    fun updateClearSceneSurfaceExperiment(value: Boolean) {
        clearSceneSurfaceExperiment = value
        prefs.edit().putBoolean(planJKey("clearSceneSurfaceExperiment"), value).apply()
    }
    /** Session-only compatible clear renderer ownership experiment.
     * Default remains the qualified generation-specific owner. */
    var clearSceneOwnerReuseExperiment by mutableStateOf(false)
        private set
    fun updateClearSceneOwnerReuseExperiment(value:Boolean) { clearSceneOwnerReuseExperiment=value }

    /** Same-player clear finite source-only timeline preparation, qualification only. */
    var archiveTimelinePreflightExperiment by mutableStateOf(false)
        private set
    fun updateArchiveTimelinePreflightExperiment(value:Boolean) { archiveTimelinePreflightExperiment=value }

    /** Session-only diagnostic candidate; requires separate fallback qualification. */
    var descriptorOnlyClearTrial by mutableStateOf(false)
        private set
    fun updateDescriptorOnlyClearTrial(value:Boolean) { descriptorOnlyClearTrial=value }

    // Retired user-facing trials. Test B did not qualify the guarded loading
    // policy; mixed atlases cannot use the compact candidate. Keep the tested
    // baseline regardless of saved experimental values from older installs.
    val decoderLowLatencyTrial: Boolean = false
    val compactClearAtlasTrial: Boolean = false
    val archiveSoftBudgetMiB: Int = 55
    val archiveInFlightGuardTrial: Boolean = false
    val steadyArchiveFreeTrimTrial: Boolean = false

    init {
        prefs.edit()
            .remove("decoderLowLatencyTrial")
            .remove("compactClearAtlasTrial")
            .remove("archiveSoftBudgetMiB")
            .remove("archiveInFlightGuardTrial")
            .remove("steadyArchiveFreeTrimTrial")
            .apply()
    }

    var independentTextureLatch by mutableStateOf(prefs.getBoolean(planJKey("independentTextureLatch"),prefs.getBoolean("independentTextureLatch", true)))
        private set
    fun updateIndependentTextureLatch(value: Boolean) {
        independentTextureLatch = value
        prefs.edit().putBoolean(planJKey("independentTextureLatch"), value).apply()
    }
    init {
        prefs.edit().putBoolean(planJKey("clearSceneSurfaceExperiment"),clearSceneSurfaceExperiment)
            .putBoolean(planJKey("independentTextureLatch"),independentTextureLatch).apply()
    }

    var mapDriverSelection by mutableStateOf(prefs.getBoolean("mapDriverSelection", true))
        private set

    fun updateMapDriverSelection(value: Boolean) {
        mapDriverSelection = value
        prefs.edit().putBoolean("mapDriverSelection", value).apply()
    }

    /** Live races: a note near the end offering to vote for Driver of the Day. */
    var votePrompt by mutableStateOf(prefs.getBoolean("votePrompt", true))
        private set

    /** Existing explicit caps (including AUTO) always win over a device default. */
    var videoQuality by mutableStateOf(DevicePlaybackDefaults.quality(
        prefs.getString("videoQuality", null), isTvDevice(appContext),
        appContext.getSystemService(android.app.ActivityManager::class.java)?.isLowRamDevice == true))
        private set

    private val feedQualityOverrides = androidx.compose.runtime.mutableStateMapOf<String, VideoQuality>().apply {
        prefs.all.forEach { (key, value) ->
            if (key.startsWith(FEED_QUALITY_PREFIX) && value is String) {
                VideoQuality.entries.firstOrNull { it.name == value }?.let { quality ->
                    put(key.removePrefix(FEED_QUALITY_PREFIX), quality)
                }
            }
        }
    }

    /** Null means inherit the default; an explicit AUTO asks Media3 to adapt this feed. */
    fun feedVideoQualityOverride(label: String): VideoQuality? = feedQualityOverrides[label]
    internal fun planA22QualitySignature()=org.json.JSONArray(feedQualityOverrides.toSortedMap().map{(key,value)->org.json.JSONArray().put(key).put(value.name)}).toString()
    // Diagnostic quality is scoped to the actual in-app scenario runner.
    // It is never serialized or restored after process death.
    private val planRQualityOverrides=androidx.compose.runtime.mutableStateMapOf<String,VideoQuality>()
    internal fun setPlanRQuality(label:String,value:VideoQuality?){
        if(value==null)planRQualityOverrides.remove(label) else planRQualityOverrides[label]=value
    }
    internal fun hasQualityOverride(label: String): Boolean =
        label in planRQualityOverrides || label in feedQualityOverrides

    fun videoQualityForFeed(label: String): VideoQuality =
        planRQualityOverrides[label] ?: feedQualityOverrides[label] ?: videoQuality

    fun updateFeedVideoQuality(label: String, quality: VideoQuality?) {
        require(label.isNotBlank() && label.length <= 256)
        val editor = prefs.edit()
        if (quality == null) {
            feedQualityOverrides.remove(label)
            editor.remove(FEED_QUALITY_PREFIX + label)
        } else {
            feedQualityOverrides[label] = quality
            editor.putString(FEED_QUALITY_PREFIX + label, quality.name)
        }
        editor.apply()
    }

    /** The requested mode is retained even when a particular stream needs a safe fallback. */
    var decoderMode by mutableStateOf(
        DecoderMode.entries.firstOrNull { it.name == prefs.getString("decoderMode", null) } ?: DecoderMode.SINGLE
    )
        private set

    /** The onboards' speed, in [MPH] or [KMH]. */
    var speedUnit by mutableStateOf(prefs.getString("speedUnit", MPH) ?: MPH)
        private set

    fun updateVideoQuality(value: VideoQuality) {
        videoQuality = value
        prefs.edit().putString("videoQuality", value.name).apply()
    }

    fun updateDecoderMode(value: DecoderMode) { decoderMode = value; prefs.edit().putString("decoderMode", value.name).apply() }

    fun updatePlatform(value: String) { platform = value; prefs.edit().putString("platform", value).apply() }
    fun updateSoftwareDrm(value: Boolean) { softwareDrm = value; prefs.edit().putBoolean("softwareDrm", value).apply() }
    fun updateSubtitles(value: Boolean) { subtitles = value; prefs.edit().putBoolean("subtitles", value).apply() }
    fun updateCaptionLanguage(language: String) {
        captionLanguage = CaptionPolicy.normalizeLanguage(language)
        prefs.edit().putString("captionLanguage", captionLanguage).apply()
    }
    fun updateCommentary(value: String) { commentary = value; prefs.edit().putString("commentary", value).apply() }
    fun updateShowStats(value: Boolean) { showStats = value; prefs.edit().putBoolean("showStats", value).apply() }
    fun updateVotePrompt(value: Boolean) { votePrompt = value; prefs.edit().putBoolean("votePrompt", value).apply() }
    fun updateSpeedUnit(value: String) { speedUnit = value; prefs.edit().putString("speedUnit", value).apply() }

    internal var onboardMetrics by mutableStateOf(
        prefs.getStringSet("onboardMetrics", null)?.let { saved ->
            OnboardMetric.entries.filter { it.name in saved }.toSet()
        } ?: OnboardMetric.entries.toSet()
    )
        private set

    internal fun updateOnboardMetric(metric: OnboardMetric, enabled: Boolean) {
        onboardMetrics = if (enabled) onboardMetrics + metric else onboardMetrics - metric
        prefs.edit().putStringSet("onboardMetrics", onboardMetrics.map { it.name }.toSet()).apply()
    }

    // A12 preserves the configured preparation level and enabled event policy.
    internal var a12DirectorMode by mutableStateOf<DirectorMode?>(null)
    internal val directorMode: DirectorMode get() = a12DirectorMode ?: cameraTestMode ?: storedDirectorMode
    internal val configuredDirectorMode get() = storedDirectorMode
    private var storedDirectorMode by mutableStateOf(
        when (prefs.getString("smartDirectorMode", null)) {
            "SUGGEST" -> DirectorMode.SUGGEST
            "AUTO" -> DirectorMode.AUTO
            "SHADOW" -> DirectorMode.SHADOW
            else -> DirectorMode.OFF
        }
    )
        private set

    internal fun updateDirectorMode(mode: DirectorMode) {
        storedDirectorMode = mode
        prefs.edit().putString("smartDirectorMode", mode.name).apply()
    }

    // Never persist a diagnostic override. A process death, cancelled run or
    // route change must leave the viewer's chosen mode and views intact.
    internal var cameraTestMode by mutableStateOf<DirectorMode?>(null)

    // Absence of a preference means Auto. A viewer who explicitly picked
    // four (or six on TV) keeps that choice when upgrading.
    internal var directorVisiblePreference by mutableStateOf(
        prefs.getInt("directorVisibleLimit", 0).coerceIn(0, 9))
        private set
    internal val directorVisibleLimit get() = directorOnboardLimit(directorVisiblePreference)

    internal fun updateDirectorVisibleLimit(count: Int) {
        directorVisiblePreference = count.coerceIn(0, 9)
        prefs.edit().apply {
            if (directorVisiblePreference == 0) remove("directorVisibleLimit")
            else putInt("directorVisibleLimit", directorVisiblePreference)
        }.apply()
    }

    internal val directorViews: Set<DirectorView> get() = (if (cameraTestMode == DirectorMode.AUTO) DirectorView.entries.toSet() else null) ?: storedDirectorViews
    private var storedDirectorViews by mutableStateOf(
        prefs.getStringSet("smartDirectorViews", null)?.let { names ->
            DirectorView.entries.filter { it.name in names || it == DirectorView.PREDICTOR && ("BATTLE_PAIR" in names || "CLOSE_BATTLES" in names) }.toSet()
        } ?: DirectorView.entries.filter { view ->
            if (view == DirectorView.PIT_STOPS) prefs.getBoolean("directorPitOnboards", true) else view.defaultOn
        }.toSet()
    )
        private set

    internal val directorPitOnboards get() = DirectorView.PIT_STOPS in directorViews

    internal fun updateDirectorView(view: DirectorView, enabled: Boolean) {
        storedDirectorViews = if (enabled) storedDirectorViews + view else storedDirectorViews - view
        prefs.edit().putStringSet("smartDirectorViews", storedDirectorViews.map { it.name }.toSet()).apply()
    }

    internal var overtakeAlertsEnabled by mutableStateOf(
        if (prefs.contains(OVERTAKE_ALERTS_ENABLED)) prefs.getBoolean(OVERTAKE_ALERTS_ENABLED, false)
        else (directorMode == DirectorMode.AUTO || directorMode == DirectorMode.SUGGEST).also { enabled ->
            // Preserve what an upgraded viewer was seeing, then persist the
            // independent switch before either feature can change.
            prefs.edit().putBoolean(OVERTAKE_ALERTS_ENABLED, enabled).apply()
        }
    )
        private set

    internal fun updateOvertakeAlertsEnabled(enabled: Boolean) {
        if (overtakeAlertsEnabled == enabled) return
        overtakeAlertsEnabled = enabled
        prefs.edit().putBoolean(OVERTAKE_ALERTS_ENABLED, enabled).apply()
    }

    internal var overtakeOptions by mutableStateOf(OvertakeOptions(
        predictor=prefs.getBoolean("overtakePredictor",true),
        confirmed=prefs.getBoolean("overtakeConfirmed",true),
        thresholdMs=prefs.getInt("overtakeThresholdMs",200).takeIf{it in 1..5000}?:200,
        sc=prefs.getBoolean("overtakeSc",true),vsc=prefs.getBoolean("overtakeVsc",true),
        favouriteOnly=prefs.getBoolean("overtakeFavouriteOnly",false),
        favourites=prefs.getStringSet("overtakeFavourites",emptySet()).orEmpty().toSet(),
        sound=prefs.getBoolean("overtakeSound",false),
        size=prefs.getInt("overtakeSize",100).coerceIn(60,150),
        opacity=prefs.getInt("overtakeOpacity",90).coerceIn(30,100),
        durationMs=OvertakeDuration.normalize(prefs.getInt("overtakeDurationMs",OvertakeDuration.DEFAULT)),
    ))
        private set

    internal val activeOvertakeOptions: OvertakeOptions
        get() = if (overtakeAlertsEnabled) overtakeOptions
            else overtakeOptions.copy(predictor = false, confirmed = false)

    internal fun updateOvertakeOptions(v:OvertakeOptions){
        if(v.thresholdMs !in 1..5000||v.size !in 60..150||v.opacity !in 30..100||!OvertakeDuration.valid(v.durationMs)||v==overtakeOptions)return
        overtakeOptions=v
        prefs.edit().putBoolean("overtakePredictor",v.predictor).putBoolean("overtakeConfirmed",v.confirmed)
            .putInt("overtakeThresholdMs",v.thresholdMs).putBoolean("overtakeSc",v.sc)
            .putBoolean("overtakeVsc",v.vsc).putBoolean("overtakeFavouriteOnly",v.favouriteOnly)
            .putStringSet("overtakeFavourites",v.favourites.toSet()).putBoolean("overtakeSound",v.sound)
            .putInt("overtakeSize",v.size).putInt("overtakeOpacity",v.opacity)
            .putInt("overtakeDurationMs",v.durationMs).apply()
    }

    companion object {
        private const val APP_PREFERENCES = "f1mv"
        private const val OVERTAKE_ALERTS_ENABLED = "overtakeAlertsEnabled"
        private const val FEED_QUALITY_PREFIX = "feedVideoQuality/"
        const val MPH = "mph"
        const val KMH = "kmh"

        internal data class F1PlaybackSettings(val platform: String, val softwareDrm: Boolean)

        internal fun readF1PlaybackSettings(context: Context): F1PlaybackSettings =
            readF1PlaybackSettings(context.getSharedPreferences(APP_PREFERENCES, Context.MODE_PRIVATE))

        private fun readF1PlaybackSettings(prefs: android.content.SharedPreferences) = F1PlaybackSettings(
            prefs.getString("platform", "WEB_DASH") ?: "WEB_DASH", prefs.getBoolean("softwareDrm", true),
        )

        /** F1 TV's commentary languages, by ISO 639-1 code. */
        val COMMENTARY = listOf(
            "en" to "English",
            "fr" to "Français",
            "de" to "Deutsch",
            "es" to "Español",
            "nl" to "Nederlands",
            "pt" to "Português",
        )
    }
}
