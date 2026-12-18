package app.grandvisor

/** Pure pre-effect decisions. A request value is not proof of the installed
 * decoder/route; retries and remote controls remain explicitly distinct. */
internal object PlaybackControlEffectPolicy {
    enum class Decision { APPLY, NO_CHANGE, STALE, INVALID }
    /** Cast preparation retires a clear-scene owner before route effects. */
    fun retireNativeSelection(candidate:Boolean,eligible:Boolean,op:Int):Boolean =
        candidate && (!eligible || op == 5)
    /** Decode the synchronous, owner-fenced Rust command. Rust alone decides
     * whether unchanged settings still require an effect (retry, remote speed,
     * named layout). Android checks the input domain and platform permissions.
     * In particular it must not reissue audio or tear down a healthy decoder. */
    fun nativeReceipt(op:Int,a:Int,b:Int,flags:Int,wire:Int):Decision? {
        val result=Decision.entries.getOrNull(wire-1)?:return null
        val setting=result==Decision.APPLY || result==Decision.NO_CHANGE
        val valid=when(op){
            1->a>=0 && b>=0 && flags and 1.inv()==0 && setting
            2->a==0&&b==0&&flags and 3.inv()==0&&when(result){
                Decision.APPLY->flags and 1!=0&&flags and 2==0
                Decision.STALE->flags and 1==0
                Decision.NO_CHANGE->flags and 1!=0&&flags and 2!=0
                else->false
            }
            3->{
                val speed=Float.fromBits(b)
                flags and 3.inv()==0 && if (speed.isFinite() && speed>0f) setting else result==Decision.INVALID
            }
            4->a==0&&b==0&&flags and 15.inv()==0&&when(result){
                Decision.NO_CHANGE->flags==3
                Decision.APPLY->flags!=3
                else->false
            }
            6->a>=0 && b>=0 && flags and 15.inv()==0 && setting
            else->false // Cast is always platform-authoritative
        }
        return result.takeIf{valid}
    }
    fun quality(previous:Int,target:Int,failed:Boolean):Decision =
        if(previous==target&&!failed)Decision.NO_CHANGE else Decision.APPLY
    fun audio(stillOwned:Boolean,exactPending:Boolean=false):Decision = when {
        !stillOwned->Decision.STALE
        exactPending->Decision.NO_CHANGE
        else->Decision.APPLY
    }
    fun castPrepare(active:Boolean,replace:Boolean,busy:Boolean):Decision =
        if(active&&!replace||busy)Decision.NO_CHANGE else Decision.APPLY
    fun speed(previous:Float,target:Float,remote:Boolean,strainHeld:Boolean):Decision = when {
        !target.isFinite()||target<=0f->Decision.INVALID
        previous==target&&!remote&&!strainHeld->Decision.NO_CHANGE
        else->Decision.APPLY
    }
    fun decoder(sameMode:Boolean,installedExact:Boolean,force:Boolean,failed:Boolean):Decision =
        if(sameMode&&installedExact&&!force&&!failed)Decision.NO_CHANGE else Decision.APPLY
}

/** Opaque exact request owner; data equality is not sufficient for a retiring
 * player, programme, relay or route. Repeated taps can join only this intent. */
internal class PendingArchiveAudioIntent(private val owner:Any,private val archive:Any,private val tile:Any,
    private val label:String,private val byUser:Boolean,private val baked:Any?,private val relay:Any?,private val native:Any?) {
    fun matches(owner:Any?,archive:Any?,tile:Any,label:String,byUser:Boolean,baked:Any?,relay:Any?,native:Any?):Boolean =
        this.owner===owner&&this.archive===archive&&this.tile===tile&&this.label==label&&this.byUser==byUser&&
            this.baked===baked&&this.relay===relay&&this.native===native
}
