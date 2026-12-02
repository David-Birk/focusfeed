package app.canonlv

import app.canonlv.canon.Eos
import app.canonlv.canon.ViewfinderParser
import app.canonlv.ptp.*
import app.canonlv.transport.FakeTransport
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PtpTest {
    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun resp(tx: Int, code: Int = PTP_RC_OK, vararg p: Int) =
        PtpContainer(PtpType.RESPONSE, code, tx, le(p.size * 4).also { b -> p.forEach { b.putInt(it) } }.array()).encode()

    @Test fun commandEncodeKnownBytes() {
        val bytes = PtpContainer.command(0x1002, 0, 1).encode()
        assertArrayEquals(byteArrayOf(16, 0, 0, 0, 1, 0, 0x02, 0x10, 0, 0, 0, 0, 1, 0, 0, 0), bytes)
        val c = PtpContainer.parse(bytes)
        assertEquals(PtpType.COMMAND, c.type); assertEquals(0x1002, c.code); assertArrayEquals(intArrayOf(1), c.params())
    }

    @Test fun parseRejectsBadLength() {
        val bytes = PtpContainer.command(0x1001, 1).encode().also { it[0] = 99 }
        assertThrows(PtpException::class.java) { PtpContainer.parse(bytes) }
        assertThrows(PtpException::class.java) { PtpContainer.parse(ByteArray(5)) }
    }

    @Test fun sessionRunsTransactionsWithIncreasingTxIds() = runTest {
        val t = FakeTransport { c ->
            if (c.type != PtpType.COMMAND) emptyList()
            else if (c.code == 0x1001) listOf(PtpContainer(PtpType.DATA, c.code, c.txId, ByteArray(3)).encode(), resp(c.txId))
            else listOf(resp(c.txId, if (c.code == Eos.OP_DO_AF) 0xA102 else PTP_RC_OK))
        }
        val s = PtpSession(t)
        s.openSession()
        val r = s.transaction(0x1001)
        assertEquals(3, r.data!!.size)
        assertFalse(s.transaction(Eos.OP_DO_AF).ok)
        assertEquals(listOf(0, 1, 2), t.sent.map { it.txId })
    }

    @Test fun sessionSendsDataPhase() = runTest {
        val t = FakeTransport { c -> if (c.type == PtpType.DATA) listOf(resp(c.txId)) else emptyList() }
        PtpSession(t).transaction(Eos.OP_SET_DEVICE_PROP_VALUE_EX, dataOut = ByteArray(12))
        assertEquals(listOf(PtpType.COMMAND, PtpType.DATA), t.sent.map { it.type })
    }

    @Test fun deviceInfoParse() {
        val b = le(512)
        b.putShort(100).putInt(0xB).putShort(100); b.put(0) // ext version, empty desc
        b.putShort(0)
        b.putInt(2).putShort(0x1001).putShort(0x9153.toShort())
        b.putInt(0); b.putInt(1).putShort(0xD1B0.toShort()); b.putInt(0); b.putInt(0)
        fun s(x: String) { b.put((x.length + 1).toByte()); x.forEach { b.putShort(it.code.toShort()) }; b.putShort(0) }
        s("Canon Inc."); s("Canon EOS M50"); s("1.0"); s("123")
        val info = DeviceInfo.parse(b.array().copyOf(b.position()))
        assertEquals("Canon EOS M50", info.model)
        assertTrue(0x9153 in info.operations); assertTrue(0xD1B0 in info.deviceProps)
        assertThrows(PtpException::class.java) { DeviceInfo.parse(ByteArray(4)) }
    }

    private fun block(type: Int, payload: ByteArray) =
        le(8 + payload.size).putInt(8 + payload.size).putInt(type).put(payload).array()

    @Test fun viewfinderSkipsOtherBlocksAndFindsJpeg() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)
        val d = block(17, ByteArray(10)) + block(Eos.LV_JPEG_A, jpeg) + block(17, ByteArray(4))
        val r = ViewfinderParser.findJpeg(d)!!
        assertEquals(8 + 18, r.offset); assertEquals(5, r.length)
        assertArrayEquals(jpeg, d.copyOfRange(r.offset, r.offset + r.length))
    }

    @Test fun viewfinderRejectsGarbage() {
        assertNull(ViewfinderParser.findJpeg(block(Eos.LV_JPEG_A, ByteArray(6)))) // no SOI
        assertNull(ViewfinderParser.findJpeg(block(1, ByteArray(10)).copyOf(12))) // truncated
        assertNull(ViewfinderParser.findJpeg(ByteArray(16))) // len 0 must not loop forever
    }
}

