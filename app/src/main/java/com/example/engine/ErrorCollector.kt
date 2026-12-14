package com.example.engine

import com.example.data.CapturedErrorEntity
import java.util.Collections

/**
 * Collects real JavaScript errors (pageerror, unhandledrejection, console.error)
 * separately from Network/HTTP errors (failed requests, timeouts, 4xx/5xx HTTP status, SSL).
 */
class ErrorCollector(private val runId: String) {
  private val collected = Collections.synchronizedList(mutableListOf<CapturedErrorEntity>())

  fun recordJsError(source: String, message: String, affectedUrl: String) {
    val cleanMsg = message.trim().take(800)
    if (cleanMsg.isEmpty()) return
    collected.add(
      CapturedErrorEntity(
        runId = runId,
        errorType = "JS_ERROR",
        errorSource = source,
        message = cleanMsg,
        affectedUrl = affectedUrl,
        timestamp = System.currentTimeMillis(),
      )
    )
  }

  fun recordNetworkError(source: String, message: String, affectedUrl: String) {
    val cleanMsg = message.trim().take(800)
    if (cleanMsg.isEmpty()) return
    collected.add(
      CapturedErrorEntity(
        runId = runId,
        errorType = "NETWORK_ERROR",
        errorSource = source,
        message = cleanMsg,
        affectedUrl = affectedUrl,
        timestamp = System.currentTimeMillis(),
      )
    )
  }

  fun getAll(): List<CapturedErrorEntity> = synchronized(collected) { collected.toList() }

  fun getForUrl(url: String): List<CapturedErrorEntity> =
    synchronized(collected) { collected.filter { it.affectedUrl == url } }
}
