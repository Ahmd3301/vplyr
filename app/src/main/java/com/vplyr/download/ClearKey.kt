package com.vplyr.download

import android.util.Base64
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import org.json.JSONArray
import org.json.JSONObject

/**
 * ClearKey material for the download path.
 *
 * The player builds a ClearKey JWK itself when it plays; a download runs through
 * Media3's own manifest preparation, which needs a DRM session manager of its
 * own or it refuses a protected stream. This mirrors the player's JWK rules
 * (hex or base64 key/KID) so both paths accept the same input.
 */
@OptIn(UnstableApi::class)
internal object ClearKey {

    fun sessionManager(key: String, kid: String): DrmSessionManager? {
        if (key.isBlank() || kid.isBlank()) return null
        val jwk = JSONObject()
            .put(
                "keys",
                JSONArray().put(
                    JSONObject()
                        .put("kty", "oct")
                        .put("k", toBase64Url(key))
                        .put("kid", toBase64Url(kid)),
                ),
            )
            .put("type", "temporary")
            .toString()
        return runCatching {
            DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                .setPlayClearSamplesWithoutKeys(true)
                .build(LocalMediaDrmCallback(jwk.toByteArray(Charsets.UTF_8)))
        }.getOrNull()
    }

    /** Hex, 0x-hex, or base64 (standard or url-safe, padded or not). */
    fun toBase64Url(value: String): String {
        val trimmed = value.trim()
        val hex = trimmed.removePrefix("0x").removePrefix("0X").lowercase()
        if (hex.length >= 2 && hex.length % 2 == 0 && hex.all { Character.digit(it, 16) >= 0 }) {
            val bytes = ByteArray(hex.length / 2)
            for (i in bytes.indices) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                bytes[i] = ((hi shl 4) or lo).toByte()
            }
            return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        }
        if (trimmed.length % 4 != 1) {
            val padded = trimmed.replace('-', '+').replace('_', '/') +
                "=".repeat((4 - trimmed.length % 4) % 4)
            runCatching {
                val bytes = Base64.decode(padded, Base64.DEFAULT)
                return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            }
        }
        return trimmed
    }
}