class PtpFilesTest {
    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun s(b: ByteBuffer, x: String) { b.put((x.length + 1).toByte()); x.forEach { b.putShort(it.code.toShort()) }; b.putShort(0) }

    @Test fun rawInfoKeepsCr3AndSkipsOthers() = runTest {
        fun info(name: String): ByteArray {
            val b = le(200); b.putInt(0x20001).putShort(0xB108.toShort()).putShort(0).putInt(27_000_000)
            while (b.position() < 52) b.put(0)
            s(b, name); s(b, "20261201T140300"); s(b, "20261201T140300")
            return b.array().copyOf(b.position())
        }
        val t = FakeTransport { c ->
            if (c.type != PtpType.COMMAND) emptyList() else {
                val h = c.params()[0]
                listOf(PtpContainer(PtpType.DATA, c.code, c.txId, info(if (h == 1) "IMG_0001.CR3" else "IMG_0002.JPG")).encode(),
                    PtpContainer(PtpType.RESPONSE, PTP_RC_OK, c.txId, ByteArray(0)).encode())
            }
        }
        val ses = PtpSession(t)
        val o = PtpFiles.rawInfo(ses, 1)!!
        assertEquals("IMG_0001.CR3", o.name); assertEquals(27_000_000L, o.size); assertEquals("20261201T140300", o.date)
        assertNull(PtpFiles.rawInfo(ses, 2))
    }

    @Test fun handleCountIsBoundedByData() = runTest {
        val t = FakeTransport { c ->
            if (c.type != PtpType.COMMAND) emptyList() else {
                val data = if (c.code == 0x1004) le(8).putInt(1).putInt(0x20001).array() else le(8).putInt(1000).putInt(7).array() // claims 1000, has 1
                listOf(PtpContainer(PtpType.DATA, c.code, c.txId, data).encode(), PtpContainer(PtpType.RESPONSE, PTP_RC_OK, c.txId, ByteArray(0)).encode())
            }
        }
        assertArrayEquals(intArrayOf(7), PtpFiles.handles(PtpSession(t)))
    }
}

class EosValuesTest {
    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)

    @Test fun valuesDecode() {
        assertEquals("100", app.canonlv.canon.EosValues.iso(0x48))
        assertEquals("Auto", app.canonlv.canon.EosValues.iso(0))
        assertEquals("1/125", app.canonlv.canon.EosValues.shutter(0x70))
        assertEquals("f/2.8", app.canonlv.canon.EosValues.aperture(0x20))
        assertEquals("-0.4 EV", app.canonlv.canon.EosValues.expComp(0xFD))
        assertNull(app.canonlv.canon.EosValues.iso(null))
        assertEquals("Akku 75%", app.canonlv.canon.EosValues.battery(4)); assertNull(app.canonlv.canon.EosValues.battery(9))
    }

    @Test fun eventsWithShortValuesAreParsed() = runTest {
        // records are not padded: a u16 property record is 14 bytes, a u8 one 13
        val iso = le(14).putInt(14).putInt(0xC189).putInt(0xD103).putShort(0x48).array()
        val u8 = le(13).putInt(13).putInt(0xC189).putInt(0xD115).put(7).array()
        val end = le(8).putInt(8).putInt(0).array()
        var served = false
        val t = FakeTransport { c ->
            if (c.type != PtpType.COMMAND) emptyList() else {
                val data = if (!served) iso + u8 + end else end; served = true
                listOf(PtpContainer(PtpType.DATA, c.code, c.txId, data).encode(), PtpContainer(PtpType.RESPONSE, PTP_RC_OK, c.txId, ByteArray(0)).encode())
            }
        }
        val cam = app.canonlv.canon.EosCamera(PtpSession(t), {})
        assertEquals(2, cam.pollEvents())
        assertEquals(0x48, cam.prop(0xD103)); assertEquals(7, cam.prop(0xD115))
    }
}
