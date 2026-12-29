package dev.filmcamera.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.filmcamera.camera.AspectRatioOption
import dev.filmcamera.camera.LensFacing
import kotlinx.coroutines.flow.first

private val Context.dataStore by preferencesDataStore(name = "camera_settings")

data class CameraSettings(
    val facing: LensFacing = LensFacing.BACK,
    val aspect: AspectRatioOption = AspectRatioOption.R3_2,
    val zoom: Float = 1f,
)

/** 마지막으로 사용한 렌즈/화면비/줌을 기억해 다음 실행 때 그대로 연다. */
class SettingsRepository(private val context: Context) {

    suspend fun load(): CameraSettings {
        val prefs = context.dataStore.data.first()
        return CameraSettings(
            facing = prefs[FACING]?.let { runCatching { LensFacing.valueOf(it) }.getOrNull() }
                ?: LensFacing.BACK,
            aspect = prefs[ASPECT]?.let { runCatching { AspectRatioOption.valueOf(it) }.getOrNull() }
                ?: AspectRatioOption.R3_2,
            zoom = prefs[ZOOM] ?: 1f,
        )
    }

    suspend fun save(settings: CameraSettings) {
        context.dataStore.edit {
            it[FACING] = settings.facing.name
            it[ASPECT] = settings.aspect.name
            it[ZOOM] = settings.zoom
        }
    }

    private companion object {
        val FACING = stringPreferencesKey("facing")
        val ASPECT = stringPreferencesKey("aspect")
        val ZOOM = floatPreferencesKey("zoom")
    }
}
