package com.asciimatrixcam.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30.*
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import kotlin.math.ceil
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Turns camera frames into ASCII art / blocks / Matrix rain on the GPU (a port of the OBS
 * filter's shader), on its own GL thread. Each camera frame is rendered once into an
 * offscreen frame (the size of the video), which is then drawn to the screen, to the
 * video encoder while recording, and read back for photos.
 *
 *  pass 1: camera -> a small texture with one texel per cell quadrant (rotated upright, mirrored)
 *  pass 2: quadrants -> glyphs from the atlas, at output resolution
 *  pass 3: output -> screen (letterboxed) and encoder
 */
class AsciiRenderer(private val context: Context) {

    enum class Mode { ASCII, BLOCKS, MATRIX }

    // Settings, written from the UI thread and read on the GL thread.
    @Volatile var mode = Mode.ASCII
    @Volatile var cols = 100
    @Volatile var edges = true
    @Volatile var invert = false
    @Volatile var mirror = false
    /** null = the picture's own colour */
    @Volatile var tint: FloatArray? = null

    /** Called on the GL thread with the output size whenever it changes. */
    var onOutputSize: ((Size) -> Unit)? = null

    private val thread = HandlerThread("ascii-gl").apply { start() }
    val handler = Handler(thread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var screen: EGLSurface = EGL14.EGL_NO_SURFACE
    private var screenW = 0
    private var screenH = 0
    private var encoder: EGLSurface = EGL14.EGL_NO_SURFACE

    // Camera input
    private class Input(val tex: Int, val st: SurfaceTexture, val surface: Surface, val size: Size)
    private var input: Input? = null                 // the one being drawn
    private val allInputs = mutableListOf<Input>()  // including old ones the camera still holds
    @Volatile private var rotation = 0
    private val stMatrix = FloatArray(16)
    private var flipX = false

    // Programs and textures
    private var progDown = 0
    private var progAscii = 0
    private var progBlit = 0
    private var atlasTex = 0
    private var atlasLevels = 1
    private var smallFbo = 0
    private var smallTex = 0
    private var smallW = 0
    private var smallH = 0
    private var outFbo = 0
    private var outTex = 0
    var outW = 0; private set
    var outH = 0; private set
    private val startTime = SystemClock.elapsedRealtime()

    private var photoCallback: ((Bitmap) -> Unit)? = null

    init {
        handler.post { initGl() }
    }

    // ---- public API (any thread) -----------------------------------------------------------

    /**
     * Makes a new camera input surface of [size] (the camera buffer size). [onReady] gets the
     * Surface to hand to the camera; call [releaseInput] with it once the camera is done.
     */
    fun newInput(size: Size, onReady: (Surface) -> Unit) = handler.post {
        val tex = genTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        val st = SurfaceTexture(tex)
        st.setDefaultBufferSize(size.width, size.height)
        st.setOnFrameAvailableListener({ handler.post { drawFrame(it) } }, handler)
        val surface = Surface(st)
        input = Input(tex, st, surface, size).also { allInputs += it }
        onReady(surface)
    }

    fun releaseInput(surface: Surface) = handler.post {
        val gone = allInputs.filter { it.surface === surface }
        for (i in gone) {
            if (input === i) input = null
            i.surface.release()
            i.st.release()
            glDeleteTextures(1, intArrayOf(i.tex), 0)
        }
        allInputs.removeAll(gone)
    }

    fun setRotation(degrees: Int) { rotation = degrees }

    fun setScreen(surface: Surface?, w: Int, h: Int) {
        val done = CountDownLatch(1)
        handler.post {
            if (screen != EGL14.EGL_NO_SURFACE) {
                makeCurrent(pbuffer)
                EGL14.eglDestroySurface(eglDisplay, screen)
                screen = EGL14.EGL_NO_SURFACE
            }
            if (surface != null && surface.isValid) {
                screen = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
                screenW = w
                screenH = h
            }
            done.countDown()
        }
        done.await()   // the surface must not be used after surfaceDestroyed returns
    }

    fun startEncoder(surface: Surface) = handler.post {
        encoder = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
    }

    fun stopEncoder() {
        val done = CountDownLatch(1)
        handler.post {
            if (encoder != EGL14.EGL_NO_SURFACE) {
                makeCurrent(pbuffer)
                EGL14.eglDestroySurface(eglDisplay, encoder)
                encoder = EGL14.EGL_NO_SURFACE
            }
            done.countDown()
        }
        done.await()
    }

    /** The next rendered frame, as a Bitmap, delivered on the GL thread. */
    fun capture(callback: (Bitmap) -> Unit) = handler.post { photoCallback = callback }

    fun release() = handler.post {
        input?.let { it.surface.release(); it.st.release() }
        input = null
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        thread.quitSafely()
    }

    // ---- GL thread -------------------------------------------------------------------------

    private fun initGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        EGL14.eglInitialize(eglDisplay, v, 0, v, 1)
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE)
        val configs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, n, 0)
        eglConfig = configs[0]
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        pbuffer = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        makeCurrent(pbuffer)

        progDown = program(VERTEX, FRAG_DOWN)
        progAscii = program(VERTEX, FRAG_ASCII)
        progBlit = program(VERTEX, FRAG_BLIT)
        loadAtlas()
    }


    /**
     * The atlas from the OBS plugin is one 89-glyph row (2136 px wide, too wide for some GPUs).
     * Repack it into a 16-wide grid with padding round each tile, so mipmaps don't bleed
     * neighbouring glyphs into each other.
     */
    private fun loadAtlas() {
        val src = context.assets.open("atlas.png").use { BitmapFactory.decodeStream(it) }
        val atlas = Bitmap.createBitmap(ATLAS_COLS * SLOT_W, ATLAS_ROWS * SLOT_H, Bitmap.Config.ARGB_8888)
        val c = Canvas(atlas)
        for (i in 0 until GLYPHS) {
            val x = (i % ATLAS_COLS) * SLOT_W + PAD
            val y = (i / ATLAS_COLS) * SLOT_H + PAD
            c.drawBitmap(src, android.graphics.Rect(i * TILE_W, 0, (i + 1) * TILE_W, TILE_H),
                android.graphics.Rect(x, y, x + TILE_W, y + TILE_H), null)
        }
        src.recycle()
        atlasTex = genTexture(GL_TEXTURE_2D)
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, atlas, 0)
        glGenerateMipmap(GL_TEXTURE_2D)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, 2)   // padding covers 2 levels
        atlasLevels = 3
        atlas.recycle()
    }

    private fun drawFrame(st: SurfaceTexture) {
        val inp = input ?: return
        if (st !== inp.st) return
        makeCurrent(if (screen != EGL14.EGL_NO_SURFACE) screen else pbuffer)
        try {
            st.updateTexImage()
        } catch (e: RuntimeException) {
            return
        }
        st.getTransformMatrix(stMatrix)

        // On many phones the camera already rotates (and, for the front camera, mirrors) the
        // picture through the SurfaceTexture matrix. Only add what it hasn't done.
        // Column-major: s = m0*x + m4*y, t = m1*x + m5*y.
        val stTurns = kotlin.math.abs(stMatrix[1]) > kotlin.math.abs(stMatrix[0])
        val rot = if (stTurns) 0 else rotation
        // A plain SurfaceTexture matrix flips y (determinant < 0); a positive one is mirrored.
        val stMirrors = stMatrix[0] * stMatrix[5] - stMatrix[4] * stMatrix[1] > 0
        flipX = mirror != stMirrors
        // Upright output size, 1080 wide at most
        val swap = stTurns != (rot % 180 != 0)
        val (uw, uh) = if (!swap) inp.size.width to inp.size.height else inp.size.height to inp.size.width
        val w = minOf(1080, uw) and 1.inv()
        val h = (w.toFloat() * uh / uw).roundToInt() and 1.inv()
        if (w != outW || h != outH) {
            outW = w; outH = h
            outTex = allocTarget(outTex, w, h, GL_LINEAR)
            outFbo = fbo(outFbo, outTex)
            onOutputSize?.invoke(Size(w, h))
        }

        // Grid: cells are twice as tall as wide; the last row may be partial
        val gx = cols.toFloat()
        val gy = gx * h / (2f * w)
        val sw = 2 * cols
        val sh = 2 * ceil(gy).toInt()
        if (sw != smallW || sh != smallH) {
            smallW = sw; smallH = sh
            smallTex = allocTarget(smallTex, sw, sh, GL_NEAREST)
            smallFbo = fbo(smallFbo, smallTex)
        }

        // Pass 1: camera -> quadrant colours
        glBindFramebuffer(GL_FRAMEBUFFER, smallFbo)
        glViewport(0, 0, sw, sh)
        glUseProgram(progDown)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, inp.tex)
        glUniform1i(glGetUniformLocation(progDown, "uCam"), 0)
        glUniformMatrix4fv(glGetUniformLocation(progDown, "uTex"), 1, false, displayToTexture(rot), 0)
        glUniform2f(glGetUniformLocation(progDown, "uGrid2"), 2 * gx, 2 * gy)
        drawQuad()

        // Pass 2: glyphs
        glBindFramebuffer(GL_FRAMEBUFFER, outFbo)
        glViewport(0, 0, w, h)
        glUseProgram(progAscii)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, smallTex)
        glUniform1i(glGetUniformLocation(progAscii, "uSmall"), 0)
        glActiveTexture(GL_TEXTURE1)
        glBindTexture(GL_TEXTURE_2D, atlasTex)
        glUniform1i(glGetUniformLocation(progAscii, "uAtlas"), 1)
        glUniform2f(glGetUniformLocation(progAscii, "uGrid"), gx, gy)
        glUniform1i(glGetUniformLocation(progAscii, "uMode"), mode.ordinal)
        glUniform1i(glGetUniformLocation(progAscii, "uEdges"), if (edges) 1 else 0)
        glUniform1i(glGetUniformLocation(progAscii, "uInvert"), if (invert) 1 else 0)
        val t = tint
        glUniform1i(glGetUniformLocation(progAscii, "uSourceColour"), if (t == null) 1 else 0)
        glUniform3f(glGetUniformLocation(progAscii, "uTint"), t?.get(0) ?: 0f, t?.get(1) ?: 0f, t?.get(2) ?: 0f)
        val elapsed = ((SystemClock.elapsedRealtime() - startTime) % 10_000_000L) / 1000f
        glUniform1f(glGetUniformLocation(progAscii, "uTime"), elapsed)
        // Mip level for the glyph size on screen: tile pixels per output pixel
        val lod = log2(max(1f, TILE_W * gx / w)).coerceAtMost((atlasLevels - 1).toFloat())
        glUniform1f(glGetUniformLocation(progAscii, "uLod"), lod)
        drawQuad()

        // Photo
        photoCallback?.let { cb ->
            photoCallback = null
            cb(readPixels(w, h))
        }

        // Pass 3: to the screen and the encoder
        if (screen != EGL14.EGL_NO_SURFACE) {
            makeCurrent(screen)
            val scale = minOf(screenW.toFloat() / w, screenH.toFloat() / h)
            val vw = (w * scale).roundToInt()
            val vh = (h * scale).roundToInt()
            blit(0, (screenW - vw) / 2, (screenH - vh) / 2, vw, vh, screenW, screenH)
            EGL14.eglSwapBuffers(eglDisplay, screen)
        }
        if (encoder != EGL14.EGL_NO_SURFACE) {
            makeCurrent(encoder)
            blit(0, 0, 0, w, h, w, h)
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoder, System.nanoTime())
            EGL14.eglSwapBuffers(eglDisplay, encoder)
        }
    }

    private fun blit(fb: Int, x: Int, y: Int, w: Int, h: Int, fullW: Int, fullH: Int) {
        glBindFramebuffer(GL_FRAMEBUFFER, fb)
        glViewport(0, 0, fullW, fullH)
        glClearColor(0f, 0f, 0f, 1f)
        glClear(GL_COLOR_BUFFER_BIT)
        glViewport(x, y, w, h)
        glUseProgram(progBlit)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, outTex)
        glUniform1i(glGetUniformLocation(progBlit, "uTex"), 0)
        drawQuad()
    }

    private fun readPixels(w: Int, h: Int): Bitmap {
        glBindFramebuffer(GL_FRAMEBUFFER, outFbo)
        val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, buf)
        // GL rows start at the bottom; flip them for the bitmap
        val flipped = ByteBuffer.allocateDirect(w * h * 4)
        val row = ByteArray(w * 4)
        for (y in h - 1 downTo 0) {
            buf.position(y * w * 4)
            buf.get(row)
            flipped.put(row)
        }
        flipped.rewind()
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(flipped) }
    }

    /**
     * Matrix taking an upright display position (x right, y up, 0..1) to camera texture
     * coordinates: mirror, undo the sensor rotation, then the SurfaceTexture's own transform.
     */
    private fun displayToTexture(rot: Int): FloatArray {
        val d = FloatArray(16)
        Matrix.setIdentityM(d, 0)
        // Buffer coordinate for display (x, y), with the buffer needing `rot` degrees clockwise
        // to stand upright: 0 -> (x, y), 90 -> (1-y, x), 180 -> (1-x, 1-y), 270 -> (y, 1-x)
        when (rot) {
            90 -> { d[0] = 0f; d[1] = 1f; d[4] = -1f; d[5] = 0f; d[12] = 1f }
            180 -> { d[0] = -1f; d[5] = -1f; d[12] = 1f; d[13] = 1f }
            270 -> { d[0] = 0f; d[1] = -1f; d[4] = 1f; d[5] = 0f; d[13] = 1f }
        }
        if (flipX) {
            val m = FloatArray(16)
            Matrix.setIdentityM(m, 0)
            m[0] = -1f; m[12] = 1f
            val r = FloatArray(16)
            Matrix.multiplyMM(r, 0, d, 0, m, 0)
            System.arraycopy(r, 0, d, 0, 16)
        }
        val out = FloatArray(16)
        Matrix.multiplyMM(out, 0, stMatrix, 0, d, 0)
        return out
    }

    // ---- GL helpers ------------------------------------------------------------------------

    private fun makeCurrent(s: EGLSurface) {
        EGL14.eglMakeCurrent(eglDisplay, s, s, eglContext)
    }

    private fun drawQuad() {
        // Fullscreen triangle strip from gl_VertexID; no buffers needed
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun genTexture(target: Int): Int {
        val t = IntArray(1)
        glGenTextures(1, t, 0)
        glBindTexture(target, t[0])
        glTexParameteri(target, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        return t[0]
    }

    private fun allocTarget(old: Int, w: Int, h: Int, filter: Int): Int {
        if (old != 0) glDeleteTextures(1, intArrayOf(old), 0)
        val t = genTexture(GL_TEXTURE_2D)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter)
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
        return t
    }

    private fun fbo(old: Int, tex: Int): Int {
        if (old != 0) glDeleteFramebuffers(1, intArrayOf(old), 0)
        val f = IntArray(1)
        glGenFramebuffers(1, f, 0)
        glBindFramebuffer(GL_FRAMEBUFFER, f[0])
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0)
        return f[0]
    }

    private fun program(vs: String, fs: String): Int {
        fun shader(type: Int, src: String): Int {
            val s = glCreateShader(type)
            glShaderSource(s, src)
            glCompileShader(s)
            val ok = IntArray(1)
            glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) error("shader: " + glGetShaderInfoLog(s))
            return s
        }
        val p = glCreateProgram()
        glAttachShader(p, shader(GL_VERTEX_SHADER, vs))
        glAttachShader(p, shader(GL_FRAGMENT_SHADER, fs))
        glLinkProgram(p)
        val ok = IntArray(1)
        glGetProgramiv(p, GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) error("link: " + glGetProgramInfoLog(p))
        return p
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        // Atlas layout, from obs-plugin/make_atlas.py
        const val GLYPHS = 89
        const val TILE_W = 24
        const val TILE_H = 48
        private const val PAD = 4
        private const val SLOT_W = TILE_W + 2 * PAD
        private const val SLOT_H = TILE_H + 2 * PAD
        private const val ATLAS_COLS = 16
        private const val ATLAS_ROWS = 6

        private const val VERTEX = """#version 300 es
out vec2 vUv;
void main() {
    vec2 p = vec2(float(gl_VertexID & 1), float(gl_VertexID >> 1));
    vUv = p;
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}"""

        // One texel per cell quadrant. Texel rows count downwards from the top of the picture.
        private const val FRAG_DOWN = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uCam;
