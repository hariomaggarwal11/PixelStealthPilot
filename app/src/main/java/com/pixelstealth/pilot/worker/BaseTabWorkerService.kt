package com.pixelstealth.pilot.worker

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.ScriptHandler
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.pixelstealth.pilot.spoof.DeviceSpoofDatabase
import com.pixelstealth.pilot.spoof.SpoofDeviceProfile
import com.pixelstealth.pilot.spoof.StealthScriptBuilder
import com.pixelstealth.pilot.workflow.VisitWorkflowBuilder
import com.pixelstealth.pilot.workflow.WorkflowStep
import org.json.JSONObject
import java.security.SecureRandom
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.system.exitProcess

abstract class BaseTabWorkerService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchEngine = NativeTouchEngine(mainHandler)
    private val rng = SecureRandom()
    private var webView: WebView? = null
    private var docStartHandler: ScriptHandler? = null
    private var callback: ITabWorkerCallback? = null

    private var currentTabIndex: Int = 1
    private var currentLandingHost: String = ""
    private var currentWorkflowMode: String = "AUTO_6_PERSONA"
    private var currentCustomJs: String = ""
    private var currentClickChance: Float = 0.90f
    private var currentDwellMinSec: Int = 14
    private var currentDwellMaxSec: Int = 26
    private var isTaskActive: Boolean = false
    private var hasRedirectedToDest: Boolean = false
    private var stealthAudited: Boolean = false
    private var landingFlowStarted: Boolean = false
    private var cycleStartMs: Long = 0L
    private var currentStealthScript: String = ""
    private var lastDwellUrl: String = ""
    private var subTimeoutCountThisCycle: Int = 0
    private var workflowGeneration: Int = 0

    private var settleRunnable: Runnable? = null
    private var finishCycleRunnable: Runnable? = null
    private var safetyTimeoutRunnable: Runnable? = null

    private val binder = object : ITabWorker.Stub() {
        override fun registerCallback(cb: ITabWorkerCallback?) {
            callback = cb
        }

        override fun startTask(
            tabIndex: Int,
            targetUrl: String,
            localProxyPort: Int,
            sessionId: String,
            countryCode: String,
            exitIp: String,
            timezone: String,
            locale: String,
            deviceProfileJson: String,
            workflowMode: String,
            customJs: String,
            clickChance: Float,
            dwellMinSec: Int,
            dwellMaxSec: Int
        ) {
            mainHandler.post {
                launchTabSession(
                    tabIndex = tabIndex,
                    targetUrl = targetUrl,
                    localProxyPort = localProxyPort,
                    sessionId = sessionId,
                    countryCode = countryCode,
                    exitIp = exitIp,
                    timezone = timezone,
                    locale = locale,
                    deviceProfileJson = deviceProfileJson,
                    workflowMode = workflowMode,
                    customJs = customJs,
                    clickChance = clickChance,
                    dwellMinSec = dwellMinSec,
                    dwellMaxSec = dwellMaxSec
                )
            }
        }

        override fun stopTask() {
            mainHandler.post { stopActiveSession() }
        }

        override fun clearSessionData() {
            mainHandler.post { wipeWebViewStorage() }
        }

        override fun terminateProcess() {
            mainHandler.post {
                stopActiveSession()
                wipeWebViewStorage()
                runCatching { docStartHandler?.remove() }
                docStartHandler = null
                runCatching { webView?.destroy() }
                webView = null
            }
            // Dedicated thread cannot be cancelled by onDestroy() -> mainHandler.removeCallbacksAndMessages(null)
            Thread {
                runCatching { Thread.sleep(140L) }
                runCatching { Process.killProcess(Process.myPid()) }
                exitProcess(0)
            }.start()
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        mainHandler.post {
            stopActiveSession()
            runCatching { webView?.destroy() }
            webView = null
        }
        super.onDestroy()
    }

    private fun cancelScheduledRunnables() {
        workflowGeneration += 1
        touchEngine.cancelAll()
        settleRunnable?.let { mainHandler.removeCallbacks(it) }
        finishCycleRunnable?.let { mainHandler.removeCallbacks(it) }
        safetyTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        settleRunnable = null
        finishCycleRunnable = null
        safetyTimeoutRunnable = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(profile: SpoofDeviceProfile): WebView {
        val existing = webView
        val wv = if (existing != null) {
            existing
        } else {
            WebView(applicationContext).apply {
                webChromeClient = createDeepChromeClient()
                webViewClient = createStealthWebViewClient()
                isFocusable = true
                isFocusableInTouchMode = true
                webView = this
            }
        }

        val widthPx = (profile.screenWidth * profile.dpr).toInt().coerceIn(720, 1440)
        val heightPx = (profile.screenHeight * profile.dpr).toInt().coerceIn(1400, 3120)
        wv.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        )
        wv.layout(0, 0, widthPx, heightPx)
        runCatching { wv.onResume() }
        runCatching { wv.resumeTimers() }
        runCatching { wv.requestFocus() }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            blockNetworkImage = false
            useWideViewPort = true
            loadWithOverviewMode = true
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = profile.userAgent
            setSupportMultipleWindows(false)
            if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(this, emptySet())
            }
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        return wv
    }

    private fun createDeepChromeClient(): WebChromeClient = object : WebChromeClient() {
        override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
            if (cm != null && isTaskActive) {
                val lvl = when (cm.messageLevel()) {
                    ConsoleMessage.MessageLevel.ERROR -> "WARN"
                    ConsoleMessage.MessageLevel.WARNING -> "DEBUG"
                    else -> null
                }
                if (lvl != null) {
                    val msg = cm.message().orEmpty().take(220)
                    val src = cm.sourceId().orEmpty().take(120)
                    notifyDeepLog(
                        level = lvl,
                        tag = "JS_CONSOLE",
                        msg = "$msg (line ${cm.lineNumber()})",
                        details = mapOf("source" to src, "line" to cm.lineNumber().toString())
                    )
                }
            }
            return super.onConsoleMessage(cm)
        }
    }

    private fun launchTabSession(
        tabIndex: Int,
        targetUrl: String,
        localProxyPort: Int,
        sessionId: String,
        countryCode: String,
        exitIp: String,
        timezone: String,
        locale: String,
        deviceProfileJson: String,
        workflowMode: String,
        customJs: String,
        clickChance: Float,
        dwellMinSec: Int,
        dwellMaxSec: Int
    ) {
        cancelScheduledRunnables()
        mainHandler.removeCallbacksAndMessages(null)
        currentTabIndex = tabIndex
        currentWorkflowMode = workflowMode
        currentCustomJs = customJs
        currentClickChance = clickChance
        currentDwellMinSec = dwellMinSec
        currentDwellMaxSec = dwellMaxSec
        hasRedirectedToDest = false
        stealthAudited = false
        landingFlowStarted = false
        lastDwellUrl = ""
        subTimeoutCountThisCycle = 0
        cycleStartMs = System.currentTimeMillis()
        isTaskActive = true
        currentLandingHost = runCatching {
            Uri.parse(targetUrl).host.orEmpty().lowercase().removePrefix("www.")
        }.getOrDefault("")

        // Sync spoofed device profile's Chrome version with Pixel 9's real WebView Chromium engine
        val baseProfile = runCatching { SpoofDeviceProfile.fromJson(deviceProfileJson) }
            .getOrElse { DeviceSpoofDatabase.profiles.first() }
        val realWebViewChrome = DeviceSpoofDatabase.detectInstalledWebViewChromeVersion(applicationContext)
        val profile = baseProfile.withSyncedChromeVersion(realWebViewChrome)

        notifyState("PREPARING", "Applying proxy 127.0.0.1:$localProxyPort & v4 stealth...")
        wipeWebViewStorage()

        val wv = ensureWebView(profile)
        currentStealthScript = StealthScriptBuilder.build(
            profile = profile,
            sessionId = sessionId,
            timezone = timezone,
            locale = locale
        )

        runCatching { docStartHandler?.remove() }
        docStartHandler = null
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            docStartHandler = WebViewCompat.addDocumentStartJavaScript(wv, currentStealthScript, setOf("*"))
            notifyDeepLog(
                level = "INFO",
                tag = "STEALTH",
                msg = "v4 Pre-DOM armed (${profile.displayName} | Chrome/${profile.chromeVersion} | $timezone | PID=${Process.myPid()})",
                details = mapOf(
                    "device" to profile.displayName,
                    "model" to profile.model,
                    "chromeVersion" to profile.chromeVersion,
                    "chromeSynced" to (realWebViewChrome != null).toString(),
                    "gpu" to profile.gpuRenderer,
                    "tz" to timezone,
                    "locale" to locale,
                    "pid" to Process.myPid().toString(),
                    "sessionId" to sessionId
                )
            )
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            val proxyConfig = ProxyConfig.Builder()
                .addProxyRule("http://127.0.0.1:$localProxyPort")
                .build()
            ProxyController.getInstance().setProxyOverride(
                proxyConfig,
                { r -> mainHandler.post(r) },
                {
                    if (!isTaskActive) return@setProxyOverride
                    val referer = pickRealisticReferer(countryCode)
                    val headers = mapOf(
                        "Referer" to referer,
                        "Accept-Language" to "$locale,en;q=0.9"
                    )
                    notifyState("LOADING", "Opening $targetUrl via $exitIp ($countryCode)")
                    notifyDeepLog(
                        level = "INFO",
                        tag = "PROXY",
                        msg = "Bound 127.0.0.1:$localProxyPort -> $exitIp [$countryCode] | Ref: $referer",
                        details = mapOf(
                            "localPort" to localProxyPort.toString(),
                            "exitIp" to exitIp,
                            "country" to countryCode,
                            "referer" to referer,
                            "targetUrl" to targetUrl
                        )
                    )
                    wv.loadUrl(targetUrl, headers)
                }
            )
        } else {
            notifyDeepLog("ERROR", "WEBVIEW", "PROXY_OVERRIDE unsupported on this WebView")
            notifyState("ERROR", "WebView PROXY_OVERRIDE unsupported")
        }
    }

    private fun isLandingHost(host: String): Boolean {
        if (currentLandingHost.isBlank() || host.isBlank()) return false
        return host == currentLandingHost || host.endsWith(".$currentLandingHost")
    }

    /**
     * Converts Android intent:// redirect links (e.g. s8ey.com Chrome intents or Play fallbacks)
     * into https:// URLs so they stay 100% inside the isolated proxied WebView without -10 crashes
     * or leaking into external Chrome.
     */
    private fun resolveIntentUrlToHttp(rawUrl: String): String? {
        val prefix = "intent://"
        if (!rawUrl.startsWith(prefix, ignoreCase = true)) return null
        val intentIdx = rawUrl.indexOf("#Intent;", ignoreCase = true)
        val body = if (intentIdx > prefix.length) {
            rawUrl.substring(prefix.length, intentIdx)
        } else {
            rawUrl.substring(prefix.length)
        }
        val fragment = if (intentIdx >= 0) rawUrl.substring(intentIdx + "#Intent;".length) else ""

        var scheme = ""
        var fallbackUrl = ""
        fragment.split(';').forEach { part ->
            when {
                part.startsWith("scheme=", ignoreCase = true) -> {
                    scheme = part.substringAfter('=').trim().lowercase()
                }
                part.startsWith("S.browser_fallback_url=", ignoreCase = true) -> {
                    fallbackUrl = runCatching { Uri.decode(part.substringAfter('=').trim()) }.getOrDefault("")
                }
            }
        }
        if ((scheme == "https" || scheme == "http") && body.isNotBlank()) {
            return "$scheme://$body"
        }
        if (fallbackUrl.startsWith("https://", ignoreCase = true) || fallbackUrl.startsWith("http://", ignoreCase = true)) {
            return fallbackUrl
        }
        return null
    }

    private fun createStealthWebViewClient(): WebViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val rawUrl = request?.url?.toString().orEmpty()
            if (rawUrl.isBlank()) return false
            val lower = rawUrl.lowercase()
            if (lower.startsWith("http://") || lower.startsWith("https://")) {
                return false
            }
            if (lower.startsWith("intent://")) {
                val resolved = resolveIntentUrlToHttp(rawUrl)
                if (resolved != null && view != null) {
                    notifyDeepLog(
                        level = "INFO",
                        tag = "INTENT_RESOLVE",
                        msg = "Resolved intent:// in-WebView -> ${resolved.take(150)}",
                        details = mapOf("original" to rawUrl.take(180), "resolved" to resolved.take(180))
                    )
                    view.loadUrl(resolved)
                    return true
                }
                notifyDeepLog(
                    level = "WARN",
                    tag = "INTENT_RESOLVE",
                    msg = "Blocked non-HTTP intent:// (zero external app leak) -> ${rawUrl.take(150)}"
                )
                return true
            }
            notifyDeepLog("DEBUG", "SCHEME_BLOCK", "Blocked external scheme -> ${rawUrl.take(120)}")
            return true
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            if (!isTaskActive || view == null) return
            if (currentStealthScript.isNotBlank()) {
                view.evaluateJavascript(currentStealthScript, null)
            }
            val safeUrl = url.orEmpty()
            notifyUrl(safeUrl)

            settleRunnable?.let { mainHandler.removeCallbacks(it) }
            settleRunnable = null

            val elapsedMs = System.currentTimeMillis() - cycleStartMs
            val host = runCatching {
                Uri.parse(safeUrl).host.orEmpty().lowercase().removePrefix("www.")
            }.getOrDefault("")

            notifyDeepLog(
                level = "DEBUG",
                tag = "URL_NAV",
                msg = "Nav (+${elapsedMs}ms) -> $safeUrl",
                details = mapOf("url" to safeUrl, "host" to host, "elapsedMs" to elapsedMs.toString())
            )

            if (currentLandingHost.isNotBlank() && host.isNotBlank() && !isLandingHost(host)) {
                workflowGeneration += 1
                touchEngine.cancelAll()
                finishCycleRunnable?.let { mainHandler.removeCallbacks(it) }
                finishCycleRunnable = null
                safetyTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                safetyTimeoutRunnable = null

                hasRedirectedToDest = true
                notifyState("REDIRECTED", "Destination reached: $host")
                notifyDeepLog(
                    level = "INFO",
                    tag = "CTA",
                    msg = "Redirected to destination -> $safeUrl",
                    details = mapOf("destHost" to host, "destUrl" to safeUrl, "elapsedMs" to elapsedMs.toString())
                )
            }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            if (!isTaskActive || view == null) return
            val safeUrl = url.orEmpty()
            if (safeUrl.isBlank() || safeUrl == "about:blank") return

            val host = runCatching {
                Uri.parse(safeUrl).host.orEmpty().lowercase().removePrefix("www.")
            }.getOrDefault("")

            if (hasRedirectedToDest && isLandingHost(host)) return
            if (hasRedirectedToDest && safeUrl == lastDwellUrl) return

            if (!stealthAudited && isLandingHost(host)) {
                stealthAudited = true
                runStealthSelfAudit(view)
            }

            if (currentWorkflowMode == "CUSTOM_JS" && currentCustomJs.isNotBlank()) {
                view.evaluateJavascript(VisitWorkflowBuilder.buildCustomScript(currentCustomJs), null)
                if (hasRedirectedToDest) {
                    lastDwellUrl = safeUrl
                    scheduleCycleFinish()
                }
                return
            }

            settleRunnable?.let { mainHandler.removeCallbacks(it) }
            val settleMs = 900L + rng.nextInt(1300)
            val task = Runnable {
                if (!isTaskActive) return@Runnable
                if (hasRedirectedToDest || !isLandingHost(host)) {
                    startDestinationNativeDwell(view, safeUrl)
                } else if (!landingFlowStarted) {
                    view.evaluateJavascript(VisitWorkflowBuilder.buildInspectPageScript()) { raw ->
                        if (!isTaskActive || hasRedirectedToDest) return@evaluateJavascript
                        val obj = parseJsJson(raw)
                        val hasCtas = obj.optBoolean("hasCtas", false)
                        if (!hasCtas) {
                            startDestinationNativeDwell(view, safeUrl)
                        } else {
                            landingFlowStarted = true
                            val plan = VisitWorkflowBuilder.buildPersonaPlan(currentWorkflowMode, currentClickChance)
                            notifyState("BROWSING", "Persona: ${plan.name} (Native Touch)")
                            notifyDeepLog(
                                level = "INFO",
                                tag = "FLOW",
                                msg = "Started native-touch workflow -> ${plan.name} (${plan.steps.size} steps)",
                                details = mapOf("persona" to plan.name, "steps" to plan.steps.size.toString(), "url" to safeUrl)
                            )
                            val gen = ++workflowGeneration
                            executeWorkflowSteps(view, plan.steps, 0, gen)
                        }
                    }
                }
            }
            settleRunnable = task
            mainHandler.postDelayed(task, settleMs)

            if (!hasRedirectedToDest && safetyTimeoutRunnable == null) {
                val maxWaitMs = ((currentDwellMaxSec + 28).coerceAtLeast(38)) * 1000L
                val safety = Runnable {
                    if (isTaskActive && !hasRedirectedToDest) {
                        flushSubTimeoutSummary()
                        notifyState("CYCLE_DONE", "Browse-only cycle finished cleanly")
                    }
                }
                safetyTimeoutRunnable = safety
                mainHandler.postDelayed(safety, maxWaitMs)
            }
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?
        ) {
            super.onReceivedError(view, request, error)
            if (!isTaskActive) return
            val isMain = request?.isForMainFrame == true
            val code = error?.errorCode ?: -1
            val desc = error?.description?.toString() ?: "network_error"
            val reqUrl = request?.url?.toString().orEmpty().take(180)

            // Throttle repetitive sub-resource timeouts (e.g. stake*.com/favicon.ico mirror sweeps)
            val isSubTimeout = !isMain && (code == -8 || desc.contains("ERR_TIMED_OUT") || desc.contains("ERR_CONNECTION_TIMED_OUT"))
            if (isSubTimeout) {
                subTimeoutCountThisCycle += 1
                when {
                    subTimeoutCountThisCycle <= 3 -> notifyDeepLog(
                        level = "DEBUG",
                        tag = "NET_ERR",
                        msg = "SUB timeout ($code): $desc -> $reqUrl",
                        details = mapOf("errorCode" to code.toString(), "url" to reqUrl)
                    )
                    subTimeoutCountThisCycle == 4 -> notifyDeepLog(
                        level = "WARN",
                        tag = "SUB_THROTTLE",
                        msg = "Throttling repetitive sub-resource timeouts (e.g. $reqUrl)",
                        details = mapOf("sampleUrl" to reqUrl)
                    )
                    else -> Unit
                }
                return
            }

            val isAbortedSub = !isMain && (code == -1 || desc.contains("ERR_FAILED") || desc.contains("ERR_ABORTED"))
            val lvl = when {
                isMain -> "ERROR"
                isAbortedSub -> "DEBUG"
                else -> "WARN"
            }
            notifyDeepLog(
                level = lvl,
                tag = "NET_ERR",
                msg = "${if (isMain) "MAIN" else "SUB"} error ($code): $desc -> $reqUrl",
                details = mapOf(
                    "isMainFrame" to isMain.toString(),
                    "errorCode" to code.toString(),
                    "description" to desc,
                    "url" to reqUrl
                )
            )
            if (isMain) {
                notifyState("ERROR", "Load failed ($code): $desc")
            }
        }

        override fun onReceivedHttpError(
            view: WebView?,
            request: WebResourceRequest?,
            errorResponse: WebResourceResponse?
        ) {
            super.onReceivedHttpError(view, request, errorResponse)
            if (!isTaskActive) return
            val isMain = request?.isForMainFrame == true
            val status = errorResponse?.statusCode ?: 0
            val reason = errorResponse?.reasonPhrase.orEmpty()
            val reqUrl = request?.url?.toString().orEmpty().take(180)
            if (isMain || status >= 400) {
                notifyDeepLog(
                    level = if (isMain) "ERROR" else "WARN",
                    tag = "HTTP_ERR",
                    msg = "HTTP $status $reason (${if (isMain) "MAIN" else "SUB"}) -> $reqUrl",
                    details = mapOf(
                        "statusCode" to status.toString(),
                        "reason" to reason,
                        "isMainFrame" to isMain.toString(),
                        "url" to reqUrl
                    )
                )
            }
        }

        override fun onReceivedSslError(
            view: WebView?,
            handler: SslErrorHandler?,
            error: SslError?
        ) {
            val primary = error?.primaryError ?: -1
            val errUrl = error?.url.orEmpty().take(180)
            notifyDeepLog(
                level = "ERROR",
                tag = "SSL_ERR",
                msg = "SSL error (code=$primary) -> $errUrl",
                details = mapOf("primaryError" to primary.toString(), "url" to errUrl)
            )
            handler?.cancel()
            notifyState("ERROR", "SSL handshake failed ($primary)")
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            val crashed = detail?.didCrash() == true
            notifyDeepLog(
                level = "ERROR",
                tag = "RENDERER",
                msg = "WebView renderer gone (didCrash=$crashed)",
                details = mapOf("didCrash" to crashed.toString())
            )
            runCatching { webView?.destroy() }
            webView = null
            notifyState("ERROR", "WebView renderer crashed/OOM")
            return true
        }
    }

    private fun startDestinationNativeDwell(view: WebView, safeUrl: String) {
        lastDwellUrl = safeUrl
        notifyState("DWELLING", "Reading destination page...")
        notifyDeepLog("INFO", "DWELL", "Natural dwell active on destination", mapOf("url" to safeUrl))
        scheduleCycleFinish()

        val gen = ++workflowGeneration
        val dwellSteps = listOf(
            WorkflowStep.Wait(1800, 3600),
            WorkflowStep.SwipeToPct(20, 58),
            WorkflowStep.Wait(3500, 7000),
            WorkflowStep.SwipeToPct(40, 82)
        )
        executeWorkflowSteps(view, dwellSteps, 0, gen)
    }

    private fun executeWorkflowSteps(view: WebView, steps: List<WorkflowStep>, idx: Int, gen: Int) {
        if (!isTaskActive || gen != workflowGeneration || idx >= steps.size) return
        when (val step = steps[idx]) {
            is WorkflowStep.Wait -> {
                val delayMs = randInt(step.minMs, step.maxMs).toLong()
                mainHandler.postDelayed({
                    executeWorkflowSteps(view, steps, idx + 1, gen)
                }, delayMs)
            }
            is WorkflowStep.SwipeToPct -> {
                view.evaluateJavascript(VisitWorkflowBuilder.buildScrollStateScript()) { raw ->
                    if (!isTaskActive || gen != workflowGeneration) return@evaluateJavascript
                    val st = parseJsJson(raw)
                    val maxY = st.optDouble("maxY", 0.0)
                    val curY = st.optDouble("scrollY", 0.0)
                    val pct = randInt(step.minPct, step.maxPct) / 100.0
                    val goalY = (maxY * pct).coerceIn(0.0, maxY)
                    performNativeSwipeToY(view, curY, goalY, maxY, gen) {
                        executeWorkflowSteps(view, steps, idx + 1, gen)
                    }
                }
            }
            is WorkflowStep.TapTarget -> {
                performNativeTapTarget(view, step, gen) {
                    executeWorkflowSteps(view, steps, idx + 1, gen)
                }
            }
        }
    }

    private fun performNativeSwipeToY(
        view: WebView,
        currentY: Double,
        targetY: Double,
        maxY: Double,
        gen: Int,
        onDone: () -> Unit
    ) {
        val delta = targetY - currentY
        if (maxY < 20.0 || abs(delta) < 18.0) {
            onDone()
            return
        }
        val w = view.width.coerceAtLeast(720).toFloat()
        val h = view.height.coerceAtLeast(1400).toFloat()
        val scrollingDown = delta > 0
        val startX = w * (0.36f + rng.nextFloat() * 0.30f)
        val endX = (startX + (rng.nextFloat() - 0.5f) * (w * 0.09f)).coerceIn(w * 0.15f, w * 0.85f)
        val startY = if (scrollingDown) h * (0.68f + rng.nextFloat() * 0.12f) else h * (0.24f + rng.nextFloat() * 0.12f)
        val endY = if (scrollingDown) h * (0.22f + rng.nextFloat() * 0.14f) else h * (0.68f + rng.nextFloat() * 0.12f)

        touchEngine.dispatchCurvedSwipe(view, startX, startY, endX, endY) {
            if (!isTaskActive || gen != workflowGeneration) return@dispatchCurvedSwipe
            // Verify scroll progress; if offscreen WebView compositor didn't commit scroll fling,
            // smoothly align scrollY while the page already received authentic isTrusted touch events.
            view.evaluateJavascript(VisitWorkflowBuilder.buildScrollStateScript()) { raw ->
                if (!isTaskActive || gen != workflowGeneration) return@evaluateJavascript
                val afterY = parseJsJson(raw).optDouble("scrollY", currentY)
                val moved = abs(afterY - currentY)
                if (moved < abs(delta) * 0.25) {
                    val safeGoal = targetY.roundToInt()
                    view.evaluateJavascript("window.scrollTo({top:$safeGoal,behavior:'smooth'});", null)
                    mainHandler.postDelayed({
                        if (isTaskActive && gen == workflowGeneration) onDone()
                    }, 220L + rng.nextInt(160))
                } else {
                    onDone()
                }
            }
        }
    }

    private fun performNativeTapTarget(
        view: WebView,
        step: WorkflowStep.TapTarget,
        gen: Int,
        onDone: () -> Unit
    ) {
        val selectJs = VisitWorkflowBuilder.buildSelectTargetScript(
            selector = step.selector,
            balancedByHost = step.balancedByHost,
            fallbackGeneric = step.isPrimaryCta
        )
        view.evaluateJavascript(selectJs) { raw ->
            if (!isTaskActive || gen != workflowGeneration) return@evaluateJavascript
            val obj = parseJsJson(raw)
            if (!obj.optBoolean("found", false)) {
                onDone()
                return@evaluateJavascript
            }
            val inView = obj.optBoolean("inView", false)
            if (!inView) {
                val scrollY = obj.optDouble("scrollY", 0.0)
                val maxY = obj.optDouble("maxY", 0.0)
                val vh = obj.optDouble("vh", 915.0)
                val absTop = obj.optDouble("absTop", scrollY)
                val desiredY = (absTop - vh * 0.42).coerceIn(0.0, maxY)
                performNativeSwipeToY(view, scrollY, desiredY, maxY, gen) {
                    mainHandler.postDelayed({
                        if (isTaskActive && gen == workflowGeneration) {
                            armAndNativeTap(view, step.isPrimaryCta, gen, onDone)
                        }
                    }, 280L + rng.nextInt(420))
                }
            } else {
                mainHandler.postDelayed({
                    if (isTaskActive && gen == workflowGeneration) {
                        armAndNativeTap(view, step.isPrimaryCta, gen, onDone)
                    }
                }, 220L + rng.nextInt(380))
            }
        }
    }

    private fun armAndNativeTap(
        view: WebView,
        isPrimaryCta: Boolean,
        gen: Int,
        onDone: () -> Unit
    ) {
        view.evaluateJavascript(VisitWorkflowBuilder.buildArmAndMeasureSelectedScript()) { raw ->
            if (!isTaskActive || gen != workflowGeneration) return@evaluateJavascript
            val obj = parseJsJson(raw)
            if (!obj.optBoolean("found", false)) {
                onDone()
                return@evaluateJavascript
            }
            val cx = obj.optDouble("cx", 200.0)
            val cy = obj.optDouble("cy", 400.0)
            val vw = obj.optDouble("vw", 412.0).coerceAtLeast(1.0)
            val vh = obj.optDouble("vh", 915.0).coerceAtLeast(1.0)
            val viewX = ((cx / vw) * view.width).toFloat().coerceIn(8f, (view.width - 8).coerceAtLeast(16).toFloat())
            val viewY = ((cy / vh) * view.height).toFloat().coerceIn(8f, (view.height - 8).coerceAtLeast(16).toFloat())

            touchEngine.dispatchHumanTap(view, viewX, viewY) {
                if (!isTaskActive) return@dispatchHumanTap
                if (isPrimaryCta && hasRedirectedToDest) {
                    notifyDeepLog(
                        level = "INFO",
                        tag = "NATIVE_TOUCH",
                        msg = "Native CTA tap triggered navigation (isTrusted=true) @ (${viewX.toInt()},${viewY.toInt()})",
                        details = mapOf(
                            "touchTrusted" to "true",
                            "clickTrusted" to "true",
                            "x" to viewX.toInt().toString(),
                            "y" to viewY.toInt().toString(),
                            "primaryCta" to "true"
                        )
                    )
                    return@dispatchHumanTap
                }
                if (gen != workflowGeneration) return@dispatchHumanTap
                mainHandler.postDelayed({
                    if (!isTaskActive) return@postDelayed
                    if (isPrimaryCta && hasRedirectedToDest) {
                        notifyDeepLog(
                            level = "INFO",
                            tag = "NATIVE_TOUCH",
                            msg = "Native CTA tap navigated cleanly (isTrusted=true) @ (${viewX.toInt()},${viewY.toInt()})",
                            details = mapOf(
                                "touchTrusted" to "true",
                                "clickTrusted" to "true",
                                "x" to viewX.toInt().toString(),
                                "y" to viewY.toInt().toString(),
                                "primaryCta" to "true"
                            )
                        )
                        return@postDelayed
                    }
                    if (gen != workflowGeneration) return@postDelayed
                    view.evaluateJavascript(VisitWorkflowBuilder.buildVerifyAndFallbackScript()) { verifyRaw ->
                        val v = parseJsJson(verifyRaw)
                        val touchOk = v.optBoolean("touchTrusted", false)
                        val clickOk = v.optBoolean("clickTrusted", false)
                        val fallback = v.optBoolean("usedFallback", false)
                        notifyDeepLog(
                            level = if (touchOk || clickOk) "INFO" else "DEBUG",
                            tag = "NATIVE_TOUCH",
                            msg = "Tap (${viewX.toInt()},${viewY.toInt()}): touchTrusted=$touchOk | clickTrusted=$clickOk | fallback=$fallback",
                            details = mapOf(
                                "touchTrusted" to touchOk.toString(),
                                "clickTrusted" to clickOk.toString(),
                                "usedFallback" to fallback.toString(),
                                "x" to viewX.toInt().toString(),
                                "y" to viewY.toInt().toString(),
                                "primaryCta" to isPrimaryCta.toString()
                            )
                        )
                        if (isTaskActive && gen == workflowGeneration) onDone()
                    }
                }, 480L)
            }
        }
    }

    private fun runStealthSelfAudit(view: WebView) {
        val auditJs = """
            (function(){
              try {
                var gl = document.createElement('canvas').getContext('webgl');
                var dbg = gl && gl.getExtension('WEBGL_debug_renderer_info');
                var gpu = (gl && dbg) ? gl.getParameter(dbg.UNMASKED_RENDERER_WEBGL) : 'none';
                var toStrOk = Function.prototype.toString.call(HTMLCanvasElement.prototype.toDataURL).indexOf('[native code]') !== -1;
                return JSON.stringify({
                  wd: !!navigator.webdriver,
                  vis: document.visibilityState,
                  focus: document.hasFocus(),
                  nativeMask: toStrOk,
                  tz: Intl.DateTimeFormat().resolvedOptions().timeZone || '',
                  off: new Date().getTimezoneOffset(),
                  dateTz: new Date().toString().slice(-34),
                  lang: navigator.language,
                  mem: navigator.deviceMemory || 0,
                  cores: navigator.hardwareConcurrency || 0,
                  scr: screen.width + 'x' + screen.height + '@' + window.devicePixelRatio,
                  gpu: String(gpu),
                  uaTail: navigator.userAgent.slice(-42)
                });
              } catch(e) { return JSON.stringify({ err: String(e) }); }
            })();
        """.trimIndent()
        view.evaluateJavascript(auditJs) { raw ->
            if (!isTaskActive || raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
            val obj = parseJsJson(raw)
            val details = linkedMapOf<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                details[k] = obj.optString(k)
            }
            notifyDeepLog(
                level = "DEBUG",
                tag = "STEALTH_AUDIT",
                msg = "v4 audit: wd=${details["wd"]} | vis=${details["vis"]} | focus=${details["focus"]} | nativeMask=${details["nativeMask"]} | tz=${details["tz"]}",
                details = details
            )
        }
    }

    private fun flushSubTimeoutSummary() {
        if (subTimeoutCountThisCycle > 3) {
            val suppressed = subTimeoutCountThisCycle - 3
            notifyDeepLog(
                level = "DEBUG",
                tag = "SUB_THROTTLE",
                msg = "Suppressed $suppressed repetitive sub-resource timeouts this cycle"
            )
        }
        subTimeoutCountThisCycle = 0
    }

    private fun scheduleCycleFinish() {
        finishCycleRunnable?.let { mainHandler.removeCallbacks(it) }
        val dwellSec = currentDwellMinSec + rng.nextInt((currentDwellMaxSec - currentDwellMinSec).coerceAtLeast(1) + 1)
        notifyDeepLog("INFO", "DWELL", "Holding destination for ${dwellSec}s before cold-boot wipe & IP rotation")
        val finish = Runnable {
            if (isTaskActive) {
                flushSubTimeoutSummary()
                notifyState("CYCLE_DONE", "Completed (${dwellSec}s dwell)")
            }
        }
        finishCycleRunnable = finish
        mainHandler.postDelayed(finish, dwellSec * 1000L)
    }

    private fun stopActiveSession() {
        isTaskActive = false
        flushSubTimeoutSummary()
        cancelScheduledRunnables()
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { webView?.stopLoading() }
        runCatching { webView?.loadUrl("about:blank") }
        notifyState("IDLE", "Stopped")
    }

    private fun wipeWebViewStorage() {
        runCatching {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        }
        runCatching { WebStorage.getInstance().deleteAllData() }
        runCatching { webView?.clearCache(true) }
        runCatching { webView?.clearHistory() }
    }

    private fun parseJsJson(raw: String?): JSONObject {
        if (raw.isNullOrBlank() || raw == "null") return JSONObject()
        val unescaped = runCatching { JSONObject("{\"v\":$raw}").optString("v") }.getOrDefault(raw)
        return runCatching { JSONObject(unescaped) }.getOrDefault(JSONObject())
    }

    private fun randInt(min: Int, max: Int): Int {
        if (max <= min) return min
        return min + rng.nextInt(max - min + 1)
    }

    private fun pickRealisticReferer(countryCode: String): String {
        val usRefs = listOf(
            "https://www.google.com/",
            "https://www.google.com/",
            "https://duckduckgo.com/",
            "https://www.bing.com/",
            "https://t.co/"
        )
        val caRefs = listOf(
            "https://www.google.ca/",
            "https://www.google.ca/",
            "https://www.google.com/",
            "https://duckduckgo.com/",
            "https://www.bing.com/"
        )
        val pool = if (countryCode.equals("CA", ignoreCase = true)) caRefs else usRefs
        return pool[rng.nextInt(pool.size)]
    }

    private fun notifyState(status: String, detail: String) {
        runCatching { callback?.onStateChanged(currentTabIndex, status, detail) }
    }

    private fun notifyDeepLog(
        level: String,
        tag: String,
        msg: String,
        details: Map<String, String> = emptyMap()
    ) {
        val json = if (details.isEmpty()) "" else JSONObject(details).toString()
        runCatching { callback?.onDeepLog(currentTabIndex, level, tag, msg, json) }
    }

    private fun notifyUrl(url: String) {
        runCatching { callback?.onUrlChanged(currentTabIndex, url) }
    }
}
