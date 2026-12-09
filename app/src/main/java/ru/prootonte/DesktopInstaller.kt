package ru.prootonte

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

data class DesktopInstallProgress(val percent: Int, val message: String)

object DesktopInstaller {
    private const val INSTALL_SCRIPT = "/root/.kde-desktop-install.sh"
    private const val INSTALLED_MARKER = "root/.local/share/.kde-desktop-installed"
    private const val PROGRESS_PREFIX = "DESKTOP_PROGRESS:"

    fun isInstalled(
        filesDir: File,
        desktopEnvironment: String = DesktopEnvironment.KDE,
    ): Boolean {
        val rootfs = RootfsInstaller.rootfsDirectory(filesDir)
        val marker = File(rootfs, "root/.local/share/.$desktopEnvironment-desktop-installed")
        return marker.isFile ||
            (desktopEnvironment == DesktopEnvironment.KDE && File(rootfs, INSTALLED_MARKER).isFile)
    }

    suspend fun install(
        context: Context,
        filesDir: File,
        nativeLibraryDir: String,
        configuration: SetupWizardState = SetupWizardState(),
        onProcess: (Process?) -> Unit = {},
        onProgress: suspend (DesktopInstallProgress) -> Unit,
    ) = withContext(Dispatchers.IO) {
        check(RootfsInstaller.isInstalled(filesDir)) {
            "Сначала установите rootfs"
        }
        val script = File(RootfsInstaller.rootfsDirectory(filesDir), INSTALL_SCRIPT.removePrefix("/"))
        script.parentFile?.let { parent ->
            check(parent.isDirectory || parent.mkdirs()) {
                "Не удалось создать каталог скрипта установки"
            }
        }
        context.assets.open("kde-setup.sh").use { asset ->
            script.outputStream().use { output -> asset.copyTo(output) }
        }
        copyRuntimeAssets(context, filesDir)

        val process = ProotRunner.start(
            filesDir = filesDir,
            nativeLibraryDir = nativeLibraryDir,
            guestCommand = listOf(
                "/usr/bin/env",
                "-i",
                "HOME=/root",
                "USER=root",
                "LOGNAME=root",
                "TERM=xterm-256color",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "LANG=C.UTF-8",
                "TZ=Etc/UTC",
                "DEBIAN_FRONTEND=noninteractive",
                "DESKTOP_ENV=${
                    if (configuration.desktopEnvironment == DesktopEnvironment.XFCE) {
                        DesktopEnvironment.XFCE
                    } else {
                        DesktopEnvironment.KDE
                    }
                }",
                "KDE_FULL=${configuration.kdeFull}",
                "INSTALL_JAVA17=${configuration.java17}",
                "INSTALL_JAVA21=${configuration.java21}",
                "INSTALL_TELEGRAM=${configuration.telegram}",
                "INSTALL_BROWSER=${configuration.browser}",
                "INSTALL_PRISM=${configuration.prismLauncher}",
                "LINUX_USERNAME=${configuration.username}",
                "LINUX_PASSWORD=${configuration.password}",
                "/bin/bash",
                INSTALL_SCRIPT,
            ),
        )
        onProcess(process)
        val recentOutput = ArrayDeque<String>()
        var lastPercent = -1
        var lastDownloadResource = ""
        var lastDownloadPercent = -1
        var lastPackage = ""
        var lastPackagePercent = -1