uniform mat4 uTex;
uniform vec2 uGrid2;
out vec4 o;
void main() {
    vec3 s = vec3(0.0);
    for (int j = 0; j < 2; j++)
        for (int i = 0; i < 2; i++) {
            vec2 p = (gl_FragCoord.xy + vec2(float(i), float(j)) * 0.5 - 0.25) / uGrid2;
            vec2 up = vec2(p.x, 1.0 - p.y);
            s += texture(uCam, (uTex * vec4(up, 0.0, 1.0)).xy).rgb;
        }
    o = vec4(s * 0.25, 1.0);
}"""

        // The OBS filter's shader (obs-plugin/data/ascii-cam.effect), in GLSL ES
        private const val FRAG_ASCII = """#version 300 es
precision highp float;
precision highp int;
uniform sampler2D uSmall;
uniform sampler2D uAtlas;
uniform vec2 uGrid;
uniform int uMode;
uniform bool uEdges;
uniform bool uInvert;
uniform bool uSourceColour;
uniform vec3 uTint;
uniform float uTime;
uniform float uLod;
in vec2 vUv;
out vec4 o;

const float CONTRAST = 1.3;
const float GAMMA = 0.85;
const float EDGE_THRESHOLD = 0.25;
const float ASCII_FIRST = 0.0;
const float EDGE_FIRST = 16.0;
const float BLOCK_FIRST = 20.0;
const float RAIN_FIRST = 25.0;
const float RAIN_COUNT = 64.0;
const float MATRIX_CLARITY = 0.5;

