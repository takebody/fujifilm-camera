package dev.filmcamera.gl

import android.opengl.GLES11Ext
import android.opengl.GLES30
import dev.filmcamera.camera.PersonMask
import dev.filmcamera.film.FilmEffects
import dev.filmcamera.film.FilmLut
import dev.filmcamera.film.FilmPreset
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * 한 번 그릴 때 필요한 크기/효과 정보.
 * @param outWidth/outHeight 출력 픽셀 크기 (그레인 크기, 비네팅 비율 계산)
 * @param inWidth/inHeight 입력 텍스처 픽셀 크기 (할레이션 반경 계산)
 * @param grainSeed 그레인 패턴 시드 (미리보기는 매 프레임 바뀌어 입자가 움직임)
 * @param leakSeed 빛샘/먼지 위치 시드 (미리보기와 다음 사진이 같은 값을 써서 일치)
 * @param flipY 사진(비트맵 업로드)은 위아래가 반대라 효과 좌표를 뒤집는다
 */
class DrawParams(
    val outWidth: Int,
    val outHeight: Int,
    val inWidth: Int,
    val inHeight: Int,
    val effects: FilmEffects,
    val grainSeed: Float,
    val leakSeed: Float,
    val flipY: Boolean,
    /** 인물 마스크 텍스처(R8). 0이면 배경 흐림 없음 */
    val maskTexture: Int = 0,
    /** 배경 흐림 샘플의 밉맵 레벨 (사진만, 큰 해상도에서 샘플 사이 빈틈을 메움) */
    val blurLod: Float = 0f,
)

/**
 * 필름 셰이더. 미리보기(카메라 OES 텍스처)와 사진(일반 2D 텍스처)이
 * 입력 샘플러만 다르고 색 처리·효과 코드는 완전히 같아서 결과가 일치한다.
 * 효과 크기는 모두 이미지 짧은 변 기준 비율이라 해상도가 달라도 같은 느낌이 난다.
 */
class FilmProgram(private val external: Boolean) {

    private val program: Int = linkProgram(VERTEX, fragmentSource(external))
    private val aPos = GLES30.glGetAttribLocation(program, "aPos")
    private val aTex = GLES30.glGetAttribLocation(program, "aTex")
    private val uTexMatrix = GLES30.glGetUniformLocation(program, "uTexMatrix")
    private val uTex = GLES30.glGetUniformLocation(program, "uTex")
    private val uLut = GLES30.glGetUniformLocation(program, "uLut")
    private val uLutSize = GLES30.glGetUniformLocation(program, "uLutSize")
    private val uIntensity = GLES30.glGetUniformLocation(program, "uIntensity")
    private val uResolution = GLES30.glGetUniformLocation(program, "uResolution")
    private val uInputTexel = GLES30.glGetUniformLocation(program, "uInputTexel")
    private val uSeed = GLES30.glGetUniformLocation(program, "uSeed")
    private val uLeakSeed = GLES30.glGetUniformLocation(program, "uLeakSeed")
    private val uFx = GLES30.glGetUniformLocation(program, "uFx")
    private val uFlipY = GLES30.glGetUniformLocation(program, "uFlipY")
    private val uOverlay = GLES30.glGetUniformLocation(program, "uOverlay")
    private val uOverlayOn = GLES30.glGetUniformLocation(program, "uOverlayOn")
    private val uMask = GLES30.glGetUniformLocation(program, "uMask")
    private val uMaskOn = GLES30.glGetUniformLocation(program, "uMaskOn")
    private val uBlurLod = GLES30.glGetUniformLocation(program, "uBlurLod")

    private var lutTexture = 0
    private var lutPreset: FilmPreset? = null

