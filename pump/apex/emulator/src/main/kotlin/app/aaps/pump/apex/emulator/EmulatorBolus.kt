package app.aaps.pump.apex.emulator

import app.aaps.core.interfaces.pump.emulator.EmulatorSpeed
import java.time.LocalDateTime

/**
 * A bolus as the pump gives it, portion by portion (the bench page of the delivery steps): the first portion
 * 0.8 s after the acceptance and one a second after it, 5.2 s and every 5 s at the slow speed. Below 1 U the
 * portions are 0.025 U; up to 7.5 U 0.05 U; to 15 U 150 portions, the first 20 × (B − 7.5) of them 0.1 U;
 * above, all 0.1 U.
 *
 * Each portion is reported by a progress frame, the end by a completion frame (object_a1_a0, object_a1_aa);
 * a bolus from the keys reports nothing. A cancel ends it with no frame. An alarm freezes it, and its record is
 * written when the alarm is taken off, not before (the alarm rule of the bench, 08.10.2026).
 */
internal class EmulatorBolus(
    private val pump: ApexEmulatedPump,
    private val now: () -> Long,
    private val send: (ByteArray) -> Unit,
    private val later: (Long, () -> Unit) -> Unit
) {

    private class Running(val start: LocalDateTime, val askedRaw: Int, val portions: List<Int>, val keypad: Boolean, var next: Int = 0, var givenRaw: Int = 0)

    @Volatile private var current: Running? = null
    private var frozen: Running? = null
    private var generation = 0

    /** A test's stop: the next bolus stops at this much with an occlusion, then it is gone. */
    @Volatile var stopAtRaw: Int? = null

    val running: Boolean get() = current != null

    fun start(nowMs: Long, askedRaw: Int, fromKeypad: Boolean, speed: EmulatorSpeed) {
        pump.advance(nowMs)
        run(Running(pump.pumpTime(nowMs), askedRaw, portions(askedRaw), fromKeypad), speed, first = true)
    }

    /** The running bolus as text for the saved pump, null when none runs: start, dose, given, next portion, keypad. */
    fun saved(): String? = current?.let { "${it.start};${it.askedRaw};${it.givenRaw};${it.next};${it.keypad}" }

    /** The pump came back from a save while giving [saved]: the bolus goes on where it was. */
    fun resume(saved: String, speed: EmulatorSpeed) {
        val f = saved.split(';')
        val asked = f[1].toInt()
        run(Running(LocalDateTime.parse(f[0]), asked, portions(asked), f[4].toBoolean(), next = f[3].toInt(), givenRaw = f[2].toInt()), speed, first = false)
    }

    private fun run(bolus: Running, speed: EmulatorSpeed, first: Boolean) {
        current = bolus
        val slow = pump.settings[0].toInt() and 0x01 != 0
        val gen = ++generation
        val firstMs = if (slow) SLOW_FIRST_MS else FIRST_MS
        val step = if (slow) SLOW_PORTION_MS else PORTION_MS
        fun scale(ms: Long) = if (speed == EmulatorSpeed.REAL) ms else maxOf(1L, ms / FAST_DIVISOR)
        fun portion() {
            if (gen != generation || current !== bolus) return
            give(bolus)
            if (current === bolus) later(scale(step)) { portion() }
        }
        later(scale(if (first) firstMs else step)) { portion() }
    }

    private fun give(bolus: Running) {
        val nowMs = now()
        pump.advance(nowMs)
        if (pump.frozen) return freeze(bolus)
        val raw = bolus.portions[bolus.next++]
        pump.give(nowMs, raw.toDouble(), ApexEmulatedPump.BOLUS)
        bolus.givenRaw += raw
        if (!bolus.keypad) send(EmulatorFrames.progress(bolus.givenRaw))
        val stopAt = stopAtRaw
        if (stopAt != null && bolus.givenRaw >= stopAt) {
            stopAtRaw = null
            if (ApexEmulatedPump.OCCLUSION !in pump.alarms) pump.alarms += ApexEmulatedPump.OCCLUSION
            return freeze(bolus)
        }
        if (bolus.next < bolus.portions.size && !pump.frozen) return
        if (pump.frozen) return freeze(bolus)
        current = null
        if (!bolus.keypad) send(EmulatorFrames.completed(bolus.givenRaw))
        pump.writeBolusRecord(bolus.start, bolus.askedRaw, bolus.givenRaw)
    }

    /** Under an alarm nothing more is given and no frame comes; the record waits for the alarm to go. */
    private fun freeze(bolus: Running) {
        current = null
        frozen = bolus
    }

    /** A cancel: the bolus ends with what it gave, and no completion frame; false when none runs. */
    fun stop(nowMs: Long): Boolean {
        val bolus = current ?: return false
        current = null
        pump.advance(nowMs)
        pump.writeBolusRecord(bolus.start, bolus.askedRaw, bolus.givenRaw)
        return true
    }

    fun alarmsCleared(nowMs: Long) {
        pump.advance(nowMs)
        pump.alarms.clear()
        frozen?.let { pump.writeBolusRecord(it.start, it.askedRaw, it.givenRaw) }
        frozen = null
    }

    companion object {

        const val FIRST_MS = 800L
        const val PORTION_MS = 1_000L
        const val SLOW_FIRST_MS = 5_200L
        const val SLOW_PORTION_MS = 5_000L
        const val FAST_DIVISOR = 50L

        /** The portions of a dose of [askedRaw] steps of 0.025 U, each in steps. */
        fun portions(askedRaw: Int): List<Int> = when {
            askedRaw < 40  -> List(askedRaw) { 1 }
            askedRaw <= 300 -> List(askedRaw / 2) { 2 } + List(askedRaw % 2) { 1 }
            askedRaw <= 600 -> {
                val big = (askedRaw - 300) / 2
                List(big) { 4 } + List(150 - big) { 2 }
            }

            else           -> List(askedRaw / 4) { 4 } + List(askedRaw % 4) { 1 }
        }
    }
}
