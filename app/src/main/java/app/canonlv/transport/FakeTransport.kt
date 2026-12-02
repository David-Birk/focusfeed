package app.canonlv.transport

import app.canonlv.ptp.PtpContainer
import app.canonlv.ptp.PtpTransport

/** Camera stand-in: [respond] maps each container the host sends to the raw containers the "camera" answers with. */
class FakeTransport(private val respond: (PtpContainer) -> List<ByteArray>) : PtpTransport {
    val sent = mutableListOf<PtpContainer>()
    private val queue = ArrayDeque<ByteArray>()

    override suspend fun send(container: ByteArray) {
        val c = PtpContainer.parse(container).also { sent += it }
        queue.addAll(respond(c))
    }

    override suspend fun receive(): ByteArray = queue.removeFirstOrNull() ?: error("FakeTransport: no reply queued")
    override fun close() {}
}
