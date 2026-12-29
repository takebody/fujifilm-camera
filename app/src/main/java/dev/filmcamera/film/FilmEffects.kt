package dev.filmcamera.film

/**
 * 아날로그 효과 on/off. PRD 기본값: 그레인·비네팅·할레이션 on, 빛샘·날짜 스탬프 off.
 * 강도는 MVP에서 고정이며 [FilmProgram] 셰이더 상수로 정의돼 있다.
 */
data class FilmEffects(
    /** 필름 입자 */
    val grain: Boolean = true,
    /** 가장자리 어둡게 */
    val vignette: Boolean = true,
    /** 밝은 부분 주변 붉은 번짐 */
    val halation: Boolean = true,
    /** 빛샘 + 먼지 (사진마다 무작위) */
    val lightLeak: Boolean = false,
    /** 주황색 날짜 각인 */
    val dateStamp: Boolean = false,
)
