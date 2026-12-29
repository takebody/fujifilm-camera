package dev.filmcamera.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.filmcamera.camera.AspectRatioOption
import dev.filmcamera.camera.CameraCapabilities
import dev.filmcamera.camera.CaptureMode
import dev.filmcamera.camera.FilmCameraController
import dev.filmcamera.camera.LensFacing
import dev.filmcamera.camera.MediaRepository
import dev.filmcamera.data.CameraSettings
import dev.filmcamera.film.DateStamp
import dev.filmcamera.film.FilmEffects
import dev.filmcamera.film.FilmPreset
import dev.filmcamera.data.SettingsRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

// 필름 카메라 바디 느낌의 팔레트: 따뜻한 먹색 바탕 + 아이보리 글자 + 호박색 강조
private val Accent = Color(0xFFE8A33D)
private val Ink = Color(0xFF0E0D0C)
private val Panel = Color(0xFF1A1816)
private val Ivory = Color(0xFFF1EBDD)
private val IvoryMuted = Ivory.copy(alpha = 0.55f)
private val Hairline = Ivory.copy(alpha = 0.28f)

@SuppressLint("ClickableViewAccessibility")
@Composable
fun CameraScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val controller = remember { FilmCameraController(context, FilmPreset.CHROME) }
    DisposableEffect(Unit) { onDispose { controller.release() } }
    val feedback = remember { CameraFeedback(context) }
    val hostView = LocalView.current
    DisposableEffect(Unit) { onDispose { feedback.release() } }
    val media = remember { MediaRepository(context) }
    val settingsRepo = remember { SettingsRepository(context.applicationContext) }

    var settings by remember { mutableStateOf<CameraSettings?>(null) }
    var caps by remember { mutableStateOf<CameraCapabilities?>(null) }
    var lastUri by remember { mutableStateOf<Uri?>(null) }
    var thumbnail by remember { mutableStateOf<Bitmap?>(null) }
    var capturing by remember { mutableStateOf(false) }
    var processing by remember { mutableStateOf(false) }
    val focusState = remember { mutableStateOf<Offset?>(null) }
    var focusPoint by focusState
    val shutterFlash = remember { Animatable(0f) }
    var filmBanner by remember { mutableStateOf<FilmPreset?>(null) }
    var showEffects by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf(CaptureMode.PHOTO) }
    var recording by remember { mutableStateOf(false) }
    var recordedNanos by remember { mutableLongStateOf(0L) }
    var personFound by remember { mutableStateOf(false) }
    DisposableEffect(controller) {
        controller.onPersonDetected = { personFound = it }
        onDispose { controller.onPersonDetected = {} }
    }

    // 동영상 모드로 들어갈 때 마이크 권한을 요청 (거부하면 소리 없이 녹화)
    val audioPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (!it) Toast.makeText(context, "마이크 권한이 없어 소리 없이 녹화합니다", Toast.LENGTH_SHORT).show()
    }
    fun hasAudioPermission() = ContextCompat.checkSelfPermission(
        context, Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED

    fun switchMode(newMode: CaptureMode) {
        if (recording || capturing || newMode == mode) return
        feedback.tick(hostView)
        mode = newMode
        showEffects = false
        personFound = false
        if (newMode == CaptureMode.VIDEO && !hasAudioPermission()) {
            audioPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // 기기를 돌려 잡으면 글자/아이콘을 바로 세워 보이도록 돌리는 각도 (누적값이라 항상 짧은 방향으로 회전)
    var uiTargetAngle by remember { mutableFloatStateOf(0f) }
    val uiAngle by animateFloatAsState(uiTargetAngle, tween(250), label = "uiAngle")

    fun selectFilm(film: FilmPreset) {
        val s = settings ?: return
        if (s.film == film) return
        feedback.tick(hostView)
        settings = s.copy(film = film)
        filmBanner = film
    }

    // 미리보기에서 좌우 스와이프 → 필름 변경 (뷰 리스너에서 최신 상태를 쓰도록 rememberUpdatedState)
    val onSwipe by rememberUpdatedState { forward: Boolean ->
        settings?.film?.let { selectFilm(if (forward) it.next() else it.previous()) }
    }

    val swipeThresholdPx = with(LocalDensity.current) { 64.dp.toPx() }
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            // TextureView 기반: Compose에서 화면비 전환 시 잘림/애니메이션이 자연스럽다
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            var downX = 0f
            var downY = 0f
            setOnTouchListener { v, e ->
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.x
                        downY = e.y
                    }
                    MotionEvent.ACTION_UP -> {
                        val dx = e.x - downX
                        val dy = e.y - downY
                        if (abs(dx) > swipeThresholdPx && abs(dx) > abs(dy) * 1.5f) {
                            // 왼쪽으로 밀면 다음 필름
                            onSwipe(dx < 0)
                        } else {
                            controller.focusAt(meteringPointFactory.createPoint(e.x, e.y))
                            focusState.value = Offset(e.x, e.y)
                        }
                        v.performClick()
                    }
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
        // 렌즈 방향/화면비/모드가 바뀌면 카메라 재바인딩
        LaunchedEffect(current.facing, current.aspect, mode) {
            try {
                caps = controller.bind(
                    lifecycleOwner, previewView.surfaceProvider, current.facing, current.aspect, mode,
                )
                controller.setZoom(if (current.facing == LensFacing.BACK) current.zoom else 1f)
            } catch (e: Exception) {
                Toast.makeText(context, "카메라를 열 수 없습니다: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        // 필름/효과 변경은 재바인딩 없이 셰이더 값만 교체
        LaunchedEffect(current.film) { controller.setFilm(current.film) }
        LaunchedEffect(current.effects) { controller.setEffects(current.effects) }
        LaunchedEffect(current) { settingsRepo.save(current) }
    }

    LaunchedEffect(filmBanner) {
        if (filmBanner != null) {
            delay(1300)
            filmBanner = null
        }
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
        feedback.shutter(previewView)
        scope.launch {
            shutterFlash.snapTo(0.85f)
            shutterFlash.animateTo(0f, tween(220))
        }
        scope.launch {
            try {
                val uri = controller.takePhoto(s.facing, s.film, s.effects) { processing = true }
                lastUri = uri
                thumbnail = media.thumbnail(uri)
            } catch (e: Exception) {
                Toast.makeText(context, "촬영 실패: ${e.message}", Toast.LENGTH_SHORT).show()
            } finally {
                // 메모리 보호를 위해 처리·저장이 끝날 때까지 다음 촬영은 막는다
                processing = false
                capturing = false
            }
        }
    }

    fun toggleRecording() {
        if (recording) {
            feedback.recordStop(previewView)
            controller.stopRecording()
            return
        }
        feedback.recordStart(previewView)
        recordedNanos = 0L
        recording = true
        controller.startRecording(
            withAudio = hasAudioPermission(),
            onDuration = { recordedNanos = it },
            onFinished = { result ->
                recording = false
                result.onSuccess { uri ->
                    lastUri = uri
                    scope.launch { thumbnail = media.thumbnail(uri) }
                }.onFailure { e ->
                    Toast.makeText(context, e.message ?: "녹화 실패", Toast.LENGTH_SHORT).show()
                }
            },
        )
    }

    fun openGallery() {
        val uri = lastUri ?: return
        try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, context.contentResolver.getType(uri) ?: "image/jpeg")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "갤러리 앱을 찾을 수 없습니다", Toast.LENGTH_SHORT).show()
        }
    }

    Box(Modifier.fillMaxSize().background(Ink)) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            // 상단: 화면비 / 장전된 필름 / 효과
            Row(
                modifier = Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 18.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                current?.let { s ->
                    // 동영상은 16:9 고정이라 화면비 버튼은 사진 모드에서만 동작
                    TextChip(
                        text = if (mode == CaptureMode.VIDEO) "16:9" else s.aspect.label,
                        selected = false,
                        rotation = uiAngle,
                        onClick = {
                            if (mode.isStill) settings = s.copy(aspect = s.aspect.next())
                        },
                        modifier = Modifier.alpha(if (mode.isStill) 1f else 0.45f),
                    )
                    if (recording) {
                        RecordingTimer(recordedNanos, rotation = uiAngle)
                    } else if (deviceBucket(uiTargetAngle) == 0) {
                        // 필름 카메라 뒷면의 "필름 메모 홀더"처럼 지금 넣은 필름을 표시
                        // (가로로 들면 긴 글자가 옆 버튼과 겹쳐서 세로일 때만)
                        FilmMemo(s.film)
                    }
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(CircleShape)
                            .background(if (showEffects) Accent else Color.Transparent)
                            .border(1.dp, if (showEffects) Accent else Hairline, CircleShape)
                            .clickable { showEffects = !showEffects },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Filled.AutoAwesome,
                            contentDescription = "효과",
                            tint = if (showEffects) Ink else Ivory,
                            modifier = Modifier.size(20.dp).rotate(uiAngle),
                        )
                    }
                }
            }

            // 뷰파인더
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                val ratio = if (mode == CaptureMode.VIDEO) {
                    AspectRatioOption.R16_9.portraitWidthOverHeight
                } else {
                    current?.aspect?.portraitWidthOverHeight ?: (2f / 3f)
                }
                Box(Modifier.padding(horizontal = 6.dp).aspectRatio(ratio).clip(RoundedCornerShape(14.dp))) {
                    AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
                    focusPoint?.let { FocusRing(it) }
                    Box(
                        Modifier.fillMaxSize().alpha(shutterFlash.value).background(Color.Black)
                    )
                    // 동영상 모드는 GPU가 버퍼에 직접 새기므로 화면 오버레이는 사진 모드에서만
                    if (current?.effects?.dateStamp == true && mode.isStill) {
                        DateStampOverlay(deviceBucket = deviceBucket(uiTargetAngle))
                    }
                    if (mode == CaptureMode.PORTRAIT && !personFound) {
                        Text(
                            text = "인물을 찾고 있어요",
                            color = Color.White,
                            fontSize = 13.sp,
                            modifier = Modifier
                                .align(Alignment.Center)
                                .rotate(uiAngle)
                                .clip(RoundedCornerShape(50))
                                .background(Color(0x88000000))
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                        )
                    }
                    filmBanner?.let { film ->
                        FilmBanner(film, rotation = uiAngle, modifier = Modifier.align(Alignment.Center))
                    }
                    if (showEffects && current != null) {
                        // 바깥을 누르면 닫힘
                        Box(
                            Modifier.fillMaxSize().clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { showEffects = false }
                        )
                        EffectsPanel(
                            effects = current.effects,
                            rotation = uiAngle,
                            onChange = { settings = current.copy(effects = it) },
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }
                }
            }

            // 렌즈 프리셋: 작은 알약 모양 다이얼 (전면은 줌 없음 → 같은 높이만 비워 둠)
            Row(
                modifier = Modifier.fillMaxWidth().height(58.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val s = current
                val presets = caps?.zoomPresets.orEmpty()
                if (s != null && s.facing == LensFacing.BACK && presets.isNotEmpty()) {
                    val active = presets.minByOrNull { abs(it.ratio - s.zoom) }
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(Panel)
                            .padding(horizontal = 4.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        presets.forEach { preset ->
                            val selected = preset == active
                            TextChip(
                                text = if (selected) "${preset.label}x" else preset.label,
                                selected = selected,
                                rotation = uiAngle,
                                outlined = false,
                                onClick = {
                                    if (!selected) feedback.tick(hostView)
                                    settings = s.copy(zoom = preset.ratio)
                                    controller.setZoom(preset.ratio)
                                },
                                modifier = Modifier.padding(horizontal = 2.dp),
                            )
                        }
                    }
                }
            }

            // 카메라 바디: 필름 선택 · 셔터 · 모드를 한 판 위에
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                    .background(Panel)
                    .padding(top = 10.dp),
            ) {
            // 필름 선택
            Row(
                modifier = Modifier.fillMaxWidth().height(56.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                current?.let { s ->
                    FilmPreset.entries.forEach { film ->
                        TextChip(
                            text = film.code,
                            selected = film == s.film,
                            rotation = uiAngle,
                            onClick = { selectFilm(film) },
                            modifier = Modifier.padding(horizontal = 9.dp),
                        )
                    }
                }
            }

            // 하단: 썸네일 / 셔터 / 전후면 전환
            Row(
                modifier = Modifier.fillMaxWidth().height(120.dp).padding(horizontal = 32.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Thumbnail(thumbnail, rotation = uiAngle, busy = processing, onClick = ::openGallery)
                if (mode == CaptureMode.VIDEO) {
                    RecordButton(recording = recording, onClick = ::toggleRecording)
                } else {
                    ShutterButton(enabled = !capturing, portrait = mode == CaptureMode.PORTRAIT, onClick = ::shoot)
                }
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(CircleShape)
                        .border(1.dp, Hairline, CircleShape)
                        .alpha(if (recording) 0.4f else 1f)
                        .clickable(enabled = !recording) {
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
                        tint = Ivory,
                        modifier = Modifier.size(22.dp).rotate(uiAngle),
                    )
                }
            }

            // 사진 / 인물 / 동영상 모드
            Row(
                modifier = Modifier.fillMaxWidth().height(52.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ModeTab("사진", selected = mode == CaptureMode.PHOTO, enabled = !recording) {
                    switchMode(CaptureMode.PHOTO)
                }
                Spacer(Modifier.width(18.dp))
                ModeTab("인물", selected = mode == CaptureMode.PORTRAIT, enabled = !recording) {
                    switchMode(CaptureMode.PORTRAIT)
                }
                Spacer(Modifier.width(18.dp))
                ModeTab("동영상", selected = mode == CaptureMode.VIDEO, enabled = !recording) {
                    switchMode(CaptureMode.VIDEO)
                }
            }
            }
        }
    }
}

