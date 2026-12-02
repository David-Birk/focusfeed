package app.canonlv.canon

import app.canonlv.ptp.*
import kotlinx.coroutines.delay
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Canon EOS live-view control, following libgphoto2's EOS (M) sequence. */
class EosCamera(private val s: PtpSession, private val log: (String) -> Unit, private val wifi: Boolean = false) {
    private val props = HashMap<Int, Int>()
    var zoom = 1; private set
    fun prop(code: Int): Int? = props[code]
    private var eventLogBudget = 300 // diagnostic: what does the camera report on shutter / busy?

    /** Camera-side zoom (1, 5, 10). Which values the M50 accepts is not documented; the result is logged. */
    suspend fun setZoom(z: Int): Boolean = s.transaction(Eos.OP_ZOOM, z).also { log("Zoom($z) -> 0x%x".format(it.code)); if (it.ok) zoom = z }.ok

    /** Moves the zoom window; x/y are in live-view image pixels (unverified coordinate space on the M50). */
    suspend fun zoomPosition(x: Int, y: Int): Boolean = s.transaction(Eos.OP_ZOOM_POSITION, x, y).also { log("ZoomPosition($x,$y) -> 0x%x".format(it.code)) }.ok

    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)

    /** Drains one GetEvent batch; only PropValueChanged (0xC189) is tracked. */
    /** Like libgphoto2's ptp_check_eos_events and Camera Connect: ask again until the camera reports an empty list (bounded). */
    suspend fun drainEvents() { for (i in 0 until 5) if (pollEvents() == 0) return } // capped: the camera keeps emitting status events, so "empty" may never come

    /** One GetEvent round trip; returns how many event records it contained. */
    suspend fun pollEvents(): Int {
        val d = s.transaction(Eos.OP_GET_EVENT).check("GetEvent").data ?: return 0
        var n = 0
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        var off = 0
        while (off + 8 <= d.size) {
            val size = b.getInt(off); val code = b.getInt(off + 4)
            if (size < 8 || off + size > d.size || (size == 8 && code == 0)) break
            n++
            if (code == 0xC189 && size >= 13) { // value width varies per property (u8/u16/u32): size - 12 bytes
                var v = 0
                for (i in 0 until minOf(4, size - 12)) v = v or ((d[off + 12 + i].toInt() and 0xFF) shl (8 * i))
                props[b.getInt(off + 8)] = v
            }
            else if (code != 0xC18A && eventLogBudget > 0) { // 0xC18A (available-values lists) is too noisy
                eventLogBudget--
                log("event 0x%x size=%d %s".format(code, size, d.copyOfRange(off + 8, minOf(off + size, off + 8 + 24)).joinToString("") { "%02x".format(it) }))
            }
            off += size
        }
        return n
    }

    suspend fun setProp(prop: Int, value: Int): PtpResult =
        s.transaction(Eos.OP_SET_DEVICE_PROP_VALUE_EX, dataOut = le(12).putInt(12).putInt(prop).putInt(value).array())

    private suspend fun remoteMode(m: Int) = s.transaction(Eos.OP_SET_REMOTE_MODE, m)
    private suspend fun eventMode(m: Int) = s.transaction(Eos.OP_SET_EVENT_MODE, m)

    private var lastFetchCode = PTP_RC_OK
    private var output = Eos.OUT_TFT // the EVF output value that produced live view

    /** Returns the raw GetViewFinderData payload, or null if the camera has no frame right now (not ready, busy, playback...). */
    suspend fun fetch(): ByteArray? {
        val r = s.transaction(Eos.OP_GET_VIEWFINDER_DATA, 0x00200000, if (wifi) 1 else 0, 0) // wifi args as sent by Canon Camera Connect
        if (r.code != lastFetchCode) log("GetViewFinderData -> 0x%x".format(r.code))
        lastFetchCode = r.code
        return if (r.ok) r.data else null
    }

    /** After the camera paused live view (e.g. playback), put the output back so it starts streaming again. */
    suspend fun rearm() {
        drainEvents()
        val cur = props[Eos.PROP_EVF_OUTPUT_DEVICE]
        if (cur != null && cur != output) log("EVFOutputDevice is 0x%x, restoring 0x%x -> 0x%x".format(cur, output, setProp(Eos.PROP_EVF_OUTPUT_DEVICE, output).code))
    }

    /** Tries EVF output TFT+PC, then PC, then MOBILE2 until JPEG frames arrive. Returns the output value that worked. */
    /** Remote mode + event mode, as needed for both live view and card access. */
    suspend fun enterRemote(): Int {
        // 0x15 is libgphoto2's default for EOS M; 1 for regular EOS.
        val mode = listOf(0x15, 1).firstOrNull { m -> remoteMode(m).also { log("SetRemoteMode(0x%x) -> 0x%x".format(m, it.code)) }.ok }
            ?: throw PtpException(-1, "SetRemoteMode rejected")
        if (wifi) { // sequence seen in a Camera Connect capture: 902f, SetEventMode(2), OLCInfoGroup, then RollingPitchingLevel
            s.transaction(0x902F).also { log("902F -> 0x%x".format(it.code)) }
            eventMode(2).also { log("SetEventMode(2) -> 0x%x".format(it.code)) }
            s.transaction(0x913D, 0xFFF).also { log("SetRequestOLCInfoGroup -> 0x%x".format(it.code)) }
            s.transaction(0x913E, 0).also { log("913E -> 0x%x".format(it.code)) }
        } else eventMode(1).also { log("SetEventMode(1) -> 0x%x".format(it.code)) }
        for (i in 0 until 10) { // the camera answers with empty event lists at first
            drainEvents()
            if (Eos.PROP_EVF_OUTPUT_DEVICE in props) break
            delay(50)
        }
        log("EVFOutputDevice = ${props[Eos.PROP_EVF_OUTPUT_DEVICE]?.let { "0x%x".format(it) }}, remote mode 0x%x".format(mode))
        return mode
    }

    /** Live view proper; call [enterRemote] once per session before the first use. */
    suspend fun start(): Int {
        // A previous aborted session can leave the output on 9/3/...; setting the same value again would not restart live view.
        props[Eos.PROP_EVF_OUTPUT_DEVICE]?.takeIf { it != Eos.OUT_TFT }?.let {
            log("stale EVFOutputDevice 0x%x -> reset to TFT first (-> 0x%x)".format(it, setProp(Eos.PROP_EVF_OUTPUT_DEVICE, Eos.OUT_TFT).code))
            delay(150); drainEvents()
        }

        // 9 = TFT + MOBILE2 is what Camera Connect uses over wifi
        for ((out, evMode) in if (wifi) listOf(9 to 2, 3 to 2, 8 to 2) else listOf(3 to 1, 2 to 1, 8 to 2)) {
            if (evMode != (if (wifi) 2 else 1)) eventMode(evMode).also { log("SetEventMode($evMode) -> 0x%x".format(it.code)) }
            val r = setProp(Eos.PROP_EVF_OUTPUT_DEVICE, out)
            log("EVFOutputDevice=$out -> 0x%x".format(r.code))
            if (!r.ok) continue
            val deadline = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < deadline) {
                pollEvents()
                val f = fetch()
                if (f != null && ViewfinderParser.findJpeg(f) != null) { output = out; log("Live view OK with output=$out"); return out }
                delay(20)
            }
            log("no JPEG with output=$out")
        }
        throw PtpException(-1, "no live view frames with any output mode")
    }

    private suspend fun step(name: String, f: suspend () -> PtpResult) =
        try { log("$name -> 0x%x".format(f().code)) } catch (e: Exception) { log("$name failed: $e") }

    /** Leaving live view but staying connected: zoom back to 1x and the camera display back to TFT. */
    suspend fun leaveLive() {
        if (zoom != 1) { step("Zoom(1)") { s.transaction(Eos.OP_ZOOM, 1) }; zoom = 1 }
        step("EVFOutputDevice=TFT") { setProp(Eos.PROP_EVF_OUTPUT_DEVICE, Eos.OUT_TFT) }
    }

    /**
     * Leaving over Wi-Fi exactly like Camera Connect (from a packet capture): output back to TFT, 913E(1), PushMode=1, 902F, then
     * NetworkCommunicationMode=0 - the camera answers by resetting the connection and shutting its Wi-Fi off itself.
     * Deliberately no SetRemoteMode(0)/SetEventMode(0)/CloseSession: the official app never sends them, and with them the camera stayed "busy".
     */
    suspend fun stopWifi() {
        leaveLive()
        try { drainEvents() } catch (e: Exception) { log("drain failed: $e") }
        step("913E(1)") { s.transaction(0x913E, 1) }
        step("PushMode=1") { setProp(0xD136, 1) }
        try { drainEvents() } catch (e: Exception) { log("drain failed: $e") }
        step("902F") { s.transaction(0x902F) }
        step("NetworkCommunicationMode=0") { setProp(0xD175, 0) }
    }

    /** Best-effort: each step is attempted even if the previous one failed, so the camera is not left locked. */
    suspend fun stop() {
        leaveLive()
        step("SetRemoteMode(0)") { remoteMode(0) }
        // No SetRemoteMode(1) here: libgphoto2 sends it on DSLRs to bring the display back, but on the M50 it appears to leave the camera "busy".
        step("SetEventMode(0)") { eventMode(0) }
    }
}
