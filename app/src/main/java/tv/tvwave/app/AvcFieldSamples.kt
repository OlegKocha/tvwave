package tv.tvwave.app

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.container.NalUnitUtil
import androidx.media3.container.ParsableNalUnitBitArray

/** Classifies Annex B access units using the SPS and PPS referenced by each slice. */
internal class AvcFieldSamples private constructor() {
    sealed interface Picture
    data object Frame : Picture
    data object Incomplete : Picture
    data class Field(val frame: Int, val pps: Int, val bottom: Boolean, val idr: Int?) : Picture {
        fun completes(first: Field) = frame == first.frame && pps == first.pps && bottom != first.bottom &&
            (idr == null || idr == first.idr)
    }

    private val sequences = mutableMapOf<Int, NalUnitUtil.SpsData>()
    private val pictures = mutableMapOf<Int, NalUnitUtil.PpsData>()
    private val prefixes = BooleanArray(3)

    companion object {
        fun from(format: Format): AvcFieldSamples? {
            if (format.sampleMimeType != MimeTypes.VIDEO_H264 || format.containerMimeType != MimeTypes.VIDEO_MP2T ||
                format.drmInitData != null) return null
            val parser = AvcFieldSamples()
            for (csd in format.initializationData) parser.inspect(csd, 0, csd.size)
            return parser.takeIf { it.sequences.values.any { sps -> !sps.frameMbsOnlyFlag } && it.pictures.isNotEmpty() }
        }
    }

    private fun startCode(data: ByteArray, start: Int, end: Int): Int {
        prefixes.fill(false)
        return NalUnitUtil.findNalUnit(data, start, end, prefixes)
    }

    fun inspect(data: ByteArray, start: Int, end: Int): Picture {
        var picture: Picture? = null
        var delimiter = startCode(data, start, end)
        try {
            while (delimiter + 3 < end) {
                val header = delimiter + 3
                delimiter = startCode(data, header + 1, end)
                when (val type = data[header].toInt() and 31) {
                    7 -> NalUnitUtil.parseSpsNalUnit(data, header, delimiter).let { sequences[it.seqParameterSetId] = it }
                    8 -> NalUnitUtil.parsePpsNalUnit(data, header, delimiter).let { pictures[it.picParameterSetId] = it }
                    1, 2, 5 -> {
                        val slice = ParsableNalUnitBitArray(data, header + 1, delimiter)
                        if (!slice.canReadExpGolombCodedNum()) return Incomplete
                        if (slice.readUnsignedExpGolombCodedInt() != 0) continue // another slice of the same picture
                        val next = pictureHeader(slice, type == 5)
                        picture = when {
                            picture == null -> next
                            next is Field && picture is Field && next.completes(picture) -> Frame
                            else -> Incomplete
                        }
                    }
                }
            }
        } catch (_: RuntimeException) {
            // A truncated parameter set or slice must not join two unrelated pictures.
            return Incomplete
        }
        return picture ?: Incomplete
    }

    private fun pictureHeader(bits: ParsableNalUnitBitArray, isIdr: Boolean): Picture {
        bits.readUnsignedExpGolombCodedInt() // slice_type
        val pps = bits.readUnsignedExpGolombCodedInt()
        val sequence = sequences[pictures[pps]?.seqParameterSetId] ?: return Incomplete
        if (sequence.frameMbsOnlyFlag) return Frame
        if (sequence.separateColorPlaneFlag) bits.skipBits(2)
        val frame = bits.readBits(sequence.frameNumLength)
        if (!bits.readBit()) return Frame // frame-coded picture in an interlaced-capable stream
        val bottom = bits.readBit()
        return Field(frame, pps, bottom, if (isIdr) bits.readUnsignedExpGolombCodedInt() else null)
    }
}
