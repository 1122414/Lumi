package com.lumi.camera.filter

import com.lumi.camera.gallery.GalleryJpeg
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.util.Log
import com.lumi.camera.camera.Extent
import com.lumi.camera.camera.FrameGeometry
import com.lumi.camera.camera.CaptureAspectRatio
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

internal object PhotoFilterRenderer {
    private val IDENTITY_MATRIX = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f,
    )

    data class SavedPhoto(val uri: Uri, val filterApplied: Boolean, val width: Int, val height: Int, val sampled: Boolean)

    fun saveFilteredJpeg(
        context: Context,
        jpegBytes: ByteArray,
        grade: FilterGrade,
        frame: FrameGeometry,
        aspectRatio: CaptureAspectRatio = CaptureAspectRatio.RATIO_3_4,
        capturedAtMs: Long,
        grainSeed: Float,
        filePrefix: String = "Lumi",
        acceptFrame: ((Bitmap) -> Boolean)? = null,
    ): SavedPhoto? {
        val exifMap = runCatching { GalleryJpeg.read(ByteArrayInputStream(jpegBytes)) }.getOrDefault(emptyMap())
        val rawOrientation = exifMap[ExifInterface.TAG_ORIENTATION]?.toIntOrNull()
            ?: ExifInterface.ORIENTATION_UNDEFINED
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val encoded = Extent(bounds.outWidth, bounds.outHeight)
        val output = decodedPhotoGeometry(frame, encoded, encoded, rawOrientation, aspectRatio).crop
        // Free heap already accounts for JPEGs queued behind this shot. Leave room for new callbacks.
        val runtime = Runtime.getRuntime()
        val headroom = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        val sample = renderSample(encoded, output.width, output.height, !grade.isIdentity, headroom / 2)
        val decoded = runCatching {
            BitmapFactory.decodeByteArray(
                jpegBytes,
                0,
                jpegBytes.size,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            )
        }.getOrNull() ?: return null

        var base = decoded
        var outputBitmap: Bitmap? = null
        return try {
            val geometry = decodedPhotoGeometry(frame, Extent(bounds.outWidth, bounds.outHeight),
                Extent(decoded.width, decoded.height), rawOrientation, aspectRatio)
            val crop = geometry.crop
            val matrix = Matrix().apply {
                postRotate(geometry.rotation.toFloat())
                if (geometry.mirrored) postScale(-1f, 1f)
            }
            base = Bitmap.createBitmap(decoded, crop.left, crop.top, crop.width, crop.height, matrix, true)
            if (base !== decoded) decoded.recycle()
            if (acceptFrame?.invoke(base) == false) return null
            outputBitmap = try {
                if (grade.isIdentity) base else renderWithOffscreenGl(base, grade, grainSeed) ?: base
            } catch (t: Throwable) {
                Log.w("LumiFilter", "Offscreen GL photo filter failed, saving ungraded photo", t)
                base
            }

            SavedPhoto(GalleryJpeg.save(context, outputBitmap, exifMap, filePrefix, capturedAtMs),
                filterApplied = outputBitmap !== base, outputBitmap.width, outputBitmap.height, sampled = sample > 1)
        } catch (t: Throwable) {
            Log.e("LumiFilter", "Photo filter/save failed", t)
            null
        } finally {
            if (outputBitmap !== base) outputBitmap?.recycle()
            base.recycle()
        }
    }

    private fun renderWithOffscreenGl(source: Bitmap, grade: FilterGrade, grainSeed: Float): Bitmap? {
        val width = source.width
        val height = source.height
        if (width <= 0 || height <= 0) return null

        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglInitialized = false
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        var program: GlFilterProgram? = null
        var texId = 0

        return try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return null
            val versions = IntArray(2)
            if (!EGL14.eglInitialize(display, versions, 0, versions, 1)) return null
            eglInitialized = true

            val configAttribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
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
                return null
            }
            val chosen = configs[0]!!
            val maxPbufW = IntArray(1)
            val maxPbufH = IntArray(1)
            val maxPbufPixels = IntArray(1)
            EGL14.eglGetConfigAttrib(display, chosen, EGL14.EGL_MAX_PBUFFER_WIDTH, maxPbufW, 0)
            EGL14.eglGetConfigAttrib(display, chosen, EGL14.EGL_MAX_PBUFFER_HEIGHT, maxPbufH, 0)
            EGL14.eglGetConfigAttrib(display, chosen, EGL14.EGL_MAX_PBUFFER_PIXELS, maxPbufPixels, 0)
            if ((maxPbufW[0] > 0 && width > maxPbufW[0]) ||
                (maxPbufH[0] > 0 && height > maxPbufH[0]) ||
                (maxPbufPixels[0] > 0 && width.toLong() * height.toLong() > maxPbufPixels[0].toLong())
            ) {
                Log.w("LumiFilter", "Image ${width}x${height} exceeds EGL pbuffer limit (${maxPbufW[0]}x${maxPbufH[0]})")
                return null
            }

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            context = EGL14.eglCreateContext(display, chosen, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (context == null || context == EGL14.EGL_NO_CONTEXT) return null

            val pbufAttribs = intArrayOf(
                EGL14.EGL_WIDTH, width,
                EGL14.EGL_HEIGHT, height,
                EGL14.EGL_NONE,
            )
            surface = EGL14.eglCreatePbufferSurface(display, chosen, pbufAttribs, 0)
            if (surface == null || surface == EGL14.EGL_NO_SURFACE) return null

            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return null

            val maxTex = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTex, 0)
            if (maxTex[0] > 0 && (width > maxTex[0] || height > maxTex[0])) {
                Log.w("LumiFilter", "Image ${width}x${height} exceeds GL_MAX_TEXTURE_SIZE (${maxTex[0]})")
                return null
            }
            // Clear any pre-existing GL error flags before uploading & drawing.
            while (GLES20.glGetError() != GLES20.GL_NO_ERROR) { /* drain */ }

            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            texId = texIds[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, source, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            if (GLES20.glGetError() != GLES20.GL_NO_ERROR) return null

            program = GlFilterProgram(externalOes = false)
            GLES20.glViewport(0, 0, width, height)
            program.draw(
                textureId = texId,
                sampleMatrix = IDENTITY_MATRIX,
                grade = grade,
                width = width,
                height = height,
                seed = grainSeed,
            )
            GLES20.glFinish()
            if (GLES20.glGetError() != GLES20.GL_NO_ERROR) return null

            val pixelBuffer = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelBuffer)
            if (GLES20.glGetError() != GLES20.GL_NO_ERROR) return null
            pixelBuffer.rewind()
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
                copyPixelsFromBuffer(pixelBuffer)
            }
        } finally {
            if (eglInitialized && display != EGL14.EGL_NO_DISPLAY) {
                program?.release()
                if (texId != 0) GLES20.glDeleteTextures(1, intArrayOf(texId), 0)
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
        }
    }

    internal fun renderSample(encoded: Extent, width: Int, height: Int, filtered: Boolean, budget: Long): Int {
        val cropPixels = width.toLong() * height
        val decodeBytes = (encoded.width.toLong() * encoded.height + cropPixels) * 4
        // Base bitmap, texture, pbuffer, readback and output bitmap for the cropped frame.
        val peakBytes = max(decodeBytes, cropPixels * if (filtered) 20L else 4L)
        var sample = 1
        while (max(width, height) > 4096L * sample ||
            peakBytes / sample / sample > budget.coerceAtLeast(1024L * 1024)) sample *= 2
        return sample
    }
}
