package com.nuvio.app.core.diagnostics

import android.app.ApplicationExitInfo
import android.app.ActivityManager
import android.util.AtomicFile
import java.io.File
import java.nio.file.Files
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34], manifest = Config.NONE)
class LocalCrashReportsTest {
    @Test
    @Config(sdk = [28])
    fun olderAndroidCanOpenTheReportWithoutTheSystemExitApi() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        try {
            LocalCrashReports.install(RuntimeEnvironment.getApplication())
            assertNull(LocalCrashReports.load())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test
    @Config(sdk = [34])
    fun readsOnlyFailuresInTheMainProcessAndKeepsThemAcrossNormalStops() {
        val context = RuntimeEnvironment.getApplication()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        try {
            LocalCrashReports.install(context)
            val manager = shadowOf(context.getSystemService(ActivityManager::class.java))
            fun add(timestamp: Long, reason: Int, process: String = context.packageName, status: Int = 0) {
                manager.addApplicationExitInfo(ApplicationExitInfoBuilder.newBuilder()
                    .setProcessName(process).setTimestamp(timestamp).setReason(reason).setStatus(status).build())
            }
            add(1000, ApplicationExitInfo.REASON_CRASH_NATIVE)
            add(2000, ApplicationExitInfo.REASON_SIGNALED, status = 9)
            add(3000, ApplicationExitInfo.REASON_USER_REQUESTED)
            add(4000, ApplicationExitInfo.REASON_CRASH, "${context.packageName}:other")
            val report = LocalCrashReports.load().orEmpty()
            assertTrue(report.contains("Process terminated by signal"))
            assertTrue(report.contains("status 9"))
            assertFalse(report.contains("Killed by Android for low memory"))
            assertTrue(report.contains("PSS unavailable; RSS unavailable"))
            add(5000, ApplicationExitInfo.REASON_USER_STOPPED)
            assertEquals(report, LocalCrashReports.load())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test
    fun savesBoundedReportsThatSurviveReopeningAndInterruptedReplacement() {
        val directory = Files.createTempDirectory("local-crash-report").toFile()
        try {
            val report = SavedCrashReport(1234, "x".repeat(MAX_REPORT_CHARS + 200))
            CrashReportStore(directory).write("exception", report)
            assertEquals(SavedCrashReport(1234, "x".repeat(MAX_REPORT_CHARS)), CrashReportStore(directory).read("exception"))
            val atomic = AtomicFile(File(directory, "exception.json"))
            atomic.startWrite().use { it.write("interrupted".toByteArray()) }
            assertEquals(report.timestampMs, CrashReportStore(directory).read("exception")?.timestampMs)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun corruptOrOversizedExceptionDoesNotEraseTheOtherSavedExit() {
        val directory = Files.createTempDirectory("local-crash-report").toFile()
        try {
            val store = CrashReportStore(directory)
            store.write("exit", SavedCrashReport(2000, "Native code crash"))
            File(directory, "exception.json").writeText("broken json")
            assertNull(store.read("exception"))
            assertEquals("Native code crash", store.read("exit")?.text)
            File(directory, "exception.json").writeText("x".repeat(MAX_REPORT_CHARS * 6 + 2000))
            assertNull(store.read("exception"))
            assertEquals(2000L, store.read("exit")?.timestampMs)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun exceptionMessagesAndCustomToStringCannotLeakAccountDetails() {
        val secret = "https://provider.test/user/password/1.ts?token=private-token"
        val cause = IllegalArgumentException(secret)
        val failure = object : IllegalStateException(secret, cause) {
            override fun toString(): String = error("Must not render arbitrary exception text")
        }.apply {
            addSuppressed(RuntimeException("Bearer secret-value"))
            stackTrace = arrayOf(StackTraceElement("Plugin", "load", secret, 12))
        }
        val report = exceptionFrames(failure)
        assertTrue(report.contains("IllegalArgumentException"))
        assertTrue(report.contains("Caused by:"))
        assertTrue(report.contains("Suppressed:"))
        assertTrue(report.contains("  at "))
        assertFalse(report.contains("provider.test"))
        assertFalse(report.contains("private-token"))
        assertFalse(report.contains("secret-value"))
    }

    @Test
    fun exceptionCyclesAndDeepStacksAreBounded() {
        val first = IllegalStateException("first")
        val second = IllegalStateException("second", first)
        first.initCause(second)
        first.stackTrace = Array(100_000) { StackTraceElement("Player", "play", "Player.kt", it) }
        val report = exceptionFrames(first)
        assertTrue(report.length <= MAX_REPORT_CHARS)
        assertTrue(report.contains("remaining frames omitted"))
        assertTrue(report.lines().count { it.contains("Player.play") } <= 32)
    }

    @Test
    fun alwaysDelegatesTheOriginalFailureAfterSavingOrStorageFailure() {
        val thread = Thread.currentThread()
        val failure = IllegalStateException("original")
        for (saveFails in listOf(false, true)) {
            val events = mutableListOf<String>()
            val handler = RecordingExceptionHandler(
                save = { _, _ ->
                    events += "save"
                    if (saveFails) throw OutOfMemoryError("cannot save")
                },
                next = Thread.UncaughtExceptionHandler { receivedThread, receivedFailure ->
                    events += "delegate"
                    assertSame(thread, receivedThread)
                    assertSame(failure, receivedFailure)
                },
            )
            handler.uncaughtException(thread, failure)
            assertEquals(listOf("save", "delegate"), events)
        }
    }

    @Test
    fun absentSystemMemorySamplesAreNotPresentedAsZeroUsage() {
        assertEquals("unavailable", sampledMemory(0))
        assertEquals("unavailable", sampledMemory(-1))
        assertEquals("<1 MiB", sampledMemory(512))
        assertEquals("4 MiB", sampledMemory(4096))
    }

    @Test
    fun signalIsNotMisreportedAsLowMemoryAndNormalStopsAreExcluded() {
        assertTrue(isFailureExit(ApplicationExitInfo.REASON_SIGNALED))
        assertEquals("Process terminated by signal", exitReason(ApplicationExitInfo.REASON_SIGNALED))
        assertEquals("Killed by Android for low memory", exitReason(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertFalse(isFailureExit(ApplicationExitInfo.REASON_USER_REQUESTED))
        assertFalse(isFailureExit(ApplicationExitInfo.REASON_USER_STOPPED))
        assertFalse(isFailureExit(ApplicationExitInfo.REASON_EXIT_SELF))
        assertTrue(isFailureExit(ApplicationExitInfo.REASON_CRASH_NATIVE))
        assertTrue(isFailureExit(ApplicationExitInfo.REASON_ANR))
    }
}