    /** 현재 GL 컨텍스트에 필름 LUT를 올린다 (같은 필름이면 무시). */
    fun setFilm(preset: FilmPreset) {
        if (preset == lutPreset && lutTexture != 0) return
        if (lutTexture == 0) {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            lutTexture = ids[0]
        }
        val n = FilmLut.SIZE
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexture)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8, n, n, n, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, FilmLut.buffer(preset),
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        lutPreset = preset
    }

    /**
     * @param overlayTexture 출력 크기와 같은 투명 오버레이(동영상 날짜 스탬프). 0이면 없음.
     *   비트맵 업로드 텍스처라 0행이 이미지 위쪽이다.
     */
    fun draw(inputTexture: Int, texMatrix: FloatArray, params: DrawParams, overlayTexture: Int = 0) {
        GLES30.glUseProgram(program)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(if (external) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES30.GL_TEXTURE_2D, inputTexture)
        GLES30.glUniform1i(uTex, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexture)
        GLES30.glUniform1i(uLut, 1)
        GLES30.glUniform1f(uLutSize, FilmLut.SIZE.toFloat())
        GLES30.glUniform1f(uIntensity, if (lutTexture != 0) 1f else 0f)

        GLES30.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)

        GLES30.glUniform2f(uResolution, params.outWidth.toFloat(), params.outHeight.toFloat())
        GLES30.glUniform2f(uInputTexel, 1f / params.inWidth, 1f / params.inHeight)
        GLES30.glUniform1f(uSeed, params.grainSeed)
        GLES30.glUniform1f(uLeakSeed, params.leakSeed)
        val fx = params.effects
        GLES30.glUniform4f(
            uFx,
            if (fx.grain) 1f else 0f,
            if (fx.vignette) 1f else 0f,
            if (fx.halation) 1f else 0f,
            if (fx.lightLeak) 1f else 0f,
        )
        GLES30.glUniform1f(uFlipY, if (params.flipY) 1f else 0f)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, overlayTexture)
        GLES30.glUniform1i(uOverlay, 2)
        GLES30.glUniform1f(uOverlayOn, if (overlayTexture != 0) 1f else 0f)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, params.maskTexture)
        GLES30.glUniform1i(uMask, 3)
        GLES30.glUniform1f(uMaskOn, if (params.maskTexture != 0) 1f else 0f)
        GLES30.glUniform1f(uBlurLod, params.blurLod)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)

        QUAD.position(0)
        GLES30.glVertexAttribPointer(aPos, 2, GLES30.GL_FLOAT, false, 16, QUAD)
        GLES30.glEnableVertexAttribArray(aPos)
        QUAD.position(2)
        GLES30.glVertexAttribPointer(aTex, 2, GLES30.GL_FLOAT, false, 16, QUAD)
        GLES30.glEnableVertexAttribArray(aTex)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(aPos)
        GLES30.glDisableVertexAttribArray(aTex)
    }

    fun release() {
        if (lutTexture != 0) GLES30.glDeleteTextures(1, intArrayOf(lutTexture), 0)
        lutTexture = 0
        GLES30.glDeleteProgram(program)
    }

    companion object {
        /** 인물 마스크를 R8 텍스처로 올린다 (0이면 새로 만든다). 현재 GL 컨텍스트에서 호출. */
        fun uploadMask(texture: Int, mask: PersonMask): Int {
            val tex = if (texture != 0) texture else IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, mask.width, mask.height, 0,
                GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, ByteBuffer.wrap(mask.pixels),
            )
            return tex
        }

        /** x, y, s, t (triangle strip) */
        private val QUAD: FloatBuffer = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f,
        ).let {
            ByteBuffer.allocateDirect(it.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                .put(it).also { b -> b.position(0) }
        }

        private const val VERTEX = """#version 300 es
in vec4 aPos;
in vec4 aTex;
uniform mat4 uTexMatrix;
out vec2 vTex;
out vec2 vUv;
void main() {
    gl_Position = aPos;
    vTex = (uTexMatrix * aTex).xy;
    vUv = aPos.xy * 0.5 + 0.5;
}
"""

        /**
         * 입력 샘플러와 무관한 색 처리 + 아날로그 효과 본문.
         * 순서: 할레이션(원본 하이라이트에서 추출) → 필름 LUT → 할레이션 합성 → 비네팅 → 빛샘/먼지 → 그레인
         */
        private const val FILM_BODY = """
uniform highp sampler3D uLut;
uniform float uLutSize;
uniform float uIntensity;
uniform vec2 uResolution;
uniform vec2 uInputTexel;
uniform float uSeed;
uniform float uLeakSeed;
uniform vec4 uFx;      // x=그레인, y=비네팅, z=할레이션, w=빛샘+먼지
uniform float uFlipY;
uniform sampler2D uOverlay;   // 동영상 날짜 스탬프 (premultiplied alpha)
uniform float uOverlayOn;
uniform mat4 uTexMatrix;
uniform sampler2D uMask;      // 인물 마스크 (r: 0 배경 ~ 1 인물), 0행이 이미지 위쪽
uniform float uMaskOn;
uniform float uBlurLod;
in vec2 vTex;
in vec2 vUv;
out vec4 fragColor;

// ---- 강도 상수 (MVP는 고정값) ----
const float GRAIN_CELLS = 850.0;      // 짧은 변에 들어가는 입자 수
const float GRAIN_AMOUNT = 0.10;
const float VIGNETTE_AMOUNT = 0.30;
const float HALATION_RADIUS = 0.006;  // 짧은 변 대비
const float HALATION_AMOUNT = 0.55;
const float LEAK_AMOUNT = 0.75;
const float BOKEH_RADIUS = 0.022;     // 짧은 변 대비 배경 흐림 반경
const int BOKEH_TAPS = 40;

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

float valueNoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash12(i);
    float b = hash12(i + vec2(1.0, 0.0));
    float c = hash12(i + vec2(0.0, 1.0));
    float d = hash12(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
vec3 screen(vec3 a, vec3 b) { return 1.0 - (1.0 - a) * (1.0 - b); }

vec3 applyLut(vec3 c) {
    vec3 coord = clamp(c, 0.0, 1.0) * ((uLutSize - 1.0) / uLutSize) + 0.5 / uLutSize;
    return texture(uLut, coord).rgb;
}

// 밝은 부분 주변을 두 개의 링으로 샘플링해 붉은 번짐을 만든다 (필름 뒷면 반사광 재현)
vec3 halation() {
    vec2 inSize = 1.0 / uInputTexel;
    vec2 r = uInputTexel * min(inSize.x, inSize.y) * HALATION_RADIUS;
    float acc = 0.0;
    for (int i = 0; i < 12; i++) {
        float a = float(i) * 0.5235988 + 0.26;
        vec2 dir = vec2(cos(a), sin(a));
        acc += smoothstep(0.72, 1.0, luma(texture(uTex, vTex + dir * r).rgb));
        acc += smoothstep(0.72, 1.0, luma(texture(uTex, vTex + dir * r * 0.45).rgb));
    }
    return vec3(1.0, 0.32, 0.12) * (acc / 24.0) * HALATION_AMOUNT;
}

// ---- 인물 모드: 배경 흐림 ----
// 출력 좌표(vUv 공간)의 점 p → 마스크 좌표 / 입력 텍스처 좌표
vec2 maskUv(vec2 p) { return vec2(p.x, mix(1.0 - p.y, p.y, uFlipY)); }
float personAt(vec2 p) { return smoothstep(0.2, 0.9, texture(uMask, maskUv(p)).r); }
vec2 camUv(vec2 p) { return (uTexMatrix * vec4(p, 0.0, 1.0)).xy; }

// 원판(디스크) 블러: 인물 픽셀은 섞지 않아 배경으로 번지지 않고, 밝은 점은 가중치를 키워 보케처럼 보이게
vec3 bokeh(vec3 sharp) {
    vec2 r = BOKEH_RADIUS * min(uResolution.x, uResolution.y) / uResolution;
    // 화소마다 나선 패턴을 돌려 규칙적인 무늬 대신 고운 노이즈가 되게 (그레인에 묻힘)
    float rot = 6.2831853 * fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
    vec3 acc = vec3(0.0);
    float wsum = 0.0;
    for (int i = 0; i < BOKEH_TAPS; i++) {
        float fi = float(i) + 0.5;
        float a = fi * 2.3999632 + rot;
        vec2 p = vUv + vec2(cos(a), sin(a)) * sqrt(fi / float(BOKEH_TAPS)) * r;
        vec3 s = SAMPLE_BLUR(camUv(p));
        float w = (1.0 - personAt(p)) * (1.0 + 3.0 * smoothstep(0.7, 1.0, luma(s)));
        acc += s * w;
        wsum += w;
    }
    return wsum > 0.01 ? acc / wsum : sharp;
}

void main() {
    // 효과용 좌표: (0,0)=이미지 왼쪽 아래, 가로세로비 보정용 aspect
    vec2 uv = vec2(vUv.x, mix(vUv.y, 1.0 - vUv.y, uFlipY));
    float aspect = uResolution.x / uResolution.y;
    float shortSide = min(uResolution.x, uResolution.y);

    vec3 raw = texture(uTex, vTex).rgb;
    if (uMaskOn > 0.5) {
        float person = personAt(vUv);
        if (person < 0.999) raw = mix(bokeh(raw), raw, person);
    }
    vec3 halo = uFx.z > 0.5 ? halation() : vec3(0.0);

    vec3 c = mix(raw, applyLut(raw), uIntensity);
    c = screen(c, halo);

    if (uFx.y > 0.5) {
        vec2 d = (uv - 0.5) * vec2(aspect, 1.0);
        float dist = length(d) / length(vec2(aspect, 1.0) * 0.5);   // 중앙 0, 모서리 1
        c *= 1.0 - VIGNETTE_AMOUNT * smoothstep(0.35, 1.05, dist);
    }

    if (uFx.w > 0.5) {
        // 빛샘: 좌/우 가장자리 바깥에서 들어오는 주황~호박색 빛
        float h1 = hash12(vec2(uLeakSeed, 1.7));
        float h2 = hash12(vec2(uLeakSeed, 9.1));
        float h3 = hash12(vec2(uLeakSeed, 4.3));
        vec2 origin = vec2(h1 < 0.5 ? -0.12 : 1.12, mix(0.15, 0.85, h2));
        vec2 dl = (uv - origin) * vec2(aspect, 1.0);
        float leak = exp(-dot(dl, dl) / (0.16 + 0.14 * h3));
        vec3 leakColor = mix(vec3(1.0, 0.32, 0.08), vec3(1.0, 0.66, 0.22), h3);
        c = screen(c, leakColor * leak * LEAK_AMOUNT);

        // 먼지: 드문드문 어두운 점과 밝은 점
        vec2 dp = uv * uResolution / shortSide * 28.0;
        vec2 cell = floor(dp);
        float hd = hash12(cell + uLeakSeed * 13.0);
        if (hd > 0.985) {
            vec2 center = vec2(hash12(cell + 3.1), hash12(cell + 7.7)) * 0.7 + 0.15;
            float rr = mix(0.03, 0.10, hash12(cell + 5.3));
            float spot = smoothstep(rr, rr * 0.35, length(fract(dp) - center));
            vec3 speck = hd > 0.994 ? vec3(0.92) : c * 0.3;
            c = mix(c, speck, spot * 0.55);
        }
    }

    if (uOverlayOn > 0.5) {
        // 필름에 빛으로 새긴 날짜처럼 그레인보다 먼저 합성
        vec4 ov = texture(uOverlay, vec2(vUv.x, 1.0 - vUv.y));
        c = c * (1.0 - ov.a) + ov.rgb;
    }

    if (uFx.x > 0.5) {
        // 그레인: 중간 톤에서 가장 강하고 암부/하이라이트에서 약해진다
        vec2 gp = uv * uResolution / shortSide * GRAIN_CELLS;
        float n = valueNoise(gp + uSeed * 37.0) + 0.5 * valueNoise(gp * 2.1 + uSeed * 91.0);
        n = n / 1.5 - 0.5;
        float l = luma(c);
        float w = 0.35 + 0.65 * 4.0 * l * (1.0 - l);
        c += n * GRAIN_AMOUNT * w;
    }

    fragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
"""

        private fun fragmentSource(external: Boolean): String = if (external) {
            "#version 300 es\n" +
                "#extension GL_OES_EGL_image_external_essl3 : require\n" +
                "precision highp float;\n" +
                "uniform samplerExternalOES uTex;\n" +
                "#define SAMPLE_BLUR(p) texture(uTex, p).rgb\n" + FILM_BODY
        } else {
            "#version 300 es\n" +
                "precision highp float;\n" +
                "uniform sampler2D uTex;\n" +
                "#define SAMPLE_BLUR(p) textureLod(uTex, p, uBlurLod).rgb\n" + FILM_BODY
        }

        private fun compile(type: Int, source: String): Int {
            val shader = GLES30.glCreateShader(type)
            GLES30.glShaderSource(shader, source)
            GLES30.glCompileShader(shader)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                val log = GLES30.glGetShaderInfoLog(shader)
                GLES30.glDeleteShader(shader)
                error("셰이더 컴파일 실패: $log")
            }
            return shader
        }

        private fun linkProgram(vs: String, fs: String): Int {
            val v = compile(GLES30.GL_VERTEX_SHADER, vs)
            val f = compile(GLES30.GL_FRAGMENT_SHADER, fs)
            val p = GLES30.glCreateProgram()
            GLES30.glAttachShader(p, v)
            GLES30.glAttachShader(p, f)
            GLES30.glLinkProgram(p)
            val ok = IntArray(1)
            GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
            GLES30.glDeleteShader(v)
            GLES30.glDeleteShader(f)
            if (ok[0] == 0) {
                val log = GLES30.glGetProgramInfoLog(p)
                GLES30.glDeleteProgram(p)
                error("셰이더 링크 실패: $log")
            }
            return p
        }
    }
}
