package com.jarvis.app.runtime

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Jarvis 内置可切换 AI 浏览器管理器（运行于 :daemon 进程，使用独立 WebView 数据目录后缀避免与主控制台冲突）：
 * - AI 可随时在后台静默搜索、打开网页、读取 DOM 文本与链接、点击/输入/翻页；
 * - 用户也可随时通过 AiBrowserActivity 切入同一枚 WebView 实时查看或接管操作，切回后台时状态无缝保留。
 */
object JarvisWebBrowserManager {

    interface UiListener {
        fun onStateChanged(url: String, title: String, progress: Int, loading: Boolean)
    }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val lock = Any()

    @Volatile private var suffixInitialized = false
    @Volatile private var contextWrapper: MutableContextWrapper? = null
    @Volatile private var webView: WebView? = null
    @Volatile private var currentUrl: String = "about:blank"
    @Volatile private var currentTitle: String = ""
    @Volatile private var currentProgress: Int = 0
    @Volatile private var isLoading: Boolean = false
    @Volatile private var lastError: String = ""
    @Volatile private var pendingLoadLatch: CountDownLatch? = null
    @Volatile private var activeActivityRef: WeakReference<AiBrowserActivity>? = null
    @Volatile private var uiListener: UiListener? = null
    @Volatile private var lastUsedAtMs: Long = 0L

    internal fun shouldTrimWebView(
        hasWebView: Boolean,
        hasVisibleActivity: Boolean,
        lastUsedAtMs: Long,
        nowMs: Long,
        idleTimeoutMs: Long
    ): Boolean {
        if (!hasWebView || hasVisibleActivity || lastUsedAtMs <= 0L) return false
        return (nowMs - lastUsedAtMs) >= idleTimeoutMs
    }

