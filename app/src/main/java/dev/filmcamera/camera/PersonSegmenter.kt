package dev.filmcamera.camera

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.SegmentationMask
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlinx.coroutines.tasks.await

/**
 * 인물 마스크. 이미지와 같은 방향(위가 위)이며 0행이 이미지 위쪽.
 * 값 0 = 배경, 255 = 인물.
 */
class PersonMask(val width: Int, val height: Int, val pixels: ByteArray)

/**
 * ML Kit 셀피 세그멘테이션으로 인물을 분리한다.
 * - 미리보기: [analyzer]가 작은 프레임마다 마스크를 만들어 [onMask]로 넘긴다 (분석 스레드)
 * - 사진: [segmentPhoto]가 결과 사진을 줄여서 한 번 더 정확하게 분리한다
 * 모델 출력은 내부 해상도가 낮아 경계가 뭉개지므로, 원본 영상을 길잡이로 한 가이드 필터로
 * 머리카락·어깨 같은 실제 윤곽에 맞게 다듬는다.
 */
class PersonSegmenter {

    private val streamSegmenter = Segmentation.getClient(
        SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
            .build()
    )
    private val photoSegmenter = Segmentation.getClient(
        SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .build()
    )

    /** 전면 카메라면 미리보기처럼 좌우를 뒤집어 마스크를 화면과 맞춘다 */
    @Volatile var mirror: Boolean = false

    /** 인물이 없으면 null */
    @Volatile var onMask: (PersonMask?) -> Unit = {}

    val analyzer = ImageAnalysis.Analyzer { image -> image.use { analyze(it) } }

    private fun analyze(image: ImageProxy) {
        val t0 = System.nanoTime()
        val upright = runCatching { uprightSmall(image) }.getOrElse {
            Log.w(TAG, "analysis frame convert failed", it)
            return
        }
        val t1 = System.nanoTime()
        var t2 = t1
        val mask = try {
            val raw = Tasks.await(streamSegmenter.process(InputImage.fromBitmap(upright, 0)))
            t2 = System.nanoTime()
            raw.toPersonMask(upright)
        } catch (e: Exception) {
            Log.w(TAG, "stream segmentation failed", e)
            null
        } finally {
            upright.recycle()
        }
        onMask(mask)
        perfAnalysis(t1 - t0, t2 - t1, System.nanoTime() - t2)
    }

    // ---- 성능 측정: 3초마다 분석 fps와 단계별 평균 시간 ----
    private var perfStart = 0L
    private var perfCount = 0
    private val perfSum = LongArray(3)

    private fun perfAnalysis(convert: Long, segment: Long, refine: Long) {
        val now = System.nanoTime()
        if (perfStart == 0L) perfStart = now
        perfCount++
        perfSum[0] += convert
        perfSum[1] += segment
        perfSum[2] += refine
        val elapsed = now - perfStart
        if (elapsed >= 3_000_000_000L) {
            Log.i(
                "Perf",
                "analysis fps=%.1f convertMs=%.1f segmentMs=%.1f refineMs=%.1f".format(
                    perfCount * 1e9 / elapsed,
                    perfSum[0] / 1e6 / perfCount, perfSum[1] / 1e6 / perfCount, perfSum[2] / 1e6 / perfCount,
                ),
            )
            perfStart = now
            perfCount = 0
            perfSum.fill(0)
        }
    }

    /** ViewPort 크롭 + 회전 + (전면) 좌우반전 + 축소를 한 번에 적용 → 미리보기 출력과 같은 구도 */
    private fun uprightSmall(image: ImageProxy): Bitmap {
        val full = image.toBitmap()
        val crop = image.cropRect.takeIf { !it.isEmpty && full.width >= it.right && full.height >= it.bottom }
            ?: Rect(0, 0, full.width, full.height)
        val scale = STREAM_SHORT_SIDE.toFloat() / minOf(crop.width(), crop.height())
        val matrix = Matrix().apply {
            postScale(scale, scale)
            postRotate(image.imageInfo.rotationDegrees.toFloat())
            if (mirror) postScale(-1f, 1f)
        }
        val out = Bitmap.createBitmap(full, crop.left, crop.top, crop.width(), crop.height(), matrix, true)
        if (out !== full) full.recycle()
        return out
    }

