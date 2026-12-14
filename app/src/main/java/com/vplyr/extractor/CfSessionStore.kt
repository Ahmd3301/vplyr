package com.vplyr.extractor

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.webkit.CookieManager
import java.security.KeyStore
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Persisted Cloudflare/login sessions, one per host, surviving process death
 * and app restarts until the session truly expires (known cookie expiry,
 * the unknown-expiry cap, or a fresh challenge invalidating it).
 *
 * Storage: app-private SharedPreferences, each session JSON-encrypted with
 * AES-256-GCM under an AndroidKeyStore key that never leaves the device —
 * no new dependency. Cookies (cf_clearance, login cookies) are credentials,
 * so they are never written in plaintext; if encryption is unavailable the
 * session is simply not persisted (the live WebView still holds it).
 *
 * On restore, sessions are pushed back into the WebView CookieManager (with
 * Domain/Path/Secure/Expires attributes) and served to OkHttp through
 * [cookieHeaderFor], so both stacks resume the same solved session.
 *
 * All entry points are synchronized: SiteClient is used from IO threads
 * while solves complete on the main thread.
 */
object CfSessionStore {
    private const val PREFS = "cf_session_v2"
    private const val LEGACY_PREFS = "cf_session"
    private const val KEY_ALIAS = "vplyr_cf_session"
    private const val GCM_TAG_BITS = 128
    private const val GCM_IV_BYTES = 12

    private val lock = Any()

    @Volatile
    private var restoredToWebView = false

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Preference key: hash of the normalised host (hostnames need not be enumerable). */
    private fun keyFor(host: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(host.toByteArray(Charsets.UTF_8))
        return "s_" + digest.joinToString("") { "%02x".format(it) }
    }

    // ------------------------------------------------------------------ save

    fun save(ctx: Context, session: CfSession) {
        val host = CfSessionHosts.normalize(session.host) ?: return
        if (session.cookies.isEmpty()) return
        synchronized(lock) {
            val blob = encrypt(CfSessionCodec.encode(session.copy(host = host))) ?: return
            prefs(ctx).edit().putString(keyFor(host), blob).apply()
        }
    }

