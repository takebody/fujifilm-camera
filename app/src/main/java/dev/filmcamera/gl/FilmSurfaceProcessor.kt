package dev.filmcamera.gl

import android.graphics.SurfaceTexture
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLUtils
import dev.filmcamera.camera.PersonMask
import dev.filmcamera.film.DateStamp
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import dev.filmcamera.film.FilmEffects
import dev.filmcamera.film.FilmPreset
import java.util.concurrent.Executor

/**
 * 카메라 프레임을 받아 필름 셰이더를 거쳐 미리보기 Surface로 그리는 CameraX SurfaceProcessor.
 * 모든 GL 작업은 전용 스레드 하나에서 실행된다.
 */
class FilmSurfaceProcessor(initialFilm: FilmPreset) : SurfaceProcessor {

    private val thread = HandlerThread("FilmPreviewGL").apply { start() }
    private val handler = Handler(thread.looper)
    val executor: Executor = Executor { handler.post(it) }

    private var egl: EglCore? = null
    private var pbuffer: EGLSurface? = null
    private var program: FilmProgram? = null
    private var film: FilmPreset = initialFilm
    private var effects: FilmEffects = FilmEffects()
    private var leakSeed: Float = 0f
    private var frameCount = 0L
    private var released = false

    private class Input(
        val texture: Int,
        val surfaceTexture: SurfaceTexture,
        val surface: Surface,
        val width: Int,
        val height: Int,
    )

    private var input: Input? = null
    private val outputs = LinkedHashMap<SurfaceOutput, EGLSurface>()
    private val texMatrix = FloatArray(16)
    private val outMatrix = FloatArray(16)

    /** CameraX에 넘길 효과. 미리보기에만 적용한다 (사진은 전체 해상도로 따로 처리). */
    val effect: CameraEffect = object : CameraEffect(
        CameraEffect.PREVIEW,
        executor,
        this@FilmSurfaceProcessor,
        { e -> Log.e(TAG, "preview effect error", e) },
    ) {}

    /** 동영상 모드: 같은 프로세서가 미리보기와 녹화 Surface에 동시에 그린다 */
    val videoEffect: CameraEffect = object : CameraEffect(
        CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE,
        executor,
        this@FilmSurfaceProcessor,
        { e -> Log.e(TAG, "video effect error", e) },
    ) {}

    fun setFilm(preset: FilmPreset) = handler.post {
        film = preset
        if (egl != null) {
            makeCurrentAny()
            program?.setFilm(preset)
        }
    }

    fun setEffects(value: FilmEffects) = handler.post { effects = value }

    /**
     * 동영상 출력에 날짜 스탬프를 새긴다. [rotationCw]는 영상 재생 시 회전값(0/90/180/270),
     * null이면 끈다. 동영상 모드에서는 미리보기도 같은 버퍼라 화면에도 똑같이 보인다.
     */
    fun setVideoStamp(rotationCw: Int?) = handler.post { videoStampRotation = rotationCw }

    private var videoStampRotation: Int? = null
    private var overlayTexture = 0
    private var overlayKey: String? = null

