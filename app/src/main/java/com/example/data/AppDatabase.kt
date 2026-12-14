package com.example.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
  entities =
    [
      AutomationWorkflowEntity::class,
      AutomationRunEntity::class,
      UrlResultEntity::class,
      CapturedErrorEntity::class,
      AppSettingsEntity::class,
    ],
  version = 1,
  exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
  abstract fun workflowDao(): WorkflowDao

  abstract fun runDao(): AutomationRunDao

  abstract fun settingsDao(): SettingsDao

  companion object {
    @Volatile private var instance: AppDatabase? = null

    fun getInstance(context: Context): AppDatabase {
      return instance
        ?: synchronized(this) {
          instance
            ?: Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                "autopilot_web.db",
              )
              .build()
              .also { instance = it }
        }
    }
  }
}
