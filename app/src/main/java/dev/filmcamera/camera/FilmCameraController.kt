package dev.filmcamera.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.Rational
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.MeteringPoint
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import dev.filmcamera.film.DateStamp
import dev.filmcamera.film.FilmEffects
import dev.filmcamera.film.FilmPreset
import dev.filmcamera.gl.FilmImageRenderer
import dev.filmcamera.gl.FilmSurfaceProcessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random

/** bind 결과로 UI에 알려줄 카메라 능력 정보 */
data class CameraCapabilities(
    val minZoom: Float,
    val maxZoom: Float,
    val zoomPresets: List<ZoomPreset>,
)

/**
 * CameraX 래퍼.
 * - 미리보기: [FilmSurfaceProcessor]를 CameraEffect로 붙여 실시간 필름 셰이더 적용
 * - 사진: 전체 해상도 JPEG를 메모리로 받아 [FilmImageRenderer]로 같은 셰이더 적용 후 저장
 * Preview와 ImageCapture는 같은 [ViewPort]를 공유하므로 화면비 구도가 일치한다.
 */
class FilmCameraController(context: Context, initialFilm: FilmPreset) {

    private val appContext = context.applicationContext
    private val mainExecutor = ContextCompat.getMainExecutor(appContext)
    private val media = MediaRepository(appContext)
    private val previewProcessor = FilmSurfaceProcessor(initialFilm)
    private val photoRenderer = FilmImageRenderer()

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var targetRotation: Int = Surface.ROTATION_0

    /** 다음 사진의 빛샘/먼지 위치. 미리보기에도 같은 값을 보내 결과를 맞춘다. */
    private var leakSeed: Float = Random.nextFloat().also { previewProcessor.setLeakSeed(it) }

    fun setFilm(film: FilmPreset) {
        previewProcessor.setFilm(film)
    }

    fun setEffects(effects: FilmEffects) {
        previewProcessor.setEffects(effects)
    }

    suspend fun bind(
        owner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        facing: LensFacing,
        aspect: AspectRatioOption,
    ): CameraCapabilities {
        val provider = provider ?: awaitProvider().also { provider = it }

        val ratioStrategy = if (aspect == AspectRatioOption.R16_9) {
            AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        } else {
            // 3:2, 1:1은 4:3 센서 출력에서 ViewPort로 잘라낸다
            AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        }

        val preview = Preview.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder().setAspectRatioStrategy(ratioStrategy).build()
            )
            .build()
            .also { it.setSurfaceProvider(surfaceProvider) }

