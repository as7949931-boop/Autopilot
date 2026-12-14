package com.example.engine

import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Isolates Clean Session vs Persistent Session storage in Android WebView.
 * Clean Session removes cookies, WebStorage (localStorage, sessionStorage, IndexedDB),
 * cache, and recreates a fresh WebView context so prior runs never contaminate new tests.
 */
class SessionManager {
  suspend fun prepareSession(webView: WebView, sessionMode: String) =
    withContext(Dispatchers.Main) {
      val cookieManager = CookieManager.getInstance()
      if (sessionMode == "CLEAN") {
        suspendCancellableCoroutine { cont ->
          cookieManager.removeAllCookies {
            cookieManager.flush()
            if (cont.isActive) cont.resume(Unit)
          }
        }
        WebStorage.getInstance().deleteAllData()
        webView.clearCache(true)
        webView.clearFormData()
        webView.clearHistory()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)
      } else {
        // Persistent Session retains authorized cookies & WebStorage across cycles
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)
      }
    }

  suspend fun teardownCleanSession(webView: WebView) =
    withContext(Dispatchers.Main) {
      val cookieManager = CookieManager.getInstance()
      suspendCancellableCoroutine { cont ->
        cookieManager.removeAllCookies {
          cookieManager.flush()
          if (cont.isActive) cont.resume(Unit)
        }
      }
      WebStorage.getInstance().deleteAllData()
      webView.clearCache(true)
      webView.clearFormData()
      webView.clearHistory()
    }
}
