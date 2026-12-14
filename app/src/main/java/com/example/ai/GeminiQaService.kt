package com.example.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.example.data.AutomationRunEntity
import com.example.data.CapturedErrorEntity
import com.example.data.UrlResultEntity
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout

private const val TAG = "GeminiQaService"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES =
  listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
  )

sealed interface AiUiState {
  data object Idle : AiUiState

  data object Loading : AiUiState

  data class Streaming(val text: String, val contextId: String) : AiUiState

  data class Success(val text: String, val contextId: String) : AiUiState

  data class Error(val message: String, val contextId: String) : AiUiState
}

class GeminiQaService {
  private val qaSystemInstruction: Content by lazy {
    content {
      text(
        """
        You are a senior Website Quality Assurance and Browser Automation Engineer embedded in AutoPilot Web.
        Analyze real browser test metrics, Navigation Timing values, HTTP status codes, JavaScript console/page errors, network failures, Deep Reader page structure, and optional screenshots.
        Be concise, factual, and strictly grounded in the provided telemetry. Never invent timings, scores, or errors that were not supplied.
        Provide clear sections: 1) Summary, 2) Key Findings & Root Causes, 3) Actionable Next Steps.
        """
          .trimIndent()
      )
    }
  }

  private fun createModel(modelName: String, level: ThinkingLevel): GenerativeModel =
    Firebase.ai.generativeModel(
      modelName = modelName,
      generationConfig =
        generationConfig {
          thinkingConfig = thinkingConfig { thinkingLevel = level }
          maxOutputTokens = 2048
        },
      systemInstruction = qaSystemInstruction,
    )

  private val primaryModel by lazy {
    createModel(modelName = "gemini-4-hydrogen", level = ThinkingLevel.LOW)
  }

  private val fallbackModel by lazy {
    createModel(modelName = "gemini-3.5-flash-lite", level = ThinkingLevel.MINIMAL)
  }

  private val _uiState = MutableStateFlow<AiUiState>(AiUiState.Idle)
  val uiState: StateFlow<AiUiState> = _uiState.asStateFlow()

