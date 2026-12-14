package com.example.engine

import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.example.ai.AiUiState
import com.example.ai.GeminiQaService
import com.example.data.AppSettingsEntity
import com.example.data.AutoPilotRepository
import com.example.data.AutomationWorkflowEntity
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class AutoPilotBridge(
  private val repository: AutoPilotRepository,
  private val browserRunner: BrowserRunner,
  private val browserManager: BrowserManager,
  private val automationService: AutomationService,
  private val screenshotService: ScreenshotService,
  private val proxyManager: ProxyManager,
  private val reportExporter: ReportExporter,
  private val geminiQaService: GeminiQaService,
  private val scope: CoroutineScope,
  private val onThemeChanged: (String) -> Unit,
  private val onRequestFileExport: (mimeType: String, fileName: String, bytes: ByteArray) -> Unit,
) {
  @Volatile var hostWebView: WebView? = null
  private var activeAiJob: Job? = null

  fun pushTelemetry(telemetry: JSONObject) {
    val payload = JSONObject.quote(telemetry.toString())
    evaluateInHost("window.__onTelemetry && window.__onTelemetry(JSON.parse($payload));")
  }

  fun pushRunFinished(runId: String) {
    val payload = JSONObject.quote(runId)
    evaluateInHost("window.__onRunFinished && window.__onRunFinished($payload);")
  }

  fun notifyExportStatus(ok: Boolean, message: String) {
    val obj = JSONObject().apply {
      put("ok", ok)
      put("message", message)
    }
    val quoted = JSONObject.quote(obj.toString())
    evaluateInHost("window.__onExportComplete && window.__onExportComplete(JSON.parse($quoted));")
  }

  fun pushAiUpdate(aiState: AiUiState) {
    val obj = JSONObject()
    when (aiState) {
      is AiUiState.Idle -> {
        obj.put("status", "idle")
      }
      is AiUiState.Loading -> {
        obj.put("status", "loading")
      }
      is AiUiState.Streaming -> {
        obj.put("status", "streaming")
        obj.put("contextId", aiState.contextId)
        obj.put("text", aiState.text)
      }
      is AiUiState.Success -> {
        obj.put("status", "success")
        obj.put("contextId", aiState.contextId)
        obj.put("text", aiState.text)
      }
      is AiUiState.Error -> {
        obj.put("status", "error")
        obj.put("contextId", aiState.contextId)
        obj.put("error", aiState.message)
      }
    }
    val quoted = JSONObject.quote(obj.toString())
    evaluateInHost("window.__onAiUpdate && window.__onAiUpdate(JSON.parse($quoted));")
  }

  private fun evaluateInHost(js: String) {
    val wv = hostWebView ?: return
    wv.post { wv.evaluateJavascript(js, null) }
  }

  @JavascriptInterface
  fun request(requestId: String, endpoint: String, payloadJson: String) {
    scope.launch(Dispatchers.IO) {
      val response =
        try {
          handleEndpoint(endpoint, payloadJson)
        } catch (e: Exception) {
          errorResponse(500, e.message ?: "Internal bridge error")
        }
      val quotedId = JSONObject.quote(requestId)
      val quotedResp = JSONObject.quote(response.toString())
      evaluateInHost(
        "window.__onBridgeResponse && window.__onBridgeResponse($quotedId, JSON.parse($quotedResp));"
      )
    }
  }

  private suspend fun handleEndpoint(endpoint: String, payloadJson: String): JSONObject {
    val body =
      if (payloadJson.isBlank()) JSONObject() else runCatching { JSONObject(payloadJson) }.getOrDefault(JSONObject())

    return when {
      endpoint == "GET /api/health" -> {
        okResponse(
          JSONObject().apply {
            put("status", "ok")
            put("service", "AutoPilot Web Native Android Bridge")
            put("version", "1.0.0")
            put("timestamp", System.currentTimeMillis())
          }
        )
      }

      endpoint == "GET /api/runner/status" -> {
        val settings = repository.getOrCreateSettings()
        val status = browserRunner.verifyStatus(settings.remoteRunnerUrl)
        okResponse(statusToJson(status))
      }

      endpoint == "GET /api/dashboard" -> {
        val settings = repository.getOrCreateSettings()
        val runner = browserRunner.verifyStatus(settings.remoteRunnerUrl)
        val stats = repository.computeDashboardStats()
        val runs = repository.getAllRuns().take(8)
        okResponse(
          JSONObject().apply {
            put("stats", JSONObject().apply {
              put("totalRuns", stats.totalRuns)
              put("successfulTests", stats.successfulTests)
              put("failedTests", stats.failedTests)
              put("websitesMonitored", stats.websitesMonitored)
            })
            put("runner", statusToJson(runner))
            put("recentRuns", JSONArray().apply { runs.forEach { put(runToJson(it)) } })
            put("live", automationService.getLiveStatusJson())
          }
        )
      }

      endpoint == "POST /api/targets/validate" -> {
        val arr = body.optJSONArray("urls") ?: JSONArray()
        val results = JSONArray()
        var allValid = arr.length() > 0
        for (i in 0 until arr.length()) {
          val raw = arr.optString(i, "")
          val res = SsrfValidator.validateUrl(raw)
          if (!res.valid) allValid = false
          results.put(
            JSONObject().apply {
              put("originalUrl", res.originalUrl)
              put("normalizedUrl", res.normalizedUrl ?: JSONObject.NULL)
              put("valid", res.valid)
              put("reason", res.reason ?: JSONObject.NULL)
              put("resolvedIps", JSONArray(res.resolvedIps))
            }
          )
        }
        okResponse(
          JSONObject().apply {
            put("allValid", allValid)
            put("results", results)
          }
        )
      }

      endpoint == "GET /api/automations" -> {
        val runs = repository.getAllRuns()
        val workflows = repository.getWorkflows()
        okResponse(
          JSONObject().apply {
            put("runs", JSONArray().apply { runs.forEach { put(runToJson(it)) } })
            put("workflows", JSONArray().apply { workflows.forEach { put(workflowToJson(it)) } })
            put("live", automationService.getLiveStatusJson())
          }
        )
      }

      endpoint == "POST /api/automations" -> {
        val urlsArr = body.optJSONArray("urls") ?: JSONArray()
        val urls = List(urlsArr.length()) { idx -> urlsArr.optString(idx, "").trim() }.filter { it.isNotEmpty() }
        if (urls.isEmpty()) {
          return errorResponse(400, "At least one HTTP/HTTPS URL is required.")
        }
        for (u in urls) {
          val v = SsrfValidator.validateUrl(u)
          if (!v.valid) {
            return errorResponse(400, "Invalid target URL ($u): ${v.reason}")
          }
        }
        val id = body.optString("id", "").ifBlank { "wf_${UUID.randomUUID().toString().take(8)}" }
        val now = System.currentTimeMillis()
        val workflow =
          AutomationWorkflowEntity(
            id = id,
            name = body.optString("name", "Untitled Automation").ifBlank { "Untitled Automation" },
            urlsJson = JSONArray(urls).toString(),
            mode = body.optString("mode", "SCROLL_REFRESH"),
            scrollStrategy = body.optString("scrollStrategy", "SMOOTH"),
            scrollDurationMs = body.optInt("scrollDurationMs", 2500).coerceIn(400, 15000),
            scrollDistancePx = body.optInt("scrollDistancePx", 1200).coerceIn(200, 4000),
            settleDelayMs = body.optInt("settleDelayMs", 1500).coerceIn(0, 15000),
            refreshIntervalMs = body.optInt("refreshIntervalMs", 2500).coerceIn(500, 30000),
            maxRefreshCycles = body.optInt("maxRefreshCycles", 2).coerceIn(1, 20),
            stopOnError = body.optBoolean("stopOnError", false),
            tabCount = body.optInt("tabCount", 1).coerceIn(1, 6),
            maxConcurrentTabs = body.optInt("maxConcurrentTabs", 2).coerceIn(1, 6),
            environment = body.optString("environment", "MOBILE"),
            mobileWidth = body.optInt("mobileWidth", 390).coerceIn(320, 600),
            mobileHeight = body.optInt("mobileHeight", 844).coerceIn(568, 1200),
            mobileScale = body.optDouble("mobileScale", 2.0).toFloat().coerceIn(1.0f, 3.5f),
            sessionMode = body.optString("sessionMode", "CLEAN"),
            connectionMode = body.optString("connectionMode", "DIRECT"),
            createdAt = body.optLong("createdAt", now),
            updatedAt = now,
          )
        repository.saveWorkflow(workflow)
        okResponse(JSONObject().apply { put("workflow", workflowToJson(workflow)) })
      }

      endpoint.startsWith("DELETE /api/automations/") -> {
        val id = endpoint.removePrefix("DELETE /api/automations/").trim()
        if (id.startsWith("wf_")) {
          repository.deleteWorkflow(id)
        } else {
          repository.deleteRunAndFiles(id)
        }
        okResponse(JSONObject().apply { put("deletedId", id) })
      }

      endpoint == "POST /api/automations/start" ||
        (endpoint.startsWith("POST /api/automations/") && endpoint.endsWith("/start")) -> {
        val settings = repository.getOrCreateSettings()
        val targetId =
          endpoint
            .removePrefix("POST /api/automations/")
            .removeSuffix("/start")
            .trim()

        val config =
          if (targetId.startsWith("wf_") && body.length() == 0) {
            val wf = repository.getWorkflow(targetId)
              ?: return errorResponse(404, "Workflow $targetId not found.")
            val arr = JSONArray(wf.urlsJson)
            RunRequestConfig(
              workflowId = wf.id,
              name = wf.name,
              urls = List(arr.length()) { arr.getString(it) },
              mode = wf.mode,
              scrollStrategy = wf.scrollStrategy,
              scrollDurationMs = wf.scrollDurationMs,
              scrollDistancePx = wf.scrollDistancePx,
              settleDelayMs = wf.settleDelayMs,
              refreshIntervalMs = wf.refreshIntervalMs,
              maxRefreshCycles = wf.maxRefreshCycles,
              stopOnError = wf.stopOnError,
              tabCount = wf.tabCount,
              maxConcurrentTabs = wf.maxConcurrentTabs,
              environment = wf.environment,
              mobileWidth = wf.mobileWidth,
              mobileHeight = wf.mobileHeight,
              mobileScale = wf.mobileScale,
              sessionMode = wf.sessionMode,
              connectionMode = wf.connectionMode,
            )
          } else {
            val arr = body.optJSONArray("urls") ?: JSONArray()
            RunRequestConfig(
              workflowId = body.optString("workflowId", "").ifBlank { null },
              name = body.optString("name", "Automation Run"),
              urls = List(arr.length()) { arr.optString(it, "").trim() }.filter { it.isNotEmpty() },
              mode = body.optString("mode", "SCROLL_REFRESH"),
              scrollStrategy = body.optString("scrollStrategy", "SMOOTH"),
              scrollDurationMs = body.optInt("scrollDurationMs", 2500),
              scrollDistancePx = body.optInt("scrollDistancePx", 1200),
              settleDelayMs = body.optInt("settleDelayMs", settings.defaultSettleDelayMs),
              refreshIntervalMs = body.optInt("refreshIntervalMs", 2500),
              maxRefreshCycles = body.optInt("maxRefreshCycles", 2),
              stopOnError = body.optBoolean("stopOnError", false),
              tabCount = body.optInt("tabCount", 1),
              maxConcurrentTabs = body.optInt("maxConcurrentTabs", 2),
              environment = body.optString("environment", settings.defaultEnvironment),
              mobileWidth = body.optInt("mobileWidth", 390),
              mobileHeight = body.optInt("mobileHeight", 844),
              mobileScale = body.optDouble("mobileScale", 2.0).toFloat(),
              sessionMode = body.optString("sessionMode", settings.defaultSessionMode),
              connectionMode = body.optString("connectionMode", if (settings.proxyEnabled) "PROXY" else "DIRECT"),
            )
          }

        val (ok, msgOrRunId) = automationService.startAutomation(config, settings)
        if (!ok) {
          errorResponse(400, msgOrRunId)
        } else {
          okResponse(
            JSONObject().apply {
              put("runId", msgOrRunId)
              put("status", "RUNNING")
            }
          )
        }
      }

      endpoint.startsWith("POST /api/automations/") && endpoint.endsWith("/stop") -> {
        val stopped = automationService.requestStop()
        if (!stopped) errorResponse(400, "No active automation to stop.")
        else okResponse(JSONObject().apply { put("status", "STOPPING") })
      }

      endpoint.startsWith("POST /api/automations/") && endpoint.endsWith("/pause") -> {
        val paused = automationService.requestPause()
        if (!paused) errorResponse(400, "No running automation to pause.")
        else okResponse(JSONObject().apply { put("status", "PAUSING") })
      }

      endpoint.startsWith("POST /api/automations/") && endpoint.endsWith("/resume") -> {
        val resumed = automationService.requestResume()
        if (!resumed) errorResponse(400, "No paused automation to resume.")
        else okResponse(JSONObject().apply { put("status", "RUNNING") })
      }

      endpoint.startsWith("GET /api/automations/") && endpoint.endsWith("/results") -> {
        val runId =
          endpoint.removePrefix("GET /api/automations/").removeSuffix("/results").trim()
        val run = repository.getRun(runId) ?: return errorResponse(404, "Run $runId not found.")
        val results = repository.getResultsForRun(runId)
        val errors = repository.getErrorsForRun(runId)
        okResponse(
          JSONObject().apply {
            put("run", runToJson(run))
            put("results", JSONArray().apply { results.forEach { put(resultToJson(it)) } })
            put("errors", JSONArray().apply { errors.forEach { put(errorToJson(it)) } })
          }
        )
      }

      endpoint.startsWith("GET /api/automations/") && endpoint.endsWith("/screenshots") -> {
        val runId =
          endpoint.removePrefix("GET /api/automations/").removeSuffix("/screenshots").trim()
        val results = repository.getResultsForRun(runId)
        val shots = JSONArray()
        for (res in results) {
          val path = res.screenshotPath ?: continue
          val dataUrl = screenshotService.readAsDataUrl(path) ?: continue
          shots.put(
            JSONObject().apply {
              put("resultId", res.id)
              put("targetUrl", res.targetUrl)
              put("mode", res.screenshotMode)
              put("environment", res.environment)
              put("viewport", res.viewportDimensions)
              put("filePath", path)
              put("fileName", path.substringAfterLast("/"))
              put("dataUrl", dataUrl)
            }
          )
        }
        okResponse(JSONObject().apply { put("screenshots", shots) })
      }

      endpoint.startsWith("GET /api/automations/") -> {
        val runId = endpoint.removePrefix("GET /api/automations/").trim()
        val run = repository.getRun(runId) ?: return errorResponse(404, "Run $runId not found.")
        val results = repository.getResultsForRun(runId)
        val errors = repository.getErrorsForRun(runId)
        okResponse(
          JSONObject().apply {
            put("run", runToJson(run))
            put("results", JSONArray().apply { results.forEach { put(resultToJson(it)) } })
            put("errors", JSONArray().apply { errors.forEach { put(errorToJson(it)) } })
          }
        )
      }

      endpoint == "GET /api/tabs" -> {
        okResponse(JSONObject().apply { put("tabs", browserManager.listTabsJson()) })
      }

      endpoint == "POST /api/tabs/switch" -> {
        val tabId = body.optString("tabId", "")
        val switched = browserManager.switchTab(tabId)
        if (!switched) errorResponse(404, "Tab not found.")
        else okResponse(JSONObject().apply { put("tabs", browserManager.listTabsJson()) })
      }

      endpoint == "POST /api/tabs/close" -> {
        val tabId = body.optString("tabId", "")
        val closed = browserManager.closeTab(tabId)
        if (!closed) errorResponse(404, "Tab not found.")
        else okResponse(JSONObject().apply { put("tabs", browserManager.listTabsJson()) })
      }

      endpoint == "GET /api/settings" -> {
        val settings = repository.getOrCreateSettings()
        okResponse(settingsToJson(settings, repository.hasProxyPassword()))
      }

      endpoint == "POST /api/settings" -> {
        val current = repository.getOrCreateSettings()
        val newTheme = body.optString("theme", current.theme).let { if (it == "light") "light" else "dark" }
        val proxyEnabled = body.optBoolean("proxyEnabled", current.proxyEnabled)
        val proxyType = body.optString("proxyType", current.proxyType).uppercase()
        val proxyHost = body.optString("proxyHost", current.proxyHost).trim()
        val proxyPort = body.optInt("proxyPort", current.proxyPort).coerceIn(1, 65535)
        val proxyUser = body.optString("proxyUsername", current.proxyUsername).trim()

        if (proxyEnabled) {
          val proxyErr = proxyManager.validateProxyFields(proxyType, proxyHost, proxyPort)
          if (proxyErr != null) {
            return errorResponse(400, proxyErr)
          }
        }

        val updated =
          current.copy(
            theme = newTheme,
            defaultEnvironment = body.optString("defaultEnvironment", current.defaultEnvironment),
            defaultSessionMode = body.optString("defaultSessionMode", current.defaultSessionMode),
            defaultPageTimeoutMs = body.optInt("defaultPageTimeoutMs", current.defaultPageTimeoutMs).coerceIn(5000, 60000),
            defaultSettleDelayMs = body.optInt("defaultSettleDelayMs", current.defaultSettleDelayMs).coerceIn(0, 15000),
            maxTabsLimit = body.optInt("maxTabsLimit", current.maxTabsLimit).coerceIn(1, 6),
            maxRunDurationSec = body.optInt("maxRunDurationSec", current.maxRunDurationSec).coerceIn(15, 1800),
            retryLimit = body.optInt("retryLimit", current.retryLimit).coerceIn(0, 5),
            proxyEnabled = proxyEnabled,
            proxyType = proxyType,
            proxyHost = proxyHost,
            proxyPort = proxyPort,
            proxyUsername = proxyUser,
            remoteRunnerUrl = body.optString("remoteRunnerUrl", current.remoteRunnerUrl).trim(),
          )

        val clearPassword = body.optBoolean("clearProxyPassword", false)
        val suppliedPassword =
          if (body.has("proxyPassword")) body.optString("proxyPassword", "") else null
        if (clearPassword) {
          repository.clearProxyPassword()
        }
        repository.saveSettings(updated, proxyPasswordUpdate = suppliedPassword)
        onThemeChanged(updated.theme)

        okResponse(settingsToJson(updated, repository.hasProxyPassword()))
      }

      endpoint == "POST /api/proxy/test" -> {
        val type = body.optString("proxyType", "HTTP")
        val host = body.optString("proxyHost", "")
        val port = body.optInt("proxyPort", 8080)
        val username = body.optString("proxyUsername", "")
        val password =
          body.optString("proxyPassword", "").ifBlank { repository.getProxyPassword() }
        val result = proxyManager.testProxyConnection(type, host, port, username, password)
        okResponse(
          JSONObject().apply {
            put("success", result.success)
            put("message", result.message)
            put("latencyMs", result.latencyMs)
            put("webViewSupported", result.webViewSupported)
          }
        )
      }

      endpoint == "GET /api/reports" -> {
        val runs = repository.getAllRuns()
        val results = repository.getAllResults()
        val errors = repository.getAllErrors()
        okResponse(
          JSONObject().apply {
            put("hasData", runs.isNotEmpty())
            put("totalRuns", runs.size)
            put("totalChecks", results.size)
            put("totalErrors", errors.size)
            put("runs", JSONArray().apply { runs.forEach { put(runToJson(it)) } })
          }
        )
      }

      endpoint == "POST /api/reports/export" -> {
        val format = body.optString("format", "CSV").uppercase()
        val runIdFilter = body.optString("runId", "").ifBlank { null }
        val result =
          if (format == "PDF") {
            reportExporter.buildPdfBytes(runIdFilter)
          } else {
            reportExporter.buildCsvBytes(runIdFilter)
          }

        result.fold(
          onSuccess = { bytes ->
            val ext = if (format == "PDF") "pdf" else "csv"
            val mime = if (format == "PDF") "application/pdf" else "text/csv"
            val suffix = runIdFilter ?: "all_runs"
            val fileName = "autopilot_report_${suffix}_${System.currentTimeMillis()}.$ext"
            onRequestFileExport(mime, fileName, bytes)
            okResponse(
              JSONObject().apply {
                put("queued", true)
                put("format", format)
                put("fileName", fileName)
                put("byteSize", bytes.size)
              }
            )
          },
          onFailure = { err -> errorResponse(400, err.message ?: "Export failed.") },
        )
      }

      endpoint == "POST /api/screenshots/download" -> {
        val path = body.optString("filePath", "")
        val bytes = screenshotService.readFileBytes(path)
        if (bytes == null) {
          errorResponse(404, "Screenshot file not found.")
        } else {
          val fileName = path.substringAfterLast("/").ifBlank { "autopilot_screenshot.png" }
          onRequestFileExport("image/png", fileName, bytes)
          okResponse(JSONObject().apply { put("queued", true); put("fileName", fileName) })
        }
      }

      endpoint == "POST /api/ai/analyze-run" -> {
        val runId = body.optString("runId", "").trim()
        val question = body.optString("question", "").trim()
        val includeScreenshot = body.optBoolean("includeScreenshot", true)
        val run = repository.getRun(runId) ?: return errorResponse(404, "Run $runId not found.")
        val results = repository.getResultsForRun(runId)
        val errors = repository.getErrorsForRun(runId)
        activeAiJob?.cancel()
        activeAiJob =
          scope.launch {
            geminiQaService.analyzeRun(
              run = run,
              results = results,
              errors = errors,
              question = question,
              includeScreenshot = includeScreenshot,
              onUpdate = ::pushAiUpdate,
            )
          }
        okResponse(JSONObject().apply { put("started", true); put("runId", runId) })
      }

      endpoint == "POST /api/ai/ask" -> {
        val question = body.optString("question", "").trim()
        if (question.isEmpty()) {
          return errorResponse(400, "Enter a question for Gemini QA Advisor.")
        }
        activeAiJob?.cancel()
        activeAiJob =
          scope.launch {
            geminiQaService.askGeneralQaAssistant(
              question = question,
              onUpdate = ::pushAiUpdate,
            )
          }
        okResponse(JSONObject().apply { put("started", true) })
      }

      else -> errorResponse(404, "Unknown endpoint: $endpoint")
    }
  }

  private fun okResponse(data: JSONObject): JSONObject =
    JSONObject().apply {
      put("ok", true)
      put("status", 200)
      put("data", data)
    }

  private fun errorResponse(status: Int, message: String): JSONObject =
    JSONObject().apply {
      put("ok", false)
      put("status", status)
      put("error", message)
    }

  private fun statusToJson(s: RunnerStatusSnapshot) =
    JSONObject().apply {
      put("apiStatus", s.apiStatus)
      put("browserRunnerStatus", s.browserRunnerStatus)
      put("browserEngineName", s.browserEngineName)
      put("engineVersion", s.engineVersion)
      put("appVersion", s.appVersion)
      put("executionMode", s.executionMode)
      put("detailMessage", s.detailMessage)
      put("remoteRunnerStatus", s.remoteRunnerStatus)
      put("checkedAt", s.checkedAt)
    }

  private fun workflowToJson(wf: AutomationWorkflowEntity) =
    JSONObject().apply {
      put("id", wf.id)
      put("name", wf.name)
      put("urls", runCatching { JSONArray(wf.urlsJson) }.getOrDefault(JSONArray()))
      put("mode", wf.mode)
      put("scrollStrategy", wf.scrollStrategy)
      put("scrollDurationMs", wf.scrollDurationMs)
      put("scrollDistancePx", wf.scrollDistancePx)
      put("settleDelayMs", wf.settleDelayMs)
      put("refreshIntervalMs", wf.refreshIntervalMs)
      put("maxRefreshCycles", wf.maxRefreshCycles)
      put("stopOnError", wf.stopOnError)
      put("tabCount", wf.tabCount)
      put("maxConcurrentTabs", wf.maxConcurrentTabs)
      put("environment", wf.environment)
      put("mobileWidth", wf.mobileWidth)
      put("mobileHeight", wf.mobileHeight)
      put("mobileScale", wf.mobileScale.toDouble())
      put("sessionMode", wf.sessionMode)
      put("connectionMode", wf.connectionMode)
      put("createdAt", wf.createdAt)
      put("updatedAt", wf.updatedAt)
    }

  private fun runToJson(r: com.example.data.AutomationRunEntity) =
    JSONObject().apply {
      put("runId", r.runId)
      put("workflowId", r.workflowId ?: JSONObject.NULL)
      put("name", r.name)
      put("targetUrls", runCatching { JSONArray(r.targetUrlsJson) }.getOrDefault(JSONArray()))
      put("primaryTargetUrl", r.primaryTargetUrl)
      put("startTime", r.startTime)
      put("endTime", r.endTime ?: JSONObject.NULL)
      put("durationMs", r.durationMs)
      put("mode", r.mode)
      put("environment", r.environment)
      put("viewportLabel", r.viewportLabel)
      put("sessionMode", r.sessionMode)
      put("connectionModeLabel", r.connectionModeLabel)
      put("status", r.status)
      put("completedTasks", r.completedTasks)
      put("failedTasks", r.failedTasks)
      put("totalTasks", r.totalTasks)
      put("errorSummary", r.errorSummary)
    }

  private fun resultToJson(res: com.example.data.UrlResultEntity) =
    JSONObject().apply {
      put("id", res.id)
      put("runId", res.runId)
      put("cycleIndex", res.cycleIndex)
      put("tabIndex", res.tabIndex)
      put("targetUrl", res.targetUrl)
      put("finalUrl", res.finalUrl)
      put("httpStatus", res.httpStatus)
      put("healthLabel", res.healthLabel)
      put("pageTitle", res.pageTitle)
      put("navigationDurationMs", res.navigationDurationMs)
      put("navigationStartMs", res.navigationStartMs)
      put("domContentLoadedMs", res.domContentLoadedMs)
      put("loadEventMs", res.loadEventMs)
      put("responseTimingMs", res.responseTimingMs)
      put("extractedText", res.extractedText)
      put("structure", runCatching { JSONObject(res.structureJson) }.getOrDefault(JSONObject()))
      put("screenshotPath", res.screenshotPath ?: JSONObject.NULL)
      put("screenshotMode", res.screenshotMode)
      put("environment", res.environment)
      put("viewportDimensions", res.viewportDimensions)
      put("errorMessage", res.errorMessage ?: JSONObject.NULL)
      put("timestamp", res.timestamp)
    }

  private fun errorToJson(err: com.example.data.CapturedErrorEntity) =
    JSONObject().apply {
      put("id", err.id)
      put("runId", err.runId)
      put("errorType", err.errorType)
      put("errorSource", err.errorSource)
      put("message", err.message)
      put("affectedUrl", err.affectedUrl)
      put("timestamp", err.timestamp)
    }

  private fun settingsToJson(s: AppSettingsEntity, hasPassword: Boolean) =
    JSONObject().apply {
      put("theme", s.theme)
      put("defaultEnvironment", s.defaultEnvironment)
      put("defaultSessionMode", s.defaultSessionMode)
      put("defaultPageTimeoutMs", s.defaultPageTimeoutMs)
      put("defaultSettleDelayMs", s.defaultSettleDelayMs)
      put("maxTabsLimit", s.maxTabsLimit)
      put("maxRunDurationSec", s.maxRunDurationSec)
      put("retryLimit", s.retryLimit)
      put("proxyEnabled", s.proxyEnabled)
      put("proxyType", s.proxyType)
      put("proxyHost", s.proxyHost)
      put("proxyPort", s.proxyPort)
      put("proxyUsername", s.proxyUsername)
      put("hasProxyPassword", hasPassword)
      put("remoteRunnerUrl", s.remoteRunnerUrl)
      put("webViewProxySupported", proxyManager.isWebViewProxyOverrideSupported())
    }
}
