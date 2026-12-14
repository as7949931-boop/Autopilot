package com.example.engine

import android.annotation.SuppressLint
import android.content.Context
import android.view.View
import android.webkit.WebSettings
import android.webkit.WebView
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class ManagedTabInfo(
  val tabId: String,
  val tabIndex: Int,
  val url: String,
  val title: String,
  val status: String,
  val environment: String,
  val viewport: String,
  val isActive: Boolean,
)

class BrowserManager(private val context: Context) {
  private val tabs = ConcurrentHashMap<String, TabEntry>()
  @Volatile var activeTabId: String? = null
    private set

  data class TabEntry(
    val tabId: String,
    val tabIndex: Int,
    val webView: WebView,
    var url: String,
    var title: String,
    var status: String,
    val environment: String,
    val viewport: String,
  )

  @SuppressLint("SetJavaScriptEnabled")
  suspend fun createTab(
    tabIndex: Int,
    environment: String,
    mobileWidth: Int,
    mobileHeight: Int,
    mobileScale: Float,
    maxAllowedTabs: Int,
  ): TabEntry =
    withContext(Dispatchers.Main) {
      // Enforce concurrency limit
      while (tabs.size >= maxAllowedTabs.coerceIn(1, 6)) {
        val oldest = tabs.values.minByOrNull { it.tabIndex } ?: break
        closeTabInternal(oldest.tabId)
      }

      val isMobile = environment.equals("MOBILE", ignoreCase = true)
      val widthPx = if (isMobile) mobileWidth.coerceIn(320, 600) else 1280
      val heightPx = if (isMobile) mobileHeight.coerceIn(568, 1200) else 800
      val scale = if (isMobile) mobileScale.coerceIn(1.0f, 3.5f) else 1.0f
      val viewportLabel =
        if (isMobile) "${widthPx}x${heightPx} @${scale}x (Mobile Emulation)"
        else "1280x800 @1x (Desktop Emulation)"

      val wv = WebView(context.applicationContext)
      wv.settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        databaseEnabled = true
        useWideViewPort = true
        loadWithOverviewMode = true
        builtInZoomControls = false
        displayZoomControls = false
        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        userAgentString =
          if (isMobile) {
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36 AutoPilotWeb/1.0"
          } else {
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 AutoPilotWeb/1.0"
          }
      }

      // Lay out offscreen WebView to exact target viewport dimensions for accurate layout & screenshots
      val widthSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
      val heightSpec = View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
      wv.measure(widthSpec, heightSpec)
      wv.layout(0, 0, widthPx, heightPx)

      val id = "tab_${UUID.randomUUID().toString().take(8)}"
      val entry =
        TabEntry(
          tabId = id,
          tabIndex = tabIndex,
          webView = wv,
          url = "about:blank",
          title = "New Tab #$tabIndex",
          status = "Ready",
          environment = if (isMobile) "MOBILE" else "DESKTOP",
          viewport = viewportLabel,
        )
      tabs[id] = entry
      activeTabId = id
      entry
    }

  fun updateTabState(tabId: String, url: String? = null, title: String? = null, status: String? = null) {
    tabs[tabId]?.let { entry ->
      if (url != null) entry.url = url
      if (title != null) entry.title = title
      if (status != null) entry.status = status
    }
  }

  fun switchTab(tabId: String): Boolean {
    if (!tabs.containsKey(tabId)) return false
    activeTabId = tabId
    return true
  }

  suspend fun closeTab(tabId: String): Boolean =
    withContext(Dispatchers.Main) { closeTabInternal(tabId) }

  private fun closeTabInternal(tabId: String): Boolean {
    val entry = tabs.remove(tabId) ?: return false
    runCatching {
      entry.webView.stopLoading()
      entry.webView.loadUrl("about:blank")
      entry.webView.destroy()
    }
    if (activeTabId == tabId) {
      activeTabId = tabs.values.firstOrNull()?.tabId
    }
    return true
  }

  suspend fun closeAllTabs() =
    withContext(Dispatchers.Main) {
      val keys = tabs.keys.toList()
      keys.forEach { closeTabInternal(it) }
      activeTabId = null
    }

  fun getActiveTabEntry(): TabEntry? = activeTabId?.let { tabs[it] }

  fun listTabs(): List<ManagedTabInfo> {
    val active = activeTabId
    return tabs.values
      .sortedBy { it.tabIndex }
      .map {
        ManagedTabInfo(
          tabId = it.tabId,
          tabIndex = it.tabIndex,
          url = it.url,
          title = it.title,
          status = it.status,
          environment = it.environment,
          viewport = it.viewport,
          isActive = it.tabId == active,
        )
      }
  }

  fun listTabsJson(): JSONArray {
    val arr = JSONArray()
    listTabs().forEach { tab ->
      arr.put(
        JSONObject().apply {
          put("tabId", tab.tabId)
          put("tabIndex", tab.tabIndex)
          put("url", tab.url)
          put("title", tab.title)
          put("status", tab.status)
          put("environment", tab.environment)
          put("viewport", tab.viewport)
          put("isActive", tab.isActive)
        }
      )
    }
    return arr
  }
}
