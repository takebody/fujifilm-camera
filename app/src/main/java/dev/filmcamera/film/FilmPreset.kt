package dev.filmcamera.film

/** 0..1 범위 RGB 오프셋/배율 */
data class Rgb(val r: Float, val g: Float, val b: Float)

/**
 * 특정 색상(hue) 주변에만 작용하는 조정.
 * @param center 색상 중심 (도, 0=빨강, 120=초록, 240=파랑)
 * @param hueShift 색상 회전 (도, +는 빨강→노랑→초록 방향)
 * @param sat 채도 배율
 * @param value 밝기 배율 (채도가 높은 픽셀에만 작용해 무채색은 그대로)
 */
data class HueAdjust(
    val center: Float,
    val hueShift: Float = 0f,
    val sat: Float = 1f,
    val value: Float = 1f,
)

/**
 * 필름 룩을 정의하는 파라미터. [FilmLut]이 이 값으로 3D LUT을 만든다.
 * 수치는 참고 사진 4장의 톤을 기준으로 잡은 초기값이며 실기기에서 튜닝한다.
 */
data class FilmLook(
    val whiteBalance: Rgb = Rgb(1f, 1f, 1f),
    /** S-커브 강도. +면 대비 증가, -면 플랫 */
    val contrast: Float,
    /** 출력 검정 레벨 (필름처럼 뜬 블랙) */
    val blackLift: Float,
    /** 출력 흰색 레벨 (하이라이트 압축) */
    val whiteLevel: Float,
    val saturation: Float,
    val hues: List<HueAdjust>,
    val shadowTint: Rgb,
    val highlightTint: Rgb,
)

/**
 * @param code 선택 버튼에 표시하는 짧은 이름 (회전해도 원형 버튼 안에 들어가도록 2~3글자)
 * @param label 필름을 바꿀 때 배너에 보이는 이름. EXIF에는 영문 enum 이름(CHROME 등)을 쓴다
 */
enum class FilmPreset(val code: String, val label: String, val description: String, val look: FilmLook) {
    CHROME(
        code = "차분",
        label = "차분한 도시",
        description = "색을 덜어낸 담백한 톤, 진한 파란 하늘",
        look = FilmLook(
            whiteBalance = Rgb(1.0f, 1.0f, 0.985f),
            contrast = 0.35f,
            blackLift = 0.015f,
            whiteLevel = 0.97f,
            saturation = 0.78f,
            hues = listOf(
                HueAdjust(0f, sat = 0.8f),
                HueAdjust(30f, sat = 0.92f),
                HueAdjust(60f, hueShift = -4f, sat = 0.75f),
                HueAdjust(120f, hueShift = -8f, sat = 0.65f, value = 0.92f),
                HueAdjust(185f, sat = 0.8f, value = 0.9f),
                HueAdjust(220f, hueShift = -6f, sat = 0.95f, value = 0.82f),
                HueAdjust(300f, sat = 0.7f),
            ),
            shadowTint = Rgb(-0.01f, 0.005f, 0.015f),
            highlightTint = Rgb(0.01f, 0.005f, -0.01f),
        ),
    ),
    NEG(
        code = "레트로",
        label = "레트로 필름",
        description = "푸른 그림자와 따뜻한 빛, 옛날 필름 사진",
        look = FilmLook(
            contrast = 0.45f,
            blackLift = 0.035f,
            whiteLevel = 0.96f,
            saturation = 0.88f,
            hues = listOf(
                HueAdjust(0f, hueShift = -6f, sat = 0.9f),
                HueAdjust(30f, sat = 0.95f),
                HueAdjust(60f, hueShift = -6f, sat = 0.85f),
                HueAdjust(120f, hueShift = 18f, sat = 0.8f, value = 0.9f),
                HueAdjust(180f, sat = 1.05f),
                HueAdjust(220f, hueShift = -8f, sat = 0.9f, value = 0.88f),
                HueAdjust(300f, sat = 0.8f),
            ),
            shadowTint = Rgb(-0.03f, 0.01f, 0.025f),
            highlightTint = Rgb(0.035f, 0.015f, -0.03f),
        ),
    ),
    NOSTALGIA(
        code = "따뜻",
        label = "따뜻한 감성",
        description = "노을빛 온기, 야경과 네온에 어울림",
        look = FilmLook(
            whiteBalance = Rgb(1.04f, 1.0f, 0.92f),
            contrast = 0.2f,
            blackLift = 0.03f,
            whiteLevel = 0.97f,
            saturation = 0.95f,
            hues = listOf(
                HueAdjust(0f, sat = 1.05f),
                HueAdjust(30f, sat = 1.1f, value = 1.02f),
                HueAdjust(55f, hueShift = -5f, sat = 1.0f),
                HueAdjust(120f, hueShift = -10f, sat = 0.75f),
                HueAdjust(185f, sat = 0.85f),
                HueAdjust(225f, sat = 0.8f, value = 0.9f),
                HueAdjust(310f, hueShift = 5f, sat = 0.95f),
            ),
            shadowTint = Rgb(0.02f, 0.0f, -0.01f),
            highlightTint = Rgb(0.04f, 0.02f, -0.03f),
        ),
    ),
    ETERNA(
        code = "은은",
        label = "은은한 인물",
        description = "부드러운 대비, 자연스러운 피부톤",
        look = FilmLook(
            // v2: 물빠짐 개선 — 채도/대비를 올리고 뜬 블랙을 줄임 (부드러운 톤은 유지)
            contrast = 0.05f,
            blackLift = 0.025f,
            whiteLevel = 0.97f,
            saturation = 0.85f,
            hues = listOf(
                HueAdjust(0f, sat = 0.95f),
                HueAdjust(30f, sat = 1.08f),
                HueAdjust(60f, hueShift = -6f, sat = 0.88f),
                HueAdjust(115f, hueShift = -6f, sat = 0.82f, value = 0.94f),
                HueAdjust(185f, sat = 0.92f),
                HueAdjust(220f, hueShift = -5f, sat = 0.95f, value = 0.95f),
                HueAdjust(300f, sat = 0.85f),
            ),
            shadowTint = Rgb(-0.015f, 0.01f, 0.02f),
            highlightTint = Rgb(0.015f, 0.008f, -0.01f),
        ),
    );

    fun next(): FilmPreset = entries[(ordinal + 1) % entries.size]
    fun previous(): FilmPreset = entries[(ordinal - 1 + entries.size) % entries.size]
}
