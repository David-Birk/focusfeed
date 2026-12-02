package app.canonlv.ptp

import java.nio.ByteBuffer
import java.nio.ByteOrder

object PtpType { const val COMMAND = 1; const val DATA = 2; const val RESPONSE = 3; const val EVENT = 4 }

object PtpOp {
    const val GET_DEVICE_INFO = 0x1001
    const val OPEN_SESSION = 0x1002
    const val CLOSE_SESSION = 0x1003
}

const val PTP_RC_OK = 0x2001
const val PTP_HEADER = 12

class PtpException(val code: Int, msg: String) : Exception(msg)

/** payload excludes the 12-byte header. */
class PtpContainer(val type: Int, val code: Int, val txId: Int, val payload: ByteArray) {
    /** Command/response parameters: up to 5 little-endian u32. */
    fun params(): IntArray {
        val b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        return IntArray(payload.size / 4) { b.getInt(it * 4) }
    }

    fun encode(): ByteArray {
        val b = ByteBuffer.allocate(PTP_HEADER + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(PTP_HEADER + payload.size).putShort(type.toShort()).putShort(code.toShort()).putInt(txId).put(payload)
        return b.array()
    }

    companion object {
        fun command(code: Int, txId: Int, vararg params: Int): PtpContainer {
            val b = ByteBuffer.allocate(params.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            params.forEach { b.putInt(it) }
            return PtpContainer(PtpType.COMMAND, code, txId, b.array())
        }

        fun parse(bytes: ByteArray): PtpContainer {
            if (bytes.size < PTP_HEADER) throw PtpException(-1, "container too short: ${bytes.size}")
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val len = b.getInt().toLong() and 0xFFFFFFFFL
            if (len != bytes.size.toLong()) throw PtpException(-1, "length field $len != actual ${bytes.size}")
            val type = b.getShort().toInt() and 0xFFFF
            val code = b.getShort().toInt() and 0xFFFF
            val tx = b.getInt()
            return PtpContainer(type, code, tx, bytes.copyOfRange(PTP_HEADER, bytes.size))
        }
    }
}
