package com.capturecam.recorder

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Pinta la cara dentro del vídeo cuando se graba una sola app. En ese modo Android solo entrega la imagen
 * de la app elegida: la burbuja, que es una ventana aparte, no sale. Aquí se juntan las dos imágenes con
 * OpenGL: la app llega por [screenSurface], la cámara por [faceTexture] y el resultado va al codificador.
 *
 * Con la pantalla completa no hace falta (la burbuja ya sale) y saldría repetida. Android no dice qué eligió
 * el usuario, así que antes de grabar [probe] busca en la imagen una marca que enseña [CaptureProbe].
 *
 * Todo el OpenGL va en un hilo propio.
 */
class FaceCompositor(
    private val width: Int,
    private val height: Int,
    fps: Int,
    /** Dónde está la burbuja ahora mismo, o null si está apagada. Se llama desde el hilo de dibujo. */
    private val face: () -> FacePlacement?,
    private val onError: () -> Unit,
) {
    private val thread = HandlerThread("cc-gl").also { it.start() }
    private val handler = Handler(thread.looper)

    lateinit var screenSurface: Surface
        private set
    lateinit var faceTexture: SurfaceTexture
        private set
    lateinit var faceSurface: Surface
        private set

    /** Tamaño de lo que se captura, si Android lo dice; si no, se supone que ocupa toda la pantalla. */
    @Volatile var contentSize: Pair<Int, Int>? = null

    private lateinit var screenTexture: SurfaceTexture
    private var eglDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var probeSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var outSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var screenProgram = 0
    private var faceProgram = 0
    private var screenTex = 0
    private var faceTex = 0
    private val screenMatrix = FloatArray(16)
    private val faceMatrix = FloatArray(16)
    private val quad = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)

    private val minGapNs = 1_000_000_000L / fps
    private var lastDrawNs = 0L
    private var drawQueued = false
    private var hasScreen = false
    private var hasFace = false
    private var released = false

    private val probeW = maxOf(1, width / PROBE_SCALE)
    private val probeH = maxOf(1, height / PROBE_SCALE)
    private var probe: Probe? = null
    private class Probe(val x: Float, val y: Float, val color: Int, val onSeen: () -> Unit)

    init {
        val ready = CountDownLatch(1)
        var failure: Exception? = null
        handler.post {
            try {
                setUp()
            } catch (e: Exception) {
                failure = e
            }
            ready.countDown()
        }
        val inTime = ready.await(SETUP_MS, TimeUnit.MILLISECONDS)
        if (!inTime || failure != null) {
            release()
            throw IllegalStateException("OpenGL no disponible", failure)
        }
    }

    /**
     * Avisa por [onSeen] (hilo de dibujo) cuando el punto ([x], [y]), en fracciones del vídeo desde arriba a la
     * izquierda, tenga el color [color]. Solo hay una búsqueda a la vez: la nueva sustituye a la anterior.
     */
    fun probe(x: Float, y: Float, color: Int, onSeen: () -> Unit) {
        handler.post {
            probe = Probe(x, y, color, onSeen)
            if (hasScreen) checkProbe()
        }
    }

    /** Empieza a pintar en la superficie del codificador. */
    fun start(encoderSurface: Surface) {
        handler.post {
            guarded {
                probe = null
                outSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay, eglConfig, encoderSurface, intArrayOf(EGL14.EGL_NONE), 0)
                check(outSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface" }
                requestDraw()
            }
        }
    }

    /** Suelta todo. Espera al hilo de dibujo: hay que llamarlo antes de cerrar el codificador. */
    fun release() {
        handler.post {
            if (!released) {
                released = true
                tearDown()
                thread.quitSafely()
            }
        }
        runCatching { thread.join(RELEASE_MS) }
    }

    // ------------------------------------------------------------- dibujo

    private inline fun guarded(block: () -> Unit) {
        if (released) return
        try {
            block()
        } catch (e: Exception) {
            Log.e(TAG, "Falló la mezcla de la cara", e)
            outSurface = EGL14.EGL_NO_SURFACE
            onError()
        }
    }

    private fun onScreenFrame() = guarded {
        screenTexture.updateTexImage()
        screenTexture.getTransformMatrix(screenMatrix)
        hasScreen = true
        checkProbe()
        requestDraw()
    }

    private fun onFaceFrame() = guarded {
        faceTexture.updateTexImage()
        faceTexture.getTransformMatrix(faceMatrix)
        hasFace = true
        requestDraw()
    }

    /** Dibuja ya o, si hace muy poco del anterior, cuando toque: nunca más fotogramas de los pedidos. */
    private fun requestDraw() {
        if (drawQueued || outSurface == EGL14.EGL_NO_SURFACE) return
        val waitNs = lastDrawNs + minGapNs - System.nanoTime()
        drawQueued = true
        handler.postDelayed({
            drawQueued = false
            guarded { draw() }
        }, if (waitNs > 0) waitNs / 1_000_000 else 0)
    }

    private fun draw() {
        if (outSurface == EGL14.EGL_NO_SURFACE) return
        val now = System.nanoTime()
        lastDrawNs = now
        makeCurrent(outSurface)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (hasScreen) drawScreen()
        val place = face()
        if (place == null) hasFace = false else if (hasFace) drawFace(place)
        // La misma hora que usa el codificador para su línea de tiempo.
        EGLExt.eglPresentationTimeANDROID(eglDisplay, outSurface, now)
        check(EGL14.eglSwapBuffers(eglDisplay, outSurface)) { "eglSwapBuffers" }
    }

    private fun drawScreen() {
        GLES20.glUseProgram(screenProgram)
        bindTexture(screenProgram, screenTex, screenMatrix)
        drawQuad(screenProgram)
    }

    private fun drawFace(p: FacePlacement) {
        val content = contentSize ?: (p.screenW to p.screenH)
        val c = Rules.faceInVideo(p, content.first, content.second, width, height)
        val crop = Rules.faceCrop(p.imageW, p.imageH)
        val turn = Math.toRadians(p.degrees.toDouble())
        GLES20.glUseProgram(faceProgram)
        bindTexture(faceProgram, faceTex, faceMatrix)
        uniform(faceProgram, "uRect",
            2 * c.cx / width - 1, 1 - 2 * c.cy / height, 2 * c.radius / width, 2 * c.radius / height)
        uniform(faceProgram, "uTurn", Math.cos(turn).toFloat(), Math.sin(turn).toFloat())
        uniform(faceProgram, "uCrop", crop.first, crop.second)
        // Grosor del aro y suavizado del borde, en fracción del radio.
        uniform(faceProgram, "uEdge", p.ring * 2 / p.size, 1.5f / c.radius)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        drawQuad(faceProgram)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun checkProbe() {
        val p = probe ?: return
        makeCurrent(probeSurface)
        GLES20.glViewport(0, 0, probeW, probeH)
        drawScreen()
        val px = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        // En OpenGL la fila 0 es la de abajo.
        GLES20.glReadPixels(
            (p.x * probeW).toInt().coerceIn(0, probeW - 1),
            ((1 - p.y) * probeH).toInt().coerceIn(0, probeH - 1),
            1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, px)
        val near = (0..2).all { i ->
            abs((px.get(i).toInt() and 0xFF) - (p.color shr (16 - 8 * i) and 0xFF)) < COLOR_TOLERANCE
        }
        if (near) {
            probe = null
            p.onSeen()
        }
    }

    // ------------------------------------------------------------- OpenGL

    private fun setUp() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val wanted = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE)
        check(EGL14.eglChooseConfig(eglDisplay, wanted, 0, configs, 0, 1, count, 0) && count[0] > 0) {
            "eglChooseConfig" }
        eglConfig = configs[0]
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        probeSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig,
            intArrayOf(EGL14.EGL_WIDTH, probeW, EGL14.EGL_HEIGHT, probeH, EGL14.EGL_NONE), 0)
        check(probeSurface != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface" }
        makeCurrent(probeSurface)

        screenProgram = program(SCREEN_VERTEX, SCREEN_FRAGMENT)
        faceProgram = program(FACE_VERTEX, FACE_FRAGMENT)
        screenTex = externalTexture()
        faceTex = externalTexture()
        screenTexture = SurfaceTexture(screenTex).apply {
            setDefaultBufferSize(width, height)
            setOnFrameAvailableListener({ onScreenFrame() }, handler)
        }
        screenSurface = Surface(screenTexture)
        faceTexture = SurfaceTexture(faceTex).apply {
            setOnFrameAvailableListener({ onFaceFrame() }, handler)
        }
        faceSurface = Surface(faceTexture)
    }

    private fun tearDown() {
        if (this::screenSurface.isInitialized) runCatching { screenSurface.release() }
        if (this::screenTexture.isInitialized) runCatching { screenTexture.release() }
        if (this::faceSurface.isInitialized) runCatching { faceSurface.release() }
        if (this::faceTexture.isInitialized) runCatching { faceTexture.release() }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            for (s in listOf(outSurface, probeSurface)) {
                if (s != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, s)
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglReleaseThread()
        }
        outSurface = EGL14.EGL_NO_SURFACE
    }

    private fun makeCurrent(s: EGLSurface) {
        check(EGL14.eglMakeCurrent(eglDisplay, s, s, eglContext)) { "eglMakeCurrent" }
    }

    private fun externalTexture(): Int {
        val id = IntArray(1)
        GLES20.glGenTextures(1, id, 0)
        val t = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        GLES20.glBindTexture(t, id[0])
        GLES20.glTexParameteri(t, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(t, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(t, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(t, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return id[0]
    }

    private fun program(vertex: String, fragment: String): Int {
        val id = GLES20.glCreateProgram()
        for ((type, code) in listOf(GLES20.GL_VERTEX_SHADER to vertex, GLES20.GL_FRAGMENT_SHADER to fragment)) {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, code)
            GLES20.glCompileShader(shader)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "Shader: " + GLES20.glGetShaderInfoLog(shader) }
            GLES20.glAttachShader(id, shader)
            GLES20.glDeleteShader(shader)
        }
        GLES20.glLinkProgram(id)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "Programa: " + GLES20.glGetProgramInfoLog(id) }
        return id
    }

    private fun bindTexture(program: Int, texture: Int, matrix: FloatArray) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uTex"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uMatrix"), 1, false, matrix, 0)
    }

    private fun uniform(program: Int, name: String, vararg v: Float) {
        val at = GLES20.glGetUniformLocation(program, name)
        if (v.size == 2) GLES20.glUniform2f(at, v[0], v[1]) else GLES20.glUniform4f(at, v[0], v[1], v[2], v[3])
    }

    private fun drawQuad(program: Int) {
        val at = GLES20.glGetAttribLocation(program, "aPos")
        GLES20.glEnableVertexAttribArray(at)
        GLES20.glVertexAttribPointer(at, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun floats(vararg v: Float) =
        ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(v)
            position(0)
        }

    companion object {
        private const val TAG = "CaptureCam"
        private const val SETUP_MS = 2_000L
        private const val RELEASE_MS = 1_500L
        private const val PROBE_SCALE = 4
        private const val COLOR_TOLERANCE = 70

        private const val SCREEN_VERTEX = """
            attribute vec2 aPos;
            uniform mat4 uMatrix;
            varying vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = (uMatrix * vec4(aPos * 0.5 + 0.5, 0.0, 1.0)).xy;
            }"""
        private const val SCREEN_FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTex;
            varying vec2 vUv;
            void main() { gl_FragColor = vec4(texture2D(uTex, vUv).rgb, 1.0); }"""

        /** aPos va de -1 a 1 dentro de la burbuja, con la y hacia arriba. */
        private const val FACE_VERTEX = """
            attribute vec2 aPos;
            uniform mat4 uMatrix;
            uniform vec4 uRect;
            uniform vec2 uTurn;
            uniform vec2 uCrop;
            varying vec2 vPos;
            varying vec2 vUv;
            void main() {
                gl_Position = vec4(uRect.xy + aPos * uRect.zw, 0.0, 1.0);
                vPos = aPos;
                // Deshace el giro en sentido horario que lleva la imagen de la burbuja.
                vec2 p = vec2(aPos.x * uTurn.x - aPos.y * uTurn.y, aPos.x * uTurn.y + aPos.y * uTurn.x);
                vUv = (uMatrix * vec4(0.5 + 0.5 * p * uCrop, 0.0, 1.0)).xy;
            }"""
        private const val FACE_FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTex;
            uniform vec2 uEdge;
            varying vec2 vPos;
            varying vec2 vUv;
            void main() {
                float d = length(vPos);
                float ring = smoothstep(1.0 - uEdge.x - uEdge.y, 1.0 - uEdge.x, d) * 0.9;
                vec3 color = mix(texture2D(uTex, vUv).rgb, vec3(1.0), ring);
                gl_FragColor = vec4(color, 1.0 - smoothstep(1.0 - uEdge.y, 1.0, d));
            }"""
    }
}
