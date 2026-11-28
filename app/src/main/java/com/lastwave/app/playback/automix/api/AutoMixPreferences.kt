package com.lastwave.app.playback.automix.api

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

enum class TransitionDurationMode {
    AUTO,
    MANUAL,
}

enum class ThermalProfile {
    ECO,
    BALANCED,
    PERFORMANCE,
}

data class AutoMixSettings(
    val autoMixEnabled: Boolean = false,
    val durationMode: TransitionDurationMode = TransitionDurationMode.AUTO,
    val targetDurationSeconds: Int = 12, // 12s..30s, default 12s
    val spectralFilterSweepsEnabled: Boolean = true,
    val thermalProfile: ThermalProfile = ThermalProfile.BALANCED,
    val neuralMixEnabled: Boolean = false,
    val intelligentDjEnabled: Boolean = false,
    val neuralBass: Boolean = true,
    val neuralVocals: Boolean = true,
    val neuralQuality: ThermalProfile = ThermalProfile.BALANCED,
    val neuralAllQueues: Boolean = true,
    val neuralPriorityTracks: Int = 3,
    val neuralStyle: NeuralTransitionStyle = NeuralTransitionStyle.CINEMATIC,
    val neuralBlendBeats: Int = 32,
    val neuralSmoothRestore: Boolean = true,
)

internal val Context.autoMixDataStore by preferencesDataStore(name = "automix_prefs")

