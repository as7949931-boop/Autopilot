package com.example.engine

import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import com.example.data.AutoPilotRepository
import com.example.data.AutomationRunEntity
import com.example.data.CapturedErrorEntity
import com.example.data.UrlResultEntity
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ReportExporter(private val repository: AutoPilotRepository) {
  private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

  suspend fun buildCsvBytes(runIdFilter: String? = null): Result<ByteArray> {
    val runs =
      if (runIdFilter.isNullOrBlank()) {
        repository.getAllRuns()
      } else {
        listOfNotNull(repository.getRun(runIdFilter))
      }

    if (runs.isEmpty()) {
      return Result.failure(
        IllegalStateException("No automation run data available. Run at least one test before exporting.")
      )
    }

    val sb = StringBuilder()
    sb.appendLine(
      "RunID,AutomationName,TargetURL,FinalURL,HTTPStatus,Health,PageTitle,Environment,Viewport,SessionMode,ConnectionMode,NavigationDurationMs,DOMContentLoadedMs,LoadEventMs,ResponseTimingMs,JSErrors,NetworkErrors,ScreenshotFile,ExecutionDate,OverallStatus"
    )

    for (run in runs) {
      val results = repository.getResultsForRun(run.runId)
      val errors = repository.getErrorsForRun(run.runId)
      val jsErrCount = errors.count { it.errorType == "JS_ERROR" }
      val netErrCount = errors.count { it.errorType == "NETWORK_ERROR" }
      val execDate = dateFormat.format(Date(run.startTime))

      if (results.isEmpty()) {
        sb.appendLine(
          listOf(
              run.runId,
              run.name,
              run.primaryTargetUrl,
              "",
              "0",
              run.status,
              "",
              run.environment,
              run.viewportLabel,
              run.sessionMode,
              run.connectionModeLabel,
              run.durationMs.toString(),
              "0",
              "0",
              "0",
              jsErrCount.toString(),
              netErrCount.toString(),
              "",
              execDate,
              run.status,
            )
            .joinToString(",") { csvEscape(it) }
        )
      } else {
        for (res in results) {
          val urlJsErrs =
            errors.count { it.errorType == "JS_ERROR" && it.affectedUrl == res.targetUrl }
          val urlNetErrs =
            errors.count { it.errorType == "NETWORK_ERROR" && it.affectedUrl == res.targetUrl }
          sb.appendLine(
            listOf(
                run.runId,
                run.name,
                res.targetUrl,
                res.finalUrl,
                res.httpStatus.toString(),
                res.healthLabel,
                res.pageTitle,
                res.environment,
                res.viewportDimensions,
                run.sessionMode,
                run.connectionModeLabel,
                res.navigationDurationMs.toString(),
                res.domContentLoadedMs.toString(),
                res.loadEventMs.toString(),
                res.responseTimingMs.toString(),
                urlJsErrs.toString(),
                urlNetErrs.toString(),
                res.screenshotPath?.substringAfterLast("/") ?: "None",
                execDate,
                run.status,
              )
              .joinToString(",") { csvEscape(it) }
          )
        }
      }
    }

    return Result.success(sb.toString().toByteArray(Charsets.UTF_8))
  }

  suspend fun buildPdfBytes(runIdFilter: String? = null): Result<ByteArray> {
    val runs =
      if (runIdFilter.isNullOrBlank()) {
        repository.getAllRuns()
      } else {
        listOfNotNull(repository.getRun(runIdFilter))
      }

    if (runs.isEmpty()) {
      return Result.failure(
        IllegalStateException("No automation run data available. Run at least one test before generating a PDF report.")
      )
    }

    val pdf = PdfDocument()
    val pageWidth = 595
    val pageHeight = 842
    var pageNumber = 1
    var page = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
    var canvas = page.canvas
    var y = 48f

    val titlePaint =
      Paint().apply {
        color = Color.rgb(10, 25, 47)
        textSize = 18f
        isFakeBoldText = true
      }
    val subtitlePaint =
      Paint().apply {
        color = Color.rgb(71, 85, 105)
        textSize = 10f
      }
    val sectionPaint =
      Paint().apply {
        color = Color.rgb(6, 132, 166)
        textSize = 12f
        isFakeBoldText = true
      }
    val bodyPaint =
      Paint().apply {
        color = Color.rgb(30, 41, 59)
        textSize = 9.5f
      }
    val dividerPaint =
      Paint().apply {
        color = Color.rgb(203, 213, 225)
        strokeWidth = 1f
      }

    fun ensureSpace(needed: Float) {
      if (y + needed > pageHeight - 48f) {
        pdf.finishPage(page)
        pageNumber += 1
        page = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
        canvas = page.canvas
        y = 48f
      }
    }

    fun drawWrappedLine(text: String, paint: Paint = bodyPaint, x: Float = 40f, maxWidth: Float = 515f) {
      val words = text.split(" ")
      var line = ""
      for (word in words) {
        val candidate = if (line.isEmpty()) word else "$line $word"
        if (paint.measureText(candidate) > maxWidth) {
          ensureSpace(14f)
          canvas.drawText(line, x, y, paint)
          y += 13f
          line = word
        } else {
          line = candidate
        }
      }
      if (line.isNotEmpty()) {
        ensureSpace(14f)
        canvas.drawText(line, x, y, paint)
        y += 13f
      }
    }

    // Header
    canvas.drawText("AutoPilot Web — QA Automation Report", 40f, y, titlePaint)
    y += 16f
    canvas.drawText(
      "Generated: ${dateFormat.format(Date())}   |   Version: 1.0.0   |   Runs Included: ${runs.size}",
      40f,
      y,
      subtitlePaint,
    )
    y += 12f
    canvas.drawLine(40f, y, pageWidth - 40f, y, dividerPaint)
    y += 18f

    for (run in runs) {
      val results = repository.getResultsForRun(run.runId)
      val errors = repository.getErrorsForRun(run.runId)
      renderRunBlock(
        run = run,
        results = results,
        errors = errors,
        ensureSpace = ::ensureSpace,
        drawWrappedLine = { txt, p -> drawWrappedLine(txt, p) },
        sectionPaint = sectionPaint,
        bodyPaint = bodyPaint,
        dividerPaint = dividerPaint,
        getY = { y },
        setY = { y = it },
        canvasProvider = { canvas },
        pageWidth = pageWidth,
      )
    }

    pdf.finishPage(page)
    val out = ByteArrayOutputStream()
    pdf.writeTo(out)
    pdf.close()
    return Result.success(out.toByteArray())
  }

  private fun renderRunBlock(
    run: AutomationRunEntity,
    results: List<UrlResultEntity>,
    errors: List<CapturedErrorEntity>,
    ensureSpace: (Float) -> Unit,
    drawWrappedLine: (String, Paint) -> Unit,
    sectionPaint: Paint,
    bodyPaint: Paint,
    dividerPaint: Paint,
    getY: () -> Float,
    setY: (Float) -> Unit,
    canvasProvider: () -> android.graphics.Canvas,
    pageWidth: Int,
  ) {
    ensureSpace(75f)
    drawWrappedLine("Run: ${run.name} (${run.runId})", sectionPaint)
    drawWrappedLine("Target URL: ${run.primaryTargetUrl}", bodyPaint)
    drawWrappedLine(
      "Execution Date: ${dateFormat.format(Date(run.startTime))}  |  Duration: ${run.durationMs}ms  |  Result: ${run.status}",
      bodyPaint,
    )
    drawWrappedLine(
      "Environment: ${run.environment} (${run.viewportLabel})  |  Session: ${run.sessionMode}  |  Connection: ${run.connectionModeLabel}",
      bodyPaint,
    )
    drawWrappedLine(
      "Error Summary: ${run.errorSummary.ifBlank { "No errors recorded." }}",
      bodyPaint,
    )

    if (results.isNotEmpty()) {
      ensureSpace(22f)
      drawWrappedLine("Page Load & Health Results (${results.size} check(s)):", sectionPaint)
      for ((idx, res) in results.withIndex()) {
        ensureSpace(42f)
        val shotRef = res.screenshotPath?.substringAfterLast("/") ?: "None"
        drawWrappedLine(
          "  ${idx + 1}. [${res.healthLabel}] HTTP ${res.httpStatus} | ${res.targetUrl}",
          bodyPaint,
        )
        drawWrappedLine(
          "     Title: ${res.pageTitle.ifBlank { "(untitled)" }} | Final URL: ${res.finalUrl}",
          bodyPaint,
        )
        drawWrappedLine(
          "     Browser Timings -> Nav: ${res.navigationDurationMs}ms, DCL: ${res.domContentLoadedMs}ms, Load: ${res.loadEventMs}ms, Resp: ${res.responseTimingMs}ms | Screenshot: $shotRef",
          bodyPaint,
        )
      }
    }

    if (errors.isNotEmpty()) {
      ensureSpace(24f)
      drawWrappedLine("Captured Errors (${errors.size}):", sectionPaint)
      for (err in errors.take(20)) {
        drawWrappedLine(
          "  - [${err.errorType}/${err.errorSource}] ${err.affectedUrl}: ${err.message}",
          bodyPaint,
        )
      }
    }

    ensureSpace(16f)
    val nextY = getY() + 6f
    canvasProvider().drawLine(40f, nextY, pageWidth - 40f, nextY, dividerPaint)
    setY(nextY + 14f)
  }

  private fun csvEscape(value: String): String {
    val clean = value.replace("\r", " ").replace("\n", " ")
    return if (clean.contains(",") || clean.contains("\"")) {
      "\"${clean.replace("\"", "\"\"")}\""
    } else {
      clean
    }
  }
}
