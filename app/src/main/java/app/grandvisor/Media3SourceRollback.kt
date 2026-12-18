package app.grandvisor

import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource

/** Platform rollback dispatch shared by finite and rolling archive installs.
 * The caller owns its exact source/atlas and backing leases until this returns.
 * A successful dispatch is not proof that the old picture is moving again. */
@androidx.annotation.OptIn(UnstableApi::class)
internal object Media3SourceRollback {
    data class Prior(val composed:MediaSource?,val item:MediaItem?,val positionMs:Long,val playWhenReady:Boolean)
    fun restore(player:ExoPlayer,prior:Prior,boundary:MediaSourceInstallBoundary,failure:Throwable,
                remoteSuspended:Boolean,prepareOrdinary:()->Unit):Boolean = boundary.rollback(failure,restore={
        player.playWhenReady=false
        if(prior.composed!=null)player.setMediaSource(prior.composed,prior.positionMs)
        else if(prior.item!=null)player.setMediaItem(prior.item,prior.positionMs)
        else player.clearMediaItems()
        if(prior.composed!=null)player.prepare() else if(prior.item!=null)prepareOrdinary()
        player.playWhenReady=prior.playWhenReady&&!remoteSuspended
    },stopUncertain={
        player.playWhenReady=false
        try{player.stop()}finally{player.clearMediaItems()}
    })
}
