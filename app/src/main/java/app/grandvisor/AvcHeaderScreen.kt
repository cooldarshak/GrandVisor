package app.grandvisor

import androidx.media3.common.Format
import androidx.media3.container.NalUnitUtil

/** Negative screen for the clear AVC experiment. Headers alone never authorize playback. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object AvcHeaderScreen {
    fun describe(format: Format): String {
        if (format.drmInitData != null || format.cryptoType != androidx.media3.common.C.CRYPTO_TYPE_NONE) return "screen=protected"
        val blocks = format.initializationData
        if (blocks.size !in 1..2 || blocks.any { it.size !in 5..4096 }) return "screen=unknown_csd"
        var sps: NalUnitUtil.SpsData? = null
        var pps: NalUnitUtil.PpsData? = null
        try {
            for (bytes in blocks) {
                var i = 0
                while (i < bytes.size) {
                    val prefix = startCode(bytes, i)
                    if (prefix == 0 || i + prefix >= bytes.size) return "screen=invalid_csd"
                    i += prefix
                    var end = i + 1
                    while (end < bytes.size && startCode(bytes, end) == 0) end++
                    val header = bytes[i].toInt()
                    if (header < 32) return "screen=invalid_csd"
                    when (header and 31) {
                        7 -> {
                            if (sps != null) return "screen=multiple_sps"
                            sps = NalUnitUtil.parseSpsNalUnit(bytes, i, end)
                        }
                        8 -> {
                            if (pps != null) return "screen=multiple_pps"
                            pps = NalUnitUtil.parsePpsNalUnit(bytes, i, end)
                        }
                        else -> return "screen=unexpected_nal"
                    }
                    i = end
                }
            }
        } catch (_: RuntimeException) {
            return "screen=invalid_csd"
        }
        val s = sps ?: return "screen=missing_sps"
        val p = pps ?: return "screen=missing_pps"
        val result = when {
            p.seqParameterSetId != s.seqParameterSetId -> "mismatched_ids"
            p.picParameterSetId != 0 || s.seqParameterSetId != 0 -> "parameter_ids"
            s.profileIdc != 66 && s.profileIdc != 77 -> "profile"
            s.width != format.width || s.height != format.height -> "size_mismatch"
            !(s.width == 1920 && s.height == 1080 || s.width == 1280 && s.height == 720 || s.width == 960 && s.height == 540 ||
                s.width == 128 && s.height == 96) -> "geometry"
            !s.frameMbsOnlyFlag || p.bottomFieldPicOrderInFramePresentFlag -> "field_order"
            s.profileIdc == 77 && s.maxNumRefFrames == 2 && s.maxNumReorderFrames == 1 &&
                s.picOrderCountType == 0 && s.frameNumLength == 4 && format.frameRate == 50f ->
                "ipb_samples_unverified"
            s.maxNumRefFrames != 1 -> "references"
            s.picOrderCountType != 2 || s.frameNumLength != 4 -> "picture_order"
            s.maxNumReorderFrames != 0 -> "reordering"
            format.frameRate != 50f -> "cadence"
            else -> "samples_unverified"
        }
        return "screen=$result profile=${s.profileIdc} level=${s.levelIdc} refs=${s.maxNumRefFrames} " +
            "reorder=${s.maxNumReorderFrames} poc=${s.picOrderCountType} frameBits=${s.frameNumLength} " +
            "pocBits=${s.picOrderCntLsbLength} bottomFieldOrder=${p.bottomFieldPicOrderInFramePresentFlag} " +
            "progressive=${s.frameMbsOnlyFlag} display=${s.width}x${s.height}"
    }

    private fun startCode(bytes: ByteArray, i: Int): Int {
        if (i + 3 > bytes.size || bytes[i].toInt() != 0 || bytes[i + 1].toInt() != 0) return 0
        if (bytes[i + 2].toInt() == 1) return 3
        return if (i + 4 <= bytes.size && bytes[i + 2].toInt() == 0 && bytes[i + 3].toInt() == 1) 4 else 0
    }
}
