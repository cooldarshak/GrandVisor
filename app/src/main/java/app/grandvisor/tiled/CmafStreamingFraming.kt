package app.grandvisor.tiled

/** Bounded top-level ISO-BMFF framing only. Runs as bytes arrive and rejects
 * impossible box sizes/truncation before later downloads or composition.
 * Never interprets ciphertext, infers sample validity or emits media. */
internal class CmafStreamingFraming(private val limit:Int){
    init{require(limit>0)}
    private val header=ByteArray(16)
    private var filled=0
    private var headerSize=8
    private var remaining=0L
    private var toEnd=false
    private var consumed=0L
    private var prefixEligible=true
    private var moofs=0
    /** Provisional allocation extent, NOT proof of EOF or sample validity.
     * A trailing box or size-to-EOF header invalidates the candidate. */
    var declaredTerminalMdatExtent:Int?=null
        private set
    /** First complete moof/mdat extent. Framing alone does not prove valid samples. */
    var firstFramedMediaEnd:Int?=null
        private set
    private fun u32(at:Int):Long{
        var value=0L
        for(i in at until at+4)value=(value shl 8) or (header[i].toInt() and 255).toLong()
        return value
    }
    fun accept(bytes:ByteArray,offset:Int,length:Int){
        require(offset>=0&&length>=0&&offset<=bytes.size-length)
        require(length.toLong()<=limit-consumed){"CMAF body exceeds framing bound"}
        var at=offset
        val end=offset+length
        while(at<end){
            if(toEnd){consumed+=end-at;return}
            if(remaining>0){
                val count=minOf(remaining,(end-at).toLong()).toInt()
                remaining-=count;consumed+=count;at+=count
                if (firstFramedMediaEnd == null && declaredTerminalMdatExtent?.toLong() == consumed)
                    firstFramedMediaEnd = declaredTerminalMdatExtent
                continue
            }
            if(declaredTerminalMdatExtent!=null){
                // We have already consumed the entire candidate mdat.
                // More bytes invalidate the terminal-box assumption.
                declaredTerminalMdatExtent=null
                prefixEligible=false
            }
            val count=minOf(headerSize-filled,end-at)
            bytes.copyInto(header,filled,at,at+count)
            at+=count;filled+=count;consumed+=count
            if(filled<headerSize)continue
            val short=u32(0)
            if(short==1L&&headerSize==8){headerSize=16;continue}
            val size=when(short){
                0L->{toEnd=true;0L}
                1L->{require(u32(8)==0L){"CMAF extended box exceeds bounded body"};u32(12)}
                else->short
            }
            if(!toEnd){
                require(size>=headerSize&&size-headerSize<=limit-consumed){"Invalid CMAF box extent"}
                remaining=size-headerSize
                if(prefixEligible){
                    when(String(header,4,4,Charsets.ISO_8859_1)){
                        "moof"->{moofs++;if(moofs!=1)prefixEligible=false}
                        "moov"->prefixEligible=false
                        "mdat"->if(moofs==1)
                            declaredTerminalMdatExtent=(consumed+remaining).toInt()
                        else prefixEligible=false
                    }
                }
            }else prefixEligible=false
            filled=0;headerSize=8
        }
    }
    fun finish(){
        require(consumed>0&&(toEnd||filled==0&&remaining==0L)){"Truncated CMAF box"}
    }
}