@Composable
private fun ModeTab(text: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    // 선택된 모드는 아이보리 굵은 글씨 + 아래 호박색 점
    val dotAlpha by animateFloatAsState(if (selected) 1f else 0f, label = "modeDot")
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = text,
            color = when {
                selected -> Ivory
                enabled -> IvoryMuted
                else -> Ivory.copy(alpha = 0.25f)
            },
            fontSize = 14.sp,
            letterSpacing = 1.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
        )
        Spacer(Modifier.height(4.dp))
        Box(Modifier.size(4.dp).alpha(dotAlpha).clip(CircleShape).background(Accent))
    }
}

/** 상단 가운데: 지금 넣은 필름 이름 (필름 카메라 뒷면 메모 홀더 느낌) */
@Composable
private fun FilmMemo(film: FilmPreset) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .border(1.dp, Hairline, RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(Accent))
        Spacer(Modifier.width(7.dp))
        Text(
            text = film.description,
            color = Ivory,
            fontSize = 12.sp,
            letterSpacing = 0.5.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun RecordButton(recording: Boolean, onClick: () -> Unit) {
    // 대기: 빨간 원, 녹화 중: 빨간 둥근 사각형(정지)
    val innerSize by animateDpAsState(if (recording) 30.dp else 62.dp, label = "recSize")
    val corner by animateDpAsState(if (recording) 6.dp else 31.dp, label = "recCorner")
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.92f else 1f, tween(90), label = "recPress")
    Box(
        modifier = Modifier
            .size(80.dp)
            .scale(scale)
            .border(2.5.dp, Ivory, CircleShape)
            .clip(CircleShape)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(innerSize)
                .clip(RoundedCornerShape(corner))
                .background(Color(0xFFD9442E))
        )
    }
}

