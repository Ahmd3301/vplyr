package com.vplyr.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.content.pm.ApplicationInfo
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.vplyr.R
import com.vplyr.extractor.BrowserNotReadyException
import com.vplyr.extractor.BrowserReadiness
import com.vplyr.extractor.CfSessionStore
import com.vplyr.extractor.CloudflareGate
import com.vplyr.theme.PlyrColors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import java.net.URL
import kotlin.coroutines.resume

/**
 * Main-frame navigation policy for the challenge/hidden WebViews.
 *
 * The manual challenge page is pinned to the challenge host (its subdomains
 * and sibling subdomains of the same registrable domain, for canonical-host
 * redirects) plus Cloudflare's own domains, which the interstitial needs.
 * The hidden runner must load arbitrary embed hosts by design, so it gets
 * the scheme allowlist only. file:/content:/intent:/data:/javascript:
 * navigations are always refused; about:blank stays allowed (initial page).
 * Subframe loads (Turnstile iframe, player embeds) are not gated here.
 */
internal object WebViewNavPolicy {
    fun isSchemeAllowed(targetUrl: String?): Boolean {
        if (targetUrl.isNullOrBlank()) return false
        if (targetUrl == "about:blank") return true
        return try {
            URL(targetUrl).protocol == "https"
        } catch (e: Exception) {
            false
        }
    }

    fun isAllowedForChallenge(targetUrl: String?, challengeHost: String?): Boolean {
        if (!isSchemeAllowed(targetUrl)) return false
        if (targetUrl == "about:blank") return true
        val host = try {
            URL(targetUrl).host?.lowercase()
        } catch (e: Exception) {
            null
        } ?: return false
        if (host == "cloudflare.com" || host.endsWith(".cloudflare.com")) return true
        val pinned = challengeHost?.lowercase()?.takeIf { it.isNotBlank() } ?: return true
        return host == pinned || host.endsWith(".$pinned") ||
            registrableDomain(host) == registrableDomain(pinned)
    }

    /** Last two labels; good enough for the sites' canonical-host redirects. */
    private fun registrableDomain(host: String): String {
        val labels = host.split('.').filter { it.isNotEmpty() }
        return if (labels.size <= 2) host else labels.takeLast(2).joinToString(".")
    }

    fun hostOf(url: String?): String? = try {
        url?.let { URL(it).host?.lowercase() }
    } catch (e: Exception) {
        null
    }
}

@Volatile
private var webViewDebuggable: Boolean? = null

/**
 * Debug-build-only logging (debuggable flag = runtime equivalent of
 * BuildConfig.DEBUG; this module does not generate BuildConfig). Callers
 * must never pass cookie, token, query-string or body values.
 */