        val capture = ImageCapture.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(ratioStrategy)
                    .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                    .build()
            )
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setFlashMode(ImageCapture.FLASH_MODE_OFF)
            // 필름 처리 후 다시 압축하므로 원본은 최고 품질로 받는다
            .setJpegQuality(100)
            .setTargetRotation(targetRotation)
            .build()

        // 세로 고정 화면 기준 비율(가로:세로 = h:w)
        val viewPort = ViewPort.Builder(Rational(aspect.h, aspect.w), Surface.ROTATION_0)
            .setScaleType(ViewPort.FILL_CENTER)
            .build()

        val group = UseCaseGroup.Builder()
            .setViewPort(viewPort)
            .addUseCase(preview)
            .addUseCase(capture)
            .addEffect(previewProcessor.effect)
            .build()

        val selector = when (facing) {
            LensFacing.BACK -> CameraSelector.DEFAULT_BACK_CAMERA
            LensFacing.FRONT -> CameraSelector.DEFAULT_FRONT_CAMERA
        }

        provider.unbindAll()
        val cam = provider.bindToLifecycle(owner, selector, group)
        camera = cam
        imageCapture = capture

        val zoomState = cam.cameraInfo.zoomState.value
        val minZoom = zoomState?.minZoomRatio ?: 1f
        val maxZoom = zoomState?.maxZoomRatio ?: 1f
        val presets = if (facing == LensFacing.FRONT) {
            emptyList()
        } else {
            ZoomPreset.entries.filter { it.ratio >= minZoom - 0.05f && it.ratio <= maxZoom }
        }
        return CameraCapabilities(minZoom, maxZoom, presets)
    }

    fun setZoom(ratio: Float) {
        val cam = camera ?: return
        val state = cam.cameraInfo.zoomState.value
        val clamped = if (state != null) {
            ratio.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        } else {
            ratio
        }
        cam.cameraControl.setZoomRatio(clamped)
    }

    fun focusAt(point: MeteringPoint) {
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE,
        ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
        camera?.cameraControl?.startFocusAndMetering(action)
    }

    /** 기기를 돌려 잡았을 때 저장 사진의 방향을 맞춘다 (화면은 세로 고정). */
    fun setTargetRotation(rotation: Int) {
        if (rotation == targetRotation) return
        targetRotation = rotation
        imageCapture?.targetRotation = rotation
    }

    /**
     * 촬영 → 자르기/회전/좌우반전 → 필름 셰이더 → JPEG 저장.
     * [onCaptured]는 센서 촬영이 끝난 직후(처리 전) 메인 스레드에서 호출된다.
     */
    suspend fun takePhoto(
        facing: LensFacing,
        film: FilmPreset,
        effects: FilmEffects,
        onCaptured: () -> Unit = {},
    ): Uri {
        val capture = imageCapture ?: error("카메라가 아직 준비되지 않았습니다")
        val seed = leakSeed
        val image = captureImage(capture)
        // 다음 컷은 빛샘 위치가 달라지도록 미리보기 시드를 바꾼다
        leakSeed = Random.nextFloat().also { previewProcessor.setLeakSeed(it) }
        onCaptured()

        val (oriented, exif) = withContext(Dispatchers.Default) {
            image.use { prepare(it, mirror = facing == LensFacing.FRONT) }
        }
        val rendered = photoRenderer.render(oriented, film, effects, seed)
        if (effects.dateStamp) {
            withContext(Dispatchers.Default) { DateStamp.draw(rendered) }
        }
        return try {
            // EXIF UserComment는 ASCII가 안전하므로 영문 enum 이름을 기록
            media.saveJpeg(rendered, exif, film.name)
        } finally {
            rendered.recycle()
        }
    }

    fun release() {
        provider?.unbindAll()
        previewProcessor.release()
        photoRenderer.release()
    }

    private suspend fun captureImage(capture: ImageCapture): ImageProxy =
        suspendCancellableCoroutine { cont ->
            capture.takePicture(mainExecutor, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    if (cont.isActive) cont.resume(image) else image.close()
                }

                override fun onError(exception: ImageCaptureException) {
                    cont.resumeWithException(exception)
                }
            })
        }

    /** ViewPort 크롭, 회전, (전면) 좌우반전을 픽셀에 적용하고 원본 EXIF 중 남길 값을 뽑는다. */
    private fun prepare(image: ImageProxy, mirror: Boolean): Pair<Bitmap, Map<String, String>> {
        val exif = if (image.format == ImageFormat.JPEG) readExif(image) else emptyMap()
        val decoded = image.toBitmap()
        val crop = image.cropRect.takeIf { !it.isEmpty } ?: android.graphics.Rect(0, 0, decoded.width, decoded.height)
        val matrix = Matrix().apply {
            postRotate(image.imageInfo.rotationDegrees.toFloat())
            if (mirror) postScale(-1f, 1f)
        }
        val left = crop.left.coerceIn(0, decoded.width - 1)
        val top = crop.top.coerceIn(0, decoded.height - 1)
        val width = crop.width().coerceIn(1, decoded.width - left)
        val height = crop.height().coerceIn(1, decoded.height - top)
        val oriented = Bitmap.createBitmap(decoded, left, top, width, height, matrix, true)
        if (oriented !== decoded) decoded.recycle()
        return oriented to exif
    }

    private fun readExif(image: ImageProxy): Map<String, String> {
        val buffer = image.planes[0].buffer.duplicate().apply { rewind() }
        val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
        val exif = runCatching { ExifInterface(ByteArrayInputStream(bytes)) }.getOrNull() ?: return emptyMap()
        return KEPT_EXIF_TAGS.mapNotNull { tag -> exif.getAttribute(tag)?.let { tag to it } }.toMap()
    }

    private suspend fun awaitProvider(): ProcessCameraProvider =
        suspendCancellableCoroutine { cont ->
            val future = ProcessCameraProvider.getInstance(appContext)
            future.addListener({
                try {
                    cont.resume(future.get())
                } catch (e: Exception) {
                    cont.resumeWithException(e)
                }
            }, mainExecutor)
        }

    private companion object {
        val KEPT_EXIF_TAGS = listOf(
            ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_OFFSET_TIME,
            ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
            ExifInterface.TAG_SUBSEC_TIME,
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_MAKE,
            ExifInterface.TAG_MODEL,
            ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_APERTURE_VALUE,
            ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
            @Suppress("DEPRECATION") ExifInterface.TAG_ISO_SPEED_RATINGS,
            ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
            ExifInterface.TAG_WHITE_BALANCE,
            ExifInterface.TAG_FLASH,
            ExifInterface.TAG_METERING_MODE,
        )
    }
}
