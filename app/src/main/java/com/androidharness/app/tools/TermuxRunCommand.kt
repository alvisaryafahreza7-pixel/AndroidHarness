package com.androidharness.app.tools

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import com.androidharness.app.data.env.ExecutionTier
import com.androidharness.app.data.env.ShellRunResult
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

private const val TERMUX_PACKAGE = "com.termux"
private const val TERMUX_RESULT_BUNDLE = "result"
private const val EXECUTION_ID = "androidharness_execution_id"

private data class TermuxCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val errorMessage: String? = null,
)

private object TermuxCommandResults {
    private val nextId = AtomicInteger(1000)
    private val pending = ConcurrentHashMap<Int, CancellableContinuation<TermuxCommandResult>>()

    fun nextExecutionId(): Int = nextId.getAndIncrement()

    fun register(id: Int, continuation: CancellableContinuation<TermuxCommandResult>) {
        pending[id] = continuation
        continuation.invokeOnCancellation { pending.remove(id) }
    }

    fun deliver(id: Int, result: TermuxCommandResult) {
        pending.remove(id)?.let { continuation ->
            if (continuation.isActive) continuation.resume(result)
        }
    }
}

class TermuxRunCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(EXECUTION_ID, -1)
        if (id < 0) return
        val bundle: Bundle? = intent.getBundleExtra(TERMUX_RESULT_BUNDLE)
        if (bundle == null) {
            TermuxCommandResults.deliver(id, TermuxCommandResult(-1, "", "", "Termux returned no result bundle."))
            return
        }
        val internalError = bundle.getInt("err", Activity.RESULT_OK)
        val errorMessage = bundle.getString("errmsg")
        val stderr = bundle.getString("stderr").orEmpty()
        TermuxCommandResults.deliver(
            id,
            TermuxCommandResult(
                exitCode = bundle.getInt("exitCode", -1),
                stdout = bundle.getString("stdout").orEmpty(),
                stderr = if (internalError == Activity.RESULT_OK) stderr
                    else listOfNotNull(stderr, errorMessage).joinToString("\n"),
                errorMessage = errorMessage.takeIf { internalError != Activity.RESULT_OK },
            ),
        )
    }
}

/** Runs commands in the user's installed Termux app; no second Linux environment is created. */
class TermuxRunCommand(context: Context) {
    private val appContext = context.applicationContext

    suspend fun run(command: String, workingDirectory: String, timeoutMs: Int, maxOutput: Int): ShellRunResult {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            appContext.checkSelfPermission("com.termux.permission.RUN_COMMAND") !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            throw ToolFailure(
                "Grant AndroidHarness the 'Run commands in Termux environment' permission in " +
                    "Android Settings → Apps → AndroidHarness → Permissions → Additional permissions.",
            )
        }
        try {
            appContext.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        } catch (_: Exception) {
            throw ToolFailure("Termux is not installed or cannot be discovered. Open your existing Termux app first.")
        }
        val appPrivateRoots = listOfNotNull(
            appContext.getExternalFilesDir(null)?.canonicalPath,
            appContext.filesDir.canonicalPath,
        )
        val canonicalWorkingDirectory = runCatching { java.io.File(workingDirectory).canonicalPath }.getOrDefault(workingDirectory)
        if (appPrivateRoots.any { canonicalWorkingDirectory == it || canonicalWorkingDirectory.startsWith("$it/") }) {
            throw ToolFailure(
                "This workspace is inside AndroidHarness app-private storage, which Termux cannot access. " +
                    "Choose a shared-storage workspace that both apps can access.",
            )
        }

        require(command.toByteArray(Charsets.UTF_8).size < 120_000) {
            "Command is too large for the Termux RUN_COMMAND intent limit."
        }

        val id = TermuxCommandResults.nextExecutionId()
        val timeoutSeconds = (timeoutMs / 1000).coerceAtLeast(1)
        val intent = Intent("com.termux.RUN_COMMAND").apply {
            setClassName(TERMUX_PACKAGE, "com.termux.app.RunCommandService")
            putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/timeout")
            putExtra(
                "com.termux.RUN_COMMAND_ARGUMENTS",
                arrayOf("-k", "2s", "${timeoutSeconds}s", "/data/data/com.termux/files/usr/bin/bash", "-lc", command),
            )
            putExtra("com.termux.RUN_COMMAND_WORKDIR", workingDirectory)
            putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
            putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL", "AndroidHarness shell")
            putExtra("com.termux.RUN_COMMAND_COMMAND_DESCRIPTION", "Command requested by the AndroidHarness agent.")
            putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", resultPendingIntent(id))
        }

        val result = withContext(Dispatchers.IO) {
            try {
                withTimeout(timeoutMs.toLong() + 12_000L) {
                    suspendCancellableCoroutine { continuation ->
                        TermuxCommandResults.register(id, continuation)
                        try {
                            ContextCompat.startForegroundService(appContext, intent)
                        } catch (error: Exception) {
                            TermuxCommandResults.deliver(
                                id,
                                TermuxCommandResult(-1, "", "", "Could not start Termux RUN_COMMAND service: ${error.message}"),
                            )
                        }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                TermuxCommandResult(124, "", "Termux did not return a result before the timeout.")
            }
        }

        val timedOut = result.exitCode == 124 || result.exitCode == 137
        return ShellRunResult(
            exitCode = result.exitCode,
            timedOut = timedOut,
            rawOutput = result.stdout.take(maxOutput),
            rawStderr = result.stderr.take(maxOutput),
            tier = ExecutionTier.APP_LINUX,
            note = result.errorMessage?.let { "[Termux error: $it]" }
                ?: "[executed in the existing Termux app via RUN_COMMAND]",
        )
    }

    private fun resultPendingIntent(id: Int): PendingIntent {
        val callback = Intent(appContext, TermuxRunCommandReceiver::class.java).apply {
            putExtra(EXECUTION_ID, id)
        }
        val mutability = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(appContext, id, callback, PendingIntent.FLAG_ONE_SHOT or mutability)
    }
}
