package com.droidbridge.standalone.execution.android

import android.app.IntentService
import android.content.Intent
import android.os.Bundle
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * Receives Termux's one-shot RUN_COMMAND PendingIntent result in the Runtime process.
 * Termux adds the result extras to the mutable PendingIntent before sending it.
 */
internal class TermuxCommandResultService : IntentService("DroidBridgeTermuxResult") {
    override fun onHandleIntent(intent: Intent?) {
        val executionId = intent?.getStringExtra(EXTRA_EXECUTION_ID) ?: return
        val future = TermuxCommandResultBroker.pending.remove(executionId) ?: return
        val bundle: Bundle? = intent.getBundleExtra(TERMUX_RESULT_BUNDLE)
        if (bundle == null) {
            future.completeExceptionally(AndroidExecutionException("IO_ERROR", "Termux returned no result bundle"))
            return
        }
        val stdout = bundle.getString(TERMUX_STDOUT).orEmpty()
        val stderr = bundle.getString(TERMUX_STDERR).orEmpty()
        val exitCode = bundle.getInt(TERMUX_EXIT_CODE, Int.MIN_VALUE)
        val errorCode = bundle.getInt(TERMUX_ERROR, -1)
        val errorMessage = bundle.getString(TERMUX_ERROR_MESSAGE).orEmpty()
        if (errorCode != -1 || exitCode == Int.MIN_VALUE) {
            future.completeExceptionally(
                AndroidExecutionException(
                    "EXECUTION_FAILED",
                    errorMessage.ifBlank { "Termux failed before reporting a command exit status" },
                ),
            )
            return
        }
        future.complete(
            TermuxCommandResult(
                stdout = stdout,
                stderr = stderr,
                exitCode = exitCode,
                stdoutOriginalLength = bundle.getString(TERMUX_STDOUT_ORIGINAL_LENGTH)?.toLongOrNull()
                    ?: stdout.toByteArray(Charsets.UTF_8).size.toLong(),
                stderrOriginalLength = bundle.getString(TERMUX_STDERR_ORIGINAL_LENGTH)?.toLongOrNull()
                    ?: stderr.toByteArray(Charsets.UTF_8).size.toLong(),
            ),
        )
    }

    companion object {
        const val EXTRA_EXECUTION_ID = "com.droidbridge.standalone.termux.EXECUTION_ID"
        private const val TERMUX_RESULT_BUNDLE = "result"
        private const val TERMUX_STDOUT = "stdout"
        private const val TERMUX_STDERR = "stderr"
        private const val TERMUX_EXIT_CODE = "exitCode"
        private const val TERMUX_ERROR = "err"
        private const val TERMUX_ERROR_MESSAGE = "errmsg"
        private const val TERMUX_STDOUT_ORIGINAL_LENGTH = "stdout_original_length"
        private const val TERMUX_STDERR_ORIGINAL_LENGTH = "stderr_original_length"
    }
}

internal data class TermuxCommandResult(
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val stdoutOriginalLength: Long,
    val stderrOriginalLength: Long,
)

internal object TermuxCommandResultBroker {
    val pending = ConcurrentHashMap<String, CompletableFuture<TermuxCommandResult>>()
}