    /** 当浏览器无前台页面且闲置超时后销毁 Chromium WebView 释放 ~150-250MB 内存（Cookie 与持久化存储不受影响）。 */
    fun trimIfIdle(
        idleTimeoutMs: Long = 5 * 60_000L,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!shouldTrimWebView(webView != null, isVisibleToUser(), lastUsedAtMs, nowMs, idleTimeoutMs)) {
            return false
        }
        val trimmed = runOnMainSync(timeoutMs = 3_000L) {
            synchronized(lock) {
                val wv = webView ?: return@synchronized false
                if (!shouldTrimWebView(true, isVisibleToUser(), lastUsedAtMs, nowMs, idleTimeoutMs)) {
                    return@synchronized false
                }
                runCatching {
                    wv.onPause()
                    wv.stopLoading()
                    wv.loadUrl("about:blank")
                    wv.clearCache(false)
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    wv.destroy()
                }
                webView = null
                contextWrapper = null
                isLoading = false
                pendingLoadLatch?.countDown()
                pendingLoadLatch = null
                true
            }
        }
        return trimmed == true
    }

    internal fun normalizeUrl(raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return ""
        val lower = clean.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower == "about:blank") {
            return clean
        }
        if (lower.startsWith("javascript:") || lower.startsWith("file:") || lower.startsWith("content:")) {
            return ""
        }
        // Looks like a domain or host:port without scheme
        if (!clean.contains(' ') && (clean.contains('.') || clean.startsWith("localhost"))) {
            return "https://$clean"
        }
        return ""
    }

    internal fun buildSearchUrl(query: String, engine: String = "bing"): String {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        return when (engine.trim().lowercase()) {
            "baidu" -> "https://www.baidu.com/s?wd=$encoded"
            "duckduckgo", "ddg" -> "https://html.duckduckgo.com/html/?q=$encoded"
            "google" -> "https://www.google.com/search?q=$encoded"
            else -> "https://cn.bing.com/search?q=$encoded"
        }
    }

    internal fun resolveInputToUrl(input: String, engine: String = "bing"): String {
        val clean = input.trim()
        if (clean.isEmpty()) return ""
        val normalized = normalizeUrl(clean)
        return normalized.ifEmpty { buildSearchUrl(clean, engine) }
    }

    private fun ensureDataSuffix() {
        if (suffixInitialized) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { WebView.setDataDirectorySuffix("ai_browser") }
        }
        suffixInitialized = true
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebViewOnMain(context: Context): WebView {
        webView?.let { return it }
        synchronized(lock) {
            webView?.let { return it }
            ensureDataSuffix()
            val appCtx = context.applicationContext
            val wrapper = MutableContextWrapper(appCtx)
            contextWrapper = wrapper
            val wv = WebView(wrapper).apply {
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    builtInZoomControls = true
                    displayZoomControls = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    userAgentString = settingsUserAgent(userAgentString)
                }
                layout(0, 0, 1080, 1920)
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val u = request?.url?.toString().orEmpty()
                        return !(u.startsWith("http://") || u.startsWith("https://") || u == "about:blank")
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        currentUrl = url ?: currentUrl
                        isLoading = true
                        lastError = ""
                        notifyUi()
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        currentUrl = url ?: currentUrl
                        currentTitle = view?.title?.trim().orEmpty().ifBlank { currentTitle }
                        isLoading = false
                        currentProgress = 100
                        pendingLoadLatch?.countDown()
                        notifyUi()
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        super.onReceivedError(view, request, error)
                        if (request?.isForMainFrame == true) {
                            lastError = error?.description?.toString().orEmpty()
                            isLoading = false
                            pendingLoadLatch?.countDown()
                            notifyUi()
                        }
                    }
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                        super.onProgressChanged(view, newProgress)
                        currentProgress = newProgress
                        if (newProgress >= 100) {
                            isLoading = false
                            pendingLoadLatch?.countDown()
                        }
                        notifyUi()
                    }

                    override fun onReceivedTitle(view: WebView?, title: String?) {
                        super.onReceivedTitle(view, title)
                        if (!title.isNullOrBlank()) {
                            currentTitle = title.trim()
                            notifyUi()
                        }
                    }
                }
            }
            runCatching {
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
            }
            webView = wv
            return wv
        }
    }

    private fun settingsUserAgent(raw: String?): String {
        val base = raw.orEmpty()
        return base.replace("; wv)", ")").replace("Version/4.0 ", "")
    }

    private fun notifyUi() {
        val listener = uiListener ?: return
        val u = currentUrl
        val t = currentTitle
        val p = currentProgress
        val l = isLoading
        mainHandler.post { listener.onStateChanged(u, t, p, l) }
    }

    fun setUiListener(listener: UiListener?) {
        uiListener = listener
        if (listener != null) notifyUi()
    }

    fun attachToActivity(activity: AiBrowserActivity, container: ViewGroup): WebView {
        lastUsedAtMs = System.currentTimeMillis()
        val wv = ensureWebViewOnMain(activity)
        activeActivityRef = WeakReference(activity)
        contextWrapper?.baseContext = activity
        (wv.parent as? ViewGroup)?.removeView(wv)
        container.addView(
            wv,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        notifyUi()
        return wv
    }

    fun detachFromActivity(activity: AiBrowserActivity, container: ViewGroup) {
        lastUsedAtMs = System.currentTimeMillis()
        val wv = webView ?: return
        if (wv.parent === container) {
            container.removeView(wv)
        }
        if (activeActivityRef?.get() === activity) {
            activeActivityRef = null
            contextWrapper?.baseContext = activity.applicationContext
        }
    }

    fun isVisibleToUser(): Boolean {
        val act = activeActivityRef?.get() ?: return false
        return !act.isFinishing && !act.isDestroyed
    }

    fun showBrowserUi(context: Context) {
        val intent = Intent(context, AiBrowserActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        runCatching { context.startActivity(intent) }
    }

    fun hideBrowserUi() {
        val act = activeActivityRef?.get() ?: return
        mainHandler.post {
            if (!act.isFinishing && !act.isDestroyed) act.finish()
        }
    }

    fun navigateFromUi(context: Context, rawInput: String) {
        val engine = "bing"
        val targetUrl = resolveInputToUrl(rawInput, engine)
        if (targetUrl.isEmpty()) return
        mainHandler.post {
            val wv = ensureWebViewOnMain(context)
            wv.loadUrl(targetUrl)
        }
    }

    fun goBackFromUi(): Boolean {
        val wv = webView ?: return false
        return if (wv.canGoBack()) {
            wv.goBack()
            true
        } else false
    }

    fun goForwardFromUi(): Boolean {
        val wv = webView ?: return false
        return if (wv.canGoForward()) {
            wv.goForward()
            true
        } else false
    }

    fun reloadOrStopFromUi() {
        val wv = webView ?: return
        if (isLoading) wv.stopLoading() else wv.reload()
    }

    private fun <T> runOnMainSync(timeoutMs: Long = 5_000L, block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching(block).getOrNull()
        }
        val ref = AtomicReference<T?>(null)
        val latch = CountDownLatch(1)
        mainHandler.post {
            ref.set(runCatching(block).getOrNull())
            latch.countDown()
        }
        runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        return ref.get()
    }

    private fun loadAndAwait(context: Context, url: String, timeoutMs: Long = 14_000L): Boolean {
        val latch = CountDownLatch(1)
        pendingLoadLatch = latch
        val started = runOnMainSync {
            val wv = ensureWebViewOnMain(context)
            wv.loadUrl(url)
            true
        } == true
        if (!started) return false
        runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        if (pendingLoadLatch === latch) pendingLoadLatch = null
        // Allow dynamic search/page hydration JS a brief settle window
        runCatching { Thread.sleep(450L) }
        return true
    }

    private fun evalJsSync(context: Context, script: String, timeoutMs: Long = 4_000L): String {
        val ref = AtomicReference("")
        val latch = CountDownLatch(1)
        mainHandler.post {
            val wv = ensureWebViewOnMain(context)
            wv.evaluateJavascript(script) { raw ->
                ref.set(decodeEvalResult(raw))
                latch.countDown()
            }
        }
        runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        return ref.get()
    }

    private fun decodeEvalResult(raw: String?): String {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty() || s == "null" || s == "undefined") return ""
        return runCatching {
            JSONObject("{\"v\":$s}").optString("v")
        }.getOrElse { s.trim('"') }
    }

    private fun callDaemonSearch(context: Context, query: String, engine: String, count: Int): JSONObject? {
        val token = BootstrapController(context).daemonToken()
        if (token.isBlank()) return null
        return runCatching {
            val conn = (URL("http://127.0.0.1:${JarvisDaemonProcessManager.PORT}/internal/web-search").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 2500
                readTimeout = 13_000
                doOutput = true
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            val body = JSONObject()
                .put("query", query)
                .put("engine", engine)
                .put("count", count)
            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(body.toString()) }
            val code = conn.responseCode
            val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code !in 200..299) return@runCatching null
            JSONObject(raw)
        }.getOrNull()
    }

    fun executeCapability(context: Context, arguments: JSONObject): CapabilityResult {
        lastUsedAtMs = System.currentTimeMillis()
        val action = arguments.optString("action", "status").trim().lowercase()
        val showUi = arguments.optBoolean("show", false)
        return when (action) {
            "status" -> {
                val nav = runOnMainSync {
                    val wv = webView
                    JSONObject()
                        .put("url", currentUrl)
                        .put("title", currentTitle)
                        .put("loading", isLoading)
                        .put("progress", currentProgress)
                        .put("canGoBack", wv?.canGoBack() == true)
                        .put("canGoForward", wv?.canGoForward() == true)
                        .put("visibleToUser", isVisibleToUser())
                        .put("lastError", lastError)
                } ?: JSONObject().put("url", currentUrl).put("visibleToUser", isVisibleToUser())
                CapabilityResult(true, "内置浏览器状态：${nav.optString("title").ifBlank { nav.optString("url") }}", nav)
            }

            "show" -> {
                val urlArg = arguments.optString("url").trim()
                val queryArg = arguments.optString("query").trim()
                val engine = arguments.optString("engine", "bing").trim()
                val target = when {
                    urlArg.isNotBlank() -> normalizeUrl(urlArg)
                    queryArg.isNotBlank() -> buildSearchUrl(queryArg, engine)
                    else -> ""
                }
                if (target.isNotBlank()) {
                    mainHandler.post { ensureWebViewOnMain(context).loadUrl(target) }
                } else {
                    runOnMainSync { ensureWebViewOnMain(context) }
                }
                showBrowserUi(context)
                CapabilityResult(
                    true,
                    "已切换到内置浏览器界面${if (target.isNotBlank()) "：$target" else ""}",
                    JSONObject().put("url", target.ifBlank { currentUrl }).put("visibleToUser", true)
                )
            }

            "hide" -> {
                hideBrowserUi()
                CapabilityResult(
                    true,
                    "已将内置浏览器收起到后台，页面会话与历史保持在线",
                    JSONObject().put("url", currentUrl).put("visibleToUser", false)
                )
            }

            "search" -> {
                val query = arguments.optString("query", arguments.optString("q")).trim()
                if (query.isBlank()) return CapabilityResult(false, "search 需要提供 query")
                val engine = arguments.optString("engine", "bing").trim()
                val mode = arguments.optString("mode", "auto").trim().lowercase()
                val count = arguments.optInt("count", 6).coerceIn(1, 10)

                if (mode != "browser") {
                    val apiRes = callDaemonSearch(context, query, engine, count)
                    if (apiRes != null && apiRes.optBoolean("ok", false)) {
                        val results = apiRes.optJSONArray("results") ?: JSONArray()
                        if (showUi) showBrowserUi(context)
                        return CapabilityResult(
                            true,
                            "已通过 ${apiRes.optString("source", "api")} 搜索「$query」，获取 ${results.length()} 条结果",
                            apiRes
                        )
                    }
                }

                val searchUrl = buildSearchUrl(query, engine)
                if (showUi) showBrowserUi(context)
                loadAndAwait(context, searchUrl, timeoutMs = 15_000L)
                val extractedRaw = evalJsSync(context, buildExtractSearchJs(count))
                val extracted = runCatching { JSONObject(extractedRaw) }.getOrElse { JSONObject() }
                val results = extracted.optJSONArray("results") ?: JSONArray()
                val data = JSONObject()
                    .put("ok", true)
                    .put("source", "browser:$engine")
                    .put("query", query)
                    .put("url", currentUrl)
                    .put("title", currentTitle)
                    .put("results", results)
                    .put("textPreview", extracted.optString("textPreview", ""))
                    .put("visibleToUser", isVisibleToUser())
                CapabilityResult(true, "已通过内置浏览器搜索「$query」（${results.length()} 条结果）", data)
            }

            "open", "navigate" -> {
                val rawUrl = arguments.optString("url", arguments.optString("uri")).trim()
                val target = normalizeUrl(rawUrl)
                if (target.isEmpty()) return CapabilityResult(false, "请提供有效的 http/https 网址")
                if (showUi) showBrowserUi(context)
                loadAndAwait(context, target, timeoutMs = 15_000L)
                val snap = readPageSnapshot(context, maxChars = 4000)
                CapabilityResult(
                    true,
                    "已在内置浏览器打开：${snap.optString("title").ifBlank { currentUrl }}",
                    snap
                )
            }

            "read" -> {
                val maxChars = arguments.optInt("maxChars", 6000).coerceIn(500, 16_000)
                val snap = readPageSnapshot(context, maxChars = maxChars)
                CapabilityResult(true, "已读取当前网页内容（${snap.optString("title").ifBlank { currentUrl }}）", snap)
            }

            "click" -> {
                val selector = arguments.optString("selector").trim()
                val text = arguments.optString("text").trim()
                val index = arguments.optInt("index", -1)
                if (selector.isEmpty() && text.isEmpty() && index < 0) {
                    return CapabilityResult(false, "click 需要提供 selector、text 或 index")
                }
                val js = buildClickJs(selector, text, index)
                val clickRaw = evalJsSync(context, js)
                val clickRes = runCatching { JSONObject(clickRaw) }.getOrElse { JSONObject() }
                if (!clickRes.optBoolean("ok", false)) {
                    return CapabilityResult(false, clickRes.optString("error", "未找到可点击元素"), clickRes)
                }
                runCatching { Thread.sleep(1100L) }
                val snap = readPageSnapshot(context, maxChars = 4000)
                CapabilityResult(true, "已点击网页元素：${clickRes.optString("label", "")}", snap)
            }

            "input" -> {
                val text = arguments.optString("text")
                val selector = arguments.optString("selector").trim()
                val index = arguments.optInt("index", 0)
                val submit = arguments.optBoolean("submit", true)
                val js = buildInputJs(selector, index, text, submit)
                val inputRaw = evalJsSync(context, js)
                val inputRes = runCatching { JSONObject(inputRaw) }.getOrElse { JSONObject() }
                if (!inputRes.optBoolean("ok", false)) {
                    return CapabilityResult(false, inputRes.optString("error", "未找到可输入控件"), inputRes)
                }
                if (submit) runCatching { Thread.sleep(1100L) }
                val snap = readPageSnapshot(context, maxChars = 4000)
                CapabilityResult(true, "已在网页输入框填入内容", snap)
            }

            "scroll" -> {
                val dir = arguments.optString("direction", "down").trim().lowercase()
                val js = when (dir) {
                    "top" -> "window.scrollTo(0, 0); 'ok'"
                    "bottom" -> "window.scrollTo(0, document.body.scrollHeight); 'ok'"
                    "up" -> "window.scrollBy(0, -Math.round(window.innerHeight * 0.78)); 'ok'"
                    else -> "window.scrollBy(0, Math.round(window.innerHeight * 0.78)); 'ok'"
                }
                evalJsSync(context, js)
                val snap = readPageSnapshot(context, maxChars = 3500)
                CapabilityResult(true, "已向 $dir 滚动网页", snap)
            }

            "back" -> {
                val moved = runOnMainSync { goBackFromUi() } == true
                if (!moved) return CapabilityResult(false, "当前网页没有上一页历史")
                runCatching { Thread.sleep(800L) }
                val snap = readPageSnapshot(context, maxChars = 4000)
                CapabilityResult(true, "已返回上一页：${snap.optString("title").ifBlank { currentUrl }}", snap)
            }

            "forward" -> {
                val moved = runOnMainSync { goForwardFromUi() } == true
                if (!moved) return CapabilityResult(false, "当前网页没有下一页历史")
                runCatching { Thread.sleep(800L) }
                val snap = readPageSnapshot(context, maxChars = 4000)
                CapabilityResult(true, "已前进到：${snap.optString("title").ifBlank { currentUrl }}", snap)
            }

            "reload" -> {
                runOnMainSync { ensureWebViewOnMain(context).reload() }
                runCatching { Thread.sleep(1000L) }
                val snap = readPageSnapshot(context, maxChars = 4000)
                CapabilityResult(true, "已刷新网页", snap)
            }

            else -> CapabilityResult(false, "未知 web.browser action：$action")
        }
    }

    private fun readPageSnapshot(context: Context, maxChars: Int): JSONObject {
        val raw = evalJsSync(context, buildExtractDomJs(maxChars))
        val parsed = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
        val nav = runOnMainSync {
            val wv = webView
            (wv?.canGoBack() == true) to (wv?.canGoForward() == true)
        } ?: (false to false)
        return parsed
            .put("url", parsed.optString("url").ifBlank { currentUrl })
            .put("title", parsed.optString("title").ifBlank { currentTitle })
            .put("canGoBack", nav.first)
            .put("canGoForward", nav.second)
            .put("visibleToUser", isVisibleToUser())
    }

    private fun buildExtractSearchJs(maxCount: Int): String = """
        (() => {
          const out = [];
          const seen = new Set();
          const pushItem = (title, url, snippet) => {
            if (!url || !/^https?:/i.test(url)) return;
            if (seen.has(url)) return;
            seen.add(url);
            out.push({
              title: String(title || '').trim().slice(0, 180),
              url: String(url).trim().slice(0, 800),
              snippet: String(snippet || '').trim().slice(0, 360)
            });
          };
          const containers = document.querySelectorAll('li.b_algo, div.result, div.c-container, div.g, article, .result');
          for (const box of containers) {
            if (out.length >= $maxCount) break;
            const a = box.querySelector('h2 a, h3 a, a[href^="http"]');
            if (!a) continue;
            const sn = box.querySelector('p, .b_caption p, .c-abstract, .result__snippet, span');
            pushItem(a.innerText || a.textContent, a.href, sn ? (sn.innerText || sn.textContent) : '');
          }
          if (out.length === 0) {
            const links = document.querySelectorAll('a[href^="http"]');
            for (const a of links) {
              if (out.length >= $maxCount) break;
              const txt = (a.innerText || a.textContent || '').trim();
              if (txt.length >= 6) pushItem(txt, a.href, '');
            }
          }
          const preview = (document.body ? (document.body.innerText || '') : '').replace(/\s+\n/g, '\n').trim().slice(0, 2200);
          return JSON.stringify({ results: out, textPreview: preview });
        })()
    """.trimIndent()

    private fun buildExtractDomJs(maxChars: Int): String = """
        (() => {
          const text = (document.body ? (document.body.innerText || '') : '').replace(/\n{3,}/g, '\n\n').trim().slice(0, $maxChars);
          const links = [];
          const seenLinks = new Set();
          for (const a of document.querySelectorAll('a[href]')) {
            if (links.length >= 25) break;
            const href = a.href || '';
            const label = (a.innerText || a.textContent || '').trim().replace(/\s+/g, ' ').slice(0, 90);
            if (!label || !/^https?:/i.test(href) || seenLinks.has(href)) continue;
            seenLinks.add(href);
            links.push({ index: links.length, text: label, href });
          }
          const inputs = [];
          for (const el of document.querySelectorAll('input:not([type="hidden"]), textarea')) {
            if (inputs.length >= 10) break;
            inputs.push({
              index: inputs.length,
              type: el.type || el.tagName.toLowerCase(),
              name: el.name || el.id || '',
              placeholder: el.placeholder || '',
              value: (el.value || '').slice(0, 80)
            });
          }
          return JSON.stringify({
            url: location.href,
            title: document.title || '',
            text,
            links,
            inputs
          });
        })()
    """.trimIndent()

    private fun buildClickJs(selector: String, text: String, index: Int): String {
        val selJson = JSONObject.quote(selector)
        val txtJson = JSONObject.quote(text)
        return """
            (() => {
              const sel = $selJson;
              const txt = $txtJson;
              const idx = $index;
              let target = null;
              if (sel) {
                target = document.querySelector(sel);
              } else if (txt) {
                const candidates = Array.from(document.querySelectorAll('a, button, [role="button"], input[type="submit"]'));
                target = candidates.find((el) => ((el.innerText || el.value || el.textContent || '').trim().includes(txt)));
              } else if (idx >= 0) {
                const links = [];
                const seen = new Set();
                for (const a of document.querySelectorAll('a[href]')) {
                  const href = a.href || '';
                  const label = (a.innerText || a.textContent || '').trim();
                  if (!label || !/^https?:/i.test(href) || seen.has(href)) continue;
                  seen.add(href);
                  links.push(a);
                }
                target = links[idx] || null;
              }
              if (!target) return JSON.stringify({ ok: false, error: '未找到匹配的网页可点击元素' });
              const label = (target.innerText || target.value || target.textContent || '').trim().slice(0, 80);
              target.scrollIntoView({ block: 'center' });
              target.click();
              return JSON.stringify({ ok: true, label });
            })()
        """.trimIndent()
    }

    private fun buildInputJs(selector: String, index: Int, text: String, submit: Boolean): String {
        val selJson = JSONObject.quote(selector)
        val textJson = JSONObject.quote(text)
        return """
            (() => {
              const sel = $selJson;
              const val = $textJson;
              const idx = $index;
              let el = sel ? document.querySelector(sel) : null;
              if (!el) {
                const list = Array.from(document.querySelectorAll('input:not([type="hidden"]), textarea'));
                el = list[idx >= 0 ? idx : 0] || null;
              }
              if (!el) return JSON.stringify({ ok: false, error: '未找到匹配的网页输入框' });
              el.focus();
              el.value = val;
              el.dispatchEvent(new Event('input', { bubbles: true }));
              el.dispatchEvent(new Event('change', { bubbles: true }));
              if ($submit) {
                if (el.form && typeof el.form.submit === 'function') {
                  el.form.submit();
                } else {
                  el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true }));
                }
              }
              return JSON.stringify({ ok: true });
            })()
        """.trimIndent()
    }
}
