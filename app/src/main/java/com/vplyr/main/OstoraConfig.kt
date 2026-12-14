package com.vplyr.main

import android.content.Context
import java.net.URL

/**
 * Ostora API protocol configuration, editable in Settings.
 *
 * Defaults are the protocol constants extracted from the Ostora app (the
 * same values Ahmed's apixaaz reference uses); every field can be overridden
 * in Settings when the mirror domain or keys rotate. Overrides persist in
 * app-private SharedPreferences and are read through [OstoraConfigStore] -
 * the single accessor other code should use.
 */
data class OstoraConfig(
    val base: String = DEFAULT_BASE,
    val ua: String = DEFAULT_UA,
    val aesKey: String = DEFAULT_AES_KEY,
    val aesIv: String = DEFAULT_AES_IV,
) {
    companion object {
        const val DEFAULT_BASE = "https://mzqvyjnwmmx208e1srpd5nwtzka0whnxi9kbiycqgvv989kfo4.sa036.shop/api/v6.2"
        const val DEFAULT_UA = "ostora-5.5"
        const val DEFAULT_AES_KEY = "4e5c6d1a8b3fe8137a3b9df26a9c4de195267b8e6f6c0b4e1c3ae1d27f2b4e6f"
        const val DEFAULT_AES_IV = "a9c21f8d7e6b4a9db12e4f9d5c1a7b8e"
    }
}

enum class OstoraField { BASE, UA, AES_KEY, AES_IV }

/** Pure validation; returns an Arabic error message or null when valid. */
object OstoraValidation {
    private val hex = Regex("^[0-9a-fA-F]+$")

    fun errorFor(field: OstoraField, raw: String): String? {
        val value = raw.trim()
        return when (field) {
            OstoraField.BASE -> {
                val url = try { URL(value) } catch (e: Exception) { null }
                if (url == null || url.protocol != "https" || url.host.isNullOrBlank()) {
                    "أدخل رابط BASE صحيح يبدأ بـ https://"
                } else null
            }
            OstoraField.UA ->
                if (value.isBlank()) "أدخل قيمة UA" else null
            OstoraField.AES_KEY ->
                if (value.length == 64 && hex.matches(value)) null
                else "AES_KEY لازم يكون 64 حرفًا سداسيًا (hex)"
            OstoraField.AES_IV ->
                if (value.length == 32 && hex.matches(value)) null
                else "AES_IV لازم يكون 32 حرفًا سداسيًا (hex)"
        }
    }

    fun isValid(field: OstoraField, raw: String): Boolean = errorFor(field, raw) == null
}

/**
 * Loads/saves the Ostora configuration. Stored values that fail validation
 * (corrupted or from an older build) fall back to the defaults field by
 * field, so a bad value can never wedge the feature.
 */
object OstoraConfigStore {
    private const val PREFS = "vplyr_ostora"

    fun load(context: Context): OstoraConfig {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        fun pick(field: OstoraField, key: String, fallback: String): String {
            val stored = prefs.getString(key, null)?.trim().orEmpty()
            return if (stored.isNotEmpty() && OstoraValidation.isValid(field, stored)) stored else fallback
        }
        val d = OstoraConfig()
        return OstoraConfig(
            base = pick(OstoraField.BASE, "base", d.base),
            ua = pick(OstoraField.UA, "ua", d.ua),
            aesKey = pick(OstoraField.AES_KEY, "aes_key", d.aesKey),
            aesIv = pick(OstoraField.AES_IV, "aes_iv", d.aesIv),
        )
    }

    fun save(context: Context, config: OstoraConfig) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("base", config.base.trim())
            .putString("ua", config.ua.trim())
            .putString("aes_key", config.aesKey.trim().lowercase())
            .putString("aes_iv", config.aesIv.trim().lowercase())
            .apply()
    }

    fun reset(context: Context): OstoraConfig {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        return OstoraConfig()
    }
}
