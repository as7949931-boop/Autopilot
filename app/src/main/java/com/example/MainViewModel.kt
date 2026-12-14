package com.example

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.GeminiQaService
import com.example.data.AppDatabase
import com.example.data.AutoPilotRepository
import com.example.data.ProxySecretStore
import com.example.engine.AutoPilotBridge
import com.example.engine.AutomationService
import com.example.engine.BrowserManager
import com.example.engine.BrowserRunner
import com.example.engine.PerformanceAnalyzer
import com.example.engine.ProxyManager
import com.example.engine.ReportExporter
import com.example.engine.ScreenshotService
import com.example.engine.SessionManager
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class PendingExportFile(
  val mimeType: String,
  val fileName: String,
  val bytes: ByteArray,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
  private val db = AppDatabase.getInstance(application)
  private val secretStore = ProxySecretStore(application)
  val repository =
    AutoPilotRepository(
      workflowDao = db.workflowDao(),
      runDao = db.runDao(),
      settingsDao = db.settingsDao(),
      secretStore = secretStore,
    )

  private val browserRunner = BrowserRunner(application)
  private val browserManager = BrowserManager(application)
  private val sessionManager = SessionManager()
  private val screenshotService = ScreenshotService(application)
  private val performanceAnalyzer = PerformanceAnalyzer()
  private val proxyManager = ProxyManager()
  private val reportExporter = ReportExporter(repository)
  private val geminiQaService = GeminiQaService()

  private val _isDarkTheme = MutableStateFlow(true)
  val isDarkTheme: StateFlow<Boolean> = _isDarkTheme.asStateFlow()

  private val _exportRequests = MutableSharedFlow<PendingExportFile>(extraBufferCapacity = 4)
  val exportRequests = _exportRequests.asSharedFlow()

  var pendingExportBytes: ByteArray? = null

  lateinit var bridge: AutoPilotBridge
    private set

  private val automationService =
    AutomationService(
      repository = repository,
      browserManager = browserManager,
      sessionManager = sessionManager,
      screenshotService = screenshotService,
      performanceAnalyzer = performanceAnalyzer,
      proxyManager = proxyManager,
      scope = viewModelScope,
      onTelemetryUpdate = { json -> bridge.pushTelemetry(json) },
      onRunFinished = { runId -> bridge.pushRunFinished(runId) },
    )

  init {
    bridge =
      AutoPilotBridge(
        repository = repository,
        browserRunner = browserRunner,
        browserManager = browserManager,
        automationService = automationService,
        screenshotService = screenshotService,
        proxyManager = proxyManager,
        reportExporter = reportExporter,
        geminiQaService = geminiQaService,
        scope = viewModelScope,
        onThemeChanged = { theme -> _isDarkTheme.value = theme != "light" },
        onRequestFileExport = { mime, name, bytes ->
          pendingExportBytes = bytes
          _exportRequests.tryEmit(PendingExportFile(mime, name, bytes))
        },
      )

    viewModelScope.launch {
      val settings = repository.getOrCreateSettings()
      _isDarkTheme.value = settings.theme != "light"
    }
  }

  fun notifyExportResult(ok: Boolean, message: String) {
    pendingExportBytes = null
    bridge.notifyExportStatus(ok, message)
  }

  override fun onCleared() {
    super.onCleared()
    automationService.requestStop()
  }
}
