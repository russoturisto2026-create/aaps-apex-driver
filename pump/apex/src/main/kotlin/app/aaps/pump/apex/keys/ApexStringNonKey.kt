package app.aaps.pump.apex.keys

import app.aaps.core.keys.interfaces.StringNonPreferenceKey

enum class ApexStringNonKey(
    override val key: String,
    override val defaultValue: String,
    override val exportable: Boolean = true
) : StringNonPreferenceKey {

    /** The newer driver version the user was told about last, so that each is told once, see `DriverUpdate`. */
    ToldDriverVersion("apex_told_driver_version", "", exportable = false),
}
