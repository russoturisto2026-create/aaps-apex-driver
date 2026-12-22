package app.aaps.pump.apex.protocol

/**
 * One record of the pump's refill journal, newest first. [TUBING]: a new reservoir and the tubing primed, the pump
 * then holds [FULL_RESERVOIR_UNITS] less [units]. [CANNULA]: the cannula filled, out of the reservoir too.
 */
data class ApexRefillRecord(
    /** Position in the answer, 0 the newest. */
    val index: Int,
    /** The pump's stamp, see [ApexStamp]. */
    val clockSeconds: Long,
    val rawUnits: Int,
    val kind: Int,
    /** True when the stamp has no date: the month or the day byte is zero. */
    val dateBroken: Boolean
) {

    /** Primed, U. */
    val units: Double get() = rawUnits * ApexProtocol.DOSE_SCALE

    companion object {

        const val CANNULA = 0
        const val TUBING = 1

        /** What the pump holds when the piston is rolled back, before the tubing is primed, U. */
        const val FULL_RESERVOIR_UNITS = 306.0

        private const val TIMESTAMP_OFFSET = 6
        private const val UNITS_OFFSET = 12
        private const val KIND_OFFSET = 14
        const val FRAME_SIZE = 18

        /** The record, or null when the frame is not one: an empty journal comes as a short frame. */
        fun decode(frame: ApexResponseFrame): ApexRefillRecord? {
            if (frame.objectType != ApexProtocol.HistoryOpcode.REFILL_HISTORY) return null
            if (frame.raw.size < FRAME_SIZE) return null
            return ApexRefillRecord(
                index = frame.recordIndex,
                clockSeconds = ApexStamp.clockSeconds(frame, TIMESTAMP_OFFSET - ApexResponseFrame.DATA_BASE_OFFSET),
                rawUnits = u16(frame, UNITS_OFFSET),
                kind = u16(frame, KIND_OFFSET),
                dateBroken = frame.raw[TIMESTAMP_OFFSET + 1] == 0.toByte() || frame.raw[TIMESTAMP_OFFSET + 2] == 0.toByte()
            )
        }

        private fun u16(frame: ApexResponseFrame, frameOffset: Int): Int =
            (frame.raw[frameOffset].toInt() and 0xFF) or ((frame.raw[frameOffset + 1].toInt() and 0xFF) shl 8)
    }
}
