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
    private val CATEGORY_IDS = listOf(18, 31, 334, 7038, 104, 4125, 3800, 3041, 1650, 414)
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

    suspend fun openWork(cfg: OstoraConfig, workId: String): OstoraResult = withContext(Dispatchers.IO) {
        val id = workId.trim()
        if (id.isEmpty()) return@withContext OstoraResult.Failure("work id is empty")
        if (!id.all { it.isDigit() }) return@withContext OstoraResult.Failure("work id must be numeric (got $id)")
        if (cfg.base.isBlank()) return@withContext OstoraResult.Failure("BASE is empty in settings")

        when (val direct = category(cfg, id)) {
            is CategoryAnswer.Found -> return@withContext toPlaylist(cfg, direct.root, "category")
            is CategoryAnswer.Error -> return@withContext OstoraResult.Failure(direct.reason)
            CategoryAnswer.NotFound -> Unit
        }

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

    private fun category(cfg: OstoraConfig, id: String): CategoryAnswer {
        val (code, root) = get(cfg, baseUrl(cfg) + "/category/" + id)
        if (code == 0) return CategoryAnswer.Error("network error reaching the source")
        if (code == 404) return CategoryAnswer.NotFound
        if (root == null) return CategoryAnswer.Error("source replied $code but the body did not decrypt (check AES_KEY / AES_IV)")
        val data = root.optJSONObject("data")
        if (code != 200 || data == null) {
            val message = root.optString("message").ifBlank { "http $code" }
            return CategoryAnswer.Error("source said: $message")
        }
        return CategoryAnswer.Found(root)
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

    private fun toPlaylist(cfg: OstoraConfig, root: JSONObject, via: String): OstoraResult {
        val data = root.optJSONObject("data") ?: root
        val items = data.optJSONArray("items")
            ?: return OstoraResult.Failure("the source returned no list for this work")
        val list = ArrayList<PlaylistItem>(items.length())
        for (i in 0 until items.length()) {
            val row = items.optJSONObject(i) ?: continue
            toItem(cfg, row)?.let { list.add(it) }
        }
        if (list.isEmpty()) return OstoraResult.Failure("no playable streams in this work")
        val name = data.optString("name").ifBlank { "Ostora" }
        return OstoraResult.Success(name, list, via)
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
                kid = parts[0].trim().ifBlank { null }
                key = parts[1].trim().ifBlank { null }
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