@Singleton
class AutoMixPreferences @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private object Keys {
        val NEURAL_STYLE = stringPreferencesKey("neuralmix_tempo_style")
        val NEURAL_BEATS = intPreferencesKey("neuralmix_tempo_beats")
        val NEURAL_RESTORE = booleanPreferencesKey("neuralmix_tempo_restore")
        val NEURAL_ALL_QUEUES = booleanPreferencesKey("neuralmix_all_queues")
        val NEURAL_PRIORITY_TRACKS = intPreferencesKey("neuralmix_priority_tracks")
        val NEURAL_BASS = booleanPreferencesKey("neuralmix_bass")
        val NEURAL_VOCALS = booleanPreferencesKey("neuralmix_vocals")
        val NEURAL_QUALITY = stringPreferencesKey("neuralmix_quality")
        val DJ_ENABLED = booleanPreferencesKey("neuralmix_dj_enabled")
        val NEURAL_ENABLED = booleanPreferencesKey("neuralmix_enabled")
        val ENABLED = booleanPreferencesKey("automix_enabled")
        val LEGACY_ENABLED = booleanPreferencesKey("harmonic_flow_enabled")
        val DURATION_MODE = stringPreferencesKey("automix_duration_mode")
        val TARGET_SECONDS = intPreferencesKey("automix_target_seconds")
        val SPECTRAL_SWEEPS = booleanPreferencesKey("automix_spectral_sweeps")
        val THERMAL_PROFILE = stringPreferencesKey("automix_thermal_profile")
    }

    val settings: Flow<AutoMixSettings> = context.autoMixDataStore.data.map { prefs ->
        val mode = runCatching {
            TransitionDurationMode.valueOf(prefs[Keys.DURATION_MODE] ?: TransitionDurationMode.AUTO.name)
        }.getOrDefault(TransitionDurationMode.AUTO)

        val profile = runCatching {
            ThermalProfile.valueOf(prefs[Keys.THERMAL_PROFILE] ?: ThermalProfile.BALANCED.name)
        }.getOrDefault(ThermalProfile.BALANCED)

        val isEnabled = prefs[Keys.ENABLED] ?: prefs[Keys.LEGACY_ENABLED] ?: false

        AutoMixSettings(
            autoMixEnabled = isEnabled && prefs[Keys.NEURAL_ENABLED] != true,
            neuralMixEnabled = prefs[Keys.NEURAL_ENABLED] ?: false,
            intelligentDjEnabled = prefs[Keys.DJ_ENABLED] ?: true,
            neuralStyle = runCatching { NeuralTransitionStyle.valueOf(prefs[Keys.NEURAL_STYLE] ?: "CINEMATIC") }.getOrDefault(NeuralTransitionStyle.CINEMATIC),
            neuralBlendBeats = (prefs[Keys.NEURAL_BEATS] ?: 32).takeIf { it in listOf(8, 16, 32, 64) } ?: 32,
            neuralSmoothRestore = prefs[Keys.NEURAL_RESTORE] ?: true,
            neuralBass = prefs[Keys.NEURAL_BASS] ?: true,
            neuralVocals = prefs[Keys.NEURAL_VOCALS] ?: true,
            neuralAllQueues = prefs[Keys.NEURAL_ALL_QUEUES] ?: true,
            neuralPriorityTracks = (prefs[Keys.NEURAL_PRIORITY_TRACKS] ?: 3).takeIf { it in listOf(3, 5, 8) } ?: 3,
            neuralQuality = runCatching { ThermalProfile.valueOf(prefs[Keys.NEURAL_QUALITY] ?: "BALANCED") }.getOrDefault(ThermalProfile.BALANCED),
            durationMode = mode,
            targetDurationSeconds = (prefs[Keys.TARGET_SECONDS] ?: 12).coerceIn(12, 30),
            spectralFilterSweepsEnabled = prefs[Keys.SPECTRAL_SWEEPS] ?: true,
            thermalProfile = profile,
        )
    }

    suspend fun setAutoMixEnabled(enabled: Boolean) {
        context.autoMixDataStore.edit {
            val allowed = enabled && it[Keys.NEURAL_ENABLED] != true
            it[Keys.ENABLED] = allowed
            it[Keys.LEGACY_ENABLED] = allowed
        }
    }

    suspend fun setNeuralMixEnabled(enabled: Boolean) {
        context.autoMixDataStore.edit {
            it[Keys.NEURAL_ENABLED] = enabled
            if (enabled) {
                it[Keys.ENABLED] = false
                it[Keys.LEGACY_ENABLED] = false
            }
        }
    }

    suspend fun setNeuralStyle(value: NeuralTransitionStyle) { context.autoMixDataStore.edit { it[Keys.NEURAL_STYLE] = value.name } }
    suspend fun setNeuralBlendBeats(value: Int) { context.autoMixDataStore.edit { it[Keys.NEURAL_BEATS] = value.takeIf { n -> n in listOf(8, 16, 32, 64) } ?: 32 } }
    suspend fun setNeuralSmoothRestore(enabled: Boolean) { context.autoMixDataStore.edit { it[Keys.NEURAL_RESTORE] = enabled } }
    suspend fun resetNeuralTempoSettings() { context.autoMixDataStore.edit {
        it[Keys.DJ_ENABLED] = true
        it[Keys.NEURAL_STYLE] = NeuralTransitionStyle.CINEMATIC.name
        it[Keys.NEURAL_BEATS] = 32
        it[Keys.NEURAL_BASS] = true
        it[Keys.NEURAL_RESTORE] = true
    } }

    suspend fun setNeuralAllQueues(enabled: Boolean) { context.autoMixDataStore.edit { it[Keys.NEURAL_ALL_QUEUES] = enabled } }
    suspend fun setNeuralPriorityTracks(value: Int) { context.autoMixDataStore.edit { it[Keys.NEURAL_PRIORITY_TRACKS] = value.takeIf { count -> count in listOf(3, 5, 8) } ?: 3 } }
    suspend fun setNeuralBass(enabled: Boolean) { context.autoMixDataStore.edit { it[Keys.NEURAL_BASS] = enabled } }
    suspend fun setNeuralVocals(enabled: Boolean) { context.autoMixDataStore.edit { it[Keys.NEURAL_VOCALS] = enabled } }
    suspend fun setNeuralQuality(value: ThermalProfile) { context.autoMixDataStore.edit { it[Keys.NEURAL_QUALITY] = value.name } }

    suspend fun setIntelligentDjEnabled(enabled: Boolean) {
        context.autoMixDataStore.edit { it[Keys.DJ_ENABLED] = enabled }
    }

    suspend fun setDurationMode(mode: TransitionDurationMode) {
        context.autoMixDataStore.edit { it[Keys.DURATION_MODE] = mode.name }
    }

    suspend fun setTargetDurationSeconds(seconds: Int) {
        context.autoMixDataStore.edit { it[Keys.TARGET_SECONDS] = seconds.coerceIn(12, 30) }
    }

    suspend fun setSpectralFilterSweepsEnabled(enabled: Boolean) {
        context.autoMixDataStore.edit { it[Keys.SPECTRAL_SWEEPS] = enabled }
    }

    suspend fun setThermalProfile(profile: ThermalProfile) {
        context.autoMixDataStore.edit { it[Keys.THERMAL_PROFILE] = profile.name }
    }
}