    /** 이미 회전/반전이 끝난 사진에서 인물 마스크를 만든다. 인물이 없으면 null. */
    suspend fun segmentPhoto(photo: Bitmap): PersonMask? {
        val scale = PHOTO_LONG_SIDE.toFloat() / maxOf(photo.width, photo.height)
        val small = if (scale < 1f) {
            Bitmap.createScaledBitmap(photo, (photo.width * scale).toInt(), (photo.height * scale).toInt(), true)
        } else {
            photo
        }
        return try {
            photoSegmenter.process(InputImage.fromBitmap(small, 0)).await().toPersonMask(small)
        } finally {
            if (small !== photo) small.recycle()
        }
    }

    fun close() {
        streamSegmenter.close()
        photoSegmenter.close()
    }

    /** @param guide 세그멘테이션 입력 영상 (경계 보정의 길잡이) */
    private fun SegmentationMask.toPersonMask(guide: Bitmap): PersonMask? {
        val w = width
        val h = height
        val n = w * h
        val floats = buffer.apply { rewind() }.asFloatBuffer()
        val p = FloatArray(n)
        var person = 0
        for (i in 0 until n) {
            val v = floats.get(i).coerceIn(0f, 1f)
            if (v > 0.5f) person++
            p[i] = v
        }
        // 화면의 아주 작은 부분만 잡히면 오검출로 보고 인물 없음 처리
        if (person < n * MIN_COVERAGE) return null

        val g = if (guide.width == w && guide.height == h) guide else Bitmap.createScaledBitmap(guide, w, h, true)
        val argb = IntArray(n)
        g.getPixels(argb, 0, w, 0, 0, w, h)
        if (g !== guide) g.recycle()
        val cr = FloatArray(n) { Color.red(argb[it]) / 255f }
        val cg = FloatArray(n) { Color.green(argb[it]) / 255f }
        val cb = FloatArray(n) { Color.blue(argb[it]) / 255f }

        val radius = (minOf(w, h) * GUIDE_RADIUS_RATIO).toInt().coerceAtLeast(2)
        // 짧은 변 128px 정도에서 계수를 구한다 (미리보기 256 → 1/2, 사진 683 → 1/5)
        val step = (minOf(w, h) / 128).coerceAtLeast(1)
        val q = fastGuidedFilter(cr, cg, cb, p, w, h, radius, GUIDE_EPS, step)

        // 바깥으로 넓히는 것은 원래 마스크 경계 근처(반경 안)까지만 허용한다
        // → 경계에서 먼 배경의 어두운 물체(책등 등)가 머리카락으로 잡히지 않는다.
        // 안쪽으로 줄이는 것은 거의 막지 않는다: 모델이 인물을 넉넉히 잡아 어깨 위 배경이
        // 딸려 들어온 곳을 색 비교로 걷어낼 수 있게, 확실한 인물 내부(평균 0.9 이상)만 고정한다.
        val near = boxFilter(p, w, h, radius)
        val bytes = ByteArray(n) { i ->
            // 이동합 누적 오차로 near가 0을 살짝 밑돌 수 있어 먼저 0..1로 자른다
            val m = near[i].coerceIn(0f, 1f)
            // 2배면 머리카락 옆 짙은 색 물체(파란 책등 등)까지 번져서 1.6배로 제한
            val upper = (m * 1.6f).coerceAtMost(1f)
            val lower = ((m - 0.9f) * 10f).coerceIn(0f, 1f)
            (q[i].coerceIn(lower, upper) * 255f + 0.5f).toInt().toByte()
        }
        return PersonMask(w, h, bytes)
    }

