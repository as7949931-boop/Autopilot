package com.example.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Base64
import android.webkit.WebView
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class CapturedScreenshot(
  val filePath: String,
  val mode: String,
  val width: Int,
  val height: Int,
)

class ScreenshotService(private val context: Context) {
  private val screenshotsDir: File by lazy {
    File(context.filesDir, "screenshots").apply { if (!exists()) mkdirs() }
  }

  suspend fun captureWebView(
    webView: WebView,
    runId: String,
    index: Int,
    fullPage: Boolean,
  ): CapturedScreenshot? {
    val bitmapResult =
      withContext(Dispatchers.Main) {
        try {
          val w = webView.width.coerceAtLeast(360)
          val viewportH = webView.height.coerceAtLeast(640)
          val targetH =
            if (fullPage) {
              @Suppress("DEPRECATION")
              val contentPx = (webView.contentHeight * webView.scale).toInt()
              min(maxOf(contentPx, viewportH), 4096)
            } else {
              viewportH
            }

          val bitmap = Bitmap.createBitmap(w, targetH, Bitmap.Config.ARGB_8888)
          val canvas = Canvas(bitmap)
          if (fullPage && targetH > viewportH) {
            val savedScrollY = webView.scrollY
            webView.scrollTo(0, 0)
            webView.draw(canvas)
            webView.scrollTo(0, savedScrollY)
          } else {
            webView.draw(canvas)
          }
          Triple(bitmap, w, targetH)
        } catch (_: Throwable) {
          null
        }
      } ?: return null

    val (bitmap, width, height) = bitmapResult
    return withContext(Dispatchers.IO) {
      try {
        val file = File(screenshotsDir, "shot_${runId}_${index}_${System.currentTimeMillis()}.png")
        FileOutputStream(file).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 92, out) }
        bitmap.recycle()
        CapturedScreenshot(
          filePath = file.absolutePath,
          mode = if (fullPage) "FULL_PAGE" else "VIEWPORT",
          width = width,
          height = height,
        )
      } catch (_: Throwable) {
        bitmap.recycle()
        null
      }
    }
  }

  suspend fun readAsDataUrl(filePath: String): String? =
    withContext(Dispatchers.IO) {
      try {
        val file = File(filePath)
        if (!file.exists()) return@withContext null
        val bytes = file.readBytes()
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        "data:image/png;base64,$b64"
      } catch (_: Throwable) {
        null
      }
    }

  suspend fun readFileBytes(filePath: String): ByteArray? =
    withContext(Dispatchers.IO) {
      runCatching {
          val f = File(filePath)
          if (f.exists()) f.readBytes() else null
        }
        .getOrNull()
    }

  fun toThumbnailDataUrl(bitmap: Bitmap): String {
    val stream = ByteArrayOutputStream()
    bitmap.compress(Bitmap.CompressFormat.PNG, 80, stream)
    return "data:image/png;base64," + Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
  }
}
