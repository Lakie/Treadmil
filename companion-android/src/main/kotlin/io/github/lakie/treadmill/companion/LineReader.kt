package io.github.lakie.treadmill.companion

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException

/**
 * Reads '\n'-terminated UTF-8 lines from a socket with SO_TIMEOUT set, without losing a partial
 * line on timeout (BufferedReader can). Returns null on timeout, throws at end of stream.
 */
internal class LineReader(private val input: InputStream, private val maxLine: Int) {
    private val buf = ByteArray(maxLine * 2)
    private var start = 0
    private var end = 0

    fun readLine(): String? {
        while (true) {
            for (i in start until end) {
                if (buf[i] == '\n'.code.toByte()) {
                    var stop = i
                    if (stop > start && buf[stop - 1] == '\r'.code.toByte()) stop--
                    val line = String(buf, start, stop - start, Charsets.UTF_8)
                    start = i + 1
                    return line
                }
            }
            if (end - start >= maxLine) throw IOException("control line longer than $maxLine bytes")
            if (start > 0) {
                System.arraycopy(buf, start, buf, 0, end - start)
                end -= start
                start = 0
            }
            val n = try {
                input.read(buf, end, buf.size - end)
            } catch (_: SocketTimeoutException) {
                return null
            }
            if (n < 0) throw EOFException("control channel closed")
            end += n
        }
    }
}
