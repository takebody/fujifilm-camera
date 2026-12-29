package dev.filmcamera.camera

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.util.Rational
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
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
import kotlinx.coroutines.suspendCancellableCoroutine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** bind 결과로 UI에 알려줄 카메라 능력 정보 */
data class CameraCapabilities(
    val minZoom: Float,
    val maxZoom: Float,
    val zoomPresets: List<ZoomPreset>,
)

/**
 * CameraX 래퍼. Preview + ImageCapture를 하나의 [UseCaseGroup]으로 묶고
 * [ViewPort]로 화면비를 자르기 때문에 뷰파인더와 저장 결과의 구도가 같다.
 *
 * M2에서는 이 UseCaseGroup에 CameraEffect(GL 필름 셰이더)를 추가한다.
 */
class FilmCameraController(private val context: Context) {

    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var targetRotation: Int = Surface.ROTATION_0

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
            .setJpegQuality(95)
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

    /** JPEG를 DCIM/FilmCamera에 저장하고 MediaStore Uri를 반환한다. */
    suspend fun takePhoto(facing: LensFacing): Uri {
        val capture = imageCapture ?: error("카메라가 아직 준비되지 않았습니다")
        val name = "FC_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, MediaRepository.RELATIVE_PATH)
        }
        val metadata = ImageCapture.Metadata().apply {
            // 전면 카메라는 미리보기처럼 좌우 반전된 결과로 저장
            isReversedHorizontal = facing == LensFacing.FRONT
        }
        val options = ImageCapture.OutputFileOptions.Builder(
            context.contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            values,
        ).setMetadata(metadata).build()

        return suspendCancellableCoroutine { cont ->
            capture.takePicture(options, mainExecutor, object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    val uri = output.savedUri
                    if (uri != null) cont.resume(uri)
                    else cont.resumeWithException(IllegalStateException("저장된 Uri가 없습니다"))
                }

                override fun onError(exception: ImageCaptureException) {
                    cont.resumeWithException(exception)
                }
            })
        }
    }

    private suspend fun awaitProvider(): ProcessCameraProvider =
        suspendCancellableCoroutine { cont ->
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                try {
                    cont.resume(future.get())
                } catch (e: Exception) {
                    cont.resumeWithException(e)
                }
            }, mainExecutor)
        }
}
