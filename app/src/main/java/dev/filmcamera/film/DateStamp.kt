package dev.filmcamera.film

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 필름 카메라식 날짜 각인 ('26 12 29). 크기와 여백은 짧은 변 기준 비율이라
 * 미리보기 오버레이·저장 사진·동영상의 비율이 같다.
 */
object DateStamp {
    const val COLOR = 0xFFFF8A2A.toInt()
    /** 글자 높이 / 짧은 변 */
    const val TEXT_SIZE_RATIO = 0.034f
    /** 오른쪽·아래 여백 / 짧은 변 */
    const val MARGIN_RATIO = 0.045f

    fun text(date: Date = Date()): String =
        SimpleDateFormat("''yy MM dd", Locale.US).format(date)

    /** [bitmap]의 오른쪽 아래에 날짜를 그린다 (사진: 비트맵은 이미 정방향으로 회전된 상태). */
    fun draw(bitmap: Bitmap, date: Date = Date()) {
        drawUpright(Canvas(bitmap), bitmap.width.toFloat(), bitmap.height.toFloat(), date)
    }

    /**
     * 동영상용: 버퍼 크기의 투명 비트맵에 날짜를 그린다.
     * 영상은 재생 시 [rotationCw]만큼 시계방향으로 돌려 보여지므로, 돌린 뒤의 오른쪽 아래에
     * 바로 선 글자가 되도록 역회전해서 그린다.
     */
    fun overlay(bufferWidth: Int, bufferHeight: Int, rotationCw: Int, date: Date = Date()): Bitmap {
        val bitmap = Bitmap.createBitmap(bufferWidth, bufferHeight, Bitmap.Config.ARGB_8888)
        // 버퍼 → 재생 화면 변환을 만들고, 그 역변환을 캔버스에 걸어 재생 화면 좌표로 그린다
        val toDisplay = Matrix().apply { postRotate(rotationCw.toFloat()) }
        val rect = RectF(0f, 0f, bufferWidth.toFloat(), bufferHeight.toFloat())
        toDisplay.mapRect(rect)
        toDisplay.postTranslate(-rect.left, -rect.top)
        val toBuffer = Matrix().also { toDisplay.invert(it) }

        val canvas = Canvas(bitmap)
        canvas.concat(toBuffer)
        drawUpright(canvas, rect.width(), rect.height(), date)
        return bitmap
    }

    private fun drawUpright(canvas: Canvas, width: Float, height: Float, date: Date) {
        val shortSide = minOf(width, height)
        val size = shortSide * TEXT_SIZE_RATIO
        val margin = shortSide * MARGIN_RATIO
        val label = text(date)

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
        val x = width - margin
        val y = height - margin
        canvas.drawText(label, x, y, glow)
        canvas.drawText(label, x, y, core)
    }
}
