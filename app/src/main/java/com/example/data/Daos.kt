package com.example.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface WorkflowDao {
  @Query("SELECT * FROM workflows ORDER BY updatedAt DESC")
  fun observeAll(): Flow<List<AutomationWorkflowEntity>>

  @Query("SELECT * FROM workflows ORDER BY updatedAt DESC")
  suspend fun getAll(): List<AutomationWorkflowEntity>

  @Query("SELECT * FROM workflows WHERE id = :id LIMIT 1")
  suspend fun getById(id: String): AutomationWorkflowEntity?

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(workflow: AutomationWorkflowEntity)

  @Query("DELETE FROM workflows WHERE id = :id")
  suspend fun deleteById(id: String)
}

@Dao
interface AutomationRunDao {
  @Query("SELECT * FROM automation_runs ORDER BY startTime DESC")
  fun observeAllRuns(): Flow<List<AutomationRunEntity>>

  @Query("SELECT * FROM automation_runs ORDER BY startTime DESC")
  suspend fun getAllRuns(): List<AutomationRunEntity>

  @Query("SELECT * FROM automation_runs WHERE runId = :runId LIMIT 1")
  suspend fun getRunById(runId: String): AutomationRunEntity?

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsertRun(run: AutomationRunEntity)

  @Query("DELETE FROM automation_runs WHERE runId = :runId")
  suspend fun deleteRunById(runId: String)

  @Query("SELECT * FROM url_results WHERE runId = :runId ORDER BY timestamp ASC")
  suspend fun getResultsForRun(runId: String): List<UrlResultEntity>

  @Query("SELECT * FROM url_results ORDER BY timestamp DESC")
  suspend fun getAllResults(): List<UrlResultEntity>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insertResult(result: UrlResultEntity): Long

  @Query("SELECT * FROM captured_errors WHERE runId = :runId ORDER BY timestamp ASC")
  suspend fun getErrorsForRun(runId: String): List<CapturedErrorEntity>

  @Query("SELECT * FROM captured_errors ORDER BY timestamp DESC")
  suspend fun getAllErrors(): List<CapturedErrorEntity>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insertError(error: CapturedErrorEntity): Long
}

@Dao
interface SettingsDao {
  @Query("SELECT * FROM app_settings WHERE id = 1 LIMIT 1")
  suspend fun getSettings(): AppSettingsEntity?

  @Query("SELECT * FROM app_settings WHERE id = 1 LIMIT 1")
  fun observeSettings(): Flow<AppSettingsEntity?>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun saveSettings(settings: AppSettingsEntity)
}