private fun debugLog(view: WebView?, tag: String, message: String) {
    val enabled = webViewDebuggable ?: try {
        val ctx = view?.context ?: return
        ((ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
            .also { webViewDebuggable = it }
    } catch (e: Exception) {
        false
    }
    if (enabled) {
        try {
            android.util.Log.d(tag, message)
        } catch (e: Exception) {
        }
    }
}

/** Runs page decoder scripts in a 1px hidden WebView (the in-app `vm sandbox`). */
class HiddenJsRunner {
    private val readiness = BrowserReadiness()
    private val attached = MutableStateFlow<Pair<WebView, Int>?>(null)
    private val _recreateRequests = MutableStateFlow(0)

    /** Bumped when the renderer dies; the host composable recreates the view. */
    val recreateRequests: StateFlow<Int> = _recreateRequests

    val isReady: Boolean get() = attached.value != null

    /**
     * Serialises every operation on the single shared 1px WebView: two
     * concurrent extractions must never navigate over each other. Public
     * entry points take the lock; internal helpers assume it is held (the
     * Mutex is not reentrant, so fetchJsonViaBrowser calls loadPageLocked).
     */
    private val opMutex = Mutex()

    /**
     * Generation counter, bumped at the start of every operation: tells
     * stale callbacks apart on the shared WebView (e.g. a posted load or
     * evaluate from an operation that timed out and released the lock).
     */
    private val opGen = java.util.concurrent.atomic.AtomicInteger(0)

    fun attach(view: WebView) {
        attached.value = view to readiness.onAttach()
    }

    /** Clears the live reference when [view] leaves composition. */
    fun detach(view: WebView) {
        val current = attached.value ?: return
        if (current.first === view && readiness.onDetach(current.second)) {
            attached.value = null
        }
    }

    /** Renderer died: drop the dead view and ask the host to recreate it. */
    fun onRenderProcessGone(view: WebView?) {
        val current = attached.value ?: return
        if (view != null && current.first !== view) return
        if (readiness.onRenderProcessGone(current.second)) {
            attached.value = null
            _recreateRequests.value = readiness.recreateRequests
        }
    }

    /**
     * Waits (bounded) for a WebView to attach instead of failing instantly
     * when extraction starts before composition or during recreation.
     */
    private suspend fun awaitWebView(timeoutMs: Long = 15_000): WebView =
        withTimeoutOrNull(timeoutMs) { attached.first { it != null }?.first }
            ?: throw BrowserNotReadyException()

    /** Loads a full page in the hidden browser and returns its HTML. */
    suspend fun loadPage(url: String, timeoutMs: Long = 60000): String? =
        opMutex.withLock { loadPageLocked(url, timeoutMs) }

    private suspend fun loadPageLocked(url: String, timeoutMs: Long): String? {
        val view = awaitWebView()
        val gen = opGen.incrementAndGet()
        return try {
            kotlinx.coroutines.withTimeout(timeoutMs) {
                view.post { safelyLoad(view, url, gen) }
                // Wait for the MAIN document (not subframes), then for its
                // content to settle: readyState complete plus a stable
                // document length across polls, exiting early when a
                // content marker (server list / embed / video) is present
                // or a challenge is visible. Replaces the old fixed
                // complete + 1.5s guess, which was both slow on fast pages
                // and short on slow player injection. onPageFinished alone
                // fires per subframe and would capture partial HTML.
                var elapsed = 0L
                var lastLen = -1
                var stablePolls = 0
                var completeAt = -1L
                while (elapsed < timeoutMs - 2000) {
                    kotlinx.coroutines.delay(300)
                    elapsed += 300
                    val probe = evalJs(
                        view,
                        "(function(){var h=document.documentElement.outerHTML||'';" +
                            "var bad=h.indexOf('Just a moment')>=0||" +
                            "h.indexOf('Performing security verification')>=0||" +
                            "h.indexOf('Attention Required! | Cloudflare')>=0;" +
                            "var marker=bad?'CHALLENGE':" +
                            "(document.querySelector('li[data-link],iframe[src],video')?'CONTENT':'NONE');" +
                            "return document.readyState+'|'+h.length+'|'+marker;})()",
                        gen,
                    ) ?: continue
                    val parts = probe.split('|')
                    if (parts.size < 3) continue
                    if (parts[2] == "CHALLENGE") break
                    if (parts[0] != "complete") continue
                    if (completeAt < 0) completeAt = elapsed
                    val len = parts[1].toIntOrNull() ?: -1
                    if (len == lastLen) stablePolls++ else stablePolls = 0
                    lastLen = len
                    val needed = if (parts[2] == "CONTENT") 2 else 4
                    if (stablePolls >= needed) break
                    if (elapsed - completeAt > 4000) break
                }
                evalJs(view, "(function(){return document.documentElement.outerHTML;})()", gen)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: BrowserNotReadyException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun safelyLoad(view: WebView, url: String, gen: Int) {
        // A load posted by an operation that has since timed out must not
        // navigate over the operation that now owns the WebView.
        if (gen != opGen.get()) return
        try {
            view.loadUrl(url)
        } catch (e: Exception) {
        }
    }

    /**
     * Watch-page fetch (mirrors the script's browser postView): loads the
     * episode page, clicks its real View/Watch button (a real browser POST
     * that carries the button's View=1 value), waits until li[data-link]
     * renders, and returns the resulting HTML.
     *
     * Returns null when the server list never appears and no challenge is
     * visible (a diagnosable failure, see Fetcher); returns the challenge
     * HTML itself when challenged so Fetcher routes it to the manual page.
     * loadPage() above is untouched (plain loads + StreamHG interstitials).
     */
    suspend fun loadWatchPage(url: String, timeoutMs: Long = 60000): String? =
        opMutex.withLock { loadWatchPageLocked(url, timeoutMs) }

    private suspend fun loadWatchPageLocked(url: String, timeoutMs: Long): String? {
        val view = awaitWebView()
        val prevClient = try {
            view.webViewClient
        } catch (e: Exception) {
            null
        }
        val gen = opGen.incrementAndGet()
        val pageDone = CompletableDeferred<Unit>()
        try {
            return kotlinx.coroutines.withTimeout(timeoutMs) {
                view.post {
                    view.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            v: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean {
                            if (request?.isForMainFrame != true) return false
                            return !WebViewNavPolicy.isSchemeAllowed(request.url?.toString())
                        }

                        override fun onPageFinished(v: WebView?, u: String?) {
                            // Main frame only (frame URL == WebView URL), and
                            // only this generation — the WebView is shared, so
                            // stale callbacks from a previous call must not
                            // unblock the current one.
                            if (gen == opGen.get() && v != null && u != null && u == v.url) {
                                if (!pageDone.isCompleted) pageDone.complete(Unit)
                            }
                        }

                        override fun onRenderProcessGone(
                            view: WebView?,
                            detail: RenderProcessGoneDetail?,
                        ): Boolean {
                            onRenderProcessGone(view)
                            return true
                        }
                    }
                    safelyLoad(view, url, gen)
                }
                // Real navigation of THIS page — never a stale readyState from
                // the previous document (or about:blank before navigation
                // starts). Bounded wait, then best effort.
                try {
                    kotlinx.coroutines.withTimeout(25000) { pageDone.await() }
                } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    // Fall through: the page may still be usable.
                }
                // Click the real watch button first (same selectors as the
                // script) so the button's View=1 value travels with the form.
                // Never blindly submit the first POST form on the page — it
                // may be search/comments instead of the watch form.
                val clicked = evalJs(
                    view,
                    "(function(){var s=['.watchNow button','.watchNow input[type=\"submit\"]'," +
                        "'form[method=\"post\"] button'];for(var i=0;i<s.length;i++)" +
                        "{var b=document.querySelector(s[i]);if(b){try{b.click();}catch(e){}" +
                        "return 'clicked:'+s[i];}}return 'none';})()",
                    gen,
                )
                if (clicked == null || clicked == "none") {
                    // Fallback: the form holding a View field (or inside
                    // .watchNow), submitted WITH its own submitter so View=1
                    // is included; otherwise inject a hidden View=1 field.
                    evalJs(
                        view,
                        "(function(){var fs=document.forms;for(var i=0;i<fs.length;i++){var f=fs[i];" +
                            "try{var hasView=!!f.querySelector('[name=\"View\"]');" +
                            "var inWatch=!!f.closest('.watchNow');" +
                            "var isPost=!f.method||f.method.toLowerCase()==='post';" +
                            "if(isPost&&(hasView||inWatch)){" +
                            "var sub=f.querySelector('[type=submit],button');" +
                            "if(sub&&f.requestSubmit){f.requestSubmit(sub);}else{" +
                            "var h=document.createElement('input');h.type='hidden';" +
                            "h.name='View';h.value='1';f.appendChild(h);" +
                            "if(f.requestSubmit){f.requestSubmit();}else{f.submit();}}" +
                            "return 'submitted:'+i;}}catch(e){return 'err:'+i;}}" +
                            "return 'none';})()",
                        gen,
                    )
                }
                // Wait for the goal (server list), not a fixed delay.
                repeat(62) {
                    val probe = evalJs(
                        view,
                        "(function(){var h=document.documentElement.outerHTML||'';" +
                            "var bad=h.indexOf('Just a moment')>=0||" +
                            "h.indexOf('Performing security verification')>=0||" +
                            "h.indexOf('Attention Required! | Cloudflare')>=0;" +
                            "if(bad)return 'CHALLENGE';" +
                            "var n=(h.match(/<li[^>]*data-link=/g)||[]).length;" +
                            "if(n>0)return 'SERVERS:'+n;return 'WAIT';})()",
                        gen,
                    )
                    if (probe != null && probe.startsWith("SERVERS:")) {
                        return@withTimeout evalJs(view, "(function(){return document.documentElement.outerHTML;})()", gen)
                    }
                    if (probe == "CHALLENGE") {
                        // Let Fetcher detect it and route to the manual page.
                        return@withTimeout evalJs(view, "(function(){return document.documentElement.outerHTML;})()", gen)
                    }
                    kotlinx.coroutines.delay(400)
                }
                // Timeout with no servers and no challenge: diagnosable null.
                null
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: BrowserNotReadyException) {
            throw e
        } catch (e: Exception) {
            return null
        } finally {
            view.post {
                try {
                    if (prevClient != null) view.webViewClient = prevClient
                } catch (e: Exception) {
                }
            }
        }
    }

    /**
     * Same-origin JSON fetch in page context (see JsExecutor.fetchJsonViaBrowser).
     * The api call runs as fetch(location.origin + apiPath) inside the loaded
     * page, so custom X- headers travel with real browser TLS + page cookies
     * and no CORS preflight applies. Returns the body on HTTP 2xx, else null.
     */
    suspend fun fetchJsonViaBrowser(
        pageUrl: String,
        apiPath: String,
        headers: Map<String, String>,
        timeoutMs: Long = 45000,
    ): String? = opMutex.withLock { fetchJsonLocked(pageUrl, apiPath, headers, timeoutMs) }

    private suspend fun fetchJsonLocked(
        pageUrl: String,
        apiPath: String,
        headers: Map<String, String>,
        timeoutMs: Long,
    ): String? {
        val view = awaitWebView()
        fun dlog(msg: String) = debugLog(view, "EgyDead", "watchJson: " + msg.take(300))
        return try {
            kotlinx.coroutines.withTimeout(timeoutMs) {
                val page = loadPageLocked(pageUrl, (timeoutMs - 15000).coerceAtLeast(15000)) ?: run {
                    dlog("page load returned null")
                    return@withTimeout null
                }
                dlog("page len=" + page.length)
                if (page.length < 500) {
                    dlog("page too short")
                    return@withTimeout null
                }
                val gen = opGen.get()
                val loc = evalJs(view, "(function(){return location.origin;})()", gen)
                dlog("origin=" + loc)
                val headersJson = try {
                    org.json.JSONObject(headers as Map<String, String>).toString()
                } catch (e: Exception) {
                    dlog("headers json fail")
                    return@withTimeout null
                }
                val pathLit = org.json.JSONObject.quote(apiPath)
                val kick = evalJs(
                    view,
                    "window.__apires=null;window.__apierr=null;" +
                        "try{fetch(location.origin+" + pathLit + "," +
                        "{method:'GET',headers:" + headersJson + ",credentials:'same-origin'})" +
                        ".then(function(r){return r.text().then(function(x){" +
                        "window.__apires=JSON.stringify({status:r.status,body:x});});})" +
                        ".catch(function(e){window.__apierr=String((e&&e.message)||e).slice(0,120);});}" +
                        "catch(e){window.__apierr=String((e&&e.message)||e).slice(0,120);}" +
                        "'started';",
                    gen,
                )
                dlog("kick=" + kick)
                repeat(100) {
                    val probe = evalJs(
                        view,
                        "(function(){if(window.__apires)return 'DONE:'+window.__apires.length;" +
                            "if(window.__apierr)return 'FAIL:'+window.__apierr;" +
                            "return 'WAIT';})()",
                        gen,
                    )
                    if (probe != null && probe.startsWith("DONE:")) {
                        val raw = evalJs(view, "(function(){return window.__apires;})()", gen)
                        try {
                            val jo = org.json.JSONObject(raw ?: "")
                            val code = jo.optInt("status", 0)
                            val body = jo.optString("body", "")
                            dlog("done status=" + code + " bodyLen=" + body.length)
                            if (code in 200..299) {
                                return@withTimeout body.takeIf { it.isNotBlank() }
                            }
                            return@withTimeout null
                        } catch (e: Exception) {
                            dlog("done parse fail")
                            return@withTimeout null
                        }
                    }
                    if (probe != null && probe.startsWith("FAIL:")) {
                        dlog("probe=" + probe.take(160))
                        return@withTimeout null
                    }
                    kotlinx.coroutines.delay(250)
                }
                dlog("poll timeout")
                null
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: BrowserNotReadyException) {
            throw e
        } catch (e: Exception) {
            debugLog(view, "EgyDead", "watchJson: exception " + e.javaClass.simpleName)
            null
        }
    }

    private suspend fun evalJs(view: WebView, script: String, gen: Int): String? {
        val raw: String? = suspendCancellableCoroutine { cont ->
            view.post {
                if (gen != opGen.get()) {
                    if (!cont.isCompleted) cont.resume(null) {}
                    return@post
                }
                try {
                    view.evaluateJavascript(script) { result ->
                        if (!cont.isCompleted) cont.resume(result) {}
                    }
                } catch (e: Exception) {
                    if (!cont.isCompleted) cont.resume(null) {}
                }
            }
        } ?: return null
        return try {
            JSONArray("[$raw]").getString(0)
        } catch (e: Exception) {
            null
        }
    }

    suspend fun executeDecoder(script: String, pageUrl: String): String? =
        opMutex.withLock { executeDecoderLocked(script, pageUrl) }

    private suspend fun executeDecoderLocked(script: String, pageUrl: String): String? {
        val view = awaitWebView()
        val gen = opGen.incrementAndGet()
        // NOTE: `var document = ...` / `var window = ...` CANNOT shadow real
        // browser globals (read-only), so a plain prefix silently runs the
        // decoder against a real blank page and captures nothing. Instead the
        // decoder runs inside `with(__scope)` where our fakes win resolution.
        // Two separate evaluates: a trailing `//` comment in the decoder can
        // never swallow the capture expression this way.
        val host = try {
            URL(pageUrl).host
        } catch (e: Exception) {
            ""
        }
        val ua = com.vplyr.extractor.ExtractorUa.ANDROID
        val clean = script.replaceFirst(Regex("""^[\s;]*['"]use strict['"]\s*;?"""), "")
        val setup = buildString {
            append("var __cap='';")
            append("var __scope={")
            append("document:{write:function(){for(var i=0;i<arguments.length;i++)__cap+=arguments[i];},")
            append("writeln:function(){for(var i=0;i<arguments.length;i++)__cap+=arguments[i];__cap+='\\n';},")
            append("getElementById:function(id){return id==='video'?{canPlayType:function(){return '';}}:null;},")
            append("createElement:function(t){return t==='video'?{canPlayType:function(){return '';},set src(v){__cap+='<video src=\"'+v+'\">';}}:{setAttribute:function(){},appendChild:function(){},addEventListener:function(){}};},")
            append("createTextNode:function(){return {};},querySelectorAll:function(){return [];},querySelector:function(){return null;},")
            append("body:{appendChild:function(){}},head:{appendChild:function(){}}},")
            append("window:{location:{href:'$pageUrl',hostname:'$host',search:''},addEventListener:function(){},")
            append("setTimeout:function(f){try{f();}catch(e){} return 0;},setInterval:function(){return 0;},")
            append("Hls:{isSupported:function(){return false;},Events:{}},")
            append("navigator:{userAgent:'$ua'},console:{log:function(){},error:function(){},warn:function(){}}},")
            append("location:{href:'$pageUrl',hostname:'$host',search:''},")
            append("navigator:{userAgent:'$ua'},")
            append("setTimeout:function(f){try{f();}catch(e){} return 0;},setInterval:function(){return 0;},")
            append("console:{log:function(){},error:function(){},warn:function(){}}")
            append("};")
        }
        evalJs(view, setup, gen)
        evalJs(view, "with(__scope){\n$clean\n}", gen)
        val result = evalJs(view, "'__CAPTURED__:'+__cap", gen) ?: return null
        val marker = "__CAPTURED__:"
        val idx = result.indexOf(marker)
        return if (idx >= 0) result.substring(idx + marker.length) else null
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun HiddenJsWebView(runner: HiddenJsRunner) {
    // Recreate the WebView from scratch after a renderer death; the runner
    // waits for the new attachment instead of using the dead view.
    val recreateGen by runner.recreateRequests.collectAsState()
    androidx.compose.runtime.key(recreateGen) {
    AndroidView(
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                // Single identity: the hidden browser must present the SAME
                // User-Agent as the manual challenge WebView (and OkHttp).
                // cf_clearance is bound to the UA/fingerprint — a default
                // WebView UA (; wv, different Chrome version) makes
                // Cloudflare re-challenge right after a solve.
                settings.userAgentString = com.vplyr.extractor.ExtractorUa.ANDROID
                // Same cookie setup as ChallengeWebView so both share the
                // solved cookies through the global CookieManager.
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                // Resume persisted solved sessions (survives process death).
                CfSessionStore.restoreIntoWebView(ctx)
                // A dead renderer must never take the app down with it.
                webViewClient = object : WebViewClient() {
                    // Hidden runner loads arbitrary embed hosts by design,
                    // but main-frame navigation stays https-only.
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): Boolean {
                        if (request?.isForMainFrame != true) return false
                        return !WebViewNavPolicy.isSchemeAllowed(request.url?.toString())
                    }

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?,
                    ): Boolean {
                        runner.onRenderProcessGone(view)
                        return true
                    }
                }
                runner.attach(this)
            }
        },
        onRelease = { view ->
            runner.detach(view)
            try {
                view.stopLoading()
                view.destroy()
            } catch (e: Exception) {
            }
        },
        modifier = Modifier.size(1.dp),
    )
    }
}

/**
 * Manual Cloudflare solve page: same size as the player, no rotation handling,
 * shown ONLY after the hidden fetch failed. Detects clearance via the
 * cf_clearance cookie (or a stable non-challenge title) for up to 5 minutes.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ChallengeWebView(
    url: String,
    userAgent: String,
    onCleared: (cookieHeader: String, pageHtml: String?) -> Unit,
    onTimeout: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var webView by remember { mutableStateOf<WebView?>(null) }
    var timedOut by remember(url) { mutableStateOf(false) }
    var renderCrashes by remember(url) { mutableIntStateOf(0) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(PlyrColors.Background),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Text(
                text = stringResource(R.string.challenge_notice),
                color = PlyrColors.TextPrimary,
                fontSize = 13.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(PlyrColors.TitleBackground)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.databaseEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        CfSessionStore.restoreIntoWebView(ctx)
                        settings.userAgentString = userAgent
                        val challengeHost = WebViewNavPolicy.hostOf(url)
                        webViewClient = object : WebViewClient() {
                            // Pin main-frame navigation to https on the
                            // challenge host (subdomains/siblings + Cloudflare
                            // domains for the interstitial itself). Subframes
                            // (Turnstile) are not gated.
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): Boolean {
                                if (request?.isForMainFrame != true) return false
                                return !WebViewNavPolicy.isAllowedForChallenge(
                                    request.url?.toString(), challengeHost,
                                )
                            }

                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                super.onPageStarted(view, url, favicon)
                            }

                            // Survive renderer crashes (heavy challenge pages):
                            // reload a few times so the page stays until the user
                            // really gets inside, instead of killing the app.
                            override fun onRenderProcessGone(
                                view: WebView?,
                                detail: RenderProcessGoneDetail?,
                            ): Boolean {
                                if (renderCrashes++ < 3) {
                                    view?.loadUrl(url)
                                } else {
                                    onTimeout()
                                }
                                return true
                            }
                        }
                        loadUrl(url)
                        webView = this
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
        }
    }

    LaunchedEffect(url) {
        // Baseline cookies BEFORE solving: a stale cf_clearance from a previous
        // session must never count as a fresh solve, otherwise the page flashes
        // for a second, hides, fails again, and loops forever.
        fun currentCookies(): String = try {
            CookieManager.getInstance().getCookie(url).orEmpty()
        } catch (e: Exception) {
            ""
        }
        fun clearanceOf(header: String): String? = header.split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("cf_clearance=") }
            ?.substringAfter('=')
            ?.takeIf { it.isNotBlank() }

        val maxChecks = 1200 // ~5 minutes at 250ms
        var cleanPasses = 0
        suspend fun currentHtml(view: WebView): String? {
            val raw: String? = suspendCancellableCoroutine { cont ->
                view.post {
                    try {
                        view.evaluateJavascript(
                            "(function(){return document.documentElement.outerHTML;})()",
                        ) { r ->
                            if (!cont.isCompleted) cont.resume(r) {}
                        }
                    } catch (e: Exception) {
                        if (!cont.isCompleted) cont.resume(null) {}
                    }
                }
            } ?: return null
            return try {
                JSONArray("[$raw]").getString(0)
            } catch (e: Exception) {
                null
            }
        }
        repeat(maxChecks) {
            delay(250)
            if (timedOut) return@LaunchedEffect
            val view = webView ?: return@repeat
            val cookies = currentCookies()
            // Proof of real entry, checked every second. The evaluate call is
            // guarded by a timeout: during page navigation it may never answer,
            // and without the guard the whole check would stall forever while
            // the user is actually solving the challenge.
            val contentClean = try {
                kotlinx.coroutines.withTimeout(3000L) {
                    val cleanRaw: String? = suspendCancellableCoroutine { cont ->
                        view.post {
                            try {
                                view.evaluateJavascript(
                                    "(function(){var h=document.documentElement.outerHTML||'';" +
                                        "var t=document.title||'';" +
                                        "var bad=h.indexOf('Just a moment')>=0||" +
                                        "h.indexOf('Performing security verification')>=0||" +
                                        "h.indexOf('Attention Required! | Cloudflare')>=0||" +
                                        "/just a moment/i.test(t);" +
                                        "return (!bad&&h.length>5000);})()",
                                ) { r ->
                                    if (!cont.isCompleted) cont.resume(r) {}
                                }
                            } catch (e: Exception) {
                                if (!cont.isCompleted) cont.resume(null) {}
                            }
                        }
                    }
                    cleanRaw?.trim() == "true"
                }
            } catch (e: Exception) {
                false
            }
            if (contentClean) cleanPasses++ else cleanPasses = 0
            // Real entry = genuinely new clearance + clean document, or a clean
            // document twice in a row with changed cookies. Stale cookies alone
            // never count — otherwise the page flashes and loops.
            if (cleanPasses >= 2) {
                debugLog(view, "EgyDead", "challenge SOLVED cleanPasses=" + cleanPasses)
                // Pass the actually-loaded page along so the fetcher resumes
                // from it instead of refetching from zero (same evaluate
                // style as HiddenJsRunner.loadPage, no extra WebView).
                // Persist immediately: flush the WebView cookie DB to disk
                // so killing the app right after a solve cannot lose it.
                CfSessionStore.flushWebViewCookies()
                onCleared(cookies, currentHtml(view))
                return@LaunchedEffect
            }
        }
        timedOut = true
        onTimeout()
    }
}
