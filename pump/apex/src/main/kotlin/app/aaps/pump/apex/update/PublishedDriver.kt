package app.aaps.pump.apex.update

import org.json.JSONException
import org.json.JSONObject

/** The driver told about in the build repository: its [version] and, in one line, what is [fixed] in it. */
data class PublishedDriver(val version: String, val fixed: String) {

    /**
     * True when it is newer than [version]. The numbers of the two are compared one by one, from the left:
     * "v4 2026.12.30.1" is newer than "v4 2026.12.29.2".
     */
    fun isNewerThan(version: String): Boolean {
        val mine = numbers(version)
        val theirs = numbers(this.version)
        for (i in 0 until maxOf(mine.size, theirs.size)) {
            val difference = (theirs.getOrNull(i) ?: 0).compareTo(mine.getOrNull(i) ?: 0)
            if (difference != 0) return difference > 0
        }
        return false
    }

    companion object {

        private const val MAX_FIXED = 300
        private val VERSION = Regex("""v\d{1,4} \d{1,4}(\.\d{1,4}){3}""")

        private fun numbers(version: String): List<Int> = Regex("""\d{1,9}""").findAll(version).map { it.value.toInt() }.toList()

        /** The driver [json] tells about, or null when the text is not such a file. */
        fun of(json: String): PublishedDriver? = try {
            val file = JSONObject(json)
            val version = file.getString("version").trim()
            PublishedDriver(version, file.optString("fixed").trim().take(MAX_FIXED))
                .takeIf { VERSION.matches(version) }
        } catch (_: JSONException) {
            null
        }
    }
}