    /**
     * Records a manual solve: parses the WebView cookie header, merges it
     * over any stored session for the host, persists it encrypted, and
     * flushes the WebView cookie store so a process kill right after the
     * solve cannot lose it.
     */
    fun saveFromCookieHeader(ctx: Context, url: String, cookieHeader: String, userAgent: String) {
        val host = CfSessionHosts.hostOf(url) ?: return
        val fresh = CfCookieParser.parseCookieHeader(cookieHeader)
        if (fresh.isEmpty()) return
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val existing = loadLocked(ctx, host, now)
            val merged = existing?.mergedWith(fresh, now, userAgent)
                ?: CfSession(host = host, cookies = fresh, userAgent = userAgent, savedAtMs = now)
            save(ctx, merged)
        }
        flushWebViewCookies()
    }

    /** Merges Set-Cookie values observed on raw HTTP responses into the stored session. */
    fun mergeSetCookies(ctx: Context, url: String, setCookies: List<String>, userAgent: String) {
        if (setCookies.isEmpty()) return
        val host = CfSessionHosts.hostOf(url) ?: return
        val now = System.currentTimeMillis()
        val fresh = setCookies.mapNotNull { CfCookieParser.parseSetCookie(it, now) }
        if (fresh.isEmpty()) return
        synchronized(lock) {
            val existing = loadLocked(ctx, host, now)
            // Only persist raw-HTTP cookies once a session exists or a
            // clearance cookie appears; otherwise every tracker cookie from
            // every embed host would accumulate in encrypted storage.
            if (existing == null && fresh.none { it.name == "cf_clearance" }) return
            val merged = existing?.mergedWith(fresh, now, userAgent)
                ?: CfSession(host = host, cookies = fresh, userAgent = userAgent, savedAtMs = now)
            if (merged.cookies.isEmpty()) {
                invalidateLocked(ctx, host)
            } else {
                save(ctx, merged)
            }
        }
    }

    // ------------------------------------------------------------------ load

    /**
     * The valid stored session serving [host] (exact host, www variant, or a
     * parent-domain session after a canonical-host redirect), or null.
     * Expired/corrupt entries are deleted on sight.
     */
    fun load(ctx: Context, host: String): CfSession? {
        val now = System.currentTimeMillis()
        return synchronized(lock) { loadLocked(ctx, host, now) }
    }

    fun loadForUrl(ctx: Context, url: String): CfSession? =
        CfSessionHosts.hostOf(url)?.let { load(ctx, it) }

    private fun loadLocked(ctx: Context, host: String, nowMs: Long): CfSession? {
        for (candidate in CfSessionHosts.candidateKeys(host)) {
            val blob = prefs(ctx).getString(keyFor(candidate), null) ?: continue
            val session = decrypt(blob)?.let { CfSessionCodec.decode(it) }
            if (session == null || !session.isValidAt(nowMs)) {
                prefs(ctx).edit().remove(keyFor(candidate)).apply()
                continue
            }
            if (CfSessionHosts.sessionServes(session.host, host)) return session
        }
        return null
    }

    /** Cookie header for a raw HTTP request, from the stored session only. */
    fun cookieHeaderFor(ctx: Context, url: String): String? {
        val host = CfSessionHosts.hostOf(url) ?: return null
        val session = load(ctx, host) ?: return null
        return session.cookieHeaderFor(host, System.currentTimeMillis())
    }

    // ------------------------------------------------------------ invalidate

    /** Drops the stored session for [host] (fresh challenge = truly expired). */
    fun invalidate(ctx: Context, host: String) {
        synchronized(lock) { invalidateLocked(ctx, host) }
    }

    fun invalidateForUrl(ctx: Context, url: String) {
        CfSessionHosts.hostOf(url)?.let { invalidate(ctx, it) }
    }

    private fun invalidateLocked(ctx: Context, host: String) {
        val editor = prefs(ctx).edit()
        for (candidate in CfSessionHosts.candidateKeys(host)) {
            editor.remove(keyFor(candidate))
        }
        editor.apply()
    }

    // ------------------------------------------------------- WebView restore

    /**
     * Pushes every valid stored session back into the WebView CookieManager.
     * Called on first SiteClient creation and when a WebView is created, so a
     * cold start resumes solved sessions before any fetch. Idempotent.
     */
    fun restoreIntoWebView(ctx: Context) {
        if (restoredToWebView) return
        synchronized(lock) {
            if (restoredToWebView) return
            restoredToWebView = true
            val now = System.currentTimeMillis()
            val cm = try {
                CookieManager.getInstance()
            } catch (e: Exception) {
                return
            }
            cm.setAcceptCookie(true)
            for ((_, value) in prefs(ctx).all) {
                val blob = value as? String ?: continue
                val session = decrypt(blob)?.let { CfSessionCodec.decode(it) } ?: continue
                if (!session.isValidAt(now)) continue
                val base = "https://${session.host}/"
                for (cookie in session.liveCookies(now)) {
                    cm.setCookie(base, webViewCookieValue(cookie))
                }
            }
            flushWebViewCookies()
        }
    }

    private fun webViewCookieValue(cookie: CfCookie): String {
        val sb = StringBuilder()
        sb.append(cookie.name).append('=').append(cookie.value)
        // Domain attribute only when the cookie was domain-scoped; host-only
        // cookies must stay host-only or they leak to sibling subdomains.
        cookie.domain?.let { sb.append("; Domain=").append(it) }
        sb.append("; Path=").append(cookie.path.ifBlank { "/" })
        if (cookie.secure || cookie.name == "cf_clearance") sb.append("; Secure")
        cookie.expiresAtMs?.let { sb.append("; Expires=").append(httpDate(it)) }
        return sb.toString()
    }

    private fun httpDate(epochMs: Long): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        return fmt.format(Date(epochMs))
    }

    /** Forces the WebView cookie DB to disk (it is otherwise flushed lazily). */
    fun flushWebViewCookies() {
        try {
            CookieManager.getInstance().flush()
        } catch (e: Exception) {
            // No WebView provider yet; cookies still live in memory.
        }
    }

    // ---------------------------------------------- legacy latch compatibility

    /**
     * Browser-mode latch: true while a valid solved session exists for the
     * host (raw OkHttp stays rejected on hostile networks even with valid
     * cookies, so fetches go through the hidden browser), or while a legacy
     * pre-v2 flag is present. Unlike the old flag this expires with the
     * session instead of latching forever.
     */
    fun needsBrowser(ctx: Context, host: String): Boolean {
        if (load(ctx, host) != null) return true
        val normalised = CfSessionHosts.normalize(host) ?: return false
        return ctx.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
            .getBoolean("$normalised|needsBrowser", false)
    }

    fun markBrowserNeeded(ctx: Context, host: String) {
        val normalised = CfSessionHosts.normalize(host) ?: return
        ctx.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("$normalised|needsBrowser", true).apply()
    }

    fun markSolved(ctx: Context, host: String) = markBrowserNeeded(ctx, host)

    fun clear(ctx: Context, host: String) {
        invalidate(ctx, host)
        val normalised = CfSessionHosts.normalize(host) ?: return
        ctx.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove("$normalised|solvedAt")
            .remove("$normalised|needsBrowser")
            .remove("$normalised|lastOkAt")
            .apply()
    }

    fun lastOkAt(ctx: Context, host: String): Long =
        load(ctx, host)?.savedAtMs ?: 0L

    fun markOk(ctx: Context, host: String) {
        // A successful fetch refreshes the stored session's saved-at so the
        // unknown-expiry cap measures from last proven use, not first solve.
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val session = loadLocked(ctx, host, now) ?: return
            save(ctx, session.copy(savedAtMs = now))
        }
    }

    // ------------------------------------------------------------- encryption

    private fun secretKey(): SecretKey? {
        return try {
            val ks = KeyStore.getInstance("AndroidKeyStore")
            ks.load(null)
            (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
                ?: run {
                    val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                    gen.init(
                        KeyGenParameterSpec.Builder(
                            KEY_ALIAS,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                        )
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256)
                            .build(),
                    )
                    gen.generateKey()
                }
        } catch (e: Exception) {
            null
        }
    }

    /** Base64(iv || ciphertext), or null when encryption is unavailable. */
    private fun encrypt(plain: String): String? {
        return try {
            val key = secretKey() ?: return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(iv + ct, Base64.NO_WRAP)
        } catch (e: Exception) {
            null
        }
    }

    private fun decrypt(blob: String): String? {
        return try {
            val key = secretKey() ?: return null
            val raw = Base64.decode(blob, Base64.NO_WRAP)
            if (raw.size <= GCM_IV_BYTES) return null
            val iv = raw.copyOfRange(0, GCM_IV_BYTES)
            val ct = raw.copyOfRange(GCM_IV_BYTES, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            // Corrupt blob, rotated/lost key (e.g. restored backup): the
            // session is unrecoverable and the caller deletes the entry.
            null
        }
    }
}
