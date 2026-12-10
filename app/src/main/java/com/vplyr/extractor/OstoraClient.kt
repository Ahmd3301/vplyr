package com.vplyr.extractor

import android.util.Base64
import com.vplyr.player.PlaylistItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The four values the settings screen collects for the Ostora source. */
data class OstoraConfig(
    val base: String,
    val userAgent: String,
    val aesKey: String,
    val aesIv: String,
)

/** Values that ship with the app; every one of them is editable in settings. */
object OstoraDefaults {
    const val BASE = "https://mzqvyjnwmmx208e1srpd5nwtzka0whnxi9kbiycqgvv989kfo4.sa036.shop/api/v6.2"
    const val UA = "ostora-5.5"
    const val AES_KEY = "4e5c6d1a8b3fe8137a3b9df26a9c4de195267b8e6f6c0b4e1c3ae1d27f2b4e6f"
    const val AES_IV = "a9c21f8d7e6b4a9db12e4f9d5c1a7b8e"
}

sealed class OstoraResult {
    data class Success(val title: String, val items: List<PlaylistItem>, val via: String) : OstoraResult()
    data class Failure(val reason: String) : OstoraResult()
}

/**
 * Reads the Ostora source the way the wrapper script does: one encrypted
 * category endpoint, AES-256-CBC with no padding flag, page count taken from
 * data.pagination.pages. Everything it returns is already the shape the player
 * accepts, so nothing here changes playback behaviour.
 */
object OstoraClient {
    /** The same ten sections the wrapper serves; movie ids live only in these. */
    private val SECTIONS = linkedMapOf(
        "os-ar-series" to 18,
        "os-rn-series" to 31,
        "os-arall-movies" to 334,
        "os-ar26-movies" to 7038,
        "os-ar25-movies" to 104,
        "os-ar24-movies" to 4125,
        "os-ar23-movies" to 3800,
        "os-ar22-movies" to 3041,
        "os-ar21-movies" to 1650,
        "os-ar20-movies" to 414,
    )
    private val CATEGORY_IDS = SECTIONS.values.toList()
    private const val MAX_PAGES = 50

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private sealed class CategoryAnswer {
        class Found(val root: JSONObject) : CategoryAnswer()
        object NotFound : CategoryAnswer()
        class Error(val reason: String) : CategoryAnswer()
    }

    /** id -> the listing row it came from, so a movie id resolves in one sweep. */
    private val index = HashMap<String, JSONObject>()

    /**
     * The bot sends either a section slug ("os-ar26-movies") or a numeric work
     * id; both are accepted here.
     */
    suspend fun openWork(cfg: OstoraConfig, workId: String): OstoraResult = withContext(Dispatchers.IO) {
        val raw = workId.trim()
        if (raw.isEmpty()) return@withContext OstoraResult.Failure("work id is empty")
        if (cfg.base.isBlank()) return@withContext OstoraResult.Failure("BASE is empty in settings")

        val slugId = SECTIONS[raw.lowercase()]
        val id = slugId?.toString() ?: raw
        if (!id.all { it.isDigit() }) {
            return@withContext OstoraResult.Failure("unknown work \"$raw\" (not a section slug or a numeric id)")
        }

        val pages = allPages(cfg, id)
        if (pages is Pages.Found) return@withContext toPlaylist(cfg, pages.rows, pages.name, "category")
        if (pages is Pages.Error) return@withContext OstoraResult.Failure(pages.reason)
        // A section slug that returned nothing is a source error, not a lookup.
        if (slugId != null) return@withContext OstoraResult.Failure("section \"$raw\" returned no items")

        // Movie ids are not category ids: they only exist inside the section
        // listings, so the id is looked up there before giving up.
        val row = indexLookup(cfg, id)
            ?: return@withContext OstoraResult.Failure("unknown work id $id (no such category, and not in any section)")
        val single = row.second
        val item = toItem(cfg, single) ?: return@withContext OstoraResult.Failure("work $id has no stream in the listing")
        OstoraResult.Success(item.title, listOf(item), "index")
    }

    // ------------------------------------------------------------------ fetch

