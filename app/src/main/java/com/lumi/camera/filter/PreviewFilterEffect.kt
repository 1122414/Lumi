package com.lumi.camera.filter

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class PreviewFilterEffect(
    private val onFatalError: (() -> Unit)? = null,
) : SurfaceProcessor {
    private val glThread = HandlerThread("LumiFilterGL").apply { start() }
    private val glHandler = Handler(glThread.looper)
    private val glExecutor = Executor { command ->
        if (!glHandler.post(command)) {
            // Thread already quit; still run lightweight rejection/cleanup callbacks directly.
            runCatching { command.run() }
        }
    }
    private val released = AtomicBoolean(false)
    private val reportedFatal = AtomicBoolean(false)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program: GlFilterProgram? = null
    private var externalTextureId: Int = 0
    private var inputSurfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private val outputSurfaces = LinkedHashMap<SurfaceOutput, EGLSurface>()
    private val rawMatrix = FloatArray(16)
    private val outputMatrix = FloatArray(16)

    private val transition = PreviewGradeTransition()
    fun shutterFrame() = transition.presented

    private var frameCounter: Int = 0

    val cameraEffect: CameraEffect = object : CameraEffect(
        PREVIEW,
        glExecutor,
        this,
        { err ->
            Log.w("LumiFilter", "Preview filter effect error", err)
            notifyFatalError()
        },
    ) {}

    private fun notifyFatalError() {
        if (!released.get() && reportedFatal.compareAndSet(false, true)) {
            onFatalError?.invoke()
        }
    }

    fun updateGrade(next: FilterGrade) {
        transition.target = next.clamped()
    }

    override fun onInputSurface(request: SurfaceRequest) {
        if (released.get()) {
            request.willNotProvideSurface()
            return
        }
        try {
            ensureGlReady()
            // Detach frame callbacks from any previous input texture without prematurely
            // abandoning its BufferQueue; CameraX's provideSurface listener releases it safely.
            inputSurfaceTexture?.setOnFrameAvailableListener(null)
            val res = request.resolution
            val tex = SurfaceTexture(externalTextureId).apply {
                setDefaultBufferSize(res.width, res.height)
                setOnFrameAvailableListener({ renderAvailableFrame() }, glHandler)
            }
            val surface = Surface(tex)
            inputSurfaceTexture = tex
            inputSurface = surface
            request.provideSurface(surface, glExecutor) {
                if (inputSurfaceTexture === tex) {
                    releaseInputSurface()
                } else {
                    runCatching { tex.setOnFrameAvailableListener(null) }
                    runCatching { surface.release() }
                    runCatching { tex.release() }
                }
            }
        } catch (t: Throwable) {
            Log.e("LumiFilter", "Failed to prepare GL input surface", t)
            request.willNotProvideSurface()
            notifyFatalError()
        }
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        if (released.get()) {
            surfaceOutput.close()
            return
        }
        try {
            ensureGlReady()
            val surface = surfaceOutput.getSurface(glExecutor) {
                removeOutputSurface(surfaceOutput)
            }
            val config = eglConfig ?: throw IllegalStateException("Missing EGLConfig")
            val attrs = intArrayOf(EGL14.EGL_NONE)
            val eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, surface, attrs, 0)
            if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
                throw IllegalStateException("eglCreateWindowSurface failed")
            }
            outputSurfaces[surfaceOutput] = eglSurface
        } catch (t: Throwable) {
            Log.e("LumiFilter", "Failed to bind GL output surface", t)
            surfaceOutput.close()
            notifyFatalError()
        }
    }

    private fun renderAvailableFrame() {
        if (released.get()) return
        val tex = inputSurfaceTexture ?: return
        val prog = program ?: return
        try {
            makeCurrent(pbufferSurface)
            tex.updateTexImage()
            tex.getTransformMatrix(rawMatrix)
            val timestampNs = tex.timestamp
            if (outputSurfaces.isEmpty()) return

            val grade = transition.nextFrame(SystemClock.elapsedRealtime())
            frameCounter = (frameCounter + 1) and 0x3FFF
            val seed = (frameCounter % 60).toFloat()

            for ((output, eglSurface) in outputSurfaces.entries.toList()) {
                output.updateTransformMatrix(outputMatrix, rawMatrix)
                if (!makeCurrent(eglSurface)) continue
                val size = output.size
                GLES20.glViewport(0, 0, size.width, size.height)
                prog.draw(
                    textureId = externalTextureId,
                    sampleMatrix = outputMatrix,
                    grade = grade,
                    width = size.width,
                    height = size.height,
                    seed = seed,
                )
                EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, timestampNs)
                if (EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                    transition.presented = PresentedFilterFrame(grade, seed)
                } else {
                    val err = EGL14.eglGetError()
                    Log.w("LumiFilter", "eglSwapBuffers failed: 0x${err.toString(16)}")
                    if (err == EGL14.EGL_CONTEXT_LOST || err == EGL14.EGL_BAD_SURFACE || err == EGL14.EGL_BAD_ALLOC) {
                        notifyFatalError()
                        return
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w("LumiFilter", "GL preview draw error", t)
            notifyFatalError()
        }
    }

    private fun ensureGlReady() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) return
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) throw IllegalStateException("No EGL display")
        val versions = IntArray(2)
        if (!EGL14.eglInitialize(display, versions, 0, versions, 1)) {
            throw IllegalStateException("eglInitialize failed")
        }
        val configAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
            numConfigs[0] <= 0 || configs[0] == null) {
            EGL14.eglTerminate(display)
            throw IllegalStateException("eglChooseConfig failed")
        }
        val chosen = configs[0]!!
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var pbuf: EGLSurface = EGL14.EGL_NO_SURFACE
        try {
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            context = EGL14.eglCreateContext(display, chosen, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (context == null || context == EGL14.EGL_NO_CONTEXT) {
                throw IllegalStateException("eglCreateContext failed")
            }
            val pbufAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
            pbuf = EGL14.eglCreatePbufferSurface(display, chosen, pbufAttribs, 0)
            if (pbuf == null || pbuf == EGL14.EGL_NO_SURFACE) {
                throw IllegalStateException("eglCreatePbufferSurface failed")
            }
            if (!EGL14.eglMakeCurrent(display, pbuf, pbuf, context)) {
                throw IllegalStateException("eglMakeCurrent(pbuffer) failed")
            }
            eglDisplay = display
            eglConfig = chosen
            eglContext = context
            pbufferSurface = pbuf
        } catch (t: Throwable) {
            if (pbuf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuf)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
            throw t
        }

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        externalTextureId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, externalTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        program = GlFilterProgram(externalOes = true)
    }

    private fun makeCurrent(surface: EGLSurface): Boolean {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT || surface == EGL14.EGL_NO_SURFACE) {
            return false
        }
        return EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)
    }

    private fun removeOutputSurface(output: SurfaceOutput) {
        val eglSurface = outputSurfaces.remove(output)
        if (eglSurface != null && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) makeCurrent(pbufferSurface)
            EGL14.eglDestroySurface(eglDisplay, eglSurface)
        }
        runCatching { output.close() }
    }

    private fun releaseInputSurface() {
        inputSurfaceTexture?.setOnFrameAvailableListener(null)
        runCatching { inputSurface?.release() }
        runCatching { inputSurfaceTexture?.release() }
        inputSurface = null
        inputSurfaceTexture = null
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        val latch = CountDownLatch(1)
        val cleanup = Runnable {
            try {
                releaseInputSurface()
                for (output in outputSurfaces.keys.toList()) {
                    removeOutputSurface(output)
                }
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    makeCurrent(pbufferSurface)
                    program?.release()
                    program = null
                    if (externalTextureId != 0) {
                        GLES20.glDeleteTextures(1, intArrayOf(externalTextureId), 0)
                        externalTextureId = 0
                    }
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
                        pbufferSurface = EGL14.EGL_NO_SURFACE
                    }
                    if (eglContext != EGL14.EGL_NO_CONTEXT) {
                        EGL14.eglDestroyContext(eglDisplay, eglContext)
                        eglContext = EGL14.EGL_NO_CONTEXT
                    }
                    EGL14.eglTerminate(eglDisplay)
                    eglDisplay = EGL14.EGL_NO_DISPLAY
                }
            } finally {
                latch.countDown()
                glThread.quitSafely()
            }
        }
        if (Thread.currentThread() === glThread) {
            cleanup.run()
        } else if (glHandler.post(cleanup)) {
            // Wait briefly so EGL window surface detaches from TextureView before an immediate rebind.
            runCatching { latch.await(350L, TimeUnit.MILLISECONDS) }
        } else {
            glThread.quitSafely()
        }
    }

}

internal data class PresentedFilterFrame(val grade: FilterGrade = FilterGrade.IDENTITY, val grainSeed: Float = 0f)

internal class PreviewGradeTransition {
    @Volatile var target = FilterGrade.IDENTITY
    @Volatile var presented = PresentedFilterFrame()
    private var startGrade = FilterGrade.IDENTITY
    private var lastTarget = FilterGrade.IDENTITY
    private var transitionStartMs = 0L

    fun nextFrame(nowMs: Long): FilterGrade {
        val next = target
        if (next != lastTarget) {
            startGrade = presented.grade
            lastTarget = next
            transitionStartMs = nowMs
        }
        val t = ((nowMs - transitionStartMs).toFloat() / 220f).coerceIn(0f, 1f)
        return if (t >= 1f) next else startGrade.lerp(next, t)
    }
}
