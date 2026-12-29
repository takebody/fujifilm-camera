package dev.filmcamera.gl

import android.graphics.SurfaceTexture
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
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

    fun setFilm(preset: FilmPreset) = handler.post {
        film = preset
        if (egl != null) {
            makeCurrentAny()
            program?.setFilm(preset)
        }
    }

    fun setEffects(value: FilmEffects) = handler.post { effects = value }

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
        Log.i(TAG, "preview output size=${surfaceOutput.size}")
    }

    private fun drawFrame(frameInput: Input) {
        val egl = egl ?: return
        if (released || input !== frameInput) return
        makeCurrentAny()
        frameInput.surfaceTexture.updateTexImage()
        frameInput.surfaceTexture.getTransformMatrix(texMatrix)
        val timestamp = frameInput.surfaceTexture.timestamp
        // 그레인이 매 프레임 움직이도록 시드를 바꾼다 (0..1 범위 유지)
        val grainSeed = (frameCount++ * 0.6180339f) % 1f

        for ((output, eglSurface) in outputs) {
            egl.makeCurrent(eglSurface)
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
                ),
            )
            egl.setPresentationTime(eglSurface, timestamp)
            egl.swapBuffers(eglSurface)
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