    /**
     * 컬러 가이드 필터 (He et al.). 마스크 [p]를 영상(r,g,b)의 윤곽에 맞춰 다듬는다:
     * 머리카락처럼 색 경계가 뚜렷한 곳은 그 경계를 따라가고, 평평한 곳은 부드럽게 퍼진다.
     * 밝기만 쓰면 검은 머리와 어두운 배경 물체를 구분하지 못해 색 3채널을 모두 쓴다.
     */
    private fun colorGuidedCoefficients(
        ir: FloatArray, ig: FloatArray, ib: FloatArray, p: FloatArray,
        w: Int, h: Int, r: Int, eps: Float,
    ): Array<FloatArray> {
        val n = w * h
        fun box(f: (Int) -> Float) = boxFilter(FloatArray(n) { f(it) }, w, h, r)
        val mr = boxFilter(ir, w, h, r)
        val mg = boxFilter(ig, w, h, r)
        val mb = boxFilter(ib, w, h, r)
        val mp = boxFilter(p, w, h, r)
        val mrp = box { ir[it] * p[it] }
        val mgp = box { ig[it] * p[it] }
        val mbp = box { ib[it] * p[it] }
        val mrr = box { ir[it] * ir[it] }
        val mrg = box { ir[it] * ig[it] }
        val mrb = box { ir[it] * ib[it] }
        val mgg = box { ig[it] * ig[it] }
        val mgb = box { ig[it] * ib[it] }
        val mbb = box { ib[it] * ib[it] }

        val ar = FloatArray(n)
        val ag = FloatArray(n)
        val ab = FloatArray(n)
        val bb = FloatArray(n)
        for (i in 0 until n) {
            // 공분산 행렬 Σ + εI 와 공분산 벡터
            val srr = mrr[i] - mr[i] * mr[i] + eps
            val srg = mrg[i] - mr[i] * mg[i]
            val srb = mrb[i] - mr[i] * mb[i]
            val sgg = mgg[i] - mg[i] * mg[i] + eps
            val sgb = mgb[i] - mg[i] * mb[i]
            val sbb = mbb[i] - mb[i] * mb[i] + eps
            val cr = mrp[i] - mr[i] * mp[i]
            val cg = mgp[i] - mg[i] * mp[i]
            val cb = mbp[i] - mb[i] * mp[i]
            // 대칭 3x3 역행렬 (여인수)
            val i00 = sgg * sbb - sgb * sgb
            val i01 = srb * sgb - srg * sbb
            val i02 = srg * sgb - srb * sgg
            val i11 = srr * sbb - srb * srb
            val i12 = srb * srg - srr * sgb
            val i22 = srr * sgg - srg * srg
            val det = srr * i00 + srg * i01 + srb * i02
            val inv = if (det > 1e-12f) 1f / det else 0f
            ar[i] = (i00 * cr + i01 * cg + i02 * cb) * inv
            ag[i] = (i01 * cr + i11 * cg + i12 * cb) * inv
            ab[i] = (i02 * cr + i12 * cg + i22 * cb) * inv
            bb[i] = mp[i] - ar[i] * mr[i] - ag[i] * mg[i] - ab[i] * mb[i]
        }
        // 평균낸 선형 계수 (a_r, a_g, a_b, b): q = a·I + b
        return arrayOf(
            boxFilter(ar, w, h, r), boxFilter(ag, w, h, r), boxFilter(ab, w, h, r), boxFilter(bb, w, h, r),
        )
    }

