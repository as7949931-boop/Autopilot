package com.example.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "workflows")
data class AutomationWorkflowEntity(
  @PrimaryKey val id: String,
  val name: String,
  val urlsJson: String,
  val mode: String,
  val scrollStrategy: String,
  val scrollDurationMs: Int,
  val scrollDistancePx: Int,
  val settleDelayMs: Int,
  val refreshIntervalMs: Int,
  val maxRefreshCycles: Int,
  val stopOnError: Boolean,
  val tabCount: Int,
  val maxConcurrentTabs: Int,
  val environment: String,
  val mobileWidth: Int,
  val mobileHeight: Int,
  val mobileScale: Float,
  val sessionMode: String,
  val connectionMode: String,
  val createdAt: Long,
  val updatedAt: Long,
)

@Entity(tableName = "automation_runs")
data class AutomationRunEntity(
  @PrimaryKey val runId: String,
  val workflowId: String?,
  val name: String,
  val targetUrlsJson: String,
  val primaryTargetUrl: String,
  val startTime: Long,
  val endTime: Long?,
  val durationMs: Long,
  val mode: String,
  val environment: String,
  val viewportLabel: String,
  val sessionMode: String,
  val connectionModeLabel: String,
  val status: String,
  val completedTasks: Int,
  val failedTasks: Int,
  val totalTasks: Int,
  val errorSummary: String,
)

@Entity(
  tableName = "url_results",
  foreignKeys =
    [
      ForeignKey(
        entity = AutomationRunEntity::class,
        parentColumns = ["runId"],
        childColumns = ["runId"],
        onDelete = ForeignKey.CASCADE,
      )
    ],
  indices = [Index("runId")],
)
data class UrlResultEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val runId: String,
  val cycleIndex: Int,
  val tabIndex: Int,
  val targetUrl: String,
  val finalUrl: String,
  val httpStatus: Int,
  val healthLabel: String,
  val pageTitle: String,
  val navigationDurationMs: Long,
  val navigationStartMs: Long,
  val domContentLoadedMs: Long,
  val loadEventMs: Long,
  val responseTimingMs: Long,
  val extractedText: String,
  val structureJson: String,
  val screenshotPath: String?,
  val screenshotMode: String,
  val environment: String,
  val viewportDimensions: String,
  val errorMessage: String?,
  val timestamp: Long,
)

@Entity(
  tableName = "captured_errors",
  foreignKeys =
    [
      ForeignKey(
        entity = AutomationRunEntity::class,
        parentColumns = ["runId"],
        childColumns = ["runId"],
        onDelete = ForeignKey.CASCADE,
      )
    ],
  indices = [Index("runId")],
)
data class CapturedErrorEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val runId: String,
  val errorType: String,
  val errorSource: String,
  val message: String,
  val affectedUrl: String,
  val timestamp: Long,
)

@Entity(tableName = "app_settings")
data class AppSettingsEntity(
  @PrimaryKey val id: Int = 1,
  val theme: String = "dark",
  val defaultEnvironment: String = "MOBILE",
  val defaultSessionMode: String = "CLEAN",
  val defaultPageTimeoutMs: Int = 20000,
  val defaultSettleDelayMs: Int = 1500,
  val maxTabsLimit: Int = 4,
  val maxRunDurationSec: Int = 180,
  val retryLimit: Int = 1,
  val proxyEnabled: Boolean = false,
  val proxyType: String = "HTTP",
  val proxyHost: String = "",
  val proxyPort: Int = 8080,
  val proxyUsername: String = "",
  val remoteRunnerUrl: String = "",
)
