package com.vplyr.download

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
 * The one ClearKey decode path, shared by the player and downloads so a
 * stream can never play but refuse to download (or the reverse) because the
 * two sides parsed the same key differently.
 *
 * Accepted shapes: hex (32 chars, optional 0x, optional UUID dashes for a
 * KID), or base64 / base64url (padded or not). The decoded material must be
 * exactly 16 bytes — AES-128 key and KID alike. Anything else is rejected
 * outright: no silent truncation of odd-length hex, no pass-through of
 * unrecognized input for the CDM to choke on. Key material is never logged.
 */
@OptIn(UnstableApi::class)
internal object ClearKey {

    const val KEY_BYTES = 16

    /** Decoded 16-byte material, or null when [value] is not valid key/KID material. */
    fun decode(value: String): ByteArray? {
        val trimmed = value.trim()
        if (trimmed.isEmpty() || trimmed.length > 128) return null

        val hexCandidate = trimmed.removePrefix("0x").removePrefix("0X")
            .replace("-", "").lowercase()
        if (hexCandidate.length == KEY_BYTES * 2 &&
            hexCandidate.all { Character.digit(it, 16) >= 0 }
        ) {
            val bytes = ByteArray(KEY_BYTES)
            for (i in bytes.indices) {
                val hi = Character.digit(hexCandidate[i * 2], 16)
                val lo = Character.digit(hexCandidate[i * 2 + 1], 16)
                bytes[i] = ((hi shl 4) or lo).toByte()
            }
            return bytes
        }
        // A longer all-hex string is a malformed key, not base64: refuse it
        // instead of guessing (this is where silent truncation used to hide).
        if (hexCandidate.length > KEY_BYTES * 2 &&
            hexCandidate.all { Character.digit(it, 16) >= 0 }
        ) {
            return null
        }

        if (trimmed.length % 4 == 1) return null
        val padded = trimmed.replace('-', '+').replace('_', '/') +
            "=".repeat((4 - trimmed.length % 4) % 4)
        val bytes = runCatching { java.util.Base64.getDecoder().decode(padded) }.getOrNull()
            ?: return null
        return bytes.takeIf { it.size == KEY_BYTES }
    }

    /** Base64url-no-padding JWK form of [value], or null when invalid. */
    fun toBase64Url(value: String): String? =
        decode(value)?.let {
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(it)
        }

    fun isValidPair(key: String, kid: String): Boolean =
        decode(key) != null && decode(kid) != null

    /** JWK JSON for a validated pair, or null when either side is invalid. */
    fun jwkJson(key: String, kid: String): String? {
        val k = toBase64Url(key) ?: return null
        val kid64 = toBase64Url(kid) ?: return null
        return JSONObject()
            .put(
                "keys",
                JSONArray().put(
                    JSONObject()
                        .put("kty", "oct")
                        .put("k", k)
                        .put("kid", kid64),
                ),
            )
            .put("type", "temporary")
            .toString()
    }

    fun sessionManager(key: String, kid: String): DrmSessionManager? {
        if (key.isBlank() || kid.isBlank()) return null
        val jwk = jwkJson(key, kid) ?: return null
        return runCatching {
            DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                .setPlayClearSamplesWithoutKeys(true)
                .build(LocalMediaDrmCallback(jwk.toByteArray(Charsets.UTF_8)))
        }.getOrNull()
    }
}
