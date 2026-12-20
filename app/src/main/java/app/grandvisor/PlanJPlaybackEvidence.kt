package app.grandvisor

import android.os.SystemClock
import android.os.Build
import android.view.View
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray

/** Read Media3 on its application/UI looper, never from the log writer.
 * Native source dimensions and the decoder atlas are distinct evidence. */
internal object PlanJPlaybackEvidence {
    suspend fun record(app:AppState,view:View){
        val captureId=DiagnosticLogs.activePlanJWindowId?:return
        val row=JSONObject().put("schema",1).put("captureId",captureId).put("elapsedMs",SystemClock.elapsedRealtime())
            .put("pid",android.os.Process.myPid()).put("build",BuildConfig.BUILT_AT)
            .put("sourceSha",BuildConfig.SOURCE_SHA)
            .put("versionCode",BuildConfig.VERSION_CODE).put("versionName",BuildConfig.VERSION_NAME)
            .put("package",view.context.packageName)
            .put("model",Build.MODEL).put("sdk",Build.VERSION.SDK_INT)
            .put("abi",Build.SUPPORTED_ABIS.firstOrNull()?:JSONObject.NULL)
            .put("hardware",Build.HARDWARE).put("fingerprint",Build.FINGERPRINT)
            .put("displayHz",view.display?.refreshRate?.toDouble()?:JSONObject.NULL)
            .put("displayModeId",view.display?.mode?.modeId?:JSONObject.NULL)
            .put("windowBrightness",(view.context as? android.app.Activity)?.window?.attributes?.screenBrightness?.toDouble()?:JSONObject.NULL)
            .put("decoderMode",app.decoderMode.name).put("decoderCount",app.observedActiveVideoDecoders)
            .put("positionMs",app.castFramePositionMs).put("epoch",app.hudClockEpoch)
            .put("speed",app.playbackSpeed.toDouble()).put("playing",app.playing)
            .put("cast",app.castingActive).put("singleScene",app.singleDecoderSceneActive||app.protectedRollingSceneActive)
            .put("route",when{app.protectedRollingSceneActive->"PROTECTED_ROLLING_ATLAS";app.singleDecoderSceneActive->"ARCHIVE_ATLAS";app.tiles.size==1->"SINGLE_FEED_PASSTHROUGH";else->"INDEPENDENT_PLAYERS"})
            .put("atlasRustRequested",app.settings.nativeRustStitching)
            .put("archiveStitchingActual",app.singleDecoderScenePlayer?.archiveSceneSession?.let{if(it.sourceLabels.size==1)"PASSTHROUGH" else it.nativeStitchingDecision.actual.name}?:JSONObject.NULL)
            .put("physicalPresentation","UNKNOWN")
        val feeds=JSONArray()
        for((index,tile) in app.tiles.withIndex()){
            val label=tile.feed.sourceStream.profileLabel
            feeds.put(feedRow(index,tile,app.settings.videoQualityForFeed(label),app.actualSourceRendition(label)))
        }
        row.put("feeds",feeds)
        // Snapshot the UI/player on main, then transfer sole ownership to the worker.
        // System settings and network probes can involve synchronous binder calls.
        val context = view.context.applicationContext
        withContext(Dispatchers.IO) {
            row
                .put("configuredPeakHz",android.provider.Settings.System.getString(context.contentResolver,"peak_refresh_rate")?:JSONObject.NULL)
                .put("configuredMinHz",android.provider.Settings.System.getString(context.contentResolver,"min_refresh_rate")?:JSONObject.NULL)
                .put("brightness",android.provider.Settings.System.getInt(context.contentResolver,
                    android.provider.Settings.System.SCREEN_BRIGHTNESS,-1))
                .put("networkType",runCatching{
                    val cm=context.getSystemService(android.net.ConnectivityManager::class.java)
                    val nc=cm?.getNetworkCapabilities(cm.activeNetwork)
                    when{nc?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)==true->"WIFI";nc?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)==true->"CELLULAR";nc?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)==true->"ETHERNET";else->"UNKNOWN"}
                }.getOrDefault("UNKNOWN"))
            if (DiagnosticLogs.activePlanJWindowId == captureId)
                DiagnosticLogs.append(context, "PLAN_J_PLAYBACK $row")
        }
    }
    /** A logical tile can still participate in a composed picture without owning
     * a Media3 player. Keep that tile's source/geometry evidence; never
     * materialize a decoder or synthesize zero counters to make a diagnostic. */
    internal fun feedRow(index:Int,tile:Tile,requested:VideoQuality,actual:Pair<Int,Int>?):JSONObject {
        val feed=tile.feed
        val player=feed.playerOrNull
        val format=player?.videoFormat
        val counters=player?.videoDecoderCounters
        counters?.ensureUpdated()
        return JSONObject().put("index",index).put("contentId",tile.contentId)
            .put("feedOwner",System.identityHashCode(feed))
            .put("playerOwner",player?.let{System.identityHashCode(it)}?:JSONObject.NULL)
            .put("counterOwner",counters?.let{System.identityHashCode(it)}?:JSONObject.NULL)
            .put("descriptorOnly",feed.isDescriptorOnly)
            .put("channelId",tile.channel.channelId?:JSONObject.NULL)
            .put("requested",requested.name)
            .put("actualWidth",actual?.first?:JSONObject.NULL)
            .put("actualHeight",actual?.second?:JSONObject.NULL)
            .put("codedWidth",format?.width?:JSONObject.NULL)
            .put("codedHeight",format?.height?:JSONObject.NULL)
            .put("codedFps",format?.frameRate?.takeIf{it>0f}?.toDouble()?:JSONObject.NULL)
            .put("codedBitrate",format?.bitrate?.takeIf{it>0}?:JSONObject.NULL)
            .put("decoder",feed.activeVideoDecoderName?:JSONObject.NULL)
            // Callback-owned active decoder count remains valid for descriptors.
            .put("activeDecoders",feed.activeVideoDecoderCount)
            .put("softwareDrm",feed.usesSoftwareDrm)
            .put("drmSecurityLevel",feed.planJDrmLevel?:JSONObject.NULL)
            .put("drmKeysLoaded",feed.hasLoadedDrmKeys)
            .put("decoderHardware",feed.activeVideoDecoderHardware)
            .put("showingVideo",feed.showingVideo)
            .put("playing",player?.isPlaying?:JSONObject.NULL).put("state",player?.playbackState?:JSONObject.NULL)
            .put("bufferedDurationMs",player?.totalBufferedDuration?:JSONObject.NULL)
            .put("firstFrame",feed.hasRenderedFirstFrame)
            .put("rendered",counters?.renderedOutputBufferCount?:JSONObject.NULL)
            .put("skipped",counters?.skippedOutputBufferCount?:JSONObject.NULL)
            .put("dropped",counters?.droppedBufferCount?:JSONObject.NULL)
            .put("hidden",tile.protectedCompositionHidden)
            .put("coolingOff",tile.coolingOff).put("heldForSpeed",tile.heldForSpeed)
            .put("heldForDecoder",tile.heldForDecoder).put("audible",tile.audible)
            .put("geometry",JSONArray(listOf(tile.x,tile.y,tile.w,tile.h)))
    }
}
