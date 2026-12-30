package com.camnam.app.compat

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * API 29–36 per-app locale helper isolating all OS version checks for live bilingual
 * EN/AR switching without requiring `AppCompatActivity` or network fonts.
 */
object LocaleCompat {

    const val LANG_EN = "en"
    const val LANG_AR = "ar"
    const val PREFS_NAME = "camnam_locale_prefs"
    const val KEY_LANGUAGE_TAG = "app_language_tag"

    /**
     * Normalizes any raw locale or language tag to CamNam's supported pair (`"en"` or `"ar"`).
     */
    fun normalizeLanguageTag(tag: String?): String {
        val cleaned = tag?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return if (cleaned == LANG_AR || cleaned.startsWith("$LANG_AR-") || cleaned.startsWith("${LANG_AR}_")) {
            LANG_AR
        } else {
            LANG_EN
        }
    }

    /**
     * Returns `true` on Android 13+ (API 33+) where platform [LocaleManager] handles
     * per-app locales and layout direction natively.
     */
    fun usesPlatformLocaleManager(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= Build.VERSION_CODES.TIRAMISU

    /**
     * Reads the active app language tag (`"en"` or `"ar"`).
     */
    fun getCurrentLanguageTag(context: Context): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val appLocales = runCatching {
                context.getSystemService(LocaleManager::class.java)?.applicationLocales
            }.getOrNull()
            if (appLocales != null && !appLocales.isEmpty) {
                return normalizeLanguageTag(appLocales[0]?.language)
            }
        } else {
            val saved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LANGUAGE_TAG, null)
            if (!saved.isNullOrBlank()) {
                return normalizeLanguageTag(saved)
            }
        }
        val configLocale = context.resources.configuration.locales
        return if (!configLocale.isEmpty) {
            normalizeLanguageTag(configLocale[0]?.language)
        } else {
            LANG_EN
        }
    }

    private fun hasExplicitSavedLanguage(context: Context, normalized: String): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val appLocales = runCatching {
                context.getSystemService(LocaleManager::class.java)?.applicationLocales
            }.getOrNull()
            appLocales != null && !appLocales.isEmpty &&
                normalizeLanguageTag(appLocales[0]?.language) == normalized
        } else {
            val saved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LANGUAGE_TAG, null)
            !saved.isNullOrBlank() && normalizeLanguageTag(saved) == normalized
        }
    }

    /**
     * Wraps an Activity base context on API 29–32 with the persisted locale and layout direction.
     * On API 33+, returns [base] unchanged because [LocaleManager] manages resources natively.
     * Does not mutate global [Locale.setDefault] so unrelated contexts remain unaffected.
     */
    fun wrapContextForLocale(base: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return base
        }
        val saved = base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE_TAG, null)
            ?.takeIf { it.isNotBlank() }
            ?: return base
        val normalized = normalizeLanguageTag(saved)
        val locale = Locale.forLanguageTag(normalized)
        val config = Configuration(base.resources.configuration).apply {
            setLocale(locale)
            setLayoutDirection(locale)
        }
        return base.createConfigurationContext(config)
    }

    /**
     * Applies the requested app locale (`"en"` or `"ar"`) live.
     * On API 33+, delegates exclusively to [LocaleManager.setApplicationLocales]; on API 29–32,
     * persists synchronously before [Activity.recreate] so `attachBaseContext` reads the new tag.
     */
    fun applyAppLocale(activity: Activity, languageTag: String) {
        val normalized = normalizeLanguageTag(languageTag)
        if (hasExplicitSavedLanguage(activity, normalized)) {
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val localeManager = activity.getSystemService(LocaleManager::class.java) ?: return
            localeManager.applicationLocales = LocaleList.forLanguageTags(normalized)
        } else {
            // commit() is intentional here to prevent an async race with immediate activity.recreate().
            val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_LANGUAGE_TAG, normalized).commit()
            Locale.setDefault(Locale.forLanguageTag(normalized))
            activity.recreate()
        }
    }
}
