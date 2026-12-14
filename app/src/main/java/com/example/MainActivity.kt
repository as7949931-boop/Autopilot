package com.example

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ai.configureAppCheck
import com.example.ui.theme.MyApplicationTheme

class MainActivity : ComponentActivity() {
  private val viewModel: MainViewModel by viewModels()

  override fun onCreate(savedInstanceState: Bundle?) {
    // Enable full-page drawing before any WebView instances are constructed
    WebView.enableSlowWholeDocumentDraw()
    super.onCreate(savedInstanceState)

    // Configure Firebase App Check before setContent, ViewModels, or Firebase operations
    configureAppCheck(this, intent)

    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.dark(AndroidColor.parseColor("#0A0F1E")),
      navigationBarStyle = SystemBarStyle.dark(AndroidColor.parseColor("#111827")),
    )

    setContent {
      val isDark by viewModel.isDarkTheme.collectAsStateWithLifecycle()

      LaunchedEffect(isDark) {
        enableEdgeToEdge(
          statusBarStyle =
            if (isDark) SystemBarStyle.dark(AndroidColor.parseColor("#0A0F1E"))
            else SystemBarStyle.light(AndroidColor.parseColor("#FFFFFF"), AndroidColor.parseColor("#E2E8F0")),
          navigationBarStyle =
            if (isDark) SystemBarStyle.dark(AndroidColor.parseColor("#111827"))
            else SystemBarStyle.light(AndroidColor.parseColor("#F8FAFC"), AndroidColor.parseColor("#E2E8F0")),
        )
      }

      MyApplicationTheme(darkTheme = isDark, dynamicColor = false) {
        AutoPilotWebHost(viewModel = viewModel, isDark = isDark)
      }
    }
  }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun AutoPilotWebHost(viewModel: MainViewModel, isDark: Boolean) {
  val context = LocalContext.current
  var hostWebView by remember { mutableStateOf<WebView?>(null) }

  val createDocumentLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
      val bytes = viewModel.pendingExportBytes
      if (result.resultCode == Activity.RESULT_OK && result.data?.data != null && bytes != null) {
        val uri = result.data!!.data!!
        val saved =
          runCatching {
              context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(bytes)
                out.flush()
              }
              true
            }
            .getOrDefault(false)
        if (saved) {
          viewModel.notifyExportResult(true, "Report saved to selected location.")
        } else {
          viewModel.notifyExportResult(false, "Failed to write file to selected URI.")
        }
      } else {
        viewModel.notifyExportResult(false, "Export canceled.")
      }
    }

  LaunchedEffect(Unit) {
    viewModel.exportRequests.collect { req ->
      val intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
          addCategory(Intent.CATEGORY_OPENABLE)
          type = req.mimeType
          putExtra(Intent.EXTRA_TITLE, req.fileName)
        }
      createDocumentLauncher.launch(intent)
    }
  }

  BackHandler(enabled = true) {
    val wv = hostWebView
    if (wv != null) {
      wv.evaluateJavascript(
        """
        (function(){
          var modal = document.getElementById('modal-root');
          if (modal && modal.innerHTML.trim() !== '') {
            closeModal();
            return 'handled';
          }
          if (typeof state !== 'undefined' && state.page !== 'dashboard') {
            navigate('dashboard');
            return 'handled';
          }
          return 'exit';
        })();
        """
          .trimIndent()
      ) { result ->
        if (result == "\"exit\"") {
          (context as? Activity)?.finish()
        }
      }
    } else {
      (context as? Activity)?.finish()
    }
  }

  val bgColor = if (isDark) Color(0xFF0A0F1E) else Color(0xFFFFFFFF)

  Box(
    modifier =
      Modifier.fillMaxSize().background(bgColor).windowInsetsPadding(WindowInsets.safeDrawing)
  ) {
    AndroidView(
      modifier = Modifier.fillMaxSize(),
      factory = { ctx ->
        WebView(ctx).apply {
          layoutParams =
            ViewGroup.LayoutParams(
              ViewGroup.LayoutParams.MATCH_PARENT,
              ViewGroup.LayoutParams.MATCH_PARENT,
            )
          setBackgroundColor(
            if (isDark) AndroidColor.parseColor("#0A0F1E") else AndroidColor.parseColor("#FFFFFF")
          )
          settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
          }
          addJavascriptInterface(viewModel.bridge, "AutoPilotBridge")
          viewModel.bridge.hostWebView = this
          loadUrl("file:///android_asset/index.html")
          hostWebView = this
        }
      },
      update = { wv ->
        wv.setBackgroundColor(
          if (isDark) AndroidColor.parseColor("#0A0F1E") else AndroidColor.parseColor("#FFFFFF")
        )
      },
    )
  }
}
