package dev.filmcamera.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaActionSound
import android.media.SoundPool
import android.util.Log
import java.io.File
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * 셔터음과 진동.
 * - 셔터음: 기기에 들어 있는 실제 카메라 셔터 녹음(camera_click.ogg)을 작은 볼륨으로 재생한다.
 *   파일이 없는 기기에서는 코드로 합성한 셔터음을 쓴다.
 * - 진동: 묵직한 "쿵" 한 번 + 바로 뒤 작은 기계음 같은 틱 (기계식 셔터가 닫히는 손맛)
 * 무음/진동 모드에서는 소리를 내지 않는다.
 */
class CameraFeedback(context: Context) {

    private val audio = context.getSystemService(AudioManager::class.java)
    private val vibrator: Vibrator =
        context.getSystemService(VibratorManager::class.java).defaultVibrator
    private val actionSound = MediaActionSound().apply {
        load(MediaActionSound.START_VIDEO_RECORDING)
        load(MediaActionSound.STOP_VIDEO_RECORDING)
    }

    private val soundAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    /** 실제 셔터 녹음 (없으면 0) */
    private val soundPool = SoundPool.Builder().setMaxStreams(2).setAudioAttributes(soundAttributes).build()
    private val shutterSoundId: Int = loadFirst(SHUTTER_FILES)
    /** 녹화 시작/종료음도 같은 볼륨으로 (시스템 MediaActionSound는 볼륨 조절 불가) */
    private val recordStartId: Int = loadFirst(listOf("/system/media/audio/ui/VideoRecord.ogg"))
    private val recordStopId: Int = loadFirst(listOf("/system/media/audio/ui/VideoStop.ogg"))

    private fun loadFirst(paths: List<String>): Int =
        paths.firstOrNull { File(it).canRead() }?.let { soundPool.load(it, 1) } ?: 0

