package app.canonlv.ui

import android.os.SystemClock
import java.io.File

/** Timestamped lines. PTP containers are hex-dumped (first 64 bytes + total size). [onLine] only sees non-packet lines. */
class DebugLog(private val onLine: (String) -> Unit = {}) {
    private val sb = StringBuilder()
    private val t0 = SystemClock.elapsedRealtimeNanos()
    /** Set while streaming frames so the dump doesn't grow by ~60 lines/s. */
    @Volatile var quiet = false

    private fun add(msg: String): String {
        val line = "%9.3f  %s".format((SystemClock.elapsedRealtimeNanos() - t0) / 1e6, msg)
        synchronized(sb) { sb.appendLine(line) }
        android.util.Log.i("CanonLV", line)
        return line
    }

    fun log(msg: String) = onLine(add(msg))

    fun packet(outgoing: Boolean, b: ByteArray) {
        if (quiet) return
        val head = b.take(64).joinToString("") { "%02x".format(it) }
        add("${if (outgoing) "->" else "<-"} [${b.size}] $head${if (b.size > 64) "…" else ""}")
    }

    fun writeTo(f: File) = synchronized(sb) { f.writeText(sb.toString()) }
}
