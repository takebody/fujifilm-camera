package dev.filmcamera.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.widget.Toast
import androidx.camera.view.PreviewView
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.filmcamera.camera.CameraCapabilities
import dev.filmcamera.camera.FilmCameraController
import dev.filmcamera.camera.LensFacing
import dev.filmcamera.camera.MediaRepository
import dev.filmcamera.data.CameraSettings
import dev.filmcamera.data.SettingsRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private val Accent = Color(0xFFE8A33D)

@SuppressLint("ClickableViewAccessibility")
@Composable
fun CameraScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val controller = remember { FilmCameraController(context) }
    val media = remember { MediaRepository(context.contentResolver) }
    val settingsRepo = remember { SettingsRepository(context.applicationContext) }

    var settings by remember { mutableStateOf<CameraSettings?>(null) }
    var caps by remember { mutableStateOf<CameraCapabilities?>(null) }
    var lastUri by remember { mutableStateOf<Uri?>(null) }
    var thumbnail by remember { mutableStateOf<Bitmap?>(null) }
    var capturing by remember { mutableStateOf(false) }
    val focusState = remember { mutableStateOf<Offset?>(null) }
    var focusPoint by focusState
    val shutterFlash = remember { Animatable(0f) }

    // 기기를 돌려 잡으면 글자/아이콘을 바로 세워 보이도록 돌리는 각도 (누적값이라 항상 짧은 방향으로 회전)
    var uiTargetAngle by remember { mutableFloatStateOf(0f) }
    val uiAngle by animateFloatAsState(uiTargetAngle, tween(250), label = "uiAngle")

    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            // TextureView 기반: Compose에서 화면비 전환 시 잘림/애니메이션이 자연스럽다
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            setOnTouchListener { v, e ->
                if (e.action == MotionEvent.ACTION_UP) {
                    controller.focusAt(meteringPointFactory.createPoint(e.x, e.y))
                    focusState.value = Offset(e.x, e.y)
                    v.performClick()
                }
                true
            }
        }
    }

    // 초기 로드: 마지막 설정 + 최근 사진
    LaunchedEffect(Unit) {
        settings = settingsRepo.load()
        lastUri = media.latestPhoto()
        thumbnail = lastUri?.let { media.thumbnail(it) }
    }

    val current = settings
    if (current != null) {
        // 렌즈 방향/화면비가 바뀌면 카메라 재바인딩
        LaunchedEffect(current.facing, current.aspect) {
            try {
                caps = controller.bind(
                    lifecycleOwner, previewView.surfaceProvider, current.facing, current.aspect,
                )
                controller.setZoom(if (current.facing == LensFacing.BACK) current.zoom else 1f)
            } catch (e: Exception) {
                Toast.makeText(context, "카메라를 열 수 없습니다: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        LaunchedEffect(current) { settingsRepo.save(current) }
    }

    // 화면은 세로 고정이지만 기기를 돌려 찍으면 저장 사진 방향을 맞춘다
    DisposableEffect(Unit) {
        val listener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                // 기기 방향을 0/90/180/270으로 끊는다 (90 = 기기 왼쪽이 위)
                val bucket = when (orientation) {
                    in 45 until 135 -> 90
                    in 135 until 225 -> 180
                    in 225 until 315 -> 270
                    else -> 0
                }
                val rotation = when (bucket) {
                    90 -> Surface.ROTATION_270
                    180 -> Surface.ROTATION_180
                    270 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                controller.setTargetRotation(rotation)

                // 화면은 세로 고정이므로 UI는 기기 회전의 반대 방향으로 돌린다
                val desired = -bucket.toFloat()
                var delta = (desired - uiTargetAngle) % 360f
                if (delta > 180f) delta -= 360f
                if (delta < -180f) delta += 360f
                if (delta != 0f) uiTargetAngle += delta
            }
        }
        listener.enable()
        onDispose { listener.disable() }
    }

    LaunchedEffect(focusPoint) {
        if (focusPoint != null) {
            delay(1200)
            focusPoint = null
        }
    }

    fun shoot() {
        val s = settings ?: return
        if (capturing) return
        capturing = true
        previewView.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        scope.launch {
            shutterFlash.snapTo(0.85f)
            shutterFlash.animateTo(0f, tween(220))
        }
        scope.launch {
            try {
                val uri = controller.takePhoto(s.facing)
                lastUri = uri
                thumbnail = media.thumbnail(uri)
            } catch (e: Exception) {
                Toast.makeText(context, "촬영 실패: ${e.message}", Toast.LENGTH_SHORT).show()
            } finally {
                capturing = false
            }
        }
    }

    fun openGallery() {
        val uri = lastUri ?: return
        try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "image/jpeg")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "갤러리 앱을 찾을 수 없습니다", Toast.LENGTH_SHORT).show()
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            // 상단: 화면비
            Row(
                modifier = Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                current?.let { s ->
                    TextChip(
                        text = s.aspect.label,
                        selected = false,
                        rotation = uiAngle,
                        onClick = { settings = s.copy(aspect = s.aspect.next()) },
                    )
                }
            }

            // 뷰파인더
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                val ratio = current?.aspect?.portraitWidthOverHeight ?: (2f / 3f)
                Box(Modifier.aspectRatio(ratio)) {
                    AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
                    focusPoint?.let { FocusRing(it) }
                    Box(
                        Modifier.fillMaxSize().alpha(shutterFlash.value).background(Color.Black)
                    )
                }
            }

            // 렌즈 프리셋
            Row(
                modifier = Modifier.fillMaxWidth().height(56.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val s = current
                val presets = caps?.zoomPresets.orEmpty()
                if (s != null && s.facing == LensFacing.BACK) {
                    val active = presets.minByOrNull { abs(it.ratio - s.zoom) }
                    presets.forEach { preset ->
                        val selected = preset == active
                        TextChip(
                            text = if (selected) "${preset.label}x" else preset.label,
                            selected = selected,
                            rotation = uiAngle,
                            onClick = {
                                settings = s.copy(zoom = preset.ratio)
                                controller.setZoom(preset.ratio)
                            },
                            modifier = Modifier.padding(horizontal = 6.dp),
                        )
                    }
                }
            }

            // 하단: 썸네일 / 셔터 / 전후면 전환
            Row(
                modifier = Modifier.fillMaxWidth().height(128.dp).padding(horizontal = 32.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Thumbnail(thumbnail, rotation = uiAngle, onClick = ::openGallery)
                ShutterButton(enabled = !capturing, onClick = ::shoot)
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(Color(0x33FFFFFF))
                        .clickable {
                            settings?.let { s ->
                                settings = s.copy(
                                    facing = if (s.facing == LensFacing.BACK) LensFacing.FRONT
                                    else LensFacing.BACK
                                )
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Cameraswitch,
                        contentDescription = "카메라 전환",
                        tint = Color.White,
                        modifier = Modifier.rotate(uiAngle),
                    )
                }
            }
        }
    }
}