@Composable
private fun RecordingTimer(nanos: Long, rotation: Float) {
    val totalSec = nanos / 1_000_000_000L
    val text = "%02d:%02d".format(totalSec / 60, totalSec % 60)
    Row(
        modifier = Modifier
            .rotate(rotation)
            .clip(RoundedCornerShape(6.dp))
            .background(Color(0xFFD9442E))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(Ivory))
        Spacer(Modifier.width(7.dp))
        Text(text, color = Ivory, fontSize = 13.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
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
    /** 알약 안에 들어갈 때는 테두리 없이 */
    outlined: Boolean = true,
) {
    // 원형이라 가로/세로 어느 방향으로 돌려도 모양이 같다. 선택된 버튼은 크고 채워진 색으로 구분
    val size by animateDpAsState(if (selected) 46.dp else 38.dp, label = "chipSize")
    val background by animateColorAsState(
        if (selected) Accent else Color.Transparent, label = "chipBg",
    )
    val borderColor = if (outlined && !selected) Hairline else Color.Transparent
    Box(
        modifier = modifier.size(46.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(background)
                .border(1.dp, borderColor, CircleShape)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = text,
                color = if (selected) Ink else Ivory,
                // 3글자 이상(예: "레트로")은 원 안에 들어가도록 조금 작게
                fontSize = when {
                    text.length >= 3 -> if (selected) 11.sp else 10.sp
                    selected -> 13.sp
                    else -> 12.sp
                },
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                modifier = Modifier.rotate(rotation),
            )
        }
    }
}

