package com.example.engine

import android.webkit.WebView
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class PageTimingMetrics(
  val navigationStartMs: Long,
  val domContentLoadedMs: Long,
  val loadEventMs: Long,
  val responseTimingMs: Long,
  val navigationDurationMs: Long,
)

class PerformanceAnalyzer {
  suspend fun measureTimings(webView: WebView, fallbackDurationMs: Long): PageTimingMetrics =
    withContext(Dispatchers.Main) {
      val script =
        """
        (function() {
          try {
            var nav = performance.getEntriesByType && performance.getEntriesByType('navigation')[0];
            if (nav) {
              return JSON.stringify({
                navigationStart: Math.round(performance.timeOrigin || Date.now() - nav.duration),
                domContentLoaded: Math.max(0, Math.round(nav.domContentLoadedEventEnd || 0)),
                loadEvent: Math.max(0, Math.round(nav.loadEventEnd || 0)),
                responseTiming: Math.max(0, Math.round((nav.responseEnd || 0) - (nav.requestStart || 0))),
                duration: Math.max(0, Math.round(nav.duration || 0))
              });
            }
            var t = performance.timing;
            if (t && t.navigationStart) {
              return JSON.stringify({
                navigationStart: t.navigationStart,
                domContentLoaded: Math.max(0, (t.domContentLoadedEventEnd || t.domInteractive || t.navigationStart) - t.navigationStart),
                loadEvent: Math.max(0, (t.loadEventEnd || t.navigationStart) - t.navigationStart),
                responseTiming: Math.max(0, (t.responseEnd || t.navigationStart) - (t.requestStart || t.navigationStart)),
                duration: Math.max(0, (t.loadEventEnd || Date.now()) - t.navigationStart)
              });
            }
          } catch (e) {}
          return null;
        })();
        """
          .trimIndent()

      val raw = suspendCancellableCoroutine<String?> { cont ->
        webView.evaluateJavascript(script) { value ->
          if (cont.isActive) cont.resume(value)
        }
      }

      parseMetrics(raw, fallbackDurationMs)
    }

  private fun parseMetrics(rawJsonLiteral: String?, fallbackDurationMs: Long): PageTimingMetrics {
    if (rawJsonLiteral.isNullOrBlank() || rawJsonLiteral == "null") {
      return PageTimingMetrics(
        navigationStartMs = System.currentTimeMillis() - fallbackDurationMs,
        domContentLoadedMs = 0L,
        loadEventMs = 0L,
        responseTimingMs = 0L,
        navigationDurationMs = fallbackDurationMs,
      )
    }

    return try {
      val unquoted =
        if (rawJsonLiteral.startsWith("\"") && rawJsonLiteral.endsWith("\"")) {
          org.json.JSONTokener(rawJsonLiteral).nextValue().toString()
        } else {
          rawJsonLiteral
        }
      val obj = JSONObject(unquoted)
      val measuredDuration = obj.optLong("duration", 0L)
      PageTimingMetrics(
        navigationStartMs = obj.optLong("navigationStart", System.currentTimeMillis()),
        domContentLoadedMs = obj.optLong("domContentLoaded", 0L),
        loadEventMs = obj.optLong("loadEvent", 0L),
        responseTimingMs = obj.optLong("responseTiming", 0L),
        navigationDurationMs = if (measuredDuration > 0) measuredDuration else fallbackDurationMs,
      )
    } catch (_: Exception) {
      PageTimingMetrics(
        navigationStartMs = System.currentTimeMillis() - fallbackDurationMs,
        domContentLoadedMs = 0L,
        loadEventMs = 0L,
        responseTimingMs = 0L,
        navigationDurationMs = fallbackDurationMs,
      )
    }
  }
}