@Composable
private fun FocusRing(point: Offset) {
    val sizeDp = 72.dp
    val half = with(LocalDensity.current) { (sizeDp / 2).toPx() }
    Box(
        Modifier
            .offset { IntOffset((point.x - half).roundToInt(), (point.y - half).roundToInt()) }
            .size(sizeDp)
            .border(1.5.dp, Accent, RoundedCornerShape(4.dp))
    )
}

@Composable
private fun TextChip(
    text: String,
    selected: Boolean,
    rotation: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // 원형이라 가로/세로 어느 방향으로 돌려도 모양이 같다. 선택된 버튼은 크고 채워진 색으로 구분
    val size by animateDpAsState(if (selected) 46.dp else 38.dp, label = "chipSize")
    val background by animateColorAsState(
        if (selected) Accent else Color(0x33FFFFFF), label = "chipBg",
    )
    Box(
        modifier = modifier.size(46.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(background)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = text,
                color = if (selected) Color.Black else Color.White,
                fontSize = if (selected) 13.sp else 12.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                modifier = Modifier.rotate(rotation),
            )
        }
    }
}

@Composable
private fun ShutterButton(enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(78.dp)
            .border(3.dp, Color.White, CircleShape)
            .padding(7.dp)
            .clip(CircleShape)
            .background(if (enabled) Color.White else Color.Gray)
            .clickable(enabled = enabled, onClick = onClick),
    )
}

@Composable
private fun Thumbnail(bitmap: Bitmap?, rotation: Float, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(56.dp)
            .rotate(rotation)
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0x33FFFFFF))
            .clickable(enabled = bitmap != null, onClick = onClick),
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = "최근 사진",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
