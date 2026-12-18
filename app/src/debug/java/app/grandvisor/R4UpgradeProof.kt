package app.grandvisor

import android.content.Context
import androidx.annotation.Keep
import org.json.JSONObject

/** Nonshipping bridge compiled into debug and benchmark only. Exercise the
 * production serializers and settings rather than retaining a fake marker. */
@Keep
object R4UpgradeProof {
    private const val ID = "r4-proof-001"
    @JvmStatic fun seed(context:Context) {
        val settings=Settings(context)
        settings.updateSoftwareDrm(true)
        settings.updateSubtitles(true)
        settings.updateCaptionLanguage("en")
        settings.updateCommentary("en")
        settings.updateDecoderMode(DecoderMode.SINGLE)
        val layout=SavedLayout.of(listOf(Slot(0f,0f,960f),Slot(960f,0f,960f)),1920f,1080f)
        val preset=NamedLayoutPreset(ID,"R4 signed upgrade",2,true,layout,
            JSONObject().put("mapMode","TRACK").put("towerOpen",true).toString(),1L)
        check(context.getSharedPreferences("f1mv",Context.MODE_PRIVATE).edit()
            .putString("namedLayoutPresetsV1",NamedLayoutPresets.encode(listOf(preset))).commit())
        java.io.File(context.filesDir,"r4-upgrade-marker").writeText("pitwall-r4-upgrade-v1")
        verify(context,false)
    }
    @JvmStatic fun verify(context:Context) = verify(context,true)
    private fun verify(context:Context,removeMarker:Boolean) {
        val settings=Settings(context)
        check(settings.softwareDrm && settings.subtitles && settings.captionLanguage=="en")
        check(settings.commentary=="en" && settings.decoderMode==DecoderMode.SINGLE)
        val presets=NamedLayoutPresets.parse(context.getSharedPreferences("f1mv",Context.MODE_PRIVATE)
            .getString("namedLayoutPresetsV1",null))
        val preset=presets.single()
        check(preset.id==ID && preset.feedCount==2 && preset.landscape)
        check(preset.layout.boxes.size==2)
        check(JSONObject(preset.overlaySnapshot).getBoolean("towerOpen"))
        val marker=java.io.File(context.filesDir,"r4-upgrade-marker")
        check(marker.readText()=="pitwall-r4-upgrade-v1")
        if(removeMarker) check(marker.delete())
    }
}