@Composable
private fun ShutterButton(enabled: Boolean, portrait: Boolean, onClick: () -> Unit) {
    // 기계식 셔터 릴리즈처럼 누르면 살짝 들어간다. 인물 모드는 가운데 호박색 점.
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.9f else 1f, tween(90), label = "shutterPress")
    val dot by animateDpAsState(if (portrait) 14.dp else 0.dp, label = "portraitDot")
    Box(
        modifier = Modifier
            .size(80.dp)
            .border(2.5.dp, Ivory, CircleShape)
            .padding(7.dp)
            .scale(scale)
            .clip(CircleShape)
            .background(if (enabled) Ivory else IvoryMuted)
            .border(1.dp, Ink.copy(alpha = 0.10f), CircleShape)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        // 버튼 면의 은은한 동심원 (금속 릴리즈 버튼 질감)
        Box(Modifier.size(40.dp).border(1.dp, Ink.copy(alpha = 0.08f), CircleShape))
        Box(Modifier.size(dot).clip(CircleShape).background(Accent))
    }
}

@Composable
private fun Thumbnail(bitmap: Bitmap?, rotation: Float, busy: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(54.dp)
            .rotate(rotation)
            .clip(RoundedCornerShape(12.dp))
            .background(Ink)
            .border(1.5.dp, Hairline, RoundedCornerShape(12.dp))
            .clickable(enabled = bitmap != null && !busy, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = "최근 사진",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (busy) {
            // 필름 처리·저장 중
            Box(Modifier.fillMaxSize().background(Color(0x88000000)))
            CircularProgressIndicator(
                color = Accent,
                strokeWidth = 2.dp,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

@Composable
private fun FilmBanner(film: FilmPreset, rotation: Float, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .rotate(rotation)
            .clip(RoundedCornerShape(14.dp))
            .background(Ink.copy(alpha = 0.78f))
            .border(1.dp, Hairline, RoundedCornerShape(14.dp))
            .padding(horizontal = 24.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(film.label, color = Accent, fontSize = 20.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
        Spacer(Modifier.height(2.dp))
        Text(film.description, color = Ivory, fontSize = 12.sp, letterSpacing = 0.5.sp)
    }
}

/** 누적 UI 각도에서 기기 방향(0/90/180/270)을 구한다. 90 = 기기 왼쪽이 위. */
private fun deviceBucket(uiAngle: Float): Int {
    val deg = ((-uiAngle % 360f) + 360f) % 360f
    return ((deg / 90f).roundToInt() % 4) * 90
}

/**
 * 미리보기 위 날짜 각인. 저장 사진에서는 사진을 바로 세웠을 때 오른쪽 아래에 찍히므로,
 * 기기 방향에 따라 미리보기에서 그 모서리를 찾아 같은 비율 크기로 보여준다.
 */
@Composable
private fun BoxScope.DateStampOverlay(deviceBucket: Int) {
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.matchParentSize()) {
        val shortPx = with(density) { minOf(maxWidth, maxHeight).toPx() }
        val fontSize = with(density) { (shortPx * DateStamp.TEXT_SIZE_RATIO).toSp() }
        val margin = with(density) { (shortPx * DateStamp.MARGIN_RATIO).toDp() }
        val alignment = when (deviceBucket) {
            90 -> Alignment.TopEnd
            180 -> Alignment.TopStart
            270 -> Alignment.BottomStart
            else -> Alignment.BottomEnd
        }
        val color = Color(DateStamp.COLOR)
        Text(
            text = DateStamp.text(),
            color = color.copy(alpha = 0.92f),
            fontSize = fontSize,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            style = TextStyle(shadow = Shadow(color, blurRadius = with(density) { fontSize.toPx() } * 0.35f)),
            maxLines = 1,
            modifier = Modifier
                .align(alignment)
                .padding(margin)
                .rotatedLayout(-deviceBucket.toFloat()),
        )
    }
}

/** 90°/270° 회전 시 가로·세로 크기를 바꿔 배치해 모서리 여백이 정확히 맞도록 한다. */
private fun Modifier.rotatedLayout(degrees: Float): Modifier = layout { measurable, _ ->
    val p = measurable.measure(Constraints())
    val quarter = ((degrees / 90f).roundToInt() % 2 != 0)
    val w = if (quarter) p.height else p.width
    val h = if (quarter) p.width else p.height
    layout(w, h) {
        p.placeWithLayer((w - p.width) / 2, (h - p.height) / 2) { rotationZ = degrees }
    }
}

@Composable
private fun EffectsPanel(
    effects: FilmEffects,
    rotation: Float,
    onChange: (FilmEffects) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .rotate(rotation)
            .width(268.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(Panel.copy(alpha = 0.96f))
            .border(1.dp, Hairline, RoundedCornerShape(20.dp))
            .padding(vertical = 10.dp),
    ) {
        Text(
            "효과",
            color = Accent,
            fontSize = 14.sp,
            letterSpacing = 2.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
        )
        EffectRow("그레인", "필름 입자감", effects.grain) { onChange(effects.copy(grain = it)) }
        EffectRow("비네팅", "가장자리를 어둡게", effects.vignette) { onChange(effects.copy(vignette = it)) }
        EffectRow("할레이션", "밝은 곳 주변 붉은 번짐", effects.halation) { onChange(effects.copy(halation = it)) }
        EffectRow("빛샘·먼지", "사진마다 다른 빛 자국", effects.lightLeak) { onChange(effects.copy(lightLeak = it)) }
        EffectRow("날짜 스탬프", "주황색 날짜 각인", effects.dateStamp) { onChange(effects.copy(dateStamp = it)) }
    }
}

@Composable
private fun EffectRow(title: String, subtitle: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onToggle(!checked) }
            .padding(horizontal = 18.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Ivory, fontSize = 14.sp)
            Text(subtitle, color = IvoryMuted, fontSize = 11.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onToggle,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Ink,
                checkedTrackColor = Accent,
                uncheckedThumbColor = IvoryMuted,
                uncheckedTrackColor = Ink,
                uncheckedBorderColor = Hairline,
            ),
        )
    }
}
