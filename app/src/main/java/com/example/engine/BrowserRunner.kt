package com.example.engine

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

data class RunnerStatusSnapshot(
  val apiStatus: String,
  val browserRunnerStatus: String,
  val browserEngineName: String,
  val engineVersion: String,
  val appVersion: String,
  val executionMode: String,
  val detailMessage: String,
  val remoteRunnerStatus: String,
  val checkedAt: Long,
)

class BrowserRunner(private val context: Context) {
  private val httpClient =
    OkHttpClient.Builder()
      .connectTimeout(5, TimeUnit.SECONDS)
      .readTimeout(5, TimeUnit.SECONDS)
      .build()

  @SuppressLint("SetJavaScriptEnabled")
  suspend fun verifyStatus(remoteRunnerUrl: String): RunnerStatusSnapshot {
    val pkg = WebViewCompat.getCurrentWebViewPackage(context)
    val pkgName = pkg?.packageName ?: "Android System WebView"
    val pkgVersion = pkg?.versionName ?: "Unknown"

    // Actually instantiate and execute inside a real Chromium WebView before reporting Online
    val probeResult =
      withTimeoutOrNull(8000L) {
        withContext(Dispatchers.Main) {
          var probeWebView: WebView? = null
          try {
            probeWebView = WebView(context.applicationContext)
            probeWebView.settings.javaScriptEnabled = true
            val jsCheck = suspendCancellableCoroutine<String?> { cont ->
              probeWebView.loadUrl("about:blank")
              probeWebView.evaluateJavascript("(function(){return 'ok|' + navigator.userAgent;})();") {
                if (cont.isActive) cont.resume(it)
              }
            }
            if (jsCheck != null && jsCheck.contains("ok|")) {
              true to "Verified Chromium WebView launch and JS runtime."
            } else {
              false to "WebView launched but failed JS verification probe."
            }
          } catch (e: Throwable) {
            false to "WebView launch failed: ${e.message ?: e.javaClass.simpleName}"
          } finally {
            runCatching { probeWebView?.destroy() }
          }
        }
      } ?: (false to "Timed out verifying Android Chromium WebView launch.")

    val remoteStatus =
      if (remoteRunnerUrl.isBlank()) {
        "Not Configured"
      } else {
        probeRemotePlaywright(remoteRunnerUrl)
      }

    val runnerStatus = if (probeResult.first) "Connected" else "Error"
    val executionMode =
      if (remoteRunnerUrl.isNotBlank() && remoteStatus == "Connected") {
        "On-Device Chromium WebView (Remote Playwright Reachable)"
      } else {
        "On-Device Android Chromium WebView"
      }

    return RunnerStatusSnapshot(
      apiStatus = "Connected",
      browserRunnerStatus = runnerStatus,
      browserEngineName = "Android Chromium WebView ($pkgName)",
      engineVersion = pkgVersion,
      appVersion = "1.0.0",
      executionMode = executionMode,
      detailMessage = probeResult.second,
      remoteRunnerStatus = remoteStatus,
      checkedAt = System.currentTimeMillis(),
    )
  }

  private suspend fun probeRemotePlaywright(baseUrl: String): String =
    withContext(Dispatchers.IO) {
      val trimmed = baseUrl.trim().trimEnd('/')
      val validation = SsrfValidator.validateUrl(trimmed)
      if (!validation.valid) {
        return@withContext "Blocked (${validation.reason})"
      }
      try {
        val req = Request.Builder().url("$trimmed/api/runner/status").get().build()
        httpClient.newCall(req).execute().use { resp ->
          if (!resp.isSuccessful) {
            "Error (HTTP ${resp.code})"
          } else {
            val body = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(body) }.getOrNull()
            val status = json?.optString("browserRunnerStatus", "") ?: ""
            if (status.equals("Connected", true) || status.equals("Online", true)) {
              "Connected"
            } else {
              "Offline"
            }
          }
        }
      } catch (e: Exception) {
        "Offline (${e.message ?: "unreachable"})"
      }
    }
}
