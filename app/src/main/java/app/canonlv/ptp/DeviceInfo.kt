package app.canonlv.ptp

import java.nio.ByteBuffer
import java.nio.ByteOrder

class DeviceInfo(val vendorExtId: Int, val operations: Set<Int>, val events: Set<Int>, val deviceProps: Set<Int>,
                 val manufacturer: String, val model: String, val deviceVersion: String, val serial: String) {
    override fun toString() = "$manufacturer $model v$deviceVersion sn=$serial vendorExt=0x${vendorExtId.toString(16)}\n" +
        "ops=${operations.sortedBy { it }.joinToString { "%04x".format(it) }}\n" +
        "events=${events.sortedBy { it }.joinToString { "%04x".format(it) }}\n" +
        "props=${deviceProps.sortedBy { it }.joinToString { "%04x".format(it) }}"

    companion object {
        fun parse(d: ByteArray): DeviceInfo {
            val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
            fun str() = b.ptpString()
            fun arr(): Set<Int> = (0 until b.getInt()).map { b.getShort().toInt() and 0xFFFF }.toSet()
            try {
                b.getShort() // standard version
                val ext = b.getInt()
                b.getShort(); str(); b.getShort() // vendor ext version, desc, functional mode
                val ops = arr(); val ev = arr(); val props = arr()
                arr(); arr() // capture + image formats
                return DeviceInfo(ext, ops, ev, props, str(), str(), str(), str())
            } catch (e: java.nio.BufferUnderflowException) {
                throw PtpException(-1, "truncated DeviceInfo")
            }
        }
    }
}

/** PTP string: u8 character count (incl. terminating NUL), then UTF-16LE. */
fun ByteBuffer.ptpString(): String {
    val n = get().toInt() and 0xFF
    return String(CharArray(n) { getShort().toInt().toChar() }).trimEnd('\u0000')
}
