package app.grandvisor

/** Choose a single ordinary video owner without enabling a second decoder
 * while the old owner is still reporting an active decoder. Audio ownership
 * is separate. Never force a new decoder when ownership is ambiguous. */
internal object PlanRNativeFallbackPolicy {
    // The programme can already be moving with its video track suppressed.
    // Only give it the direct video role after all other codecs have retired.
    fun movingProgramme(eligible: Boolean, advancing: Boolean, programmeDecoders: Int,
                        sessionDecoders: Int): Boolean =
        eligible && advancing && programmeDecoders in 0..1 && sessionDecoders == programmeDecoders

    fun preserveProgrammeState(eligible: Boolean, originalFeed: Any, selectedFeed: Any,
                               originalPlayer: Any?, selectedPlayer: Any?): Boolean =
        eligible && originalFeed === selectedFeed && originalPlayer != null && originalPlayer === selectedPlayer

    data class Candidate(val id:Int,val activeDecoders:Int,val audible:Boolean)
    fun choose(candidates:List<Candidate>,preferred:Int?):Int? {
        if(candidates.isEmpty()||candidates.any{it.activeDecoders<0}||
            candidates.sumOf{it.activeDecoders}>1)return null
        return candidates.firstOrNull{it.activeDecoders==1}?.id
            ?:candidates.firstOrNull{it.id==preferred}?.id
            ?:candidates.firstOrNull{it.audible}?.id
            ?:candidates.first().id
    }
}
