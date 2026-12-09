package ru.prootonte

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

object ProotRunner {
    fun start(
        filesDir: File,
        nativeLibraryDir: String,
        guestCommand: List<String> = defaultShellCommand(),
        resourceLimits: ContainerResourceLimits? = null,
    ): Process {
        val rootfs = RootfsInstaller.rootfsDirectory(filesDir)
        check(RootfsInstaller.isInstalled(filesDir)) {
            "Сначала установите Linux"
        }
        val nativeDir = File(nativeLibraryDir)
        val proot = File(nativeDir, "libproot.so")
        val loader = File(nativeDir, "libproot_loader.so")
        check(proot.canExecute()) {
            "proot не найден в nativeLibraryDir: ${proot.absolutePath}"
        }
        check(loader.isFile) {
            "Загрузчик PRoot не найден: ${loader.absolutePath}"
        }

        val tempDirectory = File(filesDir, "proot-tmp")
        if (!tempDirectory.exists() && !tempDirectory.mkdirs()) {
            throw IOException("Не удалось создать временную папку PRoot")
        }
        check(tempDirectory.canWrite()) {
            "Временная папка PRoot недоступна для записи: ${tempDirectory.absolutePath}"
        }
        val loaderAlias = File(tempDirectory, "proot_loader")
        val loaderPath = loader.toPath().toAbsolutePath().normalize()
        synchronized(loaderAliasLock) {
            val aliasPath = loaderAlias.toPath()
            val aliasMatches = Files.isSymbolicLink(aliasPath) &&
                Files.readSymbolicLink(aliasPath) == loaderPath
            if (!aliasMatches) {
                if (Files.exists(aliasPath, LinkOption.NOFOLLOW_LINKS)) {
                    check(!Files.isDirectory(aliasPath, LinkOption.NOFOLLOW_LINKS)) {
                        "Путь PRoot loader занят каталогом: ${loaderAlias.absolutePath}"
                    }
                    Files.delete(aliasPath)
                }
                // Keep the executable in nativeLibraryDir while exposing its path from writable app data.
                Files.createSymbolicLink(aliasPath, loaderPath)
            }
        }

        val managedGuestCommand = resourceLimits?.let { limits ->
            listOf(
                "/usr/bin/env",
                "-i",
                "HOME=/root",
                "USER=root",
                "LOGNAME=root",
                "SHELL=/bin/bash",
                "TERM=xterm-256color",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "LANG=C.UTF-8",
                "TZ=Etc/UTC",
                "/bin/bash",
                "-c",
                "exec nice -n ${limits.cpuNice} \"\$@\"",
                "proot-session",
            ) + guestCommand
        } ?: guestCommand
        val command = listOf(
            proot.absolutePath,
            "--link2symlink",
            "--kill-on-exit",
            "-0",
            "-r",
            rootfs.absolutePath,
            "-b",
            "/dev",
            "-b",
            "/proc",
            "-b",
            "/sys",
            "-b",
            "/sdcard",
            "-w",
            "/root",
        ) + managedGuestCommand

        return ProcessBuilder(command)
            .redirectErrorStream(true)
            .apply {
                environment()["LD_LIBRARY_PATH"] = nativeDir.absolutePath
                environment()["PROOT_LOADER"] = loaderAlias.absolutePath
                environment()["PROOT_TMP_DIR"] = tempDirectory.absolutePath
                environment()["PROOT_NO_SECCOMP"] = "1"
            }
            .start()
    }

    fun keepAliveCommand(): List<String> =
        defaultEnvironment() + listOf("/usr/bin/sleep", "infinity")

    fun bashCommand(vararg arguments: String): List<String> =
        defaultEnvironment() + listOf("/bin/bash") + arguments

    private fun defaultShellCommand(): List<String> =
        defaultEnvironment() + listOf("/bin/bash", "--login")

    private fun defaultEnvironment(): List<String> = listOf(
        "/usr/bin/env",
        "-i",
        "HOME=/root",
        "USER=root",
        "LOGNAME=root",
        "SHELL=/bin/bash",
        "TERM=xterm-256color",
        "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "LANG=C.UTF-8",
        "TZ=Etc/UTC",
        "LIBGL_ALWAYS_SOFTWARE=1",
        "MESA_GL_VERSION_OVERRIDE=4.5",
        "PULSE_SERVER=tcp:127.0.0.1:4713",
    )

    private val loaderAliasLock = Any()
}
