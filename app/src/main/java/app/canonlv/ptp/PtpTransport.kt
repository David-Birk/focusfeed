package app.canonlv.ptp

import java.io.Closeable

/** Moves whole PTP containers (header + payload). Framing of the underlying link (USB bulk, PTP/IP) is the transport's job. */
interface PtpTransport : Closeable {
    suspend fun send(container: ByteArray)
    suspend fun receive(): ByteArray
}
