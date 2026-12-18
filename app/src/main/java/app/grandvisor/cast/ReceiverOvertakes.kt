package app.grandvisor.cast

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import app.grandvisor.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

@Composable
internal fun ReceiverOvertakes(state:CastTimingReceiver,position:()->Long,ready:()->Boolean,modifier:Modifier){
    if(!LocalView.current.isHardwareAccelerated)return
    val currentPosition by rememberUpdatedState(position)
    val currentReady by rememberUpdatedState(ready)
    BoxWithConstraints(modifier,contentAlignment=Alignment.TopCenter){
        val payload=state.frame?.overtakes
        val fit=overtakeStripFit(maxWidth.value,payload?.size?:100,LocalDensity.current.fontScale)
        val capacity=fit.capacity
        var visible by remember(state,capacity){mutableStateOf(emptyList<OvertakeQueue.Visible>())}
        LaunchedEffect(state,capacity){
            val model=OvertakeReceiverPresentation(capacity)
            var lastTone:Long?=null
            var last=emptyList<OvertakeQueue.Visible>()
            var tone:ToneGenerator?=null
            try{
                snapshotFlow{Triple(state.frame,state.clockEpoch,currentReady())}.collectLatest{(frame,epoch,readyNow)->
                    val data=frame?.overtakes
                    do {
                        val elapsed=SystemClock.elapsedRealtime()
                        val next=model.update(data?.events,currentPosition(),elapsed,epoch,readyNow&&currentReady(),data?.durationMs?:OvertakeDuration.DEFAULT)
                        if(next!=last){
                            val play=data?.sound==true&&next.any{v->last.none{it.id==v.id}}
                            last=next;visible=next
                            if(play&&(lastTone?.let{elapsed-it>=250}!=false))runCatching{
                                lastTone=elapsed
                                val generator=tone?:ToneGenerator(AudioManager.STREAM_MUSIC,20).also{tone=it}
                                generator.startTone(ToneGenerator.TONE_PROP_BEEP,70)
                            }
                        }
                        if(!model.needsTick||!currentReady())break
                        // Wake only for in-flight events, on the receiver's own
                        // playhead; do not need another network packet to fire.
                        val untilExpiry=next.minOfOrNull{it.since+it.durationMs-elapsed}?:100L
                        delay(untilExpiry.coerceIn(1L,100L))
                    }while(true)
                }
            }finally{tone?.release();visible=emptyList()}
        }
        if(payload!=null&&visible.isNotEmpty()&&currentReady()){
            OvertakeStrip(visible,state.geometry?.timing?.drivers.orEmpty(),
                OvertakeOptions(size=fit.size,opacity=payload.opacity,sound=payload.sound,durationMs=payload.durationMs),false)
        }
    }
}
