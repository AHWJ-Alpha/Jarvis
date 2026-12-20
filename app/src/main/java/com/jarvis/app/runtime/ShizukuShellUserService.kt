package com.jarvis.app.runtime

import android.os.Process
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * 运行在 Shizuku 特权进程（uid=2000 ADB / uid=0 Root）中的轻量 UserService：
 * 通过 Binder IPC 执行命令与二进制截屏，无需应用内 fork su 或依赖已弃用的 Shizuku.newProcess。
 */
class ShizukuShellUserService : IShizukuShellService.Stub() {

    override fun destroy() {
        exitProcess(0)
    }

    override fun getUid(): Int = Process.myUid()

    override fun execCommand(command: String?, timeoutMs: Long): String {
        val cmd = command?.trim().orEmpty()
        if (cmd.isEmpty()) return formatExecResult(1, "empty command")
        val clampedMs = timeoutMs.coerceIn(500L, 60_000L)
        return runCatching {
            val proc = ProcessBuilder("/system/bin/sh", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            runCatching { proc.outputStream.close() }
            val out = StringBuilder()
            val reader = Thread {
                runCatching {
                    proc.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                        synchronized(out) {
                            if (out.length < MAX_TEXT_CHARS) {
                                if (out.isNotEmpty()) out.append('\n')
                                out.append(line)
                            }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val finished = proc.waitFor(clampedMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
            }
            reader.join(500)
            val text = synchronized(out) { out.toString() }
            if (!finished) {
                val sec = (clampedMs / 1000L).coerceAtLeast(1L)
                val prefix = if (text.isNotBlank()) "${text.take(1500)}\n" else ""
                formatExecResult(-1, "${prefix}shizuku 命令执行超时（>${sec}s），已强停")
            } else {
                formatExecResult(proc.exitValue(), text)
            }
        }.getOrElse {
            formatExecResult(1, "shizuku exec failed: ${it.message ?: it.javaClass.simpleName}")
        }
    }

    override fun execBinary(command: String?, timeoutMs: Long): ByteArray {
        val cmd = command?.trim().orEmpty()
        if (cmd.isEmpty()) return ByteArray(0)
        val clampedMs = timeoutMs.coerceIn(500L, 30_000L)
        return runCatching {
            val proc = ProcessBuilder("/system/bin/sh", "-c", cmd).start()
            runCatching { proc.outputStream.close() }
            val baos = ByteArrayOutputStream()
            val reader = Thread {
                runCatching {
                    val buf = ByteArray(16 * 1024)
                    proc.inputStream.use { input ->
                        var total = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            val toWrite = minOf(n, MAX_BINARY_BYTES - total)
                            if (toWrite > 0) {
                                baos.write(buf, 0, toWrite)
                                total += toWrite
                            }
                            if (total >= MAX_BINARY_BYTES) break
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val finished = proc.waitFor(clampedMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
                return@runCatching ByteArray(0)
            }
            reader.join(800)
            if (proc.exitValue() == 0) baos.toByteArray() else ByteArray(0)
        }.getOrDefault(ByteArray(0))
    }

    companion object {
        private const val MAX_TEXT_CHARS = 12_000
        private const val MAX_BINARY_BYTES = 8 * 1024 * 1024
        private const val EXIT_PREFIX = "EXIT:"

        internal fun formatExecResult(exitCode: Int, output: String): String =
            "$EXIT_PREFIX$exitCode\n$output"

        internal fun parseExecResult(raw: String?): Pair<Boolean, String> {
            if (raw == null) return false to "shizuku service returned null"
            if (!raw.startsWith(EXIT_PREFIX)) return false to raw
            val nl = raw.indexOf('\n')
            val codeStr = if (nl >= 0) raw.substring(EXIT_PREFIX.length, nl) else raw.substring(EXIT_PREFIX.length)
            val body = if (nl >= 0 && nl + 1 <= raw.length) raw.substring(nl + 1) else ""
            val code = codeStr.trim().toIntOrNull() ?: 1
            return (code == 0) to body
        }
    }
}
