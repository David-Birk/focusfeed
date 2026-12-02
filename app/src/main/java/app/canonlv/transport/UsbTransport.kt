package app.canonlv.transport

import android.hardware.usb.*
import app.canonlv.ptp.PtpTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class UsbTransport private constructor(
    private val conn: UsbDeviceConnection, private val iface: UsbInterface,
    private val epIn: UsbEndpoint, private val epOut: UsbEndpoint,
) : PtpTransport {
    private val first = ByteArray(16384) // multiple of any bulk packet size (512/1024)

    override suspend fun send(container: ByteArray) = withContext(Dispatchers.IO) {
        var off = 0
        while (off < container.size) {
            val n = minOf(16384, container.size - off)
            if (conn.bulkTransfer(epOut, container, off, n, TIMEOUT) < 0) throw IOException("bulk out failed at $off")
            off += n
        }
        // A transfer that ends exactly on a packet boundary needs a zero-length packet to terminate it.
        if (container.size % epOut.maxPacketSize == 0) conn.bulkTransfer(epOut, ByteArray(0), 0, 0, TIMEOUT)
        Unit
    }

    override suspend fun receive(): ByteArray = withContext(Dispatchers.IO) {
        var n: Int
        do { // skip stray zero-length packets
            n = conn.bulkTransfer(epIn, first, first.size, TIMEOUT)
            if (n < 0) throw IOException("bulk in failed")
        } while (n == 0)
        if (n < 12) throw IOException("short read: $n")
        val len = ByteBuffer.wrap(first, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
        if (len < 12 || len > MAX_CONTAINER) throw IOException("bad container length $len")
        val out = ByteArray(len.toInt())
        System.arraycopy(first, 0, out, 0, minOf(n, out.size))
        var got = n
        while (got < out.size) {
            val r = conn.bulkTransfer(epIn, out, got, minOf(16384, out.size - got), TIMEOUT)
            if (r < 0) throw IOException("bulk in failed at $got/${out.size}")
            got += r
        }
        out
    }

    override fun close() {
        conn.releaseInterface(iface)
        conn.close()
    }

    companion object {
        const val CANON_VENDOR = 0x04A9
        private const val TIMEOUT = 5000
        private const val MAX_CONTAINER = 64L shl 20

        fun isPtp(d: UsbDevice) = (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE }

        /** Returns null if the device has no PTP interface with bulk endpoints or cannot be opened. */
        fun open(usb: UsbManager, d: UsbDevice): UsbTransport? {
            val iface = (0 until d.interfaceCount).map(d::getInterface).firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE } ?: return null
            val eps = (0 until iface.endpointCount).map(iface::getEndpoint)
            val bulk = eps.filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
            val epIn = bulk.firstOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: return null
            val epOut = bulk.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT } ?: return null
            val conn = usb.openDevice(d) ?: return null
            if (!conn.claimInterface(iface, true)) { conn.close(); return null }
            return UsbTransport(conn, iface, epIn, epOut)
        }
    }
}