  private fun isTransientAiFailure(e: Exception): Boolean {
    if (e is RequestTimeoutException || e is QuotaExceededException) {
      return true
    }
    if (e is ServerException) {
      val message = e.message.orEmpty().lowercase()
      if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
        return false
      }
      return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
        TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
    }
    return false
  }

  private suspend fun <T> runWithFallback(block: suspend (GenerativeModel) -> T): T {
    try {
      return withTimeout(PRIMARY_TIMEOUT_MS) { block(primaryModel) }
    } catch (e: TimeoutCancellationException) {
      currentCoroutineContext().ensureActive()
      Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      if (!isTransientAiFailure(e)) {
        throw e
      }
      Log.w(TAG, "Primary model hit transient error; falling back", e)
    }
    return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallbackModel) }
  }

  suspend fun analyzeRun(
    run: AutomationRunEntity,
    results: List<UrlResultEntity>,
    errors: List<CapturedErrorEntity>,
    question: String,
    includeScreenshot: Boolean,
    onUpdate: (AiUiState) -> Unit,
  ) {
    val ctxId = run.runId
    _uiState.value = AiUiState.Loading
    onUpdate(AiUiState.Loading)

    val telemetryPrompt = buildString {
      appendLine("Automation Run: ${run.name} (${run.runId})")
      appendLine("Mode: ${run.mode} | Environment: ${run.environment} (${run.viewportLabel}) | Session: ${run.sessionMode}")
      appendLine("Connection: ${run.connectionModeLabel} | Status: ${run.status} | Duration: ${run.durationMs}ms")
      appendLine("Summary: ${run.errorSummary}")
      appendLine()
      appendLine("URL Checks (${results.size}):")
      results.take(10).forEachIndexed { idx, r ->
        appendLine(
          "  ${idx + 1}. [${r.healthLabel}] HTTP ${r.httpStatus} | Target: ${r.targetUrl} -> Final: ${r.finalUrl} | Title: ${r.pageTitle}"
        )
        appendLine(
          "     Timings -> Nav: ${r.navigationDurationMs}ms, DCL: ${r.domContentLoadedMs}ms, Load: ${r.loadEventMs}ms, Resp: ${r.responseTimingMs}ms"
        )
        if (!r.errorMessage.isNullOrBlank()) {
          appendLine("     Error: ${r.errorMessage}")
        }
        if (r.extractedText.isNotBlank()) {
          appendLine("     Deep Reader Excerpt: ${r.extractedText.take(600)}")
        }
      }
      if (errors.isNotEmpty()) {
        appendLine()
        appendLine("Captured Errors (${errors.size}):")
        errors.take(20).forEach { err ->
          appendLine("  - [${err.errorType}/${err.errorSource}] ${err.affectedUrl}: ${err.message}")
        }
      }
      appendLine()
      appendLine(
        "User Request: " +
          question.ifBlank {
            "Provide a complete QA health, error root-cause, and performance diagnosis for this run."
          }
      )
    }

    val screenshotBitmap =
      if (includeScreenshot) {
        results.firstNotNullOfOrNull { it.screenshotPath }?.let { loadScaledBitmap(it) }
      } else {
        null
      }

    try {
      val promptContent = content {
        text(telemetryPrompt)
        if (screenshotBitmap != null) {
          image(screenshotBitmap)
          text("Also review the attached captured page screenshot for visual layout or rendering issues.")
        }
      }

      val fullText = runWithFallback { model ->
        val accumulated = StringBuilder()
        model.generateContentStream(promptContent).collect { chunk ->
          val delta = chunk.text
          if (!delta.isNullOrEmpty()) {
            accumulated.append(delta)
            val streamingState = AiUiState.Streaming(accumulated.toString(), ctxId)
            _uiState.value = streamingState
            onUpdate(streamingState)
          }
        }
        accumulated.toString()
      }

      if (fullText.isNotBlank()) {
        val successState = AiUiState.Success(fullText, ctxId)
        _uiState.value = successState
        onUpdate(successState)
      } else {
        val err = AiUiState.Error("Gemini returned an empty response.", ctxId)
        _uiState.value = err
        onUpdate(err)
      }
    } catch (e: TimeoutCancellationException) {
      Log.e(TAG, "Gemini QA analysis timed out after fallback attempt", e)
      val err = AiUiState.Error("AI analysis timed out. Please try again.", ctxId)
      _uiState.value = err
      onUpdate(err)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.e(TAG, "Gemini QA analysis failed", e)
      val err = AiUiState.Error(e.localizedMessage ?: "Gemini analysis failed.", ctxId)
      _uiState.value = err
      onUpdate(err)
    } finally {
      screenshotBitmap?.recycle()
    }
  }

  suspend fun askGeneralQaAssistant(question: String, onUpdate: (AiUiState) -> Unit) {
    val ctxId = "qa_assistant"
    _uiState.value = AiUiState.Loading
    onUpdate(AiUiState.Loading)

    try {
      val fullText = runWithFallback { model ->
        val accumulated = StringBuilder()
        model.generateContentStream(question).collect { chunk ->
          val delta = chunk.text
          if (!delta.isNullOrEmpty()) {
            accumulated.append(delta)
            val streamingState = AiUiState.Streaming(accumulated.toString(), ctxId)
            _uiState.value = streamingState
            onUpdate(streamingState)
          }
        }
        accumulated.toString()
      }
      if (fullText.isNotBlank()) {
        val success = AiUiState.Success(fullText, ctxId)
        _uiState.value = success
        onUpdate(success)
      } else {
        val err = AiUiState.Error("Gemini returned an empty response.", ctxId)
        _uiState.value = err
        onUpdate(err)
      }
    } catch (e: TimeoutCancellationException) {
      Log.e(TAG, "Gemini QA assistant timed out after fallback attempt", e)
      val err = AiUiState.Error("AI request timed out. Please try again.", ctxId)
      _uiState.value = err
      onUpdate(err)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.e(TAG, "Gemini QA assistant failed", e)
      val err = AiUiState.Error(e.localizedMessage ?: "Gemini request failed.", ctxId)
      _uiState.value = err
      onUpdate(err)
    }
  }

  private fun loadScaledBitmap(path: String): Bitmap? {
    return try {
      val file = File(path)
      if (!file.exists()) return null
      val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(path, opts)
      val maxDim = 1024
      var sampleSize = 1
      while (opts.outWidth / sampleSize > maxDim || opts.outHeight / sampleSize > maxDim) {
        sampleSize *= 2
      }
      val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
      BitmapFactory.decodeFile(path, decodeOpts)
    } catch (_: Throwable) {
      null
    }
  }
}
