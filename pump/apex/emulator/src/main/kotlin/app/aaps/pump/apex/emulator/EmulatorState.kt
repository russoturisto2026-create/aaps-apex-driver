package app.aaps.pump.apex.emulator

import java.time.LocalDate
import java.time.LocalDateTime

/**
 * All the emulated pump holds, as lines of text, for the scenario that kills the app and starts it again in a new
 * process: the pump runs on meanwhile, so it is saved with the bolus it is giving and with the moment its delivery
 * was last counted, and on restore it counts what it gave while the app was gone.
 */
internal object EmulatorState {

    fun save(pump: ApexEmulatedPump, bolus: String?): ByteArray {
        val lines = mutableListOf<String>()
        fun put(key: String, value: Any?) = lines.add("$key=${value ?: ""}")
        put("serial", pump.serial)
        put("firmware", pump.firmware.joinToString(","))
        put("protocol", "${pump.protocolMajor},${pump.protocolMinor}")
        put("password", pump.password)
        put("clockOffsetMs", pump.clockOffsetMs)
        put("settings", pump.settings.joinToString(",") { (it.toInt() and 0xFF).toString() })
        put("locked", pump.locked)
        put("paused", pump.paused)
        put("lastStop", pump.lastStop)
        pump.profiles.forEachIndexed { i, rates -> put("profile$i", rates.joinToString(",")) }
        put("activeProfile", pump.activeProfile)
        put("presets", pump.presets.joinToString(","))
        put("reservoirMilli", pump.reservoirMilli)
        put("battery", "${pump.batteryBars},${pump.batteryCentiVolts}")
        put("heartbeat", "${pump.heartbeatPeriod},${pump.heartbeatOn}")
        put("alarms", pump.alarms.joinToString(","))
        pump.bolusRecords.forEach { put("record", "${it.start};${it.askedRaw};${it.givenRaw}") }
        pump.days.forEach { (date, d) -> put("day", "$date;${d.bolusRaw};${d.basalRaw};${d.tempRaw}") }
        put("tbr", pump.tbr?.let(::tbr))
        put("lastTbrCommand", pump.lastTbrCommand?.let(::tbr))
        put("lastFinishedTbr", pump.lastFinishedTbr?.let { "${tbr(it.tbr)}|${it.result}|${it.end}" })
        put("eventSnapshot", pump.eventSnapshot)
        put("advancedMs", pump.advancedMs)
        put("carry", pump.carry.joinToString(","))
        put("bolus", bolus)
        return lines.joinToString("\n").toByteArray(Charsets.UTF_8)
    }

    /** The pump [bytes] hold, and the bolus it was giving, as [save] wrote them. */
    fun restore(bytes: ByteArray): Pair<ApexEmulatedPump, String?> {
        val lines = String(bytes, Charsets.UTF_8).lines().filter { it.contains('=') }.map { it.substringBefore('=') to it.substringAfter('=') }
        fun one(key: String) = lines.first { it.first == key }.second
        fun all(key: String) = lines.filter { it.first == key }.map { it.second }
        fun ints(text: String) = if (text.isEmpty()) emptyList() else text.split(',').map { it.toInt() }
        fun time(text: String) = text.takeIf { it.isNotEmpty() }?.let(LocalDateTime::parse)

        val pump = ApexEmulatedPump(one("serial"))
        pump.firmware = ints(one("firmware"))
        ints(one("protocol")).let { pump.protocolMajor = it[0]; pump.protocolMinor = it[1] }
        pump.password = one("password")
        pump.clockOffsetMs = one("clockOffsetMs").toLong()
        pump.settings = ints(one("settings")).map { it.toByte() }.toByteArray()
        pump.locked = one("locked").toBoolean()
        pump.paused = one("paused").toBoolean()
        pump.lastStop = time(one("lastStop"))
        for (i in 0 until 8) ints(one("profile$i")).toIntArray().copyInto(pump.profiles[i])
        pump.activeProfile = one("activeProfile").toInt()
        pump.presets = ints(one("presets")).toIntArray()
        pump.reservoirMilli = one("reservoirMilli").toInt()
        ints(one("battery")).let { pump.batteryBars = it[0]; pump.batteryCentiVolts = it[1] }
        one("heartbeat").split(',').let { pump.heartbeatPeriod = it[0].toInt(); pump.heartbeatOn = it[1].toBoolean() }
        pump.alarms += ints(one("alarms"))
        all("record").forEach { r -> r.split(';').let { pump.bolusRecords.addLast(ApexEmulatedPump.BolusRecord(LocalDateTime.parse(it[0]), it[1].toInt(), it[2].toInt())) } }
        all("day").forEach { d -> d.split(';').let { pump.days[LocalDate.parse(it[0])] = ApexEmulatedPump.Day(it[1].toInt(), it[2].toInt(), it[3].toInt()) } }
        pump.tbr = one("tbr").takeIf { it.isNotEmpty() }?.let(::tbrOf)
        pump.lastTbrCommand = one("lastTbrCommand").takeIf { it.isNotEmpty() }?.let(::tbrOf)
        pump.lastFinishedTbr = one("lastFinishedTbr").takeIf { it.isNotEmpty() }?.split('|')?.let { ApexEmulatedPump.FinishedTbr(tbrOf(it[0]), it[1].toInt(), LocalDateTime.parse(it[2])) }
        pump.eventSnapshot = time(one("eventSnapshot"))
        pump.advancedMs = one("advancedMs").toLongOrNull()
        one("carry").split(',').map { it.toDouble() }.toDoubleArray().copyInto(pump.carry)
        return pump to one("bolus").takeIf { it.isNotEmpty() }
    }

    private fun tbr(t: ApexEmulatedPump.Tbr) = "${t.start};${t.absolute};${t.quarters};${t.setValue};${t.rateRaw};${t.deliveredRaw}"

    private fun tbrOf(text: String) = text.split(';').let {
        ApexEmulatedPump.Tbr(LocalDateTime.parse(it[0]), it[1].toBoolean(), it[2].toInt(), it[3].toInt(), it[4].toInt(), it[5].toInt())
    }
}
