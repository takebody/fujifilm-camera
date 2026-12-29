package dev.filmcamera.camera

/**
 * 화면비. [w]:[h]는 가로 사진 기준 표기(예: 3:2).
 * 앱은 세로 고정이므로 뷰파인더는 h:w 비율로 그려진다.
 */
enum class AspectRatioOption(val label: String, val w: Int, val h: Int) {
    R3_2("3:2", 3, 2),
    R4_3("4:3", 4, 3),
    R1_1("1:1", 1, 1),
    R16_9("16:9", 16, 9);

    /** 세로 화면에서의 width / height */
    val portraitWidthOverHeight: Float get() = h.toFloat() / w

    fun next(): AspectRatioOption = entries[(ordinal + 1) % entries.size]
}

enum class LensFacing { BACK, FRONT }

/**
 * PORTRAIT는 사진과 같지만 인물 뒤 배경을 흐린다.
 * 동영상은 16:9 고정 (필름 카메라 영상과 같은 비율).
 */
enum class CaptureMode {
    PHOTO, PORTRAIT, VIDEO;

    val isStill: Boolean get() = this != VIDEO
}

/**
 * 후면 렌즈 프리셋. 논리 카메라 줌 비율로 S24의 초광각/메인/망원을 선택한다.
 * [label]은 숫자만 두고, 선택된 버튼에서만 "x"를 붙여 표시한다.
 */
enum class ZoomPreset(val label: String, val ratio: Float) {
    ULTRA_WIDE("0.6", 0.6f),
    WIDE("1", 1f),
    TELE("3", 3f),
}
