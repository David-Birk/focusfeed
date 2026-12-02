package app.canonlv.ptp

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class PtpResult(val code: Int, val params: IntArray, val data: ByteArray?) {
    val ok get() = code == PTP_RC_OK
    fun check(what: String): PtpResult {
        if (!ok) throw PtpException(code, "$what failed: 0x${code.toString(16)}")
        return this
    }
}

/** Runs PTP transactions one at a time. [log] sees every container as (isOutgoing, raw bytes). */
class PtpSession(private val transport: PtpTransport, var log: ((Boolean, ByteArray) -> Unit)? = null) {
    private val lock = Mutex()
    private var txId = 0

    private suspend fun out(c: PtpContainer) = c.encode().also { log?.invoke(true, it); transport.send(it) }
    private suspend fun inc() = transport.receive().also { log?.invoke(false, it) }.let(PtpContainer::parse)

    // NonCancellable: abandoning a transaction half-way would desync the camera and break the cleanup that follows.
    suspend fun transaction(code: Int, vararg params: Int, dataOut: ByteArray? = null): PtpResult = lock.withLock { withContext(NonCancellable) {
        // OpenSession is the only transaction with id 0; the counter then starts at 1.
        val tx = if (code == PtpOp.OPEN_SESSION) 0.also { txId = 0 } else ++txId
        out(PtpContainer.command(code, tx, *params))
        if (dataOut != null) out(PtpContainer(PtpType.DATA, code, tx, dataOut))
        var data: ByteArray? = null
        while (true) {
            val c = inc()
            if (c.txId != tx) throw PtpException(-1, "txId ${c.txId} != $tx")
            when (c.type) {
                PtpType.DATA -> data = c.payload
                PtpType.RESPONSE -> return@withContext PtpResult(c.code, c.params(), data)
                else -> throw PtpException(-1, "unexpected container type ${c.type}")
            }
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    } }

    suspend fun openSession() = transaction(PtpOp.OPEN_SESSION, 1).check("OpenSession")
    suspend fun closeSession() = transaction(PtpOp.CLOSE_SESSION).check("CloseSession")
    suspend fun deviceInfo() = DeviceInfo.parse(transaction(PtpOp.GET_DEVICE_INFO).check("GetDeviceInfo").data!!)
}
