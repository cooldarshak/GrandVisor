package app.grandvisor

/** Supported map painters implement exact per-primitive or isolated group alpha.
 * A topmost raw surface cannot reproduce independently composed controls/ripples. Retain the exact established
 * panel on those layouts rather than silently admitting a marker-only view.
 * HWUI embedding is a distinct candidate, never counted as raw activation. */
internal enum class HudRawIneligibility { NONE, ALPHA, INTERACTIVE }
internal fun hudRawIneligibility(opacity:Float,interactive:Boolean):HudRawIneligibility=when{
    !opacity.isFinite()||opacity !in 0f..1f->HudRawIneligibility.ALPHA
    interactive->HudRawIneligibility.INTERACTIVE
    else->HudRawIneligibility.NONE
}
internal fun hudPanelMode(mode:OverlayRendererMode,opacity:Float,interactive:Boolean):OverlayRendererMode {
    if(mode!=OverlayRendererMode.GLES||!OverlayAtlasExperiment.rawSurface)return mode
    return if(hudRawIneligibility(opacity,interactive)==HudRawIneligibility.NONE)mode
        else OverlayRendererMode.COMPOSE
}

/** Ordinary GLES can run with or without a Plan J profile. Other
 * experiments own their renderer exclusively while active. */
internal fun ordinaryHudEligible(replay:Boolean,mode:OverlayRendererMode,raw:Boolean,atlas:Boolean,
    instancing:Boolean,damage:Boolean,swappy:Boolean):Boolean =
    replay && mode==OverlayRendererMode.GLES && !raw && !atlas && !instancing && !damage && !swappy

/** The HUD consumes timing and public geometry. Clear, protected, live and
 * direct routes share it without granting authority over any media surface. */
internal fun ordinaryTimingHud(nativeRequested: Boolean, localViewer: Boolean, experiment: Boolean,
                               remoteOutput: Boolean, clipOrPip: Boolean): Boolean =
    nativeRequested && localViewer && !experiment && !remoteOutput && !clipOrPip