    private fun get(cfg: OstoraConfig, url: String): Pair<Int, JSONObject?> {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", cfg.userAgent.ifBlank { OstoraDefaults.UA })
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                response.code to decrypt(body, cfg.aesKey, cfg.aesIv)
            }
        } catch (e: Exception) {
            0 to null
        }
    }

    private fun decrypt(body: String, keyHex: String, ivHex: String): JSONObject? {
        val compact = body.filterNot { it.isWhitespace() }
        if (compact.isEmpty()) return null
        val key = hexBytes(keyHex) ?: keyHex.trim().toByteArray(Charsets.UTF_8)
        val iv = hexBytes(ivHex) ?: ivHex.trim().toByteArray(Charsets.UTF_8)
        if (key.size != 16 && key.size != 24 && key.size != 32) return null
        if (iv.size != 16) return null
        return try {
            val raw = Base64.decode(compact, Base64.DEFAULT)
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val plain = cipher.doFinal(raw)
            // the source pads PKCS7 itself; strip it by hand because the cipher
            // was initialised without padding
            val pad = plain.last().toInt() and 0xFF
            val end = if (pad in 1..16 && pad <= plain.size) plain.size - pad else plain.size
            val text = String(plain, 0, end, Charsets.UTF_8).trim()
            JSONObject(text)
        } catch (e: Exception) {
            null
        }
    }

    private fun hexBytes(value: String): ByteArray? {
        val v = value.trim()
        if (v.isEmpty() || v.length % 2 != 0) return null
        if (!v.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
        return ByteArray(v.length / 2) { i -> ((Character.digit(v[i * 2], 16) shl 4) + Character.digit(v[i * 2 + 1], 16)).toByte() }
    }

    private sealed class Pages {
        class Found(val rows: List<JSONObject>, val name: String) : Pages()
        object Empty : Pages()
        class Error(val reason: String) : Pages()
    }

    /** Every page of one category, the way the wrapper walks data.pagination.pages. */
    private fun allPages(cfg: OstoraConfig, id: String): Pages {
        val rows = ArrayList<JSONObject>()
        var name = ""
        var page = 1
        var pages = 1
        while (page <= minOf(pages, MAX_PAGES)) {
            val url = baseUrl(cfg) + "/category/" + id + if (page == 1) "" else "?page=" + page
            val (code, root) = get(cfg, url)
            if (code == 0) return Pages.Error("network error reaching the source")
            if (code == 404) return Pages.Empty
            if (root == null) {
                return Pages.Error("source replied $code but the body did not decrypt (check AES_KEY / AES_IV)")
            }
            val data = root.optJSONObject("data")
            if (code != 200 || data == null) {
                val message = root.optString("message").ifBlank { "http $code" }
                return Pages.Error("source said: " + message)
            }
            if (name.isEmpty()) name = data.optString("name")
            val items = data.optJSONArray("items") ?: break
            for (i in 0 until items.length()) items.optJSONObject(i)?.let { rows.add(it) }
            data.optJSONObject("pagination")?.optString("pages")?.toIntOrNull()?.let { pages = it }
            page++
        }
        if (rows.isEmpty()) return Pages.Empty
        return Pages.Found(rows, name.ifBlank { "Ostora" })
    }

    /** Sweeps the section listings once, then answers from memory. */
    private fun indexLookup(cfg: OstoraConfig, id: String): Pair<Int, JSONObject>? {
        index[id]?.let { return 0 to it }
        for (categoryId in CATEGORY_IDS) {
            var page = 1
            var pages = 1
            while (page <= minOf(pages, MAX_PAGES)) {
                val (code, root) = get(cfg, baseUrl(cfg) + "/category/$categoryId?page=$page")
                if (code != 200 || root == null) break
                val data = root.optJSONObject("data") ?: break
                val items = data.optJSONArray("items") ?: break
                for (i in 0 until items.length()) {
                    val row = items.optJSONObject(i) ?: continue
                    val rowId = row.optString("id")
                    if (rowId.isBlank()) continue
                    index[rowId] = row
                }
                index[id]?.let { return categoryId to it }
                data.optJSONObject("pagination")?.optString("pages")?.toIntOrNull()?.let { pages = it }
                page++
            }
        }
        return null
    }

    private fun baseUrl(cfg: OstoraConfig): String = cfg.base.trim().trimEnd('/')

    // ---------------------------------------------------------------- mapping

    private fun toPlaylist(cfg: OstoraConfig, rows: List<JSONObject>, name: String, via: String): OstoraResult {
        val list = ArrayList<PlaylistItem>(rows.size)
        for (row in rows) toItem(cfg, row)?.let { list.add(it) }
        if (list.isEmpty()) return OstoraResult.Failure("no playable streams in this work")
        return OstoraResult.Success(name, list, via)
    }

    /**
     * ClearKey material arrives base64 (standard or url-safe, padded or not)
     * and the player is fed hex, the same shape the bot produced. Anything
     * that will not decode is passed through untouched rather than dropped.
     */
    private fun toHex(token: String): String? {
        val t = token.trim()
        if (t.isEmpty()) return null
        if (t.length % 2 == 0 && t.length >= 32 && t.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            return t.lowercase()
        }
        return try {
            val clean = t.replace('-', '+').replace('_', '/')
            val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
            val bytes = Base64.decode(padded, Base64.DEFAULT)
            if (bytes.isEmpty()) t else bytes.joinToString("") { String.format("%02x", it) }
        } catch (e: Exception) {
            t
        }
    }

    /**
     * source looks like "413<F>https://host/x.m3u8?token=..." and, for DASH,
     * ".../manifest.mpd###<kid>:<key>". The prefix is dropped, the DRM pair is
     * passed through exactly as the source wrote it.
     */
    private fun toItem(cfg: OstoraConfig, row: JSONObject): PlaylistItem? {
        var raw = row.optString("source").trim()
        if (raw.isEmpty()) raw = row.optString("download").trim()
        if (raw.isEmpty()) return null
        val marker = raw.indexOf("<F>")
        if (marker >= 0) raw = raw.substring(marker + 3)
        var kid: String? = null
        var key: String? = null
        val hash = raw.indexOf("###")
        if (hash >= 0) {
            val tail = raw.substring(hash + 3)
            raw = raw.substring(0, hash)
            val parts = tail.split(":")
            if (parts.size >= 2) {
                // The source writes the pair as <kid>:<key> and in base64. The
                // bot converted both to hex before handing them to the player,
                // and that is the form that decrypted on the device, so the
                // same conversion happens here.
                kid = toHex(parts[0])
                key = toHex(parts[1])
            }
        }
        if (raw.isBlank()) return null
        val title = row.optString("name").ifBlank { row.optString("title").ifBlank { "Untitled" } }
        val agent = row.optString("agent").ifBlank { cfg.userAgent.ifBlank { OstoraDefaults.UA } }
        return PlaylistItem(
            title = title,
            src = raw,
            userAgent = agent,
            drmKey = key,
            drmKid = kid,
        )
    }
}
