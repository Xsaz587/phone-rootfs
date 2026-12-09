package ru.prootonte

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

object DesktopController {
    private val outputScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var desktopProcess: Process? = null
    @Volatile private var desktopOutputJob: Job? = null

    suspend fun start(
        context: Context,
        filesDir: java.io.File,
        nativeLibraryDir: String,
        password: String,
        resolution: String = "1600x900",
        resourceLimits: ContainerResourceLimits = ContainerResourceLimits(),
        graphicsMode: String = GraphicsDiagnostics.MODE_SOFTWARE,
        desktopEnvironment: String = DesktopEnvironment.KDE,
    ) {
        VncClient.validatePassword(password)
        check(resolution.matches(Regex("[0-9]{3,4}x[0-9]{3,4}"))) {
            "Недопустимое разрешение VNC"
        }
        withContext(Dispatchers.IO) {
            check(DesktopInstaller.isInstalled(filesDir, desktopEnvironment)) {
                "Сначала установите выбранную рабочую среду"
            }
            if (desktopProcess?.isAlive == true) return@withContext
            DesktopInstaller.refreshRuntimeScripts(
                context,
                filesDir,
                nativeLibraryDir,
                desktopEnvironment,
            )

            val passwordSetup = if (password.isEmpty()) {
                "rm -f /root/.vnc/passwd"
            } else {
                "umask 077\nprintf '%s\\n' ${shellQuote(password)} | vncpasswd -f > /root/.vnc/passwd\n" +
                    "chmod 600 /root/.vnc/passwd"
            }
            val script = listOf(
                "set -Eeuo pipefail",
                passwordSetup,
                "export KDE_VNC_GEOMETRY=${shellQuote(resolution)}",
                "touch /root/.vnc/session.log",
                if (desktopEnvironment == DesktopEnvironment.KDE) {
                    "sed -i '/PLASMA_SESSION_FAILED_3/d' /root/.vnc/session.log"
                } else {
                    ""
                },
                "/bin/sh /usr/local/bin/start-kde-desktop",
                "tail -n 30 -F /root/.vnc/*.log &",
                "printf '%s\\n' '$READY_MARKER'",
                "exec /usr/bin/sleep infinity",
            ).joinToString("\n")
            val process = ProotRunner.start(
                filesDir = filesDir,
                nativeLibraryDir = nativeLibraryDir,
                guestCommand = ProotRunner.bashCommand("-s"),
                resourceLimits = resourceLimits,
            )
            val reader = process.inputStream.bufferedReader()
            val startupOutput = ArrayDeque<String>()
            try {
                process.outputStream.bufferedWriter().use { writer ->
                    writer.write(script)
                    writer.newLine()
                }
                var ready = false
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line == READY_MARKER) {
                        ready = true
                        break
                    }
                    if (startupOutput.size == MAX_OUTPUT_LINES) startupOutput.removeFirst()
                    startupOutput.addLast(line)
                }
                check(ready) {
                    val exitCode = if (process.isAlive) "still running" else process.waitFor()
                    "VNC server did not start (exit code $exitCode):\n" +
                        startupOutput.joinToString("\n")
                }
                startupOutput.forEach { Log.i(TAG, "VNC: $it") }
                desktopProcess = process
                desktopOutputJob = outputScope.launch {
                    try {
                        reader.useLines { lines ->
                            lines.forEach { Log.i(TAG, "VNC: $it") }
                        }
                    } catch (error: IOException) {
                        if (desktopProcess === process && process.isAlive) {
                            Log.e(TAG, "Failed to read VNC startup output", error)
                        }
                    } finally {
                        if (desktopProcess === process) desktopProcess = null
                    }
                }
            } catch (error: Exception) {
                destroyProcess(process)
                throw error
            }
        }
    }

    suspend fun resetPlasmaConfiguration(filesDir: java.io.File, nativeLibraryDir: String) {
        runCommand(
            filesDir,
            nativeLibraryDir,
            "set -Eeuo pipefail\n" +
                "mkdir -p /root/.config\n" +
                "rm -f -- /root/.config/plasma-org.kde.plasma.desktop-appletsrc " +
                "/root/.config/plasmashellrc\n",
        )
    }

    suspend fun hasRepeatedPlasmaFailure(
        filesDir: java.io.File,
        nativeLibraryDir: String,
    ): Boolean = withContext(Dispatchers.IO) {
        val process = ProotRunner.start(
            filesDir = filesDir,
            nativeLibraryDir = nativeLibraryDir,
            guestCommand = ProotRunner.bashCommand(
                "-c",
                "grep -qF 'PLASMA_SESSION_FAILED_3' /root/.vnc/session.log",
            ),
        )
        try {
            process.inputStream.close()
            process.waitFor() == 0
        } finally {
            if (process.isAlive) destroyProcess(process)
        }
    }

    suspend fun stop(filesDir: java.io.File, nativeLibraryDir: String) {
        try {
            runCommand(
                filesDir,
                nativeLibraryDir,
                "exec /usr/local/bin/stop-kde-desktop\n",
            )
        } finally {
            stopPersistentProcess()
        }
    }

    fun forceStop() {
        stopPersistentProcess()
    }

    private suspend fun runCommand(
        filesDir: java.io.File,
        nativeLibraryDir: String,
        script: String,
        resourceLimits: ContainerResourceLimits = ContainerResourceLimits(),
    ) = withContext(Dispatchers.IO) {
        check(RootfsInstaller.isInstalled(filesDir)) { "Сначала установите rootfs" }
        val process = ProotRunner.start(
            filesDir = filesDir,
            nativeLibraryDir = nativeLibraryDir,
            guestCommand = ProotRunner.bashCommand("-s"),
            resourceLimits = resourceLimits,
        )
        try {
            process.outputStream.bufferedWriter().use { writer ->
                writer.write(script)
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            check(exitCode == 0) {
                "Команда управления рабочим столом завершилась с кодом $exitCode: " +
                    output.takeLast(MAX_OUTPUT_LENGTH)
            }
        } catch (error: Exception) {
            if (process.isAlive) process.destroy()
            if (process.isAlive) process.destroyForcibly()
            throw error
        } finally {
            if (process.isAlive) {
                process.destroy()
                if (process.isAlive) process.destroyForcibly()
            }
        }
    }

    private fun shellQuote(value: String): String =
        "'${value.replace("'", "'\\''")}'"

    private fun stopPersistentProcess() {
        val process = desktopProcess
        desktopProcess = null
        desktopOutputJob?.cancel()
        desktopOutputJob = null
        if (process != null) destroyProcess(process)
    }

    private fun destroyProcess(process: Process) {
        if (process.isAlive) process.destroy()
        if (process.isAlive) process.destroyForcibly()
    }

    private const val TAG = "DesktopController"
    private const val READY_MARKER = "__VNC_SERVER_READY__"
    private const val MAX_OUTPUT_LINES = 30
    private const val MAX_OUTPUT_LENGTH = 2_000
}
