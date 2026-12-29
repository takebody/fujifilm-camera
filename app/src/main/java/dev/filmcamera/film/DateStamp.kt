package dev.filmcamera.film

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 필름 카메라식 날짜 각인 ('26 12 29). 크기와 여백은 짧은 변 기준 비율이라
 * 미리보기 오버레이와 저장 사진의 비율이 같다.
 */
object DateStamp {
    const val COLOR = 0xFFFF8A2A.toInt()
    /** 글자 높이 / 짧은 변 */
    const val TEXT_SIZE_RATIO = 0.034f
    /** 오른쪽·아래 여백 / 짧은 변 */
    const val MARGIN_RATIO = 0.045f

    fun text(date: Date = Date()): String =
        SimpleDateFormat("''yy MM dd", Locale.US).format(date)

    /** [bitmap]의 오른쪽 아래에 날짜를 그린다 (비트맵은 이미 정방향으로 회전된 상태). */
    fun draw(bitmap: Bitmap, date: Date = Date()) {
        val shortSide = minOf(bitmap.width, bitmap.height).toFloat()
        val size = shortSide * TEXT_SIZE_RATIO
        val margin = shortSide * MARGIN_RATIO
        val label = text(date)
        val canvas = Canvas(bitmap)

        val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR
            textSize = size
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.RIGHT
            alpha = 150
            // 필름에 빛으로 새긴 것처럼 살짝 번지게
            setShadowLayer(size * 0.35f, 0f, 0f, COLOR)
        }
        val core = Paint(glow).apply {
            alpha = 235
            clearShadowLayer()
        }
        val x = bitmap.width - margin
        val y = bitmap.height - margin
        canvas.drawText(label, x, y, glow)
        canvas.drawText(label, x, y, core)
    }
}
