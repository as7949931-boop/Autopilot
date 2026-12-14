package com.example.engine

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.http.SslError
import android.webkit.ConsoleMessage
import android.webkit.HttpAuthHandler
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.example.data.AppSettingsEntity
import com.example.data.AutoPilotRepository
import com.example.data.AutomationRunEntity
import com.example.data.UrlResultEntity
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

data class RunRequestConfig(
  val workflowId: String?,
  val name: String,
  val urls: List<String>,
  val mode: String, // SCROLL_REFRESH or DEEP_READER
  val scrollStrategy: String, // SMOOTH, STEPPED, BOTTOM_TOP
  val scrollDurationMs: Int,
  val scrollDistancePx: Int,
  val settleDelayMs: Int,
  val refreshIntervalMs: Int,
  val maxRefreshCycles: Int,
  val stopOnError: Boolean,
  val tabCount: Int,
  val maxConcurrentTabs: Int,
  val environment: String, // MOBILE or DESKTOP
  val mobileWidth: Int,
  val mobileHeight: Int,
  val mobileScale: Float,
  val sessionMode: String, // CLEAN or PERSISTENT
  val connectionMode: String, // DIRECT or PROXY
)

class AutomationService(
  private val repository: AutoPilotRepository,
  private val browserManager: BrowserManager,
  private val sessionManager: SessionManager,
  private val screenshotService: ScreenshotService,
  private val performanceAnalyzer: PerformanceAnalyzer,
  private val proxyManager: ProxyManager,
  private val scope: CoroutineScope,
  private val onTelemetryUpdate: (JSONObject) -> Unit,
  private val onRunFinished: (String) -> Unit,
) {
  private var activeJob: Job? = null
  @Volatile private var activeRunId: String? = null
  @Volatile private var currentStatus: String = "IDLE"
  @Volatile private var currentUrl: String = ""
  @Volatile private var currentStep: String = ""
  @Volatile private var runStartMs: Long = 0L
  @Volatile private var completedTasks: Int = 0
  @Volatile private var failedTasks: Int = 0
  @Volatile private var totalTasks: Int = 0
  @Volatile private var browserStatusLabel: String = "Idle"

  private val pauseRequested = AtomicBoolean(false)
  private val stopRequested = AtomicBoolean(false)
  @Volatile private var resumeGate: CompletableDeferred<Unit>? = null

  fun isRunningOrPaused(): Boolean =
    activeJob?.isActive == true && (currentStatus == "RUNNING" || currentStatus == "PAUSED")

  fun getLiveStatusJson(): JSONObject {
    val elapsed = if (runStartMs > 0L) System.currentTimeMillis() - runStartMs else 0L
    return JSONObject().apply {
      put("runId", activeRunId ?: JSONObject.NULL)
      put("status", currentStatus)
      put("currentUrl", currentUrl)
      put("currentStep", currentStep)
      put("elapsedMs", elapsed)
      put("completedTasks", completedTasks)
      put("failedTasks", failedTasks)
      put("totalTasks", totalTasks)
      put("browserStatus", browserStatusLabel)
      put("tabs", browserManager.listTabsJson())
    }
  }

  private fun emitTelemetry() {
    onTelemetryUpdate(getLiveStatusJson())
  }

  suspend fun startAutomation(config: RunRequestConfig, settings: AppSettingsEntity): Pair<Boolean, String> {
    if (isRunningOrPaused()) {
      return false to "An automation run is already active ($activeRunId). Stop it before starting another."
    }

    if (config.urls.isEmpty()) {
      return false to "Add at least one valid HTTP/HTTPS URL."
    }

    // Validate all target URLs via SSRF Validator first
    val validatedUrls = mutableListOf<String>()
    for (raw in config.urls) {
      val check = SsrfValidator.validateUrl(raw)
      if (!check.valid || check.normalizedUrl == null) {
        return false to "Target rejected ($raw): ${check.reason ?: "Invalid URL"}"
      }
      validatedUrls.add(check.normalizedUrl)
    }

    val useProxy = config.connectionMode == "PROXY"
    val proxyPassword = if (useProxy) repository.getProxyPassword() else ""
    if (useProxy && !settings.proxyEnabled) {
      return false to "Proxy mode selected, but proxy is disabled or unconfigured in Settings."
    }

    val (proxyOk, proxyMsg) =
      proxyManager.applyProxyIfNeeded(
        enabled = useProxy,
        type = settings.proxyType,
        host = settings.proxyHost,
        port = settings.proxyPort,
        username = settings.proxyUsername,
        password = proxyPassword,
      )
    if (!proxyOk) {
      return false to proxyMsg
    }

    val runId = "run_${UUID.randomUUID().toString().take(10)}"
    val cycles =
      if (config.mode == "SCROLL_REFRESH") config.maxRefreshCycles.coerceIn(1, 20) else 1
    val effectiveTabCount =
      config.tabCount.coerceIn(1, settings.maxTabsLimit.coerceIn(1, 6))
    val effectiveConcurrency =
      config.maxConcurrentTabs.coerceIn(1, settings.maxTabsLimit.coerceIn(1, 6))

    totalTasks = validatedUrls.size * cycles
    completedTasks = 0
    failedTasks = 0
    runStartMs = System.currentTimeMillis()
    activeRunId = runId
    currentStatus = "RUNNING"
    currentUrl = validatedUrls.first()
    currentStep = "Initializing browser runner"
    browserStatusLabel = if (useProxy) "Proxy Active (${settings.proxyType})" else "Direct Connection"
    pauseRequested.set(false)
    stopRequested.set(false)
    resumeGate = null

    val viewportLabel =
      if (config.environment == "MOBILE") {
        "${config.mobileWidth}x${config.mobileHeight} @${config.mobileScale}x"
      } else {
        "1280x800 @1x"
      }
    val connectionLabel =
      if (useProxy) "${settings.proxyType} Proxy (${settings.proxyHost}:${settings.proxyPort})"
      else "Direct Connection"

    val initialRun =
      AutomationRunEntity(
        runId = runId,
        workflowId = config.workflowId,
        name = config.name.ifBlank { "Automation ${runId.takeLast(4)}" },
        targetUrlsJson = JSONArray(validatedUrls).toString(),
        primaryTargetUrl = validatedUrls.first(),
        startTime = runStartMs,
        endTime = null,
        durationMs = 0L,
        mode = config.mode,
        environment = config.environment,
        viewportLabel = viewportLabel,
        sessionMode = config.sessionMode,
        connectionModeLabel = connectionLabel,
        status = "RUNNING",
        completedTasks = 0,
        failedTasks = 0,
        totalTasks = totalTasks,
        errorSummary = "",
      )
    repository.upsertRun(initialRun)
    emitTelemetry()

    activeJob =
      scope.launch {
        executeRunLoop(
          runId = runId,
          initialRun = initialRun,
          config = config,
          urls = validatedUrls,
          cycles = cycles,
          tabCount = effectiveTabCount,
          maxConcurrentTabs = effectiveConcurrency,
          settings = settings,
          proxyPassword = proxyPassword,
        )
      }

    return true to runId
  }

  fun requestPause(): Boolean {
    if (currentStatus != "RUNNING") return false
    pauseRequested.set(true)
    if (resumeGate == null) {
      resumeGate = CompletableDeferred()
    }
    currentStep = "Pausing after active browser operation..."
    emitTelemetry()
    return true
  }

  fun requestResume(): Boolean {
    if (currentStatus != "PAUSED" && !pauseRequested.get()) return false
    pauseRequested.set(false)
    currentStatus = "RUNNING"
    currentStep = "Resuming automation"
    resumeGate?.complete(Unit)
    resumeGate = null
    emitTelemetry()
    return true
  }

  fun requestStop(): Boolean {
    if (activeRunId == null || (currentStatus != "RUNNING" && currentStatus != "PAUSED")) {
      return false
    }
    stopRequested.set(true)
    pauseRequested.set(false)
    resumeGate?.complete(Unit)
    resumeGate = null
    currentStep = "Stopping browser tasks & cleaning up..."
    emitTelemetry()
    scope.launch(Dispatchers.Main) {
      browserManager.getActiveTabEntry()?.webView?.stopLoading()
    }
    return true
  }

  private suspend fun checkPauseCheckpoint(runEntity: AutomationRunEntity): Boolean {
    if (stopRequested.get()) return false
    if (pauseRequested.get()) {
      currentStatus = "PAUSED"
      currentStep = "Paused safely between operations"
      browserStatusLabel = "Paused"
      repository.upsertRun(
        runEntity.copy(
          status = "PAUSED",
          completedTasks = completedTasks,
          failedTasks = failedTasks,
          durationMs = System.currentTimeMillis() - runStartMs,
        )
      )
      emitTelemetry()
      resumeGate?.await()
      if (stopRequested.get()) return false
      currentStatus = "RUNNING"
      browserStatusLabel = "Active"
      repository.upsertRun(runEntity.copy(status = "RUNNING"))
      emitTelemetry()
    }
    return !stopRequested.get()
  }

  private suspend fun executeRunLoop(
    runId: String,
    initialRun: AutomationRunEntity,
    config: RunRequestConfig,
    urls: List<String>,
    cycles: Int,
    tabCount: Int,
    maxConcurrentTabs: Int,
    settings: AppSettingsEntity,
    proxyPassword: String,
  ) {
    val errorCollector = ErrorCollector(runId)
    val maxDurationMs = settings.maxRunDurationSec.coerceIn(15, 1800) * 1000L
    var runEntity = initialRun
    var shotCounter = 0

    try {
      // Pre-open managed tabs when in Persistent Session or multi-tab testing
      var persistentTab: BrowserManager.TabEntry? = null
      if (config.sessionMode == "PERSISTENT") {
        val initialTabs = minOf(tabCount, maxConcurrentTabs)
        for (idx in 1..initialTabs) {
          val t =
            browserManager.createTab(
              tabIndex = idx,
              environment = config.environment,
              mobileWidth = config.mobileWidth,
              mobileHeight = config.mobileHeight,
              mobileScale = config.mobileScale,
              maxAllowedTabs = maxConcurrentTabs,
            )
          sessionManager.prepareSession(t.webView, "PERSISTENT")
          if (idx == 1) persistentTab = t
        }
        emitTelemetry()
      }

      outer@ for (cycle in 1..cycles) {
        if (!checkPauseCheckpoint(runEntity)) break@outer

        for ((urlIdx, targetUrl) in urls.withIndex()) {
          if (!checkPauseCheckpoint(runEntity)) break@outer
          if (System.currentTimeMillis() - runStartMs > maxDurationMs) {
            errorCollector.recordNetworkError(
              "timeout",
              "Run exceeded maximum allowed duration (${settings.maxRunDurationSec}s).",
              targetUrl,
            )
            break@outer
          }

          currentUrl = targetUrl
          val tabNumber = (urlIdx % tabCount) + 1
          currentStep = "Cycle $cycle/$cycles · Opening Tab #$tabNumber"
          emitTelemetry()

          val activeTab: BrowserManager.TabEntry =
            if (config.sessionMode == "CLEAN") {
              // Destroy previous context and spin up a fresh isolated WebView context
              browserManager.closeAllTabs()
              val fresh =
                browserManager.createTab(
                  tabIndex = tabNumber,
                  environment = config.environment,
                  mobileWidth = config.mobileWidth,
                  mobileHeight = config.mobileHeight,
                  mobileScale = config.mobileScale,
                  maxAllowedTabs = maxConcurrentTabs,
                )
              sessionManager.prepareSession(fresh.webView, "CLEAN")
              fresh
            } else {
              val existing =
                browserManager.listTabs().firstOrNull { it.tabIndex == tabNumber }?.let { info ->
                  browserManager.switchTab(info.tabId)
                  browserManager.getActiveTabEntry()
                }
              existing
                ?: browserManager
                  .createTab(
                    tabIndex = tabNumber,
                    environment = config.environment,
                    mobileWidth = config.mobileWidth,
                    mobileHeight = config.mobileHeight,
                    mobileScale = config.mobileScale,
                    maxAllowedTabs = maxConcurrentTabs,
                  )
                  .also { sessionManager.prepareSession(it.webView, "PERSISTENT") }
            }

          browserManager.switchTab(activeTab.tabId)
          browserManager.updateTabState(activeTab.tabId, url = targetUrl, status = "Loading")
          browserStatusLabel = "Navigating Tab #$tabNumber"
          currentStep = "Cycle $cycle/$cycles · Navigating to $targetUrl"
          emitTelemetry()

          val loadOutcome =
            navigateAndMeasure(
              tab = activeTab,
              targetUrl = targetUrl,
              timeoutMs = settings.defaultPageTimeoutMs.toLong().coerceIn(5000L, 60000L),
              errorCollector = errorCollector,
              proxyUser = settings.proxyUsername,
              proxyPass = proxyPassword,
            )

          if (stopRequested.get()) break@outer

          // Page settle delay
          val settleMs = config.settleDelayMs.coerceIn(0, 15000).toLong()
          if (settleMs > 0) {
            currentStep = "Cycle $cycle/$cycles · Settling page (${settleMs}ms)"
            emitTelemetry()
            delay(settleMs)
          }

          if (!checkPauseCheckpoint(runEntity)) break@outer

          // Execute Mode actions (Scroll & Refresh vs Deep Reader)
          var extractedText = ""
          var structureJson = "{}"
          if (loadOutcome.navigated) {
            if (config.mode == "SCROLL_REFRESH") {
              currentStep = "Cycle $cycle/$cycles · Scrolling (${config.scrollStrategy})"
              browserStatusLabel = "Scrolling Page"
              emitTelemetry()
              performScroll(
                webView = activeTab.webView,
                strategy = config.scrollStrategy,
                durationMs = config.scrollDurationMs.coerceIn(400, 15000),
                distancePx = config.scrollDistancePx.coerceIn(200, 4000),
              )
            } else {
              // Deep Reader: scroll through long page + extract text & structure
              currentStep = "Deep Reader · Inspecting structure & scrolling"
              browserStatusLabel = "Deep Reading"
              emitTelemetry()
              performScroll(activeTab.webView, "STEPPED", 2200, 1800)
              val inspection = inspectPageStructure(activeTab.webView)
              extractedText = inspection.first
              structureJson = inspection.second
            }
          }

          // Capture screenshot (both full-page for Deep Reader or viewport/full-page for Scroll & Refresh)
          currentStep = "Cycle $cycle/$cycles · Capturing screenshot"
          browserStatusLabel = "Capturing Screenshot"
          emitTelemetry()
          val shot =
            screenshotService.captureWebView(
              webView = activeTab.webView,
              runId = runId,
              index = ++shotCounter,
              fullPage = config.mode == "DEEP_READER",
            )

          // Measure real browser navigation timings
          val timings =
            performanceAnalyzer.measureTimings(
              activeTab.webView,
              fallbackDurationMs = loadOutcome.durationMs,
            )

          val healthLabel =
            classifyHealth(
              timedOut = loadOutcome.timedOut,
              connectionError = loadOutcome.connectionError,
              httpStatus = loadOutcome.httpStatus,
              jsErrorCount = errorCollector.getForUrl(targetUrl).count { it.errorType == "JS_ERROR" },
            )

          if (healthLabel == "Failed" || healthLabel == "Timeout") {
            failedTasks += 1
          } else {
            completedTasks += 1
          }

          browserManager.updateTabState(
            activeTab.tabId,
            url = loadOutcome.finalUrl,
            title = loadOutcome.pageTitle.ifBlank { loadOutcome.finalUrl },
            status = healthLabel,
          )

          repository.insertResult(
            UrlResultEntity(
              runId = runId,
              cycleIndex = cycle,
              tabIndex = tabNumber,
              targetUrl = targetUrl,
              finalUrl = loadOutcome.finalUrl,
              httpStatus = loadOutcome.httpStatus,
              healthLabel = healthLabel,
              pageTitle = loadOutcome.pageTitle,
              navigationDurationMs = timings.navigationDurationMs,
              navigationStartMs = timings.navigationStartMs,
              domContentLoadedMs = timings.domContentLoadedMs,
              loadEventMs = timings.loadEventMs,
              responseTimingMs = timings.responseTimingMs,
              extractedText = extractedText,
              structureJson = structureJson,
              screenshotPath = shot?.filePath,
              screenshotMode = shot?.mode ?: "NONE",
              environment = config.environment,
              viewportDimensions = activeTab.viewport,
              errorMessage = loadOutcome.errorMessage,
              timestamp = System.currentTimeMillis(),
            )
          )

          if (config.sessionMode == "CLEAN") {
            sessionManager.teardownCleanSession(activeTab.webView)
          }

          runEntity =
            runEntity.copy(
              completedTasks = completedTasks,
              failedTasks = failedTasks,
              durationMs = System.currentTimeMillis() - runStartMs,
            )
          repository.upsertRun(runEntity)
          emitTelemetry()

          if (config.stopOnError && (healthLabel == "Failed" || healthLabel == "Timeout")) {
            currentStep = "Stopped early due to stop-on-error condition"
            break@outer
          }
        }

        if (config.mode == "SCROLL_REFRESH" && cycle < cycles && !stopRequested.get()) {
          val intervalMs = config.refreshIntervalMs.coerceIn(500, 30000).toLong()
          currentStep = "Waiting ${intervalMs}ms before refresh cycle ${cycle + 1}/$cycles"
          emitTelemetry()
          var waited = 0L
          while (waited < intervalMs && !stopRequested.get()) {
            if (!checkPauseCheckpoint(runEntity)) break@outer
            delay(250L)
            waited += 250L
          }
        }
      }
    } finally {
      // Persist all captured errors to Room
      val errors = errorCollector.getAll()
      errors.forEach { repository.insertError(it) }

      val finalStatus =
        when {
          stopRequested.get() -> "STOPPED"
          failedTasks > 0 && completedTasks == 0 -> "FAILED"
          else -> "COMPLETED"
        }

      val jsCount = errors.count { it.errorType == "JS_ERROR" }
      val netCount = errors.count { it.errorType == "NETWORK_ERROR" }
      val summary =
        when {
          errors.isEmpty() && failedTasks == 0 -> "All checks passed cleanly."
          else -> "$jsCount JS error(s), $netCount network error(s)."
        }

      val endTime = System.currentTimeMillis()
      repository.upsertRun(
        runEntity.copy(
          endTime = endTime,
          durationMs = endTime - runStartMs,
          status = finalStatus,
          completedTasks = completedTasks,
          failedTasks = failedTasks,
          errorSummary = summary,
        )
      )

      browserManager.closeAllTabs()
      proxyManager.clearProxy()
      currentStatus = finalStatus
      currentStep = "Finished ($finalStatus)"
      browserStatusLabel = "Idle"
      emitTelemetry()
      onRunFinished(runId)
      activeJob = null
    }
  }

  private data class NavigationOutcome(
    val navigated: Boolean,
    val finalUrl: String,
    val httpStatus: Int,
    val pageTitle: String,
    val durationMs: Long,
    val timedOut: Boolean,
    val connectionError: Boolean,
    val errorMessage: String?,
  )

  @SuppressLint("JavascriptInterface")
  private suspend fun navigateAndMeasure(
    tab: BrowserManager.TabEntry,
    targetUrl: String,
    timeoutMs: Long,
    errorCollector: ErrorCollector,
    proxyUser: String,
    proxyPass: String,
  ): NavigationOutcome {
    val startMs = System.currentTimeMillis()
    var mainHttpStatus = 200
    var connectionErr = false
    var firstErrorMsg: String? = null
    var redirectBlockedReason: String? = null

    val pageFinished = CompletableDeferred<Unit>()

    withContext(Dispatchers.Main) {
      val wv = tab.webView
      // Attach lightweight JS error listener interface
      wv.removeJavascriptInterface("AutoPilotErrorSink")
      wv.addJavascriptInterface(
        object {
          @JavascriptInterface
          fun reportError(source: String, msg: String) {
            errorCollector.recordJsError(source, msg, wv.url ?: targetUrl)
          }
        },
        "AutoPilotErrorSink",
      )

      wv.webChromeClient =
        object : WebChromeClient() {
          override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
            if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
              errorCollector.recordJsError(
                "console.error",
                "${consoleMessage.message()} (line ${consoleMessage.lineNumber()})",
                consoleMessage.sourceId().ifBlank { targetUrl },
              )
            }
            return true
          }
        }

      wv.webViewClient =
        object : WebViewClient() {
          override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            val injectHook =
              """
              (function(){
                if (window.__apHooked) return;
                window.__apHooked = true;
                window.addEventListener('error', function(ev){
                  try {
                    if (window.AutoPilotErrorSink) {
                      window.AutoPilotErrorSink.reportError('pageerror', (ev.message || 'Script error') + ' @ ' + (ev.filename || '') + ':' + (ev.lineno || 0));
                    }
                  } catch(e){}
                });
                window.addEventListener('unhandledrejection', function(ev){
                  try {
                    if (window.AutoPilotErrorSink) {
                      var reason = ev.reason ? (ev.reason.message || String(ev.reason)) : 'Unhandled promise rejection';
                      window.AutoPilotErrorSink.reportError('pageerror', reason);
                    }
                  } catch(e){}
                });
              })();
              """
                .trimIndent()
            view.evaluateJavascript(injectHook, null)
          }

          override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val nextUrl = request.url.toString()
            // Revalidate redirect destination synchronously via blocking run? Dispatch asynchronously or check scheme/host
            val scheme = request.url.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") {
              redirectBlockedReason = "Blocked non-HTTP redirect to $nextUrl"
              errorCollector.recordNetworkError("redirect_blocked", redirectBlockedReason!!, nextUrl)
              return true
            }
            val host = request.url.host?.lowercase().orEmpty()
            if (
              host == "localhost" ||
                host.endsWith(".localhost") ||
                host.endsWith(".local") ||
                host.endsWith(".internal") ||
                host == "127.0.0.1" ||
                host == "169.254.169.254" ||
                host.startsWith("10.") ||
                host.startsWith("192.168.")
            ) {
              redirectBlockedReason = "SSRF guard blocked redirect to restricted host: $host"
              errorCollector.recordNetworkError("redirect_blocked", redirectBlockedReason!!, nextUrl)
              if (!pageFinished.isCompleted) pageFinished.complete(Unit)
              return true
            }
            return false
          }

          override fun onReceivedHttpAuthRequest(
            view: WebView,
            handler: HttpAuthHandler,
            host: String,
            realm: String,
          ) {
            if (proxyUser.isNotBlank()) {
              handler.proceed(proxyUser, proxyPass)
            } else {
              handler.cancel()
            }
          }

          override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
          ) {
            val msg = "Net error (${error.errorCode}): ${error.description}"
            val reqUrl = request.url.toString()
            errorCollector.recordNetworkError("requestfailed", msg, reqUrl)
            if (request.isForMainFrame) {
              connectionErr = true
              mainHttpStatus = 0
              firstErrorMsg = msg
              if (!pageFinished.isCompleted) pageFinished.complete(Unit)
            }
          }

          override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse,
          ) {
            val code = errorResponse.statusCode
            val reqUrl = request.url.toString()
            errorCollector.recordNetworkError(
              "http_status",
              "HTTP $code ${errorResponse.reasonPhrase}",
              reqUrl,
            )
            if (request.isForMainFrame) {
              mainHttpStatus = code
              if (code >= 400 && firstErrorMsg == null) {
                firstErrorMsg = "HTTP $code ${errorResponse.reasonPhrase}"
              }
            }
          }

          override fun onReceivedSslError(
            view: WebView,
            handler: SslErrorHandler,
            error: SslError,
          ) {
            val msg = "SSL error (${error.primaryError}) on ${error.url}"
            errorCollector.recordNetworkError("ssl", msg, error.url ?: targetUrl)
            handler.cancel()
            connectionErr = true
            mainHttpStatus = 0
            firstErrorMsg = msg
            if (!pageFinished.isCompleted) pageFinished.complete(Unit)
          }

          override fun onPageFinished(view: WebView, url: String) {
            if (!pageFinished.isCompleted) pageFinished.complete(Unit)
          }
        }

      wv.loadUrl(targetUrl)
    }

    val completedInTime = withTimeoutOrNull(timeoutMs) { pageFinished.await() } != null
    val duration = System.currentTimeMillis() - startMs

    if (!completedInTime) {
      errorCollector.recordNetworkError("timeout", "Navigation timed out after ${timeoutMs}ms", targetUrl)
      withContext(Dispatchers.Main) { tab.webView.stopLoading() }
    }

    // Revalidate final destination URL via full DNS SSRF validator
    val (finalUrl, title) =
      withContext(Dispatchers.Main) {
        (tab.webView.url ?: targetUrl) to (tab.webView.title ?: "")
      }

    if (finalUrl.startsWith("http")) {
      val finalCheck = SsrfValidator.validateUrl(finalUrl)
      if (!finalCheck.valid) {
        redirectBlockedReason = "Blocked final destination: ${finalCheck.reason}"
        errorCollector.recordNetworkError("redirect_blocked", redirectBlockedReason!!, finalUrl)
        connectionErr = true
        firstErrorMsg = redirectBlockedReason
      }
    }

    return NavigationOutcome(
      navigated = completedInTime && !connectionErr && redirectBlockedReason == null,
      finalUrl = finalUrl,
      httpStatus = if (!completedInTime) 408 else mainHttpStatus,
      pageTitle = title,
      durationMs = duration,
      timedOut = !completedInTime,
      connectionError = connectionErr || redirectBlockedReason != null,
      errorMessage = firstErrorMsg ?: if (!completedInTime) "Timed out after ${timeoutMs}ms" else null,
    )
  }

  private suspend fun performScroll(
    webView: WebView,
    strategy: String,
    durationMs: Int,
    distancePx: Int,
  ) {
    val steps = (durationMs / 250).coerceIn(2, 24)
    val stepDelay = (durationMs / steps).toLong().coerceAtLeast(100L)
    val perStepPx = (distancePx / steps).coerceAtLeast(40)

    for (i in 1..steps) {
      if (stopRequested.get()) return
      val js =
        when (strategy.uppercase()) {
          "BOTTOM_TOP" ->
            if (i <= steps / 2) "window.scrollBy({top: $perStepPx, behavior: 'smooth'});"
            else "window.scrollBy({top: -$perStepPx, behavior: 'smooth'});"
          "STEPPED" -> "window.scrollBy(0, $perStepPx);"
          else -> "window.scrollBy({top: $perStepPx, behavior: 'smooth'});"
        }
      withContext(Dispatchers.Main) { webView.evaluateJavascript(js, null) }
      delay(stepDelay)
    }
  }

  private suspend fun inspectPageStructure(webView: WebView): Pair<String, String> =
    withContext(Dispatchers.Main) {
      val script =
        """
        (function(){
          try {
            var text = (document.body && document.body.innerText) ? document.body.innerText.replace(/\s+/g, ' ').trim() : '';
            var headings = Array.from(document.querySelectorAll('h1,h2,h3')).slice(0, 12).map(function(h){
              return { tag: h.tagName, text: (h.innerText || '').trim().slice(0, 80) };
            });
            var structure = {
              wordCount: text ? text.split(/\s+/).length : 0,
              headingCount: document.querySelectorAll('h1,h2,h3,h4').length,
              linkCount: document.querySelectorAll('a[href]').length,
              imageCount: document.querySelectorAll('img').length,
              formCount: document.querySelectorAll('form').length,
              topHeadings: headings
            };
            return JSON.stringify({
              extractedText: text.slice(0, 4000),
              structure: structure
            });
          } catch (e) {
            return JSON.stringify({ extractedText: '', structure: { error: String(e) } });
          }
        })();
        """
          .trimIndent()

      val raw = suspendCancellableCoroutine<String?> { cont ->
        webView.evaluateJavascript(script) { value ->
          if (cont.isActive) cont.resume(value)
        }
      }

      try {
        val unquoted =
          if (raw != null && raw.startsWith("\"") && raw.endsWith("\"")) {
            org.json.JSONTokener(raw).nextValue().toString()
          } else {
            raw ?: "{}"
          }
        val obj = JSONObject(unquoted)
        val txt = obj.optString("extractedText", "")
        val struct = obj.optJSONObject("structure")?.toString() ?: "{}"
        txt to struct
      } catch (_: Exception) {
        "" to "{}"
      }
    }

  private fun classifyHealth(
    timedOut: Boolean,
    connectionError: Boolean,
    httpStatus: Int,
    jsErrorCount: Int,
  ): String {
    return when {
      timedOut -> "Timeout"
      connectionError || httpStatus == 0 || httpStatus >= 500 -> "Failed"
      httpStatus in 400..499 || jsErrorCount > 0 -> "Warning"
      else -> "Healthy"
    }
  }
}
