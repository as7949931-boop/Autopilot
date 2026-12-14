package com.example.data

import java.io.File
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray

class AutoPilotRepository(
  private val workflowDao: WorkflowDao,
  private val runDao: AutomationRunDao,
  private val settingsDao: SettingsDao,
  private val secretStore: ProxySecretStore,
) {
  fun observeSettings(): Flow<AppSettingsEntity?> = settingsDao.observeSettings()

  suspend fun getOrCreateSettings(): AppSettingsEntity {
    val existing = settingsDao.getSettings()
    if (existing != null) return existing
    val defaults = AppSettingsEntity()
    settingsDao.saveSettings(defaults)
    return defaults
  }

  suspend fun saveSettings(settings: AppSettingsEntity, proxyPasswordUpdate: String? = null) {
    settingsDao.saveSettings(settings)
    if (proxyPasswordUpdate != null) {
      if (proxyPasswordUpdate.isEmpty()) {
        // Explicit empty string when clearing proxy or clearing password
        if (!settings.proxyEnabled) {
          secretStore.clearProxyPassword()
        }
      } else {
        secretStore.setProxyPassword(proxyPasswordUpdate)
      }
    }
  }

  fun getProxyPassword(): String = secretStore.getProxyPassword()

  fun hasProxyPassword(): Boolean = secretStore.hasProxyPassword()

  fun clearProxyPassword() = secretStore.clearProxyPassword()

  suspend fun getWorkflows(): List<AutomationWorkflowEntity> = workflowDao.getAll()

  suspend fun getWorkflow(id: String): AutomationWorkflowEntity? = workflowDao.getById(id)

  suspend fun saveWorkflow(workflow: AutomationWorkflowEntity) = workflowDao.upsert(workflow)

  suspend fun deleteWorkflow(id: String) = workflowDao.deleteById(id)

  suspend fun getAllRuns(): List<AutomationRunEntity> = runDao.getAllRuns()

  suspend fun getRun(runId: String): AutomationRunEntity? = runDao.getRunById(runId)

  suspend fun upsertRun(run: AutomationRunEntity) = runDao.upsertRun(run)

  suspend fun deleteRunAndFiles(runId: String) {
    val results = runDao.getResultsForRun(runId)
    results.forEach { res ->
      res.screenshotPath?.let { path ->
        runCatching { File(path).takeIf { it.exists() }?.delete() }
      }
    }
    runDao.deleteRunById(runId)
  }

  suspend fun insertResult(result: UrlResultEntity): Long = runDao.insertResult(result)

  suspend fun getResultsForRun(runId: String): List<UrlResultEntity> = runDao.getResultsForRun(runId)

  suspend fun getAllResults(): List<UrlResultEntity> = runDao.getAllResults()

  suspend fun insertError(error: CapturedErrorEntity): Long = runDao.insertError(error)

  suspend fun getErrorsForRun(runId: String): List<CapturedErrorEntity> = runDao.getErrorsForRun(runId)

  suspend fun getAllErrors(): List<CapturedErrorEntity> = runDao.getAllErrors()

  suspend fun computeDashboardStats(): DashboardStats {
    val runs = runDao.getAllRuns()
    val results = runDao.getAllResults()
    val totalRuns = runs.size
    val successfulTests = results.count { it.healthLabel == "Healthy" }
    val failedTests = results.count { it.healthLabel == "Failed" || it.healthLabel == "Timeout" }
    val monitoredHosts =
      runs
        .flatMap { run ->
          runCatching {
              val arr = JSONArray(run.targetUrlsJson)
              List(arr.length()) { idx -> arr.getString(idx) }
            }
            .getOrDefault(emptyList())
        }
        .mapNotNull { url -> runCatching { java.net.URI(url).host?.lowercase() }.getOrNull() }
        .toSet()
        .size

    return DashboardStats(
      totalRuns = totalRuns,
      successfulTests = successfulTests,
      failedTests = failedTests,
      websitesMonitored = monitoredHosts,
    )
  }
}

data class DashboardStats(
  val totalRuns: Int,
  val successfulTests: Int,
  val failedTests: Int,
  val websitesMonitored: Int,
)
