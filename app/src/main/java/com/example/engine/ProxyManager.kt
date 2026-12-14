package com.example.engine

import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request

data class ProxyTestResult(
  val success: Boolean,
  val message: String,
  val latencyMs: Long,
  val webViewSupported: Boolean,
)

class ProxyManager {
  private val directExecutor = Executor { runnable -> runnable.run() }

  fun isWebViewProxyOverrideSupported(): Boolean {
    return runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE) }
      .getOrDefault(false)
  }

  fun validateProxyFields(type: String, host: String, port: Int): String? {
    val normalizedType = type.uppercase()
    if (normalizedType !in setOf("HTTP", "HTTPS", "SOCKS5")) {
      return "Unsupported proxy type: $type. Use HTTP, HTTPS, or SOCKS5."
    }
    val trimmedHost = host.trim()
    if (trimmedHost.isEmpty()) {
      return "Proxy host is required."
    }
    if (trimmedHost.contains("://") || trimmedHost.contains(" ") || trimmedHost.contains("/")) {
      return "Enter only the proxy hostname or IP address without protocol or path."
    }
    if (port !in 1..65535) {
      return "Proxy port must be between 1 and 65535."
    }
    return null
  }

  suspend fun applyProxyIfNeeded(
    enabled: Boolean,
    type: String,
    host: String,
    port: Int,
    username: String,
    password: String,
  ): Pair<Boolean, String> {
    if (!enabled) {
      clearProxy()
      return true to "Direct Connection active."
    }

    val validationError = validateProxyFields(type, host, port)
    if (validationError != null) {
      return false to validationError
    }

    if (!isWebViewProxyOverrideSupported()) {
      return false to
        "Android System WebView on this device does not support PROXY_OVERRIDE. Switch to Direct Connection or update WebView."
    }

    val scheme =
      when (type.uppercase()) {
        "HTTPS" -> "https"
        "SOCKS5" -> "socks5"
        else -> "http"
      }

    if (scheme == "socks5" && (username.isNotBlank() || password.isNotBlank())) {
      return false to
        "Authenticated SOCKS5 proxies are not supported by Android WebView ProxyController. Use an unauthenticated SOCKS5 proxy or an HTTP/HTTPS proxy."
    }

    val proxyRule = "$scheme://${host.trim()}:$port"
    val config = ProxyConfig.Builder().addProxyRule(proxyRule).build()

    return suspendCancellableCoroutine { cont ->
      try {
        ProxyController.getInstance().setProxyOverride(config, directExecutor) {
          if (cont.isActive) {
            cont.resume(true to "${type.uppercase()} proxy active ($host:$port).")
          }
        }
      } catch (e: Exception) {
        if (cont.isActive) {
          cont.resume(false to "Failed to apply WebView proxy: ${e.message ?: "unknown error"}")
        }
      }
    }
  }

  suspend fun clearProxy() {
    if (!isWebViewProxyOverrideSupported()) return
    suspendCancellableCoroutine { cont ->
      try {
        ProxyController.getInstance().clearProxyOverride(directExecutor) {
          if (cont.isActive) cont.resume(Unit)
        }
      } catch (_: Exception) {
        if (cont.isActive) cont.resume(Unit)
      }
    }
  }

  suspend fun testProxyConnection(
    type: String,
    host: String,
    port: Int,
    username: String,
    password: String,
  ): ProxyTestResult =
    withContext(Dispatchers.IO) {
      val webViewSupported = isWebViewProxyOverrideSupported()
      val err = validateProxyFields(type, host, port)
      if (err != null) {
        return@withContext ProxyTestResult(false, err, 0L, webViewSupported)
      }

      if (type.equals("SOCKS5", ignoreCase = true) && (username.isNotBlank() || password.isNotBlank())) {
        return@withContext ProxyTestResult(
          success = false,
          message =
            "Android WebView does not support SOCKS5 username/password authentication. Use HTTP/HTTPS proxy auth or unauthenticated SOCKS5.",
          latencyMs = 0L,
          webViewSupported = webViewSupported,
        )
      }

      val startMs = System.currentTimeMillis()
      try {
        val javaProxyType =
          if (type.equals("SOCKS5", ignoreCase = true)) Proxy.Type.SOCKS else Proxy.Type.HTTP
        val proxy = Proxy(javaProxyType, InetSocketAddress(host.trim(), port))

        val clientBuilder =
          OkHttpClient.Builder()
            .proxy(proxy)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)

        if (username.isNotBlank() && javaProxyType == Proxy.Type.HTTP) {
          clientBuilder.proxyAuthenticator(
            Authenticator { _, response ->
              val credential = Credentials.basic(username, password)
              response.request.newBuilder().header("Proxy-Authorization", credential).build()
            }
          )
        }

        val client = clientBuilder.build()
        val req = Request.Builder().url("https://example.com").head().build()
        client.newCall(req).execute().use { resp ->
          val latency = System.currentTimeMillis() - startMs
          val suffix =
            if (!webViewSupported) {
              " (Warning: WebView PROXY_OVERRIDE unavailable on this Android build)"
            } else {
              ""
            }
          if (resp.isSuccessful || resp.code in 200..399) {
            ProxyTestResult(
              true,
              "Proxy reachable (${type.uppercase()} $host:$port -> HTTP ${resp.code})$suffix",
              latency,
              webViewSupported,
            )
          } else {
            ProxyTestResult(
              false,
              "Proxy returned HTTP ${resp.code} (${resp.message})$suffix",
              latency,
              webViewSupported,
            )
          }
        }
      } catch (e: Exception) {
        val latency = System.currentTimeMillis() - startMs
        ProxyTestResult(
          false,
          "Proxy connection failed: ${e.message ?: e.javaClass.simpleName}",
          latency,
          webViewSupported,
        )
      }
    }
}
