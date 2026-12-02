package app.canonlv.ptp

import java.nio.ByteBuffer
import java.nio.ByteOrder

class PtpObject(val handle: Int, val name: String, val size: Long, val date: String)

/** Standard PTP object access (GetObjectHandles / GetObjectInfo / GetPartialObject), as supported by the M50 per its DeviceInfo. */
object PtpFiles {
    private const val OP_GET_STORAGE_IDS = 0x1004
    private const val OP_GET_OBJECT_HANDLES = 0x1007
    private const val OP_GET_OBJECT_INFO = 0x1008
    private const val OP_GET_THUMB = 0x100A
    private const val OP_GET_PARTIAL_OBJECT = 0x101B
    private val RAW_EXT = listOf(".cr3", ".cr2", ".crw")

    private fun ints(d: ByteArray): IntArray {
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val n = minOf(b.getInt(), (d.size - 4) / 4) // never trust the count beyond the data we got
        return IntArray(n) { b.getInt() }
    }

    suspend fun handles(s: PtpSession): IntArray = ints(s.transaction(OP_GET_STORAGE_IDS).check("GetStorageIDs").data!!).flatMap { st ->
        // storage, any format, any parent (0 = whole tree)
        ints(s.transaction(OP_GET_OBJECT_HANDLES, st, 0, 0).check("GetObjectHandles").data!!).toList()
    }.toIntArray()

    /** Null for folders and anything that is not a RAW file. */
    suspend fun rawInfo(s: PtpSession, handle: Int): PtpObject? {
        val d = s.transaction(OP_GET_OBJECT_INFO, handle).check("GetObjectInfo").data ?: return null
        if (d.size < 60) return null
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val size = b.getInt(8).toLong() and 0xFFFFFFFFL // compressed size
        b.position(52) // fixed part of the ObjectInfo dataset
        val name = b.ptpString(); val date = b.ptpString()
        return if (RAW_EXT.any { name.lowercase().endsWith(it) }) PtpObject(handle, name, size, date) else null
    }

    /** The camera's embedded JPEG thumbnail of the object. */
    suspend fun thumb(s: PtpSession, handle: Int): ByteArray? = s.transaction(OP_GET_THUMB, handle).check("GetThumb").data

    suspend fun read(s: PtpSession, handle: Int, offset: Long, len: Int): ByteArray =
        s.transaction(OP_GET_PARTIAL_OBJECT, handle, offset.toInt(), len).check("GetPartialObject").data ?: ByteArray(0)
}