    /** 출력 크기·회전·날짜가 바뀔 때만 스탬프 비트맵을 다시 만들어 올린다. */
    private fun stampTextureFor(width: Int, height: Int, rotation: Int): Int {
        val key = "$width x $height r$rotation ${DateStamp.text()}"
        if (key == overlayKey && overlayTexture != 0) return overlayTexture
        if (overlayTexture == 0) {
            overlayTexture = IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]
        }
        val bitmap = DateStamp.overlay(width, height, rotation)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, overlayTexture)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
        bitmap.recycle()
        overlayKey = key
        return overlayTexture
    }

    private var maskTexture = 0
    private var maskOn = false

    /** 인물 모드 마스크 (미리보기 출력과 같은 구도). null이면 배경 흐림 끔. 아무 스레드에서나 호출 가능. */
    fun setPersonMask(mask: PersonMask?) = handler.post {
        if (released) return@post
        if (mask == null || egl == null) {
            maskOn = false
            return@post
        }
        makeCurrentAny()
        maskTexture = FilmProgram.uploadMask(maskTexture, mask)
        maskOn = true
    }

    /** 빛샘/먼지 위치. 다음 사진과 같은 값을 써서 미리보기와 결과를 맞춘다. */
    fun setLeakSeed(value: Float) = handler.post { leakSeed = value }

    // CameraX 콜백 (executor = GL 스레드에서 호출됨)
    override fun onInputSurface(request: SurfaceRequest) {
        if (released) {
            request.willNotProvideSurface()
            return
        }
        ensureGl()
        makeCurrentAny()

        val tex = IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(tex)
        st.setDefaultBufferSize(request.resolution.width, request.resolution.height)
        val surface = Surface(st)
        val newInput = Input(tex, st, surface, request.resolution.width, request.resolution.height)
        st.setOnFrameAvailableListener({ drawFrame(newInput) }, handler)

        request.provideSurface(surface, executor) {
            st.setOnFrameAvailableListener(null)
            surface.release()
            st.release()
            if (egl != null) {
                makeCurrentAny()
                GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
            }
            if (input === newInput) input = null
        }
        input = newInput
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        if (released) {
            surfaceOutput.close()
            return
        }
        ensureGl()
        val surface = surfaceOutput.getSurface(executor) {
            outputs.remove(surfaceOutput)?.let { egl?.releaseSurface(it) }
            surfaceOutput.close()
        }
        outputs[surfaceOutput] = egl!!.createWindowSurface(surface)
        Log.i(TAG, "output targets=${surfaceOutput.targets} size=${surfaceOutput.size}")
    }

    private fun drawFrame(frameInput: Input) {
        val egl = egl ?: return
        if (released || input !== frameInput) return
        val drawStart = System.nanoTime()
        makeCurrentAny()
        frameInput.surfaceTexture.updateTexImage()
        frameInput.surfaceTexture.getTransformMatrix(texMatrix)
        val timestamp = frameInput.surfaceTexture.timestamp
        // 그레인이 매 프레임 움직이도록 시드를 바꾼다 (0..1 범위 유지)
        val grainSeed = (frameCount++ * 0.6180339f) % 1f

        for ((output, eglSurface) in outputs) {
            egl.makeCurrent(eglSurface)
            val stampRotation = videoStampRotation
            val overlay = if (stampRotation != null && (output.targets and CameraEffect.VIDEO_CAPTURE) != 0) {
                stampTextureFor(output.size.width, output.size.height, stampRotation)
            } else {
                0
            }
            output.updateTransformMatrix(outMatrix, texMatrix)
            GLES30.glViewport(0, 0, output.size.width, output.size.height)
            program?.draw(
                frameInput.texture,
                outMatrix,
                DrawParams(
                    outWidth = output.size.width,
                    outHeight = output.size.height,
                    inWidth = frameInput.width,
                    inHeight = frameInput.height,
                    effects = effects,
                    grainSeed = grainSeed,
                    leakSeed = leakSeed,
                    flipY = false,
                    maskTexture = if (maskOn) maskTexture else 0,
                ),
                overlay,
            )
            egl.setPresentationTime(eglSurface, timestamp)
            egl.swapBuffers(eglSurface)
        }
        perfFrame(System.nanoTime() - drawStart)
    }

    // ---- 성능 측정: 3초마다 fps와 프레임당 GL 처리 시간을 로그로 ----
    private var perfWindowStart = 0L
    private var perfFrames = 0
    private var perfNanos = 0L

    private fun perfFrame(nanos: Long) {
        val now = System.nanoTime()
        if (perfWindowStart == 0L) perfWindowStart = now
        perfFrames++
        perfNanos += nanos
        val elapsed = now - perfWindowStart
        if (elapsed >= 3_000_000_000L) {
            Log.i(
                "Perf",
                "preview fps=%.1f glMs=%.2f outputs=%d portrait=%b".format(
                    perfFrames * 1e9 / elapsed, perfNanos / 1e6 / perfFrames, outputs.size, maskOn,
                ),
            )
            perfWindowStart = now
            perfFrames = 0
            perfNanos = 0
        }
    }

    private fun ensureGl() {
        if (egl != null) return
        val core = EglCore()
        egl = core
        pbuffer = core.createPbufferSurface(1, 1)
        core.makeCurrent(pbuffer!!)
        program = FilmProgram(external = true).also { it.setFilm(film) }
    }

    private fun makeCurrentAny() {
        val core = egl ?: return
        core.makeCurrent(pbuffer!!)
    }

    fun release() = handler.post {
        if (released) return@post
        released = true
        egl?.let { core ->
            makeCurrentAny()
            if (overlayTexture != 0) GLES30.glDeleteTextures(1, intArrayOf(overlayTexture), 0)
            if (maskTexture != 0) GLES30.glDeleteTextures(1, intArrayOf(maskTexture), 0)
            program?.release()
            outputs.values.forEach { core.releaseSurface(it) }
            outputs.keys.forEach { it.close() }
            outputs.clear()
            pbuffer?.let { core.releaseSurface(it) }
            core.release()
        }
        egl = null
        thread.quitSafely()
    }

    private companion object {
        const val TAG = "FilmSurfaceProcessor"
    }
}