        try {
            suspend fun reportAptStatus(message: String) {
                Log.i(TAG, message)
                onProgress(DesktopInstallProgress(22, message))
            }

            process.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith(PROGRESS_PREFIX)) {
                        val fields = line.removePrefix(PROGRESS_PREFIX).split(':', limit = 2)
                        val percent = fields.firstOrNull()?.toIntOrNull()
                        val message = fields.getOrNull(1)
                        if (percent != null && message != null) {
                            lastPercent = percent
                            onProgress(DesktopInstallProgress(percent, message))
                        }
                    } else if (line.startsWith("pmstatus:")) {
                        val fields = line.split(':', limit = 4)
                        val packageName = fields.getOrNull(1).orEmpty()
                        val aptPercent = fields.getOrNull(2)?.toDoubleOrNull()?.toInt()
                        val aptMessage = fields.getOrNull(3)?.takeIf(String::isNotBlank)
                        val packageChanged = packageName != lastPackage
                        if (packageChanged) {
                            lastPackage = packageName
                            lastPackagePercent = -1
                        }
                        if (
                            packageChanged || aptPercent == 100 ||
                            (aptPercent != null && aptPercent >= lastPackagePercent + 25)
                        ) {
                            val detail = aptMessage ?: packageName
                            val percent = aptPercent?.let { " ($it%)" }.orEmpty()
                            reportAptStatus("APT: $detail$percent")
                            lastPackagePercent = aptPercent ?: lastPackagePercent
                        }
                    } else if (line.startsWith("dlstatus:")) {
                        val payload = line.removePrefix("dlstatus:")
                        val resource = payload.substringBeforeLast(':', payload)
                        val aptPercent = payload.substringAfterLast(':').toDoubleOrNull()?.toInt()
                        val resourceChanged = resource != lastDownloadResource
                        if (
                            resourceChanged || aptPercent == 100 ||
                            (aptPercent != null && aptPercent >= lastDownloadPercent + 10)
                        ) {
                            val percent = aptPercent?.let { " ($it%)" }.orEmpty()
                            reportAptStatus("APT: загрузка ${resource.takeLast(180)}$percent")
                            lastDownloadResource = resource
                            lastDownloadPercent = aptPercent ?: lastDownloadPercent
                        }
                    } else if (
                        line.startsWith("Get:") ||
                        line.startsWith("Fetched ") ||
                        line.startsWith("Unpacking ") ||
                        line.startsWith("Setting up ") ||
                        line.startsWith("Processing triggers for ")
                    ) {
                        reportAptStatus("APT: $line")
                        if (recentOutput.size == MAX_ERROR_LINES) recentOutput.removeFirst()
                        recentOutput.addLast(line)
                    } else {
                        if (recentOutput.size == MAX_ERROR_LINES) recentOutput.removeFirst()
                        recentOutput.addLast(line)
                    }
                }
            }

            val exitCode = process.waitFor()
            if (exitCode != 0) {
                throw IOException(
                    "Скрипт установки завершился с кодом $exitCode:\n" +
                        recentOutput.joinToString("\n"),
                )
            }
            check(isInstalled(filesDir, configuration.desktopEnvironment)) {
                "Скрипт завершился без маркера успешной установки"
            }
            val desktopName = if (configuration.desktopEnvironment == DesktopEnvironment.XFCE) {
                "XFCE"
            } else {
                "KDE Plasma"
            }
            onProgress(DesktopInstallProgress(100, "$desktopName установлен"))
        } catch (error: Exception) {
            if (process.isAlive) process.destroy()
            if (process.isAlive) process.destroyForcibly()
            throw error
        } finally {
            onProcess(null)
            script.delete()
        }
    }

    suspend fun refreshRuntimeScripts(
        context: Context,
        filesDir: File,
        nativeLibraryDir: String,
        desktopEnvironment: String = DesktopEnvironment.KDE,
    ) = withContext(Dispatchers.IO) {
        check(isInstalled(filesDir, desktopEnvironment)) {
            "Сначала установите выбранную рабочую среду"
        }
        copyRuntimeAssets(context, filesDir)
        val desktopRuntimeSetup = if (desktopEnvironment == DesktopEnvironment.KDE) {
            """
                if command -v kwriteconfig6 >/dev/null 2>&1; then
                    kwriteconfig6 --file kwinrc --group Compositing --key Enabled false
                elif command -v kwriteconfig5 >/dev/null 2>&1; then
                    kwriteconfig5 --file kwinrc --group Compositing --key Enabled false
                fi
                if [ -f /root/.vnc/xstartup ]; then
                    sed -i 's/--key Enabled true/--key Enabled false/g; /--key Backend QPainter/d; /export KWIN_COMPOSE=Q/d' /root/.vnc/xstartup
                    sed -i 's@exec dbus-launch --exit-with-session startplasma-x11@exec dbus-launch --exit-with-session /bin/bash /usr/local/bin/kde-session-watchdog@' /root/.vnc/xstartup
                    sed -i 's@exec dbus-launch --exit-with-session /usr/local/bin/kde-session-watchdog@exec dbus-launch --exit-with-session /bin/bash /usr/local/bin/kde-session-watchdog@' /root/.vnc/xstartup
                fi
            """.trimIndent()
        } else {
            ""
        }
        val updateScript = """
            set -Eeuo pipefail
            install -m 0755 /root/.kde-session-watchdog.sh /usr/local/bin/kde-session-watchdog
            install -m 0755 /root/.kde-stop-desktop.sh /usr/local/bin/stop-kde-desktop
            install -m 0755 /root/.kde-start-desktop.sh /usr/local/bin/start-kde-desktop
            $desktopRuntimeSetup
        """.trimIndent()
        val process = ProotRunner.start(
            filesDir = filesDir,
            nativeLibraryDir = nativeLibraryDir,
            guestCommand = ProotRunner.bashCommand("-c", updateScript),
        )
        try {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            if (exitCode != 0) {
                throw IOException(
                    "Не удалось обновить настройки Plasma (код $exitCode): " +
                        output.takeLast(MAX_ERROR_LENGTH),
                )
            }
        } finally {
            if (process.isAlive) process.destroy()
        }
    }

    private fun copyRuntimeAssets(context: Context, filesDir: File) {
        val rootfs = RootfsInstaller.rootfsDirectory(filesDir)
        RUNTIME_ASSETS.forEach { assetName ->
            val target = File(rootfs, "root/.$assetName")
            target.parentFile?.let { parent ->
                check(parent.isDirectory || parent.mkdirs()) {
                    "Не удалось создать каталог скрипта Plasma"
                }
            }
            context.assets.open(assetName).use { asset ->
                target.outputStream().use { output -> asset.copyTo(output) }
            }
        }
    }

    private const val TAG = "DesktopInstaller"
    private const val MAX_ERROR_LINES = 30
    private const val MAX_ERROR_LENGTH = 2_000
    private val RUNTIME_ASSETS = listOf(
        "kde-session-watchdog.sh",
        "kde-stop-desktop.sh",
        "kde-start-desktop.sh",
    )
}