    /**
     * 빠른 가이드 필터 (He & Sun 2015): 영상과 마스크를 [s]배 줄여 계수를 구한 뒤
     * 계수만 원래 크기로 부드럽게 늘려 원본 영상에 적용한다. 경계 품질은 거의 같고 계산량은 약 s²분의 1.
     */
    private fun fastGuidedFilter(
        ir: FloatArray, ig: FloatArray, ib: FloatArray, p: FloatArray,
        w: Int, h: Int, r: Int, eps: Float, s: Int,
    ): FloatArray {
        val lw = (w + s - 1) / s
        val lh = (h + s - 1) / s
        val lr = downsample(ir, w, h, s, lw, lh)
        val lg = downsample(ig, w, h, s, lw, lh)
        val lb = downsample(ib, w, h, s, lw, lh)
        val lp = downsample(p, w, h, s, lw, lh)
        val (car, cag, cab, cb) = colorGuidedCoefficients(lr, lg, lb, lp, lw, lh, (r / s).coerceAtLeast(1), eps)
        val q = FloatArray(w * h)
        // 저해상도 계수를 쌍선형 보간으로 늘리며 바로 적용
        for (y in 0 until h) {
            val fy = ((y + 0.5f) / s - 0.5f).coerceIn(0f, (lh - 1).toFloat())
            val y0 = fy.toInt()
            val y1 = minOf(y0 + 1, lh - 1)
            val ty = fy - y0
            for (x in 0 until w) {
                val fx = ((x + 0.5f) / s - 0.5f).coerceIn(0f, (lw - 1).toFloat())
                val x0 = fx.toInt()
                val x1 = minOf(x0 + 1, lw - 1)
                val tx = fx - x0
                val i00 = y0 * lw + x0
                val i01 = y0 * lw + x1
                val i10 = y1 * lw + x0
                val i11 = y1 * lw + x1
                val w00 = (1 - tx) * (1 - ty)
                val w01 = tx * (1 - ty)
                val w10 = (1 - tx) * ty
                val w11 = tx * ty
                val i = y * w + x
                val ar = car[i00] * w00 + car[i01] * w01 + car[i10] * w10 + car[i11] * w11
                val ag = cag[i00] * w00 + cag[i01] * w01 + cag[i10] * w10 + cag[i11] * w11
                val ab = cab[i00] * w00 + cab[i01] * w01 + cab[i10] * w10 + cab[i11] * w11
                val b = cb[i00] * w00 + cb[i01] * w01 + cb[i10] * w10 + cb[i11] * w11
                q[i] = ar * ir[i] + ag * ig[i] + ab * ib[i] + b
            }
        }
        return q
    }

    /** s×s 칸 평균으로 줄이기 */
    private fun downsample(src: FloatArray, w: Int, h: Int, s: Int, lw: Int, lh: Int): FloatArray {
        val out = FloatArray(lw * lh)
        val cnt = IntArray(lw * lh)
        for (y in 0 until h) {
            val row = (y / s) * lw
            val srcRow = y * w
            for (x in 0 until w) {
                val j = row + x / s
                out[j] += src[srcRow + x]
                cnt[j]++
            }
        }
        for (j in out.indices) out[j] /= cnt[j]
        return out
    }

    /** 반경 r 평균 필터 (가로→세로 이동합, 가장자리는 늘려 채움) */
    private fun boxFilter(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        val inv = 1f / (2 * r + 1)
        for (y in 0 until h) {
            val row = y * w
            var sum = 0f
            for (i in -r..r) sum += src[row + i.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[row + x] = sum * inv
                sum += src[row + (x + r + 1).coerceAtMost(w - 1)] - src[row + (x - r).coerceAtLeast(0)]
            }
        }
        for (x in 0 until w) {
            var sum = 0f
            for (i in -r..r) sum += tmp[i.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                out[y * w + x] = sum * inv
                sum += tmp[(y + r + 1).coerceAtMost(h - 1) * w + x] - tmp[(y - r).coerceAtLeast(0) * w + x]
            }
        }
        return out
    }

    private companion object {
        const val TAG = "PersonSegmenter"
        /** 미리보기용 (사진은 따로 고해상도로 다시 분리하므로 작게 해서 발열을 줄인다) */
        const val STREAM_SHORT_SIDE = 192
        const val PHOTO_LONG_SIDE = 1024
        const val MIN_COVERAGE = 0.015f
        /** 짧은 변 대비 가이드 필터 반경 */
        const val GUIDE_RADIUS_RATIO = 0.012f
        /** 작을수록 영상 윤곽을 더 강하게 따라감 */
        const val GUIDE_EPS = 0.002f
    }
}
