package app.canonlv.canon

import java.nio.ByteBuffer
import java.nio.ByteOrder

class JpegRange(val offset: Int, val length: Int)

object ViewfinderParser {
    /**
     * GetViewFinderData returns blocks of `u32 len (incl. this 8-byte header), u32 type, data`.
     * Returns the first JPEG block's payload range inside [d], or null.
     * Zero-copy: BitmapFactory can decode straight from (offset, length).
     */
    fun findJpeg(d: ByteArray, size: Int = d.size): JpegRange? {
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        var off = 0
        while (off + 8 <= size) {
            val len = b.getInt(off).toLong() and 0xFFFFFFFFL
            val type = b.getInt(off + 4)
            if (len < 8 || off + len > size) return null // corrupt or truncated
            val start = off + 8
            val isJpegType = type == Eos.LV_JPEG_A || type == Eos.LV_JPEG_B || type == Eos.LV_JPEG_C
            if (isJpegType && len >= 10 && d[start] == 0xFF.toByte() && d[start + 1] == 0xD8.toByte())
                return JpegRange(start, (len - 8).toInt())
            off += len.toInt()
        }
        return null
    }
}
