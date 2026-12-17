package com.nuvio.app.core.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.AtomicFile
import com.nuvio.app.core.build.AppVersionConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.IdentityHashMap
import java.util.Locale
import java.util.TimeZone
import kotlin.system.exitProcess
import org.json.JSONObject

/** Bounded, on-device reports. No watchdog, continuous sampling, network access or backup data. */
internal object LocalCrashReports {
    private var app: Context? = null
    private var store: CrashReportStore? = null

    @Synchronized
    fun install(context: Context) {
        if (app != null) return
        val application = context.applicationContext
        app = application
        val reports = CrashReportStore(File(application.noBackupFilesDir, "crash-reports"))
        store = reports
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler(RecordingExceptionHandler(
            save = { thread, error ->
                val now = System.currentTimeMillis()
                reports.write("exception", SavedCrashReport(now, exceptionReport(thread, error, now)))
            },
            next = previous ?: Thread.UncaughtExceptionHandler { _, _ ->
                Process.killProcess(Process.myPid())
                exitProcess(10)
            },
        ))
    }

    /** Called on IO only when the report is opened; normal exits never erase a saved failure. */
    fun load(): String? {
        val context = app ?: return null
        val reports = store ?: return null
        val savedException = reports.read("exception")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val latest = runCatching {
                context.getSystemService(ActivityManager::class.java)
                    ?.getHistoricalProcessExitReasons(context.packageName, 0, 16)
                    ?.filter { it.processName == context.packageName && isFailureExit(it.reason) }
                    ?.maxByOrNull { it.timestamp }
            }.getOrNull()
            if (latest != null && latest.timestamp > (reports.read("exit")?.timestampMs ?: 0L)) {
                // A missing system record must not hide the locally saved exception.
                runCatching { reports.write("exit", SavedCrashReport(latest.timestamp, exitReport(latest))) }
            }
        }
        val incidents = listOfNotNull(savedException, reports.read("exit")).sortedByDescending { it.timestampMs }
        return incidents.joinToString("\n\n---\n\n") { it.text }.ifBlank { null }
    }

    private fun exceptionReport(thread: Thread, error: Throwable, now: Long): String = buildString {
        appendLine("SAVED APP EXCEPTION")
        appendLine("When: ${reportTime(now)}")
        appendLine("Build: phone app ${AppVersionConfig.VERSION_NAME} (${AppVersionConfig.VERSION_CODE})")
        appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("App process age: ${SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()} ms")
        val runtime = Runtime.getRuntime()
        appendLine("Java heap: ${(runtime.totalMemory() - runtime.freeMemory()) / MIB} MiB used; ${runtime.maxMemory() / MIB} MiB limit")
        appendLine("Thread ID: ${thread.id}")
        appendLine("Exception messages omitted to avoid sharing account details and private URLs.")
        append(exceptionFrames(error))
    }.take(MAX_REPORT_CHARS)

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun exitReport(exit: ApplicationExitInfo): String = buildString {
        appendLine("ANDROID PREVIOUS PROCESS EXIT")
        appendLine("When: ${reportTime(exit.timestamp)}")
        appendLine("Reason: ${exitReason(exit.reason)} (code ${exit.reason}); status ${exit.status}")
        appendLine("Importance at exit: ${exit.importance}")
        appendLine("Last sampled process memory: PSS ${sampledMemory(exit.pss)}; RSS ${sampledMemory(exit.rss)}")
        appendLine("These are historical samples, not Java heap usage or exact memory at exit.")
        appendLine("Android does not record the app build here; this exit may precede an update.")
        if (exit.reason == ApplicationExitInfo.REASON_SIGNALED) {
            appendLine("A signal alone does not establish a memory kill or an app exception.")
        }
        appendLine("System descriptions and trace contents omitted to avoid sharing private data.")
    }

    private const val MIB = 1024L * 1024L
}

