package com.example.data

import android.content.Context

/**
 * Keeps sensitive proxy passwords strictly in app-private Android storage.
 * Passwords are never persisted in Room history tables, logs, or JS snapshots.
 */
class ProxySecretStore(context: Context) {
  private val prefs =
    context.applicationContext.getSharedPreferences("autopilot_private_secrets", Context.MODE_PRIVATE)

  fun setProxyPassword(password: String) {
    if (password.isBlank()) {
      prefs.edit().remove(KEY_PROXY_PASSWORD).apply()
    } else {
      prefs.edit().putString(KEY_PROXY_PASSWORD, password).apply()
    }
  }

  fun getProxyPassword(): String = prefs.getString(KEY_PROXY_PASSWORD, "") ?: ""

  fun hasProxyPassword(): Boolean = !getProxyPassword().isEmpty()

  fun clearProxyPassword() {
    prefs.edit().remove(KEY_PROXY_PASSWORD).apply()
  }

  companion object {
    private const val KEY_PROXY_PASSWORD = "proxy_password"
  }
}
