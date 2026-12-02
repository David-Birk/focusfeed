package app.canonlv.render

import android.graphics.Bitmap
import android.opengl.GLES20.*
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** Front/back bitmap pair: the decoder writes the back one, the renderer uploads the front one; swap and upload share a lock. */
class FrameStore {
    private val lock = Any()
    private var front: Bitmap? = null
    private var tRequest = 0L
    private var fresh = false
    var back: Bitmap? = null; private set
    @Volatile var width = 0; private set
    @Volatile var height = 0; private set

    fun publish(bmp: Bitmap, requestNs: Long) = synchronized(lock) {
        back = front; front = bmp; tRequest = requestNs; fresh = true; width = bmp.width; height = bmp.height
    }

    /** Runs [upload] on the newest not-yet-shown frame; returns its request time, or null if nothing new. */
    fun consume(upload: (Bitmap) -> Unit): Long? = synchronized(lock) {
        val f = front
        if (!fresh || f == null) null else { fresh = false; upload(f); tRequest }
    }
}

class LiveViewRenderer(
    private val store: FrameStore,
    private val onStats: (fps: Int, latencyMs: Float) -> Unit,
) : GLSurfaceView.Renderer {
    @Volatile var fill = false
    @Volatile var peaking = false
    @Volatile var peakThreshold = 0.35f // Sobel magnitude on luma (0..1 scale)
    @Volatile var peakColor = floatArrayOf(1f, 0f, 0f)
    /** Half-extent of the drawn image in NDC; lets touch handling map a screen point to image coordinates. */
    @Volatile var dispSx = 1f; @Volatile var dispSy = 1f
    private var prog = 0; private var tex = 0
    private var surfW = 1; private var surfH = 1
    private var texW = 0; private var texH = 0
    private val quad = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private var frames = 0; private var latSum = 0L; private var tStat = System.nanoTime()

    override fun onSurfaceCreated(gl: GL10?, c: EGLConfig?) {
        prog = link(VERT, FRAG)
        val t = IntArray(1); glGenTextures(1, t, 0); tex = t[0]
        glBindTexture(GL_TEXTURE_2D, tex)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        texW = 0; texH = 0 // new GL context: texture storage is gone
        glClearColor(0f, 0f, 0f, 1f)
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) { surfW = w; surfH = h; glViewport(0, 0, w, h) }

    override fun onDrawFrame(gl: GL10?) {
        val req = store.consume { b ->
            glBindTexture(GL_TEXTURE_2D, tex)
            if (b.width == texW && b.height == texH) GLUtils.texSubImage2D(GL_TEXTURE_2D, 0, 0, 0, b)
            else { GLUtils.texImage2D(GL_TEXTURE_2D, 0, b, 0); texW = b.width; texH = b.height }
        }
        glClear(GL_COLOR_BUFFER_BIT)
        if (texW == 0) return
        // a > 1: image is wider than the surface. Fit letterboxes it, fill crops it.
        val a = (texW.toFloat() / texH) / (surfW.toFloat() / surfH)
        val wideFirst = (a > 1f) != fill
        val sx = if (wideFirst) 1f else a
        val sy = if (wideFirst) 1f / a else 1f
        dispSx = sx; dispSy = sy
        quad.clear(); quad.put(floatArrayOf(-sx, -sy, 0f, 1f, sx, -sy, 1f, 1f, -sx, sy, 0f, 0f, sx, sy, 1f, 0f)).position(0)
        glUseProgram(prog)
        glUniform2f(glGetUniformLocation(prog, "px"), 1f / texW, 1f / texH)
        glUniform1f(glGetUniformLocation(prog, "thr"), peakThreshold)
        glUniform3fv(glGetUniformLocation(prog, "col"), 1, peakColor, 0)
        glUniform1f(glGetUniformLocation(prog, "on"), if (peaking) 1f else 0f)
        val p = glGetAttribLocation(prog, "p"); val t = glGetAttribLocation(prog, "t")
        glEnableVertexAttribArray(p); glEnableVertexAttribArray(t)
        quad.position(0); glVertexAttribPointer(p, 2, GL_FLOAT, false, 16, quad)
        quad.position(2); glVertexAttribPointer(t, 2, GL_FLOAT, false, 16, quad)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)

        if (req != null) {
            glFinish() // so the measured time includes the GPU work
            frames++; latSum += System.nanoTime() - req
        }
        val now = System.nanoTime()
        if (now - tStat >= 1_000_000_000L) {
            onStats(frames, if (frames > 0) latSum / frames / 1e6f else 0f)
            frames = 0; latSum = 0; tStat = now
        }
    }

    private fun link(v: String, f: String): Int {
        fun sh(type: Int, src: String) = glCreateShader(type).also {
            glShaderSource(it, src); glCompileShader(it)
            val ok = IntArray(1); glGetShaderiv(it, GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { glGetShaderInfoLog(it) }
        }
        return glCreateProgram().also { glAttachShader(it, sh(GL_VERTEX_SHADER, v)); glAttachShader(it, sh(GL_FRAGMENT_SHADER, f)); glLinkProgram(it) }
    }

    private companion object {
        const val VERT = "attribute vec2 p; attribute vec2 t; varying vec2 uv; void main(){ uv=t; gl_Position=vec4(p,0.,1.); }"
        // Focus peaking: Sobel edge strength on luma; pixels above the threshold are blended towards the peaking colour.
        const val FRAG = """precision mediump float; varying vec2 uv; uniform sampler2D s; uniform vec2 px; uniform float thr; uniform vec3 col; uniform float on;
float l(vec2 o){ return dot(texture2D(s, uv + o * px).rgb, vec3(.299, .587, .114)); }
void main(){
  vec4 c = texture2D(s, uv);
  if (on > .5) {
    float tl=l(vec2(-1.,-1.)), t=l(vec2(0.,-1.)), tr=l(vec2(1.,-1.)), ml=l(vec2(-1.,0.)), mr=l(vec2(1.,0.)), bl=l(vec2(-1.,1.)), b=l(vec2(0.,1.)), br=l(vec2(1.,1.));
    float gx = -tl - 2.*ml - bl + tr + 2.*mr + br;
    float gy = -tl - 2.*t - tr + bl + 2.*b + br;
    c.rgb = mix(c.rgb, col, smoothstep(thr, thr + .08, length(vec2(gx, gy))));
  }
  gl_FragColor = c;
}"""
    }
}
