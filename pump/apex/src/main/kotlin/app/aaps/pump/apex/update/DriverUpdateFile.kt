package app.aaps.pump.apex.update

import dev.zacsweers.metro.Inject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** The file of the build repository that tells the newest driver. It is only read; nothing of the user or the pump is sent. */
@Inject
class DriverUpdateFile {

    /** The text of the file. Blocks; throws [IOException] when it cannot be read. */
    fun read(): String {
        val connection = URL(ADDRESS).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.useCaches = false
            if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${connection.responseCode}")
            return connection.inputStream.bufferedReader().use { reader ->
                val text = CharArray(MAX_CHARS)
                var length = 0
                while (length < MAX_CHARS) {
                    val read = reader.read(text, length, MAX_CHARS - length)
                    if (read < 0) break
                    length += read
                }
                String(text, 0, length)
            }
        } finally {
            connection.disconnect()
        }
    }

    private companion object {

        const val ADDRESS = "https://raw.githubusercontent.com/russoturisto2026-create/aaps-4.0-apex-custom-build/main/apex-driver.json"
        const val TIMEOUT_MS = 15_000

        /** The file is a few lines; no more than this is read, whatever comes. */
        const val MAX_CHARS = 4_096
    }
}