float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
float hash(vec2 p) { return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453); }

void main() {
    vec2 pos = vec2(vUv.x, 1.0 - vUv.y) * uGrid;      // y counts down
    vec2 cell = floor(pos);
    vec2 f = pos - cell;
    ivec2 q = ivec2(cell) * 2;
    vec3 tl = texelFetch(uSmall, q, 0).rgb;
    vec3 tr = texelFetch(uSmall, q + ivec2(1, 0), 0).rgb;
    vec3 bl = texelFetch(uSmall, q + ivec2(0, 1), 0).rgb;
    vec3 br = texelFetch(uSmall, q + ivec2(1, 1), 0).rgb;
    vec3 colour = (tl + tr + bl + br) * 0.25;

    float L = clamp((luma(colour) - 0.5) * CONTRAST + 0.5, 0.0, 1.0);
    L = pow(L, GAMMA);
    if (uInvert) L = 1.0 - L;

    float idx;
    float value = 1.0;
    float white = 0.0;
    if (uMode == 2) {
        float rain = 0.0;
        float head = 0.0;
        for (int k = 0; k < 2; k++) {
            float h1 = hash(vec2(cell.x, 7.0 + float(k) * 13.0));
            float h2 = hash(vec2(cell.x, 3.0 + float(k) * 29.0));
            float speed = 8.0 + 16.0 * h1;
            float trail = 6.0 + 20.0 * h2;
            float cycle = uGrid.y + trail + uGrid.y * h2;
            float d = mod(uTime * speed + h2 * 997.0, cycle) - cell.y;
            if (d >= 0.0 && d < trail) rain = max(rain, 1.0 - d / trail);
            if (d >= 0.0 && d < 1.0) head = 1.0;
        }
        float rate = 0.3 + 2.5 * hash(cell + 17.0) + head * 20.0;
        float g = floor(hash(cell + floor(uTime * rate) * 0.731) * RAIN_COUNT);
        idx = RAIN_FIRST + min(g, RAIN_COUNT - 1.0);
        // Outlines: Sobel over the 4x4 quadrant window around the cell, so it sees the
        // edges between cells (a person's silhouette), not just detail inside one.
        ivec2 lim = ivec2(uGrid) * 2 - 1;
        float gxs = 0.0, gys = 0.0, ring = 0.0;
        for (int j = -1; j <= 2; j++) {
            float w = (j == -1 || j == 2) ? 1.0 : 2.0;
            float r = luma(texelFetch(uSmall, clamp(q + ivec2(2, j), ivec2(0), lim), 0).rgb);
            float l = luma(texelFetch(uSmall, clamp(q + ivec2(-1, j), ivec2(0), lim), 0).rgb);
            float d = luma(texelFetch(uSmall, clamp(q + ivec2(j, 2), ivec2(0), lim), 0).rgb);
            float u = luma(texelFetch(uSmall, clamp(q + ivec2(j, -1), ivec2(0), lim), 0).rgb);
            gxs += w * (r - l);
            gys += w * (d - u);
            ring += r + l + d + u;
        }
        // Only the bright side of a boundary lights up, so outlines are one cell thin.
        float brightSide = step(ring / 16.0, luma(colour));
        float edge = smoothstep(0.6, 1.3, sqrt(gxs * gxs + gys * gys) * CONTRAST) * brightSide;
        // The picture is the base and the rain only an accent on top of it; the background
        // sinks towards black so the subject stands out.
        float s = smoothstep(0.08, 0.85, L);
        value = s * (0.5 + 0.5 * rain);
        value = max(value, edge * (0.55 + 0.25 * rain));
        value = max(value, 0.22 * rain);           // dim rain keeps falling through dark areas
        value = clamp(value * 1.2, 0.0, 1.0);
        // White heads only on the subject or its outline; outlines glow a little paler.
        white = max(head * max(step(0.55, L), edge), edge * 0.12);
        // Blend with the original look (rain-first): 0 = original, 1 = picture-first.
        float oldValue = clamp(pow(L, 1.2) * (0.22 + 0.78 * rain) * 1.4, 0.0, 1.0);
        float oldWhite = (L > 0.15) ? head : 0.0;
        value = mix(oldValue, value, MATRIX_CLARITY);
        white = mix(oldWhite, white, MATRIX_CLARITY);
    } else if (uMode == 1) {
        idx = BLOCK_FIRST + min(floor(L * 5.0), 4.0);
    } else {
        idx = ASCII_FIRST + min(floor(L * 16.0), 15.0);
        if (uEdges) {
            float gx = (luma(tr) + luma(br)) - (luma(tl) + luma(bl));
            float gy = (luma(bl) + luma(br)) - (luma(tl) + luma(tr));
            if (sqrt(gx * gx + gy * gy) * CONTRAST > EDGE_THRESHOLD) {
                float a = atan(gy, gx) * 57.29578 + 180.0;
                idx = EDGE_FIRST + mod(floor(a / 45.0 + 0.5), 4.0);
            }
        }
    }

    vec3 c;
    if (uSourceColour) {
        float m = max(max(colour.r, colour.g), max(colour.b, 0.004));
        c = 0.25 + 0.75 * (colour / m);
    } else {
        c = uTint;
    }

    // Atlas: 16 tiles per row, 24x48 tiles in 32x56 slots
    vec2 slot = vec2(mod(idx, 16.0), floor(idx / 16.0));
    vec2 px = slot * vec2(32.0, 56.0) + 4.0 + vec2(clamp(f.x, 0.02, 0.98), f.y) * vec2(24.0, 48.0);
    float ink = textureLod(uAtlas, px / vec2(512.0, 336.0), uLod).r;
    vec3 rgb = c * value;
    rgb = mix(rgb, vec3(1.0) * clamp(value, 0.5, 1.0), white);
    o = vec4(rgb * ink, 1.0);
}"""

        private const val FRAG_BLIT = """#version 300 es
precision mediump float;
uniform sampler2D uTex;
in vec2 vUv;
out vec4 o;
void main() { o = texture(uTex, vUv); }"""
    }
}
