package dev.filmcamera.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.filmcamera.camera.AspectRatioOption
import dev.filmcamera.camera.LensFacing
import dev.filmcamera.film.FilmEffects
import dev.filmcamera.film.FilmPreset
import kotlinx.coroutines.flow.first

private val Context.dataStore by preferencesDataStore(name = "camera_settings")

data class CameraSettings(
    val facing: LensFacing = LensFacing.BACK,
    val aspect: AspectRatioOption = AspectRatioOption.R3_2,
    val zoom: Float = 1f,
    val film: FilmPreset = FilmPreset.CHROME,
    val effects: FilmEffects = FilmEffects(),
)

/** 마지막으로 사용한 렌즈/화면비/줌/필름/효과를 기억해 다음 실행 때 그대로 연다. */
class SettingsRepository(private val context: Context) {

    suspend fun load(): CameraSettings {
        val prefs = context.dataStore.data.first()
        val defaults = FilmEffects()
        return CameraSettings(
            facing = prefs[FACING]?.let { runCatching { LensFacing.valueOf(it) }.getOrNull() }
                ?: LensFacing.BACK,
            aspect = prefs[ASPECT]?.let { runCatching { AspectRatioOption.valueOf(it) }.getOrNull() }
                ?: AspectRatioOption.R3_2,
            zoom = prefs[ZOOM] ?: 1f,
            film = prefs[FILM]?.let { runCatching { FilmPreset.valueOf(it) }.getOrNull() }
                ?: FilmPreset.CHROME,
            effects = FilmEffects(
                grain = prefs.bool(FX_GRAIN, defaults.grain),
                vignette = prefs.bool(FX_VIGNETTE, defaults.vignette),
                halation = prefs.bool(FX_HALATION, defaults.halation),
                lightLeak = prefs.bool(FX_LEAK, defaults.lightLeak),
                dateStamp = prefs.bool(FX_DATE, defaults.dateStamp),
            ),
        )
    }

    suspend fun save(settings: CameraSettings) {
        context.dataStore.edit {
            it[FACING] = settings.facing.name
            it[ASPECT] = settings.aspect.name
            it[ZOOM] = settings.zoom
            it[FILM] = settings.film.name
            it[FX_GRAIN] = settings.effects.grain
            it[FX_VIGNETTE] = settings.effects.vignette
            it[FX_HALATION] = settings.effects.halation
            it[FX_LEAK] = settings.effects.lightLeak
            it[FX_DATE] = settings.effects.dateStamp
        }
    }

    private fun Preferences.bool(key: Preferences.Key<Boolean>, default: Boolean) = this[key] ?: default

    private companion object {
        val FACING = stringPreferencesKey("facing")
        val ASPECT = stringPreferencesKey("aspect")
        val ZOOM = floatPreferencesKey("zoom")
        val FILM = stringPreferencesKey("film")
        val FX_GRAIN = booleanPreferencesKey("fx_grain")
        val FX_VIGNETTE = booleanPreferencesKey("fx_vignette")
        val FX_HALATION = booleanPreferencesKey("fx_halation")
        val FX_LEAK = booleanPreferencesKey("fx_leak")
        val FX_DATE = booleanPreferencesKey("fx_date")
    }
}
