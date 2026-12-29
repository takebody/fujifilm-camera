package dev.filmcamera.gl

import android.graphics.Bitmap
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import dev.filmcamera.film.FilmEffects
import dev.filmcamera.film.FilmPreset
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log2
import kotlin.math.sqrt
import kotlin.random.Random
import dev.filmcamera.camera.PersonMask

/**
 * 전체 해상도 사진에 미리보기와 같은 필름 셰이더를 오프스크린으로 적용한다.
 * 전용 GL 스레드에서 순서대로 처리된다.
 */
class FilmImageRenderer {

    private val thread = HandlerThread("FilmPhotoGL").apply { start() }
    private val handler = Handler(thread.looper)
    private val dispatcher = handler.asCoroutineDispatcher()

    private var egl: EglCore? = null
    private var pbuffer: EGLSurface? = null
    private var program: FilmProgram? = null
    private var maxTextureSize = 4096
    private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    /**
     * [src]에 필름을 적용한 새 Bitmap을 돌려준다. [src]는 호출 후 recycle된다.
     * @param mask 인물 모드 마스크 ([src]와 같은 구도). 있으면 배경을 흐린다.
     */
    suspend fun render(
        src: Bitmap,
        film: FilmPreset,
        effects: FilmEffects,
        leakSeed: Float,
        mask: PersonMask? = null,
    ): Bitmap = withContext(dispatcher) {
        ensureGl()
        val core = egl!!
        core.makeCurrent(pbuffer!!)

        // GPU 텍스처 한계를 넘으면 줄인다 (S24는 16384라 보통 해당 없음)
        val input = if (src.width > maxTextureSize || src.height > maxTextureSize) {
            val scale = maxTextureSize.toFloat() / maxOf(src.width, src.height)
            Bitmap.createScaledBitmap(src, (src.width * scale).toInt(), (src.height * scale).toInt(), true)
                .also { src.recycle() }
        } else {
            src
        }
        val w = input.width
        val h = input.height

        val textures = IntArray(2)
        GLES30.glGenTextures(2, textures, 0)
        val inTex = textures[0]
        val outTex = textures[1]

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inTex)
        setLinearClamp()
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, input, 0)
        input.recycle()

        // 배경 흐림은 반경이 커서(수십 px) 밉맵에서 샘플링해야 탭 사이 빈틈이 메워진다
        var maskTex = 0
        var blurLod = 0f
        if (mask != null) {
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR,
            )
            val radiusPx = BOKEH_RADIUS * minOf(w, h)
            val tapSpacing = radiusPx * sqrt(Math.PI.toFloat() / BOKEH_TAPS)
            blurLod = (log2(tapSpacing) - 1f).coerceAtLeast(0f)
            maskTex = FilmProgram.uploadMask(0, mask)
        }

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, outTex)
        setLinearClamp()
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null,
        )

        val fbo = IntArray(1).also { GLES30.glGenFramebuffers(1, it, 0) }[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, outTex, 0,
        )
        check(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE) {
            "프레임버퍼 생성 실패"
        }

        val prog = program!!
        prog.setFilm(film)
        GLES30.glViewport(0, 0, w, h)
        prog.draw(
            inTex,
            identity,
            DrawParams(
                outWidth = w,
                outHeight = h,
                inWidth = w,
                inHeight = h,
                effects = effects,
                grainSeed = Random.nextFloat(),
                leakSeed = leakSeed,
                flipY = true,
                maskTexture = maskTex,
                blurLod = blurLod,
            ),
        )
        if (maskTex != 0) GLES30.glDeleteTextures(1, intArrayOf(maskTex), 0)

        // 비트맵 0행 = 텍스처 t=0 = FBO 맨 아래 행 = glReadPixels 첫 행 → 뒤집을 필요 없음
        val pixels = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
        GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        GLES30.glDeleteTextures(2, textures, 0)

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        pixels.position(0)
        out.copyPixelsFromBuffer(pixels)
        out
    }

    private fun setLinearClamp() {
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    private fun ensureGl() {
        if (egl != null) return
        val core = EglCore()
        egl = core
        pbuffer = core.createPbufferSurface(1, 1)
        core.makeCurrent(pbuffer!!)
        program = FilmProgram(external = false)
        val max = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, max, 0)
        maxTextureSize = max[0].coerceAtLeast(2048)
    }

    private companion object {
        // FilmProgram 셰이더의 BOKEH_RADIUS / BOKEH_TAPS와 같은 값
        const val BOKEH_RADIUS = 0.022f
        const val BOKEH_TAPS = 40
    }

    fun release() = handler.post {
        egl?.let { core ->
            pbuffer?.let { core.makeCurrent(it) }
            program?.release()
            pbuffer?.let { core.releaseSurface(it) }
            core.release()
        }
        egl = null
        thread.quitSafely()
    }
}
