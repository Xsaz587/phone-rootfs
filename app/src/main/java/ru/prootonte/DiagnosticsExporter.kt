package ru.prootonte

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object DiagnosticsExporter {
    suspend fun share(context: Context, filesDir: File, nativeLibraryDir: String) {
        val uri = withContext(Dispatchers.IO) {
            val directory = File(context.cacheDir, "diagnostics")
            check(directory.isDirectory || directory.mkdirs()) {
                "Не удалось создать временную папку диагностики"
            }
            val archive = File(directory, "linux-container-diagnostics.zip")
            val memory = ActivityManager.MemoryInfo()
            context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
            val renderer = GraphicsDiagnostics.inspect(context, filesDir, nativeLibraryDir).renderer
            ZipOutputStream(archive.outputStream().buffered()).use { zip ->
                zip.addText(
                    "device.txt",
                    """
                        Manufacturer: ${Build.MANUFACTURER}
                        Model: ${Build.MODEL}
                        SoC: ${
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                Build.SOC_MODEL
                            } else {
                                Build.HARDWARE
                            }
                        } (${Build.HARDWARE} / ${Build.BOARD})
                        Total RAM: ${memory.totalMem}
                        Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})
                        Shell/build version: ${Build.DISPLAY} / ${Build.VERSION.INCREMENTAL}
                        GL_RENDERER: ${renderer ?: "unavailable"}
                    """.trimIndent(),
                )
                zip.addText("app-logcat.txt", readAppLogcat())
                listOf(
                    "/root/.vnc/session.log" to "session.log",
                    "/root/.vnc/plasmashell.log" to "plasmashell.log",
                    "/root/.vnc/plasma-diagnostics.txt" to "plasma-diagnostics.txt",
                    "/root/.vnc/xstartup" to "xstartup",
                ).forEach { (source, name) ->
                    val content = readRootfsFile(filesDir, nativeLibraryDir, source)
                    zip.addText(name, content)
                }
            }
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.diagnostics",
                archive,
            )
        }
        withContext(Dispatchers.Main) {
            val sendIntent = Intent(Intent.ACTION_SEND)
                .setType("application/zip")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(Intent.createChooser(sendIntent, "Экспорт диагностики"))
        }
    }

    private fun readAppLogcat(): String = try {
        val process = ProcessBuilder(
            "logcat",
            "-d",
            "-t",
            "500",
            "--pid=${Process.myPid()}",
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { "Не удалось получить logcat приложения" }
        sanitize(output)
    } catch (error: Exception) {
        "Не удалось получить logcat: ${error.message ?: error.javaClass.simpleName}"
    }

    private fun readRootfsFile(filesDir: File, nativeLibraryDir: String, path: String): String {
        if (!RootfsInstaller.isInstalled(filesDir)) {
            return "Контейнер Linux не установлен; файл недоступен."
        }
        val process = ProotRunner.start(
            filesDir = filesDir,
            nativeLibraryDir = nativeLibraryDir,
            guestCommand = ProotRunner.bashCommand(
                "-c",
                "if [ -f '$path' ]; then tail -c $MAX_LOG_CHARS -- '$path'; " +
                    "else printf '%s' '$MISSING_FILE_MARKER'; fi",
            ),
        )
        return try {
            val content = process.inputStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            when {
                exitCode != 0 -> "Не удалось прочитать файл (код $exitCode)."
                content == MISSING_FILE_MARKER -> "Файл отсутствует."
                content.isBlank() -> "Файл пуст."
                else -> sanitize(content)
            }
        } finally {
            if (process.isAlive) process.destroy()
        }
    }

    private fun ZipOutputStream.addText(name: String, text: String) {
        putNextEntry(ZipEntry(name))
        write(sanitize(text).toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    private fun sanitize(value: String): String {
        val keyedSecretsRemoved = SECRET_PATTERN.replace(value) {
            "${it.groupValues[1]}[REDACTED]"
        }
        return BEARER_PATTERN.replace(keyedSecretsRemoved, "Bearer [REDACTED]")
    }

    private val SECRET_PATTERN = Regex(
        """(?i)([A-Za-z0-9_-]*(?:password|passwd|token|secret|authorization|api[_-]?key)\b["']?\s*[:=]\s*)(?:"[^"]*"|'[^']*'|(?:Bearer\s+)?[^\s,;]+)""",
    )
    private val BEARER_PATTERN = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/-]+=*""")
    private const val MAX_LOG_CHARS = 2_000_000
    private const val MISSING_FILE_MARKER = "__DIAGNOSTICS_FILE_MISSING__"
}
