package com.example.examscan.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "examscan_settings"
)

enum class ThemeMode(val storageValue: String) {
    LIGHT("LIGHT"),
    DARK("DARK"),
    SYSTEM("SYSTEM");

    companion object {
        fun fromStorage(value: String?): ThemeMode =
            entries.firstOrNull { it.storageValue.equals(value, ignoreCase = true) } ?: LIGHT
    }
}

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.LIGHT,
    val defaultPagesPerPaper: Int = 2,
    val defaultImageFilter: String = DEFAULT_FILTER
) {
    companion object {
        const val DEFAULT_FILTER = "ORIGINAL"
        val ALLOWED_FILTERS = setOf("ORIGINAL", "GRAYSCALE", "HIGH_CONTRAST")
    }
}

class SettingsRepository(private val dataStore: DataStore<Preferences>) {

    constructor(context: Context) : this(context.settingsDataStore)

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val DEFAULT_PAGES_PER_PAPER = intPreferencesKey("default_pages_per_paper")
        val DEFAULT_IMAGE_FILTER = stringPreferencesKey("default_image_filter")
    }

    val settings: Flow<AppSettings> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { prefs ->
            val rawFilter = prefs[Keys.DEFAULT_IMAGE_FILTER]
            AppSettings(
                themeMode = ThemeMode.fromStorage(prefs[Keys.THEME_MODE]),
                defaultPagesPerPaper = (prefs[Keys.DEFAULT_PAGES_PER_PAPER] ?: 2).coerceIn(1, 50),
                defaultImageFilter = if (rawFilter in AppSettings.ALLOWED_FILTERS) rawFilter!! else AppSettings.DEFAULT_FILTER
            )
        }

    suspend fun setThemeMode(mode: ThemeMode) {
        dataStore.edit { prefs -> prefs[Keys.THEME_MODE] = mode.storageValue }
    }

    suspend fun setDefaultPagesPerPaper(pages: Int) {
        dataStore.edit { prefs -> prefs[Keys.DEFAULT_PAGES_PER_PAPER] = pages.coerceIn(1, 50) }
    }

    suspend fun setDefaultImageFilter(filter: String) {
        val safeFilter = if (filter in AppSettings.ALLOWED_FILTERS) filter else AppSettings.DEFAULT_FILTER
        dataStore.edit { prefs -> prefs[Keys.DEFAULT_IMAGE_FILTER] = safeFilter }
    }

    suspend fun applyBackupSettings(settings: AppSettings) {
        dataStore.edit { prefs ->
            prefs[Keys.THEME_MODE] = settings.themeMode.storageValue
            prefs[Keys.DEFAULT_PAGES_PER_PAPER] = settings.defaultPagesPerPaper.coerceIn(1, 50)
            prefs[Keys.DEFAULT_IMAGE_FILTER] = if (settings.defaultImageFilter in AppSettings.ALLOWED_FILTERS) {
                settings.defaultImageFilter
            } else {
                AppSettings.DEFAULT_FILTER
            }
        }
    }
}
