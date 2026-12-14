package com.vplyr.extractor

import java.net.URL
import java.security.MessageDigest

/**
 * Shared pure-logic helpers for the five extractors (audit 7/18/23/26/28/37/38).
 *
 * Everything here is Android-free so it stays unit-testable on the JVM; the one
 * exception is [debugLog], which reaches android.util.Log reflectively and is
 * gated on BuildConfig.DEBUG (also read reflectively, because BuildConfig
 * generation depends on the app module's buildFeatures flag — a direct
 * reference would not compile if that flag is off).
 */
internal object ExtractorKit {

    // ------------------------------------------------------------------
    // HTML entities / names
    // ------------------------------------------------------------------

    private val NAMED_ENTITIES = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
        "nbsp" to " ", "ndash" to "–", "mdash" to "—", "hellip" to "…",
        "laquo" to "«", "raquo" to "»", "copy" to "©", "reg" to "®",
        "trade" to "™", "middot" to "·", "bull" to "•", "deg" to "°",
        "plusmn" to "±", "times" to "×", "divide" to "÷", "frac12" to "½",
        "eacute" to "é", "egrave" to "è", "agrave" to "à", "ccedil" to "ç",
        "ouml" to "ö", "uuml" to "ü", "auml" to "ä", "szlig" to "ß",
        "rsquo" to "’", "lsquo" to "‘", "rdquo" to "”", "ldquo" to "“",
        "sbquo" to "‚", "bdquo" to "„", "prime" to "′", "Prime" to "″",
        "lsaquo" to "‹", "rsaquo" to "›", "euro" to "€", "pound" to "£",
        "yen" to "¥", "cent" to "¢", "sect" to "§", "para" to "¶",
        "dagger" to "†", "Dagger" to "‡", "permil" to "‰", "infin" to "∞",
        "ne" to "≠", "le" to "≤", "ge" to "≥", "minus" to "−",
        "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ",
        "pi" to "π", "omega" to "ω", "Omega" to "Ω",
        "larr" to "←", "uarr" to "↑", "rarr" to "→", "darr" to "↓",
        "harr" to "↔", "spades" to "♠", "clubs" to "♣", "hearts" to "♥",
        "diams" to "♦", "check" to "✓", "cross" to "✗", "star" to "★",
    )

    private val ENTITY_RX = Regex("""&(#x[0-9a-fA-F]+|#\d+|[A-Za-z][A-Za-z0-9]+);""")

    /** Decodes numeric (decimal + hex) and common named HTML entities, one pass. */
    fun htmlUnescape(s: String): String {
        if (!s.contains('&')) return s
        return ENTITY_RX.replace(s) { m ->
            val body = m.groupValues[1]
            when {
                body.startsWith("#x", ignoreCase = true) ->
                    body.substring(2).toIntOrNull(16)?.let { codePointToString(it) } ?: m.value
                body.startsWith("#") ->
                    body.substring(1).toIntOrNull()?.let { codePointToString(it) } ?: m.value
                else -> NAMED_ENTITIES[body] ?: m.value
            }
        }
    }

    private fun codePointToString(cp: Int): String? =
        if (cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF) String(Character.toChars(cp)) else null

    private val TAG_RX = Regex("<[^>]+>")
    private val WS_RX = Regex("""\s+""")

    /** Tag-strip + entity decode + whitespace collapse (site rules stay local). */
    fun cleanText(s: String): String =
        htmlUnescape(s.replace(TAG_RX, " ")).replace(WS_RX, " ").trim()

    // ------------------------------------------------------------------
    // URL handling
    // ------------------------------------------------------------------

    fun hostOf(url: String): String = try {
        URL(url).host.orEmpty()
    } catch (e: Exception) {
        ""
    }

    /** scheme://host[:port] of [url], or null when it does not parse. */
    fun originOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return try {
            val u = URL(url.trim())
            if (u.protocol != "http" && u.protocol != "https") return null
            val port = if (u.port > 0 && u.port != u.defaultPort) ":${u.port}" else ""
            "${u.protocol}://${u.host}$port"
        } catch (e: Exception) {
            null
        }
    }

    /** True only for a real http:// or https:// URL (rejects "httpevil…", file:, …). */
    fun isHttpUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val s = url.trim()
        return s.startsWith("https://", ignoreCase = true) ||
            s.startsWith("http://", ignoreCase = true)
    }

    /**
     * Cleans a URL scraped from HTML/JS: entity-decodes, unescapes `\/` and
     * `\u0026` (JSON string escapes) — but does NOT strip every backslash,
     * which could corrupt a signed path (audit 26).
     */
    fun cleanUrl(u: String): String = htmlUnescape(u.trim())
        .replace("\\/", "/")
        .replace("\\u0026", "&")
        .replace("\\u003d", "=")
        .trim()

    /**
     * Resolves [ref] (absolute, protocol-relative, root-relative or relative)
     * against [base] with real URL semantics. Returns null for blank refs and
     * for non-http(s) schemes (javascript:, file:, content:, data:, …).
     * Cleartext http is kept: some stream CDNs still serve it, and rejecting
     * it would break working servers (audit 27 decision — see NOTES).
     */
    fun absUrl(ref: String?, base: String?): String? {
        if (ref.isNullOrBlank()) return null
        val s = cleanUrl(ref)
        if (s.isBlank()) return null
        val lower = s.lowercase()
        if (lower.startsWith("javascript:") || lower.startsWith("data:") ||
            lower.startsWith("file:") || lower.startsWith("content:") ||
            lower.startsWith("blob:") || lower.startsWith("about:")
        ) {
            return null
        }
        if (s.startsWith("//")) return "https:$s"
        if (isHttpUrl(s)) return s
        if (base.isNullOrBlank()) return null
        return try {
            val resolved = URL(URL(base), s)
            if (resolved.protocol == "http" || resolved.protocol == "https") {
                resolved.toString()
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    private val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

    /** RFC 3986 percent-encoding for one path segment or query value. */
    fun percentEncode(value: String): String {
        val sb = StringBuilder()
        for (b in value.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt().toChar()
            if (c in UNRESERVED) sb.append(c) else sb.append('%').append("%02X".format(b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    /**
     * Percent-decodes %XX sequences only. Unlike URLDecoder this never turns
     * '+' into a space, so signed URLs/tokens survive (audit 25). Malformed
     * sequences are left untouched instead of throwing.
     */
    fun percentDecode(value: String): String {
        if (!value.contains('%')) return value
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '%' && i + 2 < value.length) {
                val hex = value.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    bytes.write(hex)
                    i += 3
                    continue
                }
            }
            bytes.write(c.toString().toByteArray(Charsets.UTF_8))
            i++
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    /** Adds/replaces nothing: appends [name]=percentEncoded([value]) to [url]. */
    fun withQueryParam(url: String, name: String, value: String): String {
        val sep = if (url.contains('?')) "&" else "?"
        return url + sep + percentEncode(name) + "=" + percentEncode(value)
    }

    // ------------------------------------------------------------------
    // Stable server ids (audit 16)
    // ------------------------------------------------------------------

    /**
     * "<prefix>:<12 hex of SHA-256(key)>". The prefix keeps the old id family
     * (player:/srv:/videotube:…); the hash makes the id follow the embed URL
     * instead of the position, so a page reorder cannot silently retarget an
     * explicit pick. Ids are not persisted (the saved default is the label),
     * so the format change is safe.
     */
    fun stableId(prefix: String, key: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val hex = digest.take(6).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return "$prefix:$hex"
    }

    // ------------------------------------------------------------------
    // Attribute-order-independent tag parsing (audit 18)
    // ------------------------------------------------------------------

    /** Value of attribute [name] inside a tag's attribute string, any order/quote. */
    fun attr(attrs: String, name: String): String? {
        val rx = Regex(
            """(?i)(?:^|\s)""" + Regex.escape(name) + """\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""",
        )
        val m = rx.find(attrs) ?: return null
        return htmlUnescape(m.groupValues[1].ifEmpty { m.groupValues[2].ifEmpty { m.groupValues[3] } })
    }

    /** All `<tag …>inner</tag>` pairs as (attributeString, innerHtml). */
    fun tagsWithInner(html: String, tag: String): List<Pair<String, String>> {
        val rx = Regex(
            """<""" + tag + """\b([^>]*)>([\s\S]*?)</""" + tag + """>""",
            RegexOption.IGNORE_CASE,
        )
        return rx.findAll(html).map { it.groupValues[1] to it.groupValues[2] }.toList()
    }

    /** All `<tag …>` attribute strings (void/self-closing friendly). */
    fun tagAttrs(html: String, tag: String): List<String> {
        val rx = Regex("""<""" + tag + """\b([^>]*)>""", RegexOption.IGNORE_CASE)
        return rx.findAll(html).map { it.groupValues[1] }.toList()
    }

    /**
     * Scope starting at the first element whose class contains [classMarker],
     * bounded by the next unrelated landmark (footer/related/comments) or the
     * end of the document — NOT by the first nested closing tag, which used to
     * truncate episode/season lists (audit 19). Falls back to the whole
     * document when the container is absent (callers filter by link shape).
     */
    fun containerScope(html: String, classMarker: String): String {
        val start = Regex(
            """<[a-z][^>]*class\s*=\s*["'][^"']*""" + Regex.escape(classMarker) + """[^"']*["'][^>]*>""",
            RegexOption.IGNORE_CASE,
        ).find(html) ?: return html
        val rest = html.substring(start.range.first)
        val end = Regex(
            """<(?:footer|section|div|aside)[^>]*class\s*=\s*["'][^"']*(?:related|recommend|similar|footer|comments|sidebar|widget)[^"']*["']""",
            RegexOption.IGNORE_CASE,
        ).find(rest, startIndex = 1)
        return if (end != null) rest.substring(0, end.range.first) else rest
    }

    // ------------------------------------------------------------------
    // Episode numbering (audit 20)
    // ------------------------------------------------------------------

    private val EP_TEXT_RX = Regex(
        """(?<![A-Za-z])(?:الحلقة|الحلقه|حلقة|حلقه|episode|ep\.?)\s*[-#:]?\s*0*(\d{1,4})(?!\d)""",
        RegexOption.IGNORE_CASE,
    )
    private val EP_URL_RX = Regex(
        """(?<![A-Za-z])(?:الحلقة|الحلقه|حلقة|حلقه|episode|ep)[-_]?0*(\d{1,4})(?!\d)""",
        RegexOption.IGNORE_CASE,
    )
    private val EP_TRAILING_RX = Regex("""[-_/]0*(\d{1,4})/?$""")
    private val BARE_NUM_RX = Regex("""(?<!\d)0*(\d{1,4})(?!\d)""")

    /**
     * Episode number from anchor text first, then the URL slug. Explicit
     * markers (الحلقة N / episode N / ep-N) win; a bare number is only used
     * when it is not a plausible year (1900–2099) or quality (360…2160).
     * Returns null when nothing trustworthy is present — callers assign a
     * sequential fallback instead of dropping the episode.
     */
    fun episodeNumber(text: String, url: String): Int? {
        val decodedUrl = percentDecode(url)
        EP_TEXT_RX.find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { if (it > 0) return it }
        EP_URL_RX.find(decodedUrl)?.groupValues?.get(1)?.toIntOrNull()?.let { if (it > 0) return it }
        // Bare number in the anchor text (e.g. a lone "12" chip).
        for (m in BARE_NUM_RX.findAll(text)) {
            val n = m.groupValues[1].toIntOrNull() ?: continue
            if (n in 1..999 && n !in QUALITY_NUMBERS) return n
        }
        EP_TRAILING_RX.find(decodedUrl.trimEnd('/'))?.groupValues?.get(1)?.toIntOrNull()
            ?.let { if (it in 1..999 && it !in QUALITY_NUMBERS) return it }
        return null
    }

    private val QUALITY_NUMBERS = setOf(240, 360, 480, 720, 1080, 1440, 2160)

    /**
     * Fills missing numbers with the smallest unused positive integers in
     * document order and returns (number, url) pairs sorted by number.
     * Duplicate numbers from the site are kept (dedupe is by URL, upstream).
     */
    fun numberEpisodes(refs: List<Pair<Int?, String>>): List<Pair<Int, String>> {
        val used = refs.mapNotNull { it.first }.toMutableSet()
        var next = 1
        val numbered = refs.map { (num, url) ->
            if (num != null) {
                num to url
            } else {
                while (next in used) next++
                used.add(next)
                next to url
            }
        }
        return numbered.sortedBy { it.first }
    }

    // ------------------------------------------------------------------
    // Dean-Edwards packer (audit 7/37)
    // ------------------------------------------------------------------

    private const val PACK_ALPHABET =
        "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

    /** Base-[radix] encoding with the packer alphabet; radix up to 62. */
    fun packerToken(n: Int, radix: Int): String {
        if (n == 0) return "0"
        if (radix < 2 || radix > 62) return n.toString()
        var x = n
        val sb = StringBuilder()
        while (x > 0) {
            sb.append(PACK_ALPHABET[x % radix])
            x /= radix
        }
        return sb.reverse().toString()
    }

    private val TOKEN_RX = Regex("""\b[0-9A-Za-z]+\b""")

    /**
     * Single-pass unpack: one regex scan over the payload, dictionary lookup
     * per token. Supports radix up to 62 (Kotlin's Int.toString caps at 36,
     * which silently broke TopCinema/EgyDead on radix-62 packs) and never
     * interprets '$' or '\' in dictionary words (lambda replacement).
     */
    fun unpackDeanEdwards(payload: String, radix: Int, count: Int, dictionary: List<String>): String {
        if (count <= 0 || dictionary.isEmpty()) return payload
        val map = HashMap<String, String>(count)
        for (i in 0 until minOf(count, dictionary.size)) {
            val word = dictionary[i]
            if (word.isNotEmpty()) map[packerToken(i, radix)] = word
        }
        if (map.isEmpty()) return payload
        return TOKEN_RX.replace(payload) { m -> map[m.value] ?: m.value }
    }

    private val PACK_RX = Regex(
        """eval\(function\(p,a,c,k,e,d\)[\s\S]*?\}\('([\s\S]*?)',(\d+),(\d+),'([\s\S]*?)'\.split\('\|'\)""",
    )

    /** Page HTML plus every unpacked Dean-Edwards block, via StringBuilder. */
    fun unpackAll(html: String): String {
        val blocks = PACK_RX.findAll(html).toList()
        if (blocks.isEmpty()) return html
        val sb = StringBuilder(html.length + 4096)
        sb.append(html)
        for (m in blocks) {
            try {
                sb.append('\n').append(
                    unpackDeanEdwards(
                        m.groupValues[1],
                        m.groupValues[2].toInt(),
                        m.groupValues[3].toInt(),
                        m.groupValues[4].split('|'),
                    ),
                )
            } catch (e: Exception) {
                // Malformed block: raw text may already contain the URL.
            }
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------
    // Master / stream URL scan (audit 21)
    // ------------------------------------------------------------------

    private val FILE_M3U8_RX = Regex(
        """["']?file["']?\s*[:=]\s*["']([^"']+?\.m3u8[^"']*)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val HLS_KEY_RX = Regex(
        """["']?hls\d?["']?\s*[:=]\s*["']([^"']+?\.m3u8[^"']*)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val QUOTED_M3U8_RX = Regex("""["']((?:https?:)?//[^"']+?\.m3u8[^"']*)["']""", RegexOption.IGNORE_CASE)
    private val BARE_M3U8_RX = Regex("""https?://[^\s"'<>]+?\.m3u8[^\s"'<>]*""", RegexOption.IGNORE_CASE)
    private val AD_LIKE_RX = Regex(
        """preview|/ads?/|adserver|doubleclick|googlesyndication|popads|propeller""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Finds the playable .m3u8 in (possibly unpacked) embed HTML. Preference:
     * `file:` config value → `hls*:` config value → quoted absolute URL → bare
     * URL. The file name need not literally be master.m3u8. Obvious
     * preview/ad candidates are skipped when a cleaner one exists in the same
     * tier. Relative values resolve against [baseUrl] when given.
     */
    fun findMaster(haystack: String, baseUrl: String? = null): String? {
        val tiers = listOf(FILE_M3U8_RX, HLS_KEY_RX, QUOTED_M3U8_RX, BARE_M3U8_RX)
        for ((tierIndex, rx) in tiers.withIndex()) {
            val candidates = rx.findAll(haystack)
                .map { if (tierIndex == tiers.lastIndex) it.value else it.groupValues[1] }
                .mapNotNull { absUrl(it, baseUrl) }
                .distinct()
                .toList()
            if (candidates.isEmpty()) continue
            return candidates.firstOrNull { !AD_LIKE_RX.containsMatchIn(it) } ?: candidates.first()
        }
        return null
    }

    /** Best iframe src: skips obvious ad iframes; first remaining wins. */
    fun bestIframeSrc(html: String): String? {
        val srcs = tagAttrs(html, "iframe")
            .mapNotNull { attr(it, "src") ?: attr(it, "data-src") }
            .filter { it.isNotBlank() }
        if (srcs.isEmpty()) return null
        return srcs.firstOrNull { !AD_LIKE_RX.containsMatchIn(it) } ?: srcs.first()
    }

    // ------------------------------------------------------------------
    // Trace / log hygiene (audit 28)
    // ------------------------------------------------------------------

    /** scheme://host/path with query and fragment stripped (tokens live there). */
    fun redactUrl(url: String?): String {
        if (url.isNullOrBlank()) return "?"
        return try {
            val u = URL(url.trim())
            val port = if (u.port > 0 && u.port != u.defaultPort) ":${u.port}" else ""
            "${u.protocol}://${u.host}$port${u.path}"
        } catch (e: Exception) {
            url.substringBefore('?').substringBefore('#').take(80)
        }
    }

    private val URL_IN_TEXT_RX = Regex("""https?://[^\s"']+""")

    /** Short, query-free error summary safe for traces and error messages. */
    fun shortErr(e: Throwable): String {
        val raw = (e.message ?: e.javaClass.simpleName).replace(WS_RX, " ").trim()
        val redacted = URL_IN_TEXT_RX.replace(raw) { redactUrl(it.value) }
        return (e.javaClass.simpleName + ": " + redacted).take(160)
    }

    private val debugEnabled: Boolean by lazy {
        try {
            val cls = Class.forName("com.vplyr.BuildConfig")
            cls.getField("DEBUG").getBoolean(null)
        } catch (e: Throwable) {
            false
        }
    }

    /** Log.d only in debug builds; a no-op on the JVM (unit tests). */
    fun debugLog(tag: String, message: String) {
        if (!debugEnabled) return
        try {
            val log = Class.forName("android.util.Log")
            log.getMethod("d", String::class.java, String::class.java)
                .invoke(null, tag, message.take(1000))
        } catch (e: Throwable) {
            // Not on Android (unit tests) — tracing still goes to lastTrace().
        }
    }

    // ------------------------------------------------------------------
    // Synchronized single-entry TTL cache (audit 17)
    // ------------------------------------------------------------------

    /**
     * One-entry cache shared by listServers/resolveStream. All access is
     * synchronized (concurrent list/resolve could otherwise read another
     * episode's servers) and entries expire after [ttlMs] so a rotated embed
     * is not served for the whole process lifetime.
     */
    class SingleEntryCache<K, V>(private val ttlMs: Long) {
        private var key: K? = null
        private var value: V? = null
        private var storedAtMs: Long = 0L

        @Synchronized
        fun get(k: K, nowMs: Long = System.currentTimeMillis()): V? {
            if (key != k) return null
            if (nowMs - storedAtMs > ttlMs) {
                key = null
                value = null
                return null
            }
            return value
        }

        @Synchronized
        fun put(k: K, v: V, nowMs: Long = System.currentTimeMillis()) {
            key = k
            value = v
            storedAtMs = nowMs
        }

        @Synchronized
        fun clear() {
            key = null
            value = null
        }
    }
}