    private val shutterPcm = synthesizeShutter()
    private val track: AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        )
        .setAudioFormat(
            AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
        )
        .setTransferMode(AudioTrack.MODE_STATIC)
        .setBufferSizeInBytes(shutterPcm.size * 2)
        .build()
        .also {
            it.write(shutterPcm, 0, shutterPcm.size)
            it.setVolume(SHUTTER_VOLUME)
        }

    /** 셔터 녹음 밑에 깔리는 낮은 "둥" (카메라 몸체가 울리는 느낌) */
    private val thumpPcm = synthesizeThump()
    private val thumpTrack: AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(soundAttributes)
        .setAudioFormat(
            AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
        )
        .setTransferMode(AudioTrack.MODE_STATIC)
        .setBufferSizeInBytes(thumpPcm.size * 2)
        .build()
        .also {
            it.write(thumpPcm, 0, thumpPcm.size)
            it.setVolume(THUMP_VOLUME)
        }

    private val shutterVibration: VibrationEffect = run {
        val thud = VibrationEffect.Composition.PRIMITIVE_THUD
        val low = VibrationEffect.Composition.PRIMITIVE_LOW_TICK
        val click = VibrationEffect.Composition.PRIMITIVE_CLICK
        when {
            vibrator.areAllPrimitivesSupported(thud, low) -> {
                Log.i(TAG, "shutter haptic: THUD + LOW_TICK")
                VibrationEffect.startComposition()
                    .addPrimitive(thud, HAPTIC_SCALE)
                    .addPrimitive(low, HAPTIC_SCALE * 0.7f, 28)
                    .compose()
            }
            vibrator.areAllPrimitivesSupported(click, low) -> {
                Log.i(TAG, "shutter haptic: CLICK + LOW_TICK")
                VibrationEffect.startComposition()
                    .addPrimitive(click, HAPTIC_SCALE)
                    .addPrimitive(low, HAPTIC_SCALE, 24)
                    .addPrimitive(low, HAPTIC_SCALE * 0.5f, 30)
                    .compose()
            }
            else -> {
                Log.i(TAG, "shutter haptic: waveform")
                // 강하게 25ms → 쉬고 → 약하게 15ms
                VibrationEffect.createWaveform(
                    longArrayOf(0, 25, 28, 15),
                    intArrayOf(0, (255 * HAPTIC_SCALE).toInt(), 0, (120 * HAPTIC_SCALE).toInt()),
                    -1,
                )
            }
        }
    }

    private val soundOn: Boolean get() = audio.ringerMode == AudioManager.RINGER_MODE_NORMAL

    fun shutter(view: View) {
        if (soundOn) {
            if (shutterSoundId != 0) {
                // 조금 느리고 낮게 재생 + 낮은 바디 울림을 겹쳐 묵직하게
                soundPool.play(shutterSoundId, SHUTTER_VOLUME, SHUTTER_VOLUME, 1, 0, SHUTTER_RATE)
                thumpTrack.stop()
                thumpTrack.reloadStaticData()
                thumpTrack.play()
            } else {
                track.stop()
                track.reloadStaticData()
                track.play()
            }
        }
        if (vibrator.hasVibrator()) {
            vibrator.vibrate(shutterVibration)
        } else {
            view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        }
    }

    fun recordStart(view: View) {
        if (soundOn) playOrSystem(recordStartId, MediaActionSound.START_VIDEO_RECORDING)
        view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
    }

    fun recordStop(view: View) {
        if (soundOn) playOrSystem(recordStopId, MediaActionSound.STOP_VIDEO_RECORDING)
        view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
    }

    private fun playOrSystem(soundId: Int, systemSound: Int) {
        if (soundId != 0) {
            soundPool.play(soundId, SHUTTER_VOLUME, SHUTTER_VOLUME, 1, 0, 1f)
        } else {
            actionSound.play(systemSound)
        }
    }

    /** 필름/렌즈/모드를 바꿀 때 다이얼을 돌리는 듯한 짧은 틱 */
    fun tick(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.SEGMENT_FREQUENT_TICK)
    }

    fun release() {
        track.release()
        thumpTrack.release()
        soundPool.release()
        actionSound.release()
    }

    private companion object {
        const val TAG = "CameraFeedback"
        const val SAMPLE_RATE = 48_000
        const val CLACK_DELAY_MS = 55
        /** 0..1, 이전(최대 볼륨)보다 작게 */
        const val SHUTTER_VOLUME = 0.12f
        /** 셔터 진동 세기 (0..1). 묵직한 느낌은 유지하고 세기만 줄임 */
        const val HAPTIC_SCALE = 0.55f
        /** 셔터 녹음 재생 속도 (1보다 작으면 낮고 묵직해진다) */
        const val SHUTTER_RATE = 0.85f
        const val THUMP_VOLUME = 0.10f

        /** 95Hz + 170Hz 짧은 감쇠음과 낮게 거른 잡음: 소리를 키우지 않고 무게감만 더한다 */
        fun synthesizeThump(): ShortArray {
            val total = (SAMPLE_RATE * 0.09).toInt()
            val out = FloatArray(total)
            val rnd = Random(11)
            var lp = 0f
            for (i in 0 until total) {
                val t = i.toDouble() / SAMPLE_RATE
                val body = 0.7 * sin(2 * PI * 95 * t) * exp(-t / 0.020) +
                    0.35 * sin(2 * PI * 170 * t) * exp(-t / 0.012)
                // 저역 통과 잡음 (둔탁한 기계 마찰)
                lp += 0.08f * ((rnd.nextFloat() * 2f - 1f) - lp)
                val noise = lp * exp(-t / 0.008).toFloat() * 1.5f
                out[i] = body.toFloat() + noise
            }
            for (i in 0 until 96) out[i] *= i / 96f
            val peak = out.maxOf { kotlin.math.abs(it) }.coerceAtLeast(1e-3f)
            val norm = 0.9f / peak
            return ShortArray(total) { (out[it] * norm * Short.MAX_VALUE).toInt().toShort() }
        }
        /** 기기에 들어 있는 카메라 셔터 녹음 (AOSP 표준 → 삼성) */
        val SHUTTER_FILES = listOf(
            "/system/media/audio/ui/camera_click.ogg",
            "/system/media/audio/ui/Shutter.ogg",
        )

        /**
         * 셔터 막이 열리는 가벼운 "찰"(높은 금속성 핑 + 짧은 잡음)과
         * 닫히며 미러가 내려오는 묵직한 "칵"(낮은 울림 + 조금 긴 잡음)을 합성한다.
         */
        fun synthesizeShutter(): ShortArray {
            val total = (SAMPLE_RATE * 0.16).toInt()
            val out = FloatArray(total)
            val rnd = Random(7)
            fun click(startSec: Double, noiseTau: Double, toneHz: Double, toneTau: Double, gain: Float) {
                val start = (startSec * SAMPLE_RATE).toInt()
                var prev = 0f
                for (i in start until total) {
                    val t = (i - start).toDouble() / SAMPLE_RATE
                    // 고역 통과한 잡음 (가볍고 날카로운 기계음)
                    val white = rnd.nextFloat() * 2f - 1f
                    val hp = white - prev
                    prev = white
                    val noise = hp * exp(-t / noiseTau)
                    val tone = sin(2 * PI * toneHz * t) * exp(-t / toneTau)
                    out[i] += gain * (0.55f * noise.toFloat() + 0.45f * tone.toFloat())
                }
            }
            click(0.0, 0.0012, 3200.0, 0.004, 0.55f)
            click(CLACK_DELAY_MS / 1000.0, 0.0030, 950.0, 0.012, 0.85f)
            // 아주 짧은 페이드 인으로 첫 샘플 "틱" 잡음 방지
            for (i in 0 until 48) out[i] *= i / 48f
            val peak = out.maxOf { kotlin.math.abs(it) }.coerceAtLeast(1e-3f)
            val norm = 0.7f / peak
            return ShortArray(total) { (out[it] * norm * Short.MAX_VALUE).toInt().toShort() }
        }
    }
}
