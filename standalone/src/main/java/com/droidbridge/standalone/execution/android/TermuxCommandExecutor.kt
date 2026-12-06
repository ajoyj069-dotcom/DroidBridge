package com.droidbridge.standalone.execution.android

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.Base64
import org.json.JSONObject

/**
 * Adapter for Termux's documented RUN_COMMAND API.
 *
 * This is deliberately a distinct execution identity from App and Shizuku. The API's
 * result PendingIntent is asynchronous. Its timeout only bounds DroidBridge's wait;
 * Termux does not expose a verified process-tree cancellation API.
 */
internal class TermuxCommandExecutor(
    private val context: Context,
    private val validatesFence: (String, Long, String) -> Boolean,
) : AndroidExecutionBridge {
    override suspend fun execute(request: AndroidExecutionRequest): AndroidExecutionResult {
        if (request.primitive != AndroidPrimitive.TermuxProcessStart) {
            throw AndroidExecutionException("UNSUPPORTED")
        }
        if (!validatesFence(request.runtimeEpoch, request.hostGeneration, request.runtimeInstanceId)) {
            throw AndroidExecutionException("STALE_AUTHORITY")
        }
        if (request.descriptors.isNotEmpty() || request.payload.size > MAX_REQUEST_BYTES) {
            throw AndroidExecutionException("RESOURCE_LIMIT")
        }
        if (!isTermuxInstalled()) throw AndroidExecutionException("CAPABILITY_UNAVAILABLE", "Termux is not installed")
        if (context.checkSelfPermission(RUN_COMMAND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            throw AndroidExecutionException("PERMISSION_DENIED", "Grant Run commands in Termux environment to DroidBridge")
        }
        val input = runCatching { JSONObject(request.payload.toString(Charsets.UTF_8)) }
            .getOrElse { throw AndroidExecutionException("INVALID_ARGUMENT", "Termux request is not valid JSON") }
        if (input.optString("operation") != "run_command") {
            throw AndroidExecutionException("INVALID_ARGUMENT", "Unsupported Termux operation")
        }
        val command = input.optString("command")
        if (command.isBlank() || command.toByteArray(Charsets.UTF_8).size > MAX_COMMAND_BYTES || command.contains('\u0000')) {
            throw AndroidExecutionException("INVALID_ARGUMENT", "Termux command is empty or exceeds its limit")
        }
        val cwd = input.optString("cwd", "~/")
        if (cwd.isBlank() || cwd.contains('\u0000') || (!cwd.startsWith("~/") && !cwd.startsWith(TERMUX_FILES_ROOT))) {
            throw AndroidExecutionException("INVALID_ARGUMENT", "Termux working directory must be inside Termux files")
        }
        val stdin = if (input.has("stdin") && !input.isNull("stdin")) input.getString("stdin") else null
        if ((stdin?.toByteArray(Charsets.UTF_8)?.size ?: 0) > MAX_STDIN_BYTES) {
            throw AndroidExecutionException("RESOURCE_LIMIT", "Termux stdin exceeds its limit")
        }
        val timeoutMs = input.optLong("timeout_ms", DEFAULT_TIMEOUT_MS)
        if (timeoutMs !in MIN_TIMEOUT_MS..MAX_TIMEOUT_MS) {
            throw AndroidExecutionException("INVALID_ARGUMENT", "Termux result wait timeout is out of bounds")
        }

        val executionId = request.executionId.ifBlank { UUID.randomUUID().toString() }
        val future = CompletableFuture<TermuxCommandResult>()
        if (TermuxCommandResultBroker.pending.putIfAbsent(executionId, future) != null) {
            throw AndroidExecutionException("CONFLICT", "Termux execution id is already active")
        }
        try {
            val resultIntent = Intent(context, TermuxCommandResultService::class.java).apply {
                putExtra(TermuxCommandResultService.EXTRA_EXECUTION_ID, executionId)
                data = Uri.parse("droidbridge-termux://result/$executionId")
            }
            val flags = PendingIntent.FLAG_ONE_SHOT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = PendingIntent.getService(context, 0, resultIntent, flags)

            val runIntent = Intent(ACTION_RUN_COMMAND).apply {
                component = ComponentName(TERMUX_PACKAGE, TERMUX_RUN_COMMAND_SERVICE)
                putExtra(EXTRA_COMMAND_PATH, TERMUX_SHELL)
                putExtra(EXTRA_ARGUMENTS, arrayOf("-c", command))
                putExtra(EXTRA_WORKDIR, cwd)
                putExtra(EXTRA_BACKGROUND, true)
                if (stdin != null) putExtra(EXTRA_STDIN, stdin)
                putExtra(EXTRA_PENDING_INTENT, pendingIntent)
                putExtra(EXTRA_COMMAND_LABEL, "DroidBridge command")
                putExtra(EXTRA_COMMAND_DESCRIPTION, "Command requested through DroidBridge's Termux connector")
            }
            try {
                context.startService(runIntent)
            } catch (error: SecurityException) {
                throw AndroidExecutionException("PERMISSION_DENIED", error.message)
            } catch (error: IllegalStateException) {
                throw AndroidExecutionException("EXECUTION_FAILED", error.message)
            }

            val result = try {
                future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                throw AndroidExecutionException(
                    "TIMEOUT",
                    "Timed out waiting for Termux. The Termux command may still be running; this API cannot verify or force-stop its process tree.",
                )
            } catch (error: java.util.concurrent.ExecutionException) {
                throw (error.cause as? AndroidExecutionException)
                    ?: AndroidExecutionException("IO_ERROR", error.cause?.message)
            }
            val stdoutBytes = result.stdout.toByteArray(Charsets.UTF_8)
            val stderrBytes = result.stderr.toByteArray(Charsets.UTF_8)
            val stdout = stdoutBytes.take(MAX_RETAINED_OUTPUT_BYTES).toByteArray()
            val stderr = stderrBytes.take((MAX_RETAINED_OUTPUT_BYTES - stdout.size).coerceAtLeast(0)).toByteArray()
            val encoded = JSONObject()
                .put("cause", "exited")
                .put("exit_code", result.exitCode)
                .put("stdout_base64", Base64.getEncoder().encodeToString(stdout))
                .put("stderr_base64", Base64.getEncoder().encodeToString(stderr))
                .put("stdout_truncated", result.stdoutOriginalLength > stdout.size)
                .put("stderr_truncated", result.stderrOriginalLength > stderr.size)
                .put("cleanup_verified", false)
                .toString()
            return AndroidExecutionResult(encoded.toByteArray(Charsets.UTF_8))
        } finally {
            TermuxCommandResultBroker.pending.remove(executionId, future)
        }
    }

    private fun isTermuxInstalled(): Boolean = runCatching {
        context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
    }.isSuccess

    private companion object {
        const val TERMUX_PACKAGE = "com.termux"
        const val TERMUX_FILES_ROOT = "/data/data/com.termux/files/"
        const val TERMUX_SHELL = "/data/data/com.termux/files/usr/bin/sh"
        const val TERMUX_RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
        const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
        const val RUN_COMMAND_PERMISSION = "com.termux.permission.RUN_COMMAND"
        const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
        const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
        const val EXTRA_STDIN = "com.termux.RUN_COMMAND_STDIN"
        const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
        const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
        const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"
        const val EXTRA_COMMAND_LABEL = "com.termux.RUN_COMMAND_COMMAND_LABEL"
        const val EXTRA_COMMAND_DESCRIPTION = "com.termux.RUN_COMMAND_COMMAND_DESCRIPTION"
        const val MAX_REQUEST_BYTES = 131_072
        const val MAX_COMMAND_BYTES = 32_768
        const val MAX_STDIN_BYTES = 65_536
        const val MAX_RETAINED_OUTPUT_BYTES = 65_536
        const val MIN_TIMEOUT_MS = 1_000L
        const val DEFAULT_TIMEOUT_MS = 30_000L
        const val MAX_TIMEOUT_MS = 150_000L
    }
}
