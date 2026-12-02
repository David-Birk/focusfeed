package app.canonlv.transport

import app.canonlv.ptp.*
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * PTP/IP (TCP 15740). Presents the same USB-style containers as [UsbTransport] to the layers above and translates
 * to/from PTP/IP packets. A command is held back until we know whether a data phase follows (dataPhase 1 vs 2).
 */
class PtpIpTransport private constructor(private val cmd: Socket, private val evt: Socket) : PtpTransport {
    private val inp = DataInputStream(cmd.getInputStream().buffered(1 shl 16))
    private var pending: PtpContainer? = null
    private var curCode = 0
    private val bg = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        // The camera only keeps the session while its event channel is serviced.
        bg.launch {
            try {
                val e = DataInputStream(evt.getInputStream().buffered())
                while (isActive) {
                    val len = Integer.reverseBytes(e.readInt()); val type = Integer.reverseBytes(e.readInt())
                    e.skipBytes(len - 8)
                    if (type == PING) evt.getOutputStream().apply { write(pkt(PONG)); flush() }
                }
            } catch (_: IOException) {}
        }
    }

    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun pkt(type: Int, body: ByteArray = ByteArray(0)) = le(8 + body.size).putInt(8 + body.size).putInt(type).put(body).array()

    private fun writeCommand(c: PtpContainer, dataPhase: Int) {
        curCode = c.code
        val b = le(10 + c.payload.size).putInt(dataPhase).putShort(c.code.toShort()).putInt(c.txId).put(c.payload).array()
        cmd.getOutputStream().apply { write(pkt(CMD_REQ, b)); flush() }
    }

    override suspend fun send(container: ByteArray) = withContext(Dispatchers.IO) {
        val c = PtpContainer.parse(container)
        when (c.type) {
            PtpType.COMMAND -> { pending = c }
            PtpType.DATA -> {
                val p = pending ?: throw IOException("data without command"); pending = null
                writeCommand(p, 2)
                val out = cmd.getOutputStream()
                out.write(pkt(START_DATA, le(12).putInt(c.txId).putLong(c.payload.size.toLong()).array()))
                out.write(pkt(END_DATA, le(4 + c.payload.size).putInt(c.txId).put(c.payload).array()))
                out.flush()
            }
            else -> throw IOException("cannot send container type ${c.type}")
        }
    }

    override suspend fun receive(): ByteArray = withContext(Dispatchers.IO) {
        pending?.let { pending = null; writeCommand(it, 1) }
        var data: ByteArrayOutputStream? = null
        while (true) {
            val len = Integer.reverseBytes(inp.readInt()); val type = Integer.reverseBytes(inp.readInt())
            if (len < 8 || len > MAX_PACKET) throw IOException("bad PTP/IP packet length $len")
            val body = ByteArray(len - 8).also { inp.readFully(it) }
            val b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
            when (type) {
                START_DATA -> data = ByteArrayOutputStream(minOf(b.getLong(4), MAX_PACKET.toLong()).toInt())
                DATA -> data?.write(body, 4, body.size - 4)
                END_DATA -> {
                    val d = (data ?: ByteArrayOutputStream()).apply { write(body, 4, body.size - 4) }.toByteArray()
                    return@withContext PtpContainer(PtpType.DATA, curCode, b.getInt(0), d).encode()
                }
                CMD_RESP -> return@withContext PtpContainer(PtpType.RESPONSE, b.getShort(0).toInt() and 0xFFFF, b.getInt(2),
                    body.copyOfRange(6, body.size)).encode()
                PING -> {}
            }
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    }

    override fun close() { bg.cancel(); runCatching { cmd.close() }; runCatching { evt.close() } }

    companion object {
        const val PORT = 15740
        private const val INIT_CMD_REQ = 1; private const val INIT_CMD_ACK = 2; private const val INIT_EVT_REQ = 3
        private const val INIT_EVT_ACK = 4; private const val INIT_FAIL = 5; private const val CMD_REQ = 6
        private const val CMD_RESP = 7; private const val START_DATA = 9; private const val DATA = 10
        private const val END_DATA = 12; private const val PING = 13; private const val PONG = 14
        private const val MAX_PACKET = 64 shl 20

        /**
         * Camera Connect fetches the camera's UPnP description right before every PTP/IP connection (seen in a capture). Plain socket HTTP,
         * because Android's cleartext policy blocks HttpURLConnection here. Returns the body, or null if the camera did not answer.
         */
        suspend fun fetchDescription(host: String, factory: SocketFactory): String? = withContext(Dispatchers.IO) {
            try {
                factory.createSocket().use { sk ->
                    sk.soTimeout = 3000; sk.connect(InetSocketAddress(host, 49152), 3000)
                    sk.getOutputStream().apply { write("GET /upnp/CameraDevDesc.xml HTTP/1.1\r\nHost: $host:49152\r\n\r\n".toByteArray()); flush() }
                    sk.getInputStream().readBytes().toString(Charsets.UTF_8) // the camera closes the connection after the response
                }
            } catch (e: IOException) { null }
        }

        /** [factory] should come from the Wi-Fi Network so traffic does not leak onto mobile data. */
        suspend fun connect(host: String, factory: SocketFactory, guid: ByteArray, name: String, log: (String) -> Unit = {}): PtpIpTransport = withContext(Dispatchers.IO) {
            val t0 = System.nanoTime(); fun ms() = (System.nanoTime() - t0) / 1_000_000
            fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
            fun open() = factory.createSocket().apply {
                tcpNoDelay = true; soTimeout = 5000; receiveBufferSize = 1 shl 20
                connect(InetSocketAddress(host, PORT), 5000)
            }
            fun Socket.exchange(type: Int, body: ByteArray, expect: Int): ByteBuffer {
                getOutputStream().apply { write(le(8 + body.size).putInt(8 + body.size).putInt(type).put(body).array()); flush() }
                val i = DataInputStream(getInputStream())
                val len = Integer.reverseBytes(i.readInt()); val t = Integer.reverseBytes(i.readInt())
                val r = ByteArray(len - 8).also { i.readFully(it) }
                if (t == INIT_FAIL) throw PtpException(-1, "camera refused connection (reason ${ByteBuffer.wrap(r).order(ByteOrder.LITTLE_ENDIAN).int}; 1 = not paired/rejected)")
                if (t != expect) throw PtpException(-1, "unexpected PTP/IP packet type $t")
                return ByteBuffer.wrap(r).order(ByteOrder.LITTLE_ENDIAN)
            }
            val c = open()
            log("TCP verbunden nach ${ms()} ms")
            try {
                val nm = (name + "\u0000").toByteArray(Charsets.UTF_16LE)
                c.soTimeout = 30_000 // the camera may wait for an on-screen confirmation of a new device
                val ack = c.exchange(INIT_CMD_REQ, le(16 + nm.size + 4).put(guid).put(nm).putInt(0x00010000).array(), INIT_CMD_ACK)
                val connNo = ack.int
                val camGuid = ByteArray(16).also { ack.get(it) }.joinToString("") { "%02x".format(it) }
                val camName = StringBuilder().also { sb -> while (ack.remaining() >= 2) { val ch = ack.getShort().toInt().toChar(); if (ch == '\u0000') break; sb.append(ch) } }
                log("Init-Ack nach ${ms()} ms: Kamera \"$camName\", Verbindung #$connNo, Kamera-GUID ${camGuid.take(8)}…")
                c.soTimeout = 5000
                val e = open()
                try { e.exchange(INIT_EVT_REQ, le(4).putInt(connNo).array(), INIT_EVT_ACK) } catch (x: Exception) { e.close(); throw x }
                log("Event-Kanal bereit nach ${ms()} ms")
                PtpIpTransport(c, e)
            } catch (x: Exception) { c.close(); throw x }
        }
    }
}
