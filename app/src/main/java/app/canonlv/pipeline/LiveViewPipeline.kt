package app.canonlv.pipeline

import android.graphics.BitmapFactory
import android.graphics.Bitmap
import app.canonlv.canon.EosCamera
import app.canonlv.canon.ViewfinderParser
import app.canonlv.render.FrameStore
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/**
 * Fetch loop requests the next frame the moment the previous one arrived. Decoding runs in a separate coroutine behind a
 * CONFLATED channel, so a slow decoder/renderer makes frames get dropped instead of queueing up.
 */
class LiveViewPipeline(private val cam: EosCamera, private val store: FrameStore, private val onFrame: () -> Unit,
                       private val log: (String) -> Unit) {
    private class Raw(val data: ByteArray, val requestNs: Long)

    suspend fun run(onWarm: () -> Unit) = coroutineScope {
        val ch = Channel<Raw>(Channel.CONFLATED)
        launch(Dispatchers.Default) { for (raw in ch) decode(raw) }
        var lastEvents = System.nanoTime(); var n = 0; var lastFrame = System.nanoTime(); var stalled = false; var lastRearm = 0L
        try {
            while (true) {
                ensureActive() // transactions are non-cancellable, so check here
                val t = System.nanoTime()
                val d = cam.fetch()
                if (d == null) {
                    // No frame: camera busy or in playback. Stay connected; every second re-arm the output so streaming resumes.
                    val now = System.nanoTime()
                    if (now - lastFrame > 1_500_000_000L) {
                        if (!stalled) { stalled = true; log("Kamera sendet kein Live-Bild (Wiedergabe/busy?) – warte…") }
                        if (now - lastRearm > 1_000_000_000L) { lastRearm = now; cam.rearm() }
                    }
                    delay(20); continue
                }
                if (stalled) { stalled = false; log("Live-Bild wieder da") }
                lastFrame = System.nanoTime()
                ch.trySend(Raw(d, t))
                if (++n == 20) onWarm()
                // keeps the camera from auto-powering-off and drains its event queue
                if (lastFrame - lastEvents > 1_000_000_000L) { cam.drainEvents(); lastEvents = System.nanoTime() }
            }
        } finally { ch.close() }
    }

    private fun decode(raw: Raw) {
        val r = ViewfinderParser.findJpeg(raw.data) ?: return
        val o = BitmapFactory.Options().apply { inMutable = true; inBitmap = store.back }
        val bmp = try { BitmapFactory.decodeByteArray(raw.data, r.offset, r.length, o) }
        catch (e: IllegalArgumentException) { // size mismatch with the reused bitmap
            o.inBitmap = null; BitmapFactory.decodeByteArray(raw.data, r.offset, r.length, o)
        }
        if (bmp == null) { log("JPEG decode failed"); return }
        store.publish(bmp, raw.requestNs)
        onFrame()
    }
}