internal class RecordingExceptionHandler(
    private val save: (Thread, Throwable) -> Unit,
    private val next: Thread.UncaughtExceptionHandler,
) : Thread.UncaughtExceptionHandler {
    override fun uncaughtException(thread: Thread, error: Throwable) {
        try {
            runCatching { save(thread, error) }
        } finally {
            // Preserve Android's termination and any Sentry handler in the chain, even if saving fails.
            next.uncaughtException(thread, error)
        }
    }
}

internal data class SavedCrashReport(val timestampMs: Long, val text: String)
internal const val MAX_REPORT_CHARS = 48_000

/** Atomic writes retain the previous report if storage is full or a write is interrupted. */
internal class CrashReportStore(private val directory: File) {
    @Synchronized
    fun write(kind: String, report: SavedCrashReport) {
        check(directory.isDirectory || directory.mkdirs())
        val file = AtomicFile(File(directory, "$kind.json"))
        val bytes = JSONObject().put("timestampMs", report.timestampMs)
            .put("text", report.text.take(MAX_REPORT_CHARS)).toString().toByteArray(Charsets.UTF_8)
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (error: Throwable) {
            file.failWrite(output)
            throw error
        }
    }

    @Synchronized
    fun read(kind: String): SavedCrashReport? = runCatching {
        val text = AtomicFile(File(directory, "$kind.json")).openRead().use { input ->
            // Escaped JSON and UTF-8 can be larger than the report; never read an unbounded file.
            val reader = input.bufferedReader(Charsets.UTF_8)
            val buffer = CharArray(4096)
            buildString {
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    check(length + count <= MAX_REPORT_CHARS * 6 + 1024)
                    append(buffer, 0, count)
                }
            }
        }
        val json = JSONObject(text)
        SavedCrashReport(json.getLong("timestampMs"), json.getString("text").take(MAX_REPORT_CHARS))
    }.getOrNull()
}

/** Do not call Throwable.toString/printStackTrace: either can expose URLs, credentials or SQL values. */
internal fun exceptionFrames(error: Throwable): String = buildString {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    fun appendError(current: Throwable, label: String, depth: Int) {
        if (depth >= 8 || !seen.add(current) || length >= MAX_REPORT_CHARS) return
        appendLine("$label${current.javaClass.name}")
        current.stackTrace.take(32).forEach { frame ->
            if (length < MAX_REPORT_CHARS) {
                // Script/plugin source names can themselves be private URLs or filesystem paths.
                val source = frame.fileName?.takeIf { SOURCE_NAME.matches(it) } ?: "Unknown source"
                appendLine("  at ${frame.className}.${frame.methodName}($source:${frame.lineNumber})")
            }
        }
        if (current.stackTrace.size > 32) appendLine("  (remaining frames omitted)")
        current.suppressed.take(2).forEach { appendError(it, "Suppressed: ", depth + 1) }
        current.cause?.let { appendError(it, "Caused by: ", depth + 1) }
    }
    appendError(error, "", 0)
}.take(MAX_REPORT_CHARS)

private val SOURCE_NAME = Regex("[A-Za-z0-9_.$-]{1,120}")

internal fun sampledMemory(kib: Long): String = when {
    kib <= 0 -> "unavailable"
    kib < 1024 -> "<1 MiB"
    else -> "${kib / 1024} MiB"
}

internal fun isFailureExit(reason: Int): Boolean = reason in setOf(
    ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_CRASH,
    ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_LOW_MEMORY,
    ApplicationExitInfo.REASON_SIGNALED, ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
    ApplicationExitInfo.REASON_DEPENDENCY_DIED, ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
)

internal fun exitReason(reason: Int): String = when (reason) {
    ApplicationExitInfo.REASON_ANR -> "App not responding (ANR)"
    ApplicationExitInfo.REASON_CRASH -> "App exception"
    ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native code crash"
    ApplicationExitInfo.REASON_LOW_MEMORY -> "Killed by Android for low memory"
    ApplicationExitInfo.REASON_SIGNALED -> "Process terminated by signal"
    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Excessive resource usage"
    ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "A required process stopped"
    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "Process initialization failed"
    else -> "Other system exit"
}

private fun reportTime(timestampMs: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date(timestampMs))
