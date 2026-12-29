package dev.filmcamera.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.provider.MediaStore
import android.util.Log
import androidx.camera.core.AspectRatio
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import android.util.Size
import androidx.camera.core.ImageAnalysis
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
    private val segmenter = PersonSegmenter()
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var imageAnalysis: ImageAnalysis? = null

    /** 인물 모드에서 화면에 인물이 잡혔는지 (바뀔 때만, 메인 스레드) */
    var onPersonDetected: (Boolean) -> Unit = {}
    private var personDetected: Boolean? = null

    init {
        segmenter.onMask = { mask ->
            // 모드를 바꾼 직후 늦게 도착한 마스크는 버린다
            if (imageAnalysis != null) {
                previewProcessor.setPersonMask(mask)
                val found = mask != null
                mainExecutor.execute {
                    if (imageAnalysis != null && personDetected != found) {
                        personDetected = found
                        onPersonDetected(found)
                    }
                }
            }
        }
    }

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var targetRotation: Int = Surface.ROTATION_0

    /** 다음 사진의 빛샘/먼지 위치. 미리보기에도 같은 값을 보내 결과를 맞춘다. */
    private var leakSeed: Float = Random.nextFloat().also { previewProcessor.setLeakSeed(it) }

    fun setFilm(film: FilmPreset) {
        previewProcessor.setFilm(film)
    }

    private var effects = FilmEffects()
    private var mode = CaptureMode.PHOTO

    fun setEffects(effects: FilmEffects) {
        this.effects = effects
        previewProcessor.setEffects(effects)
        updateVideoStamp()
    }

    /**
     * 동영상 날짜 스탬프 회전값을 계산해 프로세서에 보낸다.
     * 실측(S24 전면): 버퍼는 항상 1920x1080이고 재생 회전값은 ROTATION_0 → 270, ROTATION_90 → 0으로
     * CameraInfo.getSensorRotationDegrees(targetRotation)과 같다 (CameraX가 MP4 회전 메타데이터에 쓰는 값).
     */
    private fun updateVideoStamp() {
        if (recording != null) return // 녹화 중에는 시작 시점 방향 유지
        val cam = camera
        if (mode != CaptureMode.VIDEO || !effects.dateStamp || cam == null) {
            previewProcessor.setVideoStamp(null)
            return
        }
        previewProcessor.setVideoStamp(cam.cameraInfo.getSensorRotationDegrees(targetRotation))
    }

    /**
     * @param mode PHOTO면 Preview+ImageCapture, VIDEO면 Preview+VideoCapture(16:9 고정)를 묶는다.
     */
    suspend fun bind(
        owner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        facing: LensFacing,
        requestedAspect: AspectRatioOption,
        mode: CaptureMode = CaptureMode.PHOTO,
    ): CameraCapabilities {
        val provider = provider ?: awaitProvider().also { provider = it }
        val aspect = if (mode == CaptureMode.VIDEO) AspectRatioOption.R16_9 else requestedAspect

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

        // 세로 고정 화면 기준 비율(가로:세로 = h:w)
        val viewPort = ViewPort.Builder(Rational(aspect.h, aspect.w), Surface.ROTATION_0)
            .setScaleType(ViewPort.FILL_CENTER)
            .build()

        val groupBuilder = UseCaseGroup.Builder().setViewPort(viewPort).addUseCase(preview)
        var capture: ImageCapture? = null
        var video: VideoCapture<Recorder>? = null
        var analysis: ImageAnalysis? = null
        if (mode.isStill) {
            capture = ImageCapture.Builder()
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
            groupBuilder.addUseCase(capture).addEffect(previewProcessor.effect)
            if (mode == CaptureMode.PORTRAIT) {
                // 인물 분리용 작은 프레임. 같은 ViewPort라 크롭 영역이 미리보기와 일치한다.
                analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(ratioStrategy)
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(640, 480),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                                )
                            )
                            .build()
                    )
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { it.setAnalyzer(analysisExecutor, segmenter.analyzer) }
                groupBuilder.addUseCase(analysis)
            }
        } else {
            val recorder = Recorder.Builder()
                .setQualitySelector(
                    QualitySelector.from(Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.HD))
                )
                .setAspectRatio(AspectRatio.RATIO_16_9)
                .build()
            video = VideoCapture.Builder(recorder)
                .setTargetRotation(targetRotation)
                .build()
            groupBuilder.addUseCase(video).addEffect(previewProcessor.videoEffect)
        }
        val group = groupBuilder.build()

        val selector = when (facing) {
            LensFacing.BACK -> CameraSelector.DEFAULT_BACK_CAMERA
            LensFacing.FRONT -> CameraSelector.DEFAULT_FRONT_CAMERA
        }

        provider.unbindAll()
        imageAnalysis = null
        previewProcessor.setPersonMask(null)
        personDetected = null
        segmenter.mirror = facing == LensFacing.FRONT
        val cam = provider.bindToLifecycle(owner, selector, group)
        camera = cam
        imageCapture = capture
        videoCapture = video
        imageAnalysis = analysis
        this.mode = mode
        updateVideoStamp()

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
        // 녹화 중에는 방향을 바꾸지 않는다 (영상 방향은 녹화 시작 시점 기준)
        if (recording == null) videoCapture?.targetRotation = rotation
        updateVideoStamp()
    }

    val isRecording: Boolean get() = recording != null

    /**
     * 필름 효과가 들어간 영상을 DCIM/FilmCamera에 MP4로 녹화한다.
     * @param withAudio RECORD_AUDIO 권한이 있을 때만 true로 넘긴다
     * @param onDuration 녹화 경과 시간(나노초), 메인 스레드
     * @param onFinished 저장된 Uri 또는 실패 시 예외, 메인 스레드
     */
    @SuppressLint("MissingPermission")
    fun startRecording(
        withAudio: Boolean,
        onDuration: (Long) -> Unit,
        onFinished: (Result<Uri>) -> Unit,
    ) {
        val video = videoCapture ?: run {
            onFinished(Result.failure(IllegalStateException("동영상 모드가 아닙니다")))
            return
        }
        if (recording != null) return
        val name = "FC_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, MediaRepository.RELATIVE_PATH)
        }
        val output = MediaStoreOutputOptions.Builder(
            appContext.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        ).setContentValues(values).build()

        var pending = video.output.prepareRecording(appContext, output)
        if (withAudio) pending = pending.withAudioEnabled()
        recording = pending.start(mainExecutor) { event ->
            when (event) {
                is VideoRecordEvent.Status -> onDuration(event.recordingStats.recordedDurationNanos)
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    videoCapture?.targetRotation = targetRotation
                    updateVideoStamp()
                    if (event.hasError() && event.error != VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED) {
                        onFinished(Result.failure(IllegalStateException("녹화 실패 (코드 ${event.error})", event.cause)))
                    } else {
                        val uri = event.outputResults.outputUri
                        logVideoInfo(uri)
                        onFinished(Result.success(uri))
                    }
                }
                else -> Unit
            }
        }
    }

    fun stopRecording() {
        recording?.stop()
    }

    /** 영상 방향 확인용 로그 (날짜 스탬프 위치를 정하기 위한 보정 데이터) */
    private fun logVideoInfo(uri: Uri) {
        runCatching {
            MediaMetadataRetriever().use { r ->
                r.setDataSource(appContext, uri)
                Log.i(
                    TAG,
                    "video saved w=${r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)} " +
                        "h=${r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)} " +
                        "rotation=${r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)} " +
                        "targetRotation=$targetRotation " +
                        "sensorRotation=${camera?.cameraInfo?.getSensorRotationDegrees(targetRotation)} " +
                        "lens=${camera?.cameraInfo?.lensFacing}",
                )
            }
        }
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
        val tStart = System.nanoTime()
        val image = captureImage(capture)
        val tCaptured = System.nanoTime()
        // 다음 컷은 빛샘 위치가 달라지도록 미리보기 시드를 바꾼다
        leakSeed = Random.nextFloat().also { previewProcessor.setLeakSeed(it) }
        onCaptured()

        val (oriented, exif) = withContext(Dispatchers.Default) {
            image.use { prepare(it, mirror = facing == LensFacing.FRONT) }
        }
        val tPrepared = System.nanoTime()
        // 인물 모드: 결과 사진 자체에서 다시 분리해야 경계가 정확하다 (미리보기 마스크는 저해상도·지연)
        val mask = if (mode == CaptureMode.PORTRAIT) {
            runCatching { withContext(Dispatchers.Default) { segmenter.segmentPhoto(oriented) } }
                .onFailure { Log.w(TAG, "photo segmentation failed", it) }
                .getOrNull()
        } else {
            null
        }
        val tMasked = System.nanoTime()
        val size = "${oriented.width}x${oriented.height}"
        val rendered = photoRenderer.render(oriented, film, effects, seed, mask)
        if (effects.dateStamp) {
            withContext(Dispatchers.Default) { DateStamp.draw(rendered) }
        }
        val tRendered = System.nanoTime()
        return try {
            // EXIF UserComment는 ASCII가 안전하므로 영문 enum 이름을 기록
            media.saveJpeg(rendered, exif, film.name)
        } finally {
            rendered.recycle()
            val ms = { a: Long, b: Long -> (b - a) / 1_000_000 }
            Log.i(
                "Perf",
                "photo $size mode=$mode capture=${ms(tStart, tCaptured)} prepare=${ms(tCaptured, tPrepared)} " +
                    "mask=${ms(tPrepared, tMasked)} render=${ms(tMasked, tRendered)} " +
                    "save=${ms(tRendered, System.nanoTime())} total=${ms(tStart, System.nanoTime())}ms",
            )
        }
    }

    fun release() {
        recording?.stop()
        recording = null
        provider?.unbindAll()
        imageAnalysis = null
        analysisExecutor.shutdown()
        segmenter.close()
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
        const val TAG = "FilmCameraController"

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
