package dev.filmcamera.film

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.exp

/**
 * [FilmLook] 파라미터로 33³ 3D LUT(RGBA8)을 만든다.
 * 인덱스 순서는 r + g*N + b*N*N 으로 GL_TEXTURE_3D의 (s, t, r) 좌표와 일치한다.
 *
 * 나중에 직접 만든 .cube LUT로 교체하려면 이 클래스의 출력만 바꾸면 된다.
 */
object FilmLut {
    const val SIZE = 33

    private val cache = ConcurrentHashMap<FilmPreset, ByteArray>()

    /** 필름별 LUT 바이트 (캐시됨). GL 업로드 시 direct buffer로 감싸 쓴다. */
    fun bytes(preset: FilmPreset): ByteArray = cache.getOrPut(preset) { generate(preset.look) }

    fun buffer(preset: FilmPreset): ByteBuffer {
        val bytes = bytes(preset)
        return ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).apply {
            put(bytes)
            position(0)
        }
    }

    private fun generate(look: FilmLook): ByteArray {
        val n = SIZE
        val out = ByteArray(n * n * n * 4)
        val rgb = FloatArray(3)
        var i = 0
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            rgb[0] = r / (n - 1f)
            rgb[1] = g / (n - 1f)
            rgb[2] = b / (n - 1f)
            apply(look, rgb)
            out[i++] = (rgb[0] * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
            out[i++] = (rgb[1] * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
            out[i++] = (rgb[2] * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
            out[i++] = 255.toByte()
        }
        return out
    }

    /** sRGB(0..1) 색 하나에 필름 룩을 적용한다. [c]를 제자리에서 바꾼다. */
    internal fun apply(look: FilmLook, c: FloatArray) {
        // 1. 화이트밸런스
        c[0] = (c[0] * look.whiteBalance.r).coerceIn(0f, 1f)
        c[1] = (c[1] * look.whiteBalance.g).coerceIn(0f, 1f)
        c[2] = (c[2] * look.whiteBalance.b).coerceIn(0f, 1f)

        // 2. 톤 커브 (채널별 S-커브: 필름처럼 대비와 함께 채도도 약간 오른다)
        for (k in 0..2) {
            val x = c[k]
            val s = x * x * (3f - 2f * x)
            c[k] = (x + look.contrast * (s - x)).coerceIn(0f, 1f)
        }

        // 3. HSV에서 색상별 조정
        val hsv = rgbToHsv(c[0], c[1], c[2])
        var hueShift = 0f
        var satMul = 1f
        var valMul = 1f
        for (adj in look.hues) {
            val w = hueWeight(hsv[0], adj.center)
            hueShift += w * adj.hueShift
            satMul += w * (adj.sat - 1f)
            valMul += w * (adj.value - 1f)
        }
        val chroma = hsv[1]
        // 무채색에 가까울수록 색상/밝기 조정 영향을 줄인다
        hsv[0] = ((hsv[0] + hueShift * chroma) % 360f + 360f) % 360f
        hsv[1] = (hsv[1] * look.saturation * satMul).coerceIn(0f, 1f)
        hsv[2] = (hsv[2] * (1f + (valMul - 1f) * chroma)).coerceIn(0f, 1f)
        hsvToRgb(hsv[0], hsv[1], hsv[2], c)

        // 4. 스플릿 토닝: 어두운 곳/밝은 곳에 서로 다른 색을 얹는다
        val lum = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]
        val ws = (1f - lum) * (1f - lum)
        val wh = lum * lum
        c[0] += look.shadowTint.r * ws + look.highlightTint.r * wh
        c[1] += look.shadowTint.g * ws + look.highlightTint.g * wh
        c[2] += look.shadowTint.b * ws + look.highlightTint.b * wh

        // 5. 출력 레벨: 뜬 블랙, 눌린 화이트
        val range = look.whiteLevel - look.blackLift
        for (k in 0..2) {
            c[k] = (look.blackLift + c[k].coerceIn(0f, 1f) * range).coerceIn(0f, 1f)
        }
    }

    private fun hueWeight(hue: Float, center: Float): Float {
        var d = abs(hue - center) % 360f
        if (d > 180f) d = 360f - d
        val width = 28f
        return exp(-(d / width) * (d / width))
    }

    private fun rgbToHsv(r: Float, g: Float, b: Float): FloatArray {
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        val d = max - min
        val h = when {
            d == 0f -> 0f
            max == r -> 60f * (((g - b) / d) % 6f)
            max == g -> 60f * (((b - r) / d) + 2f)
            else -> 60f * (((r - g) / d) + 4f)
        }.let { if (it < 0f) it + 360f else it }
        val s = if (max == 0f) 0f else d / max
        return floatArrayOf(h, s, max)
    }

    private fun hsvToRgb(h: Float, s: Float, v: Float, out: FloatArray) {
        val c = v * s
        val hp = h / 60f
        val x = c * (1f - abs(hp % 2f - 1f))
        val (r1, g1, b1) = when (hp.toInt()) {
            0 -> Triple(c, x, 0f)
            1 -> Triple(x, c, 0f)
            2 -> Triple(0f, c, x)
            3 -> Triple(0f, x, c)
            4 -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        val m = v - c
        out[0] = r1 + m
        out[1] = g1 + m
        out[2] = b1 + m
    }
}
