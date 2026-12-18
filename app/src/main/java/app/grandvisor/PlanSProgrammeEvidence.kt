package app.grandvisor

/** Source/track ownership evidence only. A selected track is not proof of
 * audible sound or rendered captions. Missing/optional tracks are explicit. */
internal object PlanSProgrammeEvidence {
    enum class Verdict { PASS, FAIL, UNVERIFIED, INAPPLICABLE }

    data class Input(
        val muted: Boolean,
        val captionsRequested: Boolean,
        val audioOffered: Boolean,
        val audioSelected: Int,
        val audioOwnerMatches: Boolean?,
        val captionOffered: Boolean,
        val captionSelected: Int,
        val captionOwnerMatches: Boolean?,
    )
    data class Result(val audio: Verdict, val captions: Verdict) {
        val combined: Verdict get() = when {
            audio == Verdict.FAIL || captions == Verdict.FAIL -> Verdict.FAIL
            audio == Verdict.UNVERIFIED || captions == Verdict.UNVERIFIED -> Verdict.UNVERIFIED
            else -> Verdict.PASS
        }
    }
    /** A previously selected programme track disappearing on a transition
     * is missing continuity evidence, even when the new offer is unclear. */
    fun transition(before: org.json.JSONObject?, after: org.json.JSONObject?): Verdict {
        if(after==null)return Verdict.UNVERIFIED
        val result=after.optString("verdict").let { value ->
            Verdict.entries.firstOrNull { it.name==value }
        } ?: Verdict.UNVERIFIED
        if(result==Verdict.FAIL)return result
        if(before==null)return result
        if(before.optString("expectedProgramme")!=after.optString("expectedProgramme"))return Verdict.UNVERIFIED
        if((before.optInt("audioGroupsSelected")>0 && after.optInt("audioGroupsSelected")==0) ||
            (before.optInt("captionGroupsSelected")>0 && after.optInt("captionGroupsSelected")==0))return Verdict.UNVERIFIED
        return result
    }
    fun check(input: Input) = Result(
        when {
            input.audioSelected > 1 || input.audioOwnerMatches == false -> Verdict.FAIL
            input.muted -> Verdict.INAPPLICABLE
            !input.audioOffered -> Verdict.INAPPLICABLE
            input.audioSelected != 1 || input.audioOwnerMatches == null -> Verdict.UNVERIFIED
            else -> Verdict.PASS
        },
        when {
            input.captionSelected > 1 || input.captionOwnerMatches == false -> Verdict.FAIL
            !input.captionsRequested -> if(input.captionSelected == 0) Verdict.PASS else Verdict.FAIL
            !input.captionOffered -> Verdict.INAPPLICABLE
            input.captionSelected != 1 || input.captionOwnerMatches == null -> Verdict.UNVERIFIED
            else -> Verdict.PASS
        },
    )
}
