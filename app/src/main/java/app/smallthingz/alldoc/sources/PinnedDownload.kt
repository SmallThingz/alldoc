package app.smallthingz.alldoc.sources

import android.os.CancellationSignal
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** A user command supplies a pinned catalog URL. The consumer verifies the full byte count and digest. */
internal fun <T> readPinnedDownload(url: String, expectedBytes: Long, label: String, signal: CancellationSignal,
    progress: (Long, Long) -> Unit = { _, _ -> }, consume: (InputStream) -> T): T {
    signal.throwIfCanceled()
    val connection = URL(url).openConnection() as HttpsURLConnection
    connection.instanceFollowRedirects = false
    connection.connectTimeout = 15000
    connection.readTimeout = 15000
    connection.useCaches = false
    connection.setRequestProperty("Accept-Encoding", "identity")
    signal.setOnCancelListener { connection.disconnect() }
    try {
        signal.throwIfCanceled()
        if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("The $label download is unavailable")
        val announced = connection.contentLengthLong
        if (announced >= 0 && announced != expectedBytes) throw IOException("The $label download size differs from the catalog")
        progress(0, expectedBytes)
        var received = 0L
        val stream = object : FilterInputStream(connection.inputStream) {
            override fun read(): Int {
                signal.throwIfCanceled()
                return `in`.read().also { if (it >= 0) { received++; progress(received, expectedBytes) } }
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                signal.throwIfCanceled()
                return `in`.read(buffer, offset, length).also { count ->
                    if (count > 0) { received += count; progress(received, expectedBytes) }
                }
            }
        }
        return stream.use(consume)
    } finally {
        signal.setOnCancelListener(null)
        connection.disconnect()
    }
}
