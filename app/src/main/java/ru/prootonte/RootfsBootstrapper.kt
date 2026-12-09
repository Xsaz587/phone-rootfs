package ru.prootonte

import android.content.Context
import android.net.ConnectivityManager
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

object RootfsBootstrapper {
    private const val MARKER = "rootfs-bootstrap-v2"

    fun isConfigured(filesDir: File, distribution: String = "ubuntu"): Boolean =
        File(filesDir, "$MARKER.$distribution.complete").isFile

    fun configure(context: Context, filesDir: File, distribution: String = "ubuntu") {
        val rootfs = RootfsInstaller.rootfsDirectory(filesDir)
        val etc = File(rootfs, "etc")
        check(etc.isDirectory) { "Каталог /etc в rootfs не найден" }

        val connectivity =
            context.getSystemService(ConnectivityManager::class.java)
        val dnsServers = connectivity.activeNetwork
            ?.let(connectivity::getLinkProperties)
            ?.dnsServers
            .orEmpty()
            .mapNotNull { it.hostAddress?.substringBefore('%') }
            .distinct()
            .ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
        val resolvConf = File(etc, "resolv.conf")
        check(resolvConf.delete() || !resolvConf.exists()) {
            "Не удалось обновить /etc/resolv.conf"
        }
        resolvConf.writeText(dnsServers.joinToString("\n") { "nameserver $it" } + "\n")

        val aptSourcesDir = File(etc, "apt/sources.list.d")
        aptSourcesDir.mkdirs()
        aptSourcesDir.listFiles()
            ?.filter { it.extension == "sources" || it.name == "ubuntu.sources" }
            ?.forEach { check(it.delete()) { "Не удалось удалить источник APT: ${it.name}" } }
        val sources = when (distribution) {
            "ubuntu" -> """
                deb http://ports.ubuntu.com/ubuntu-ports/ noble main restricted universe multiverse
                deb http://ports.ubuntu.com/ubuntu-ports/ noble-updates main restricted universe multiverse
                deb http://ports.ubuntu.com/ubuntu-ports/ noble-backports main restricted universe multiverse
                deb http://ports.ubuntu.com/ubuntu-ports/ noble-security main restricted universe multiverse
            """.trimIndent()
            "debian" -> """
                deb http://deb.debian.org/debian bookworm main contrib non-free non-free-firmware
                deb http://deb.debian.org/debian bookworm-updates main contrib non-free non-free-firmware
                deb http://security.debian.org/debian-security bookworm-security main contrib non-free non-free-firmware
                deb http://deb.debian.org/debian bookworm-backports main contrib non-free non-free-firmware
            """.trimIndent()
            else -> error("Неподдерживаемый дистрибутив: $distribution")
        } + "\n"
        File(etc, "apt").mkdirs()
        File(etc, "apt/sources.list").writeText(sources)
        File(etc, "apt/apt.conf.d").apply {
            check(isDirectory || mkdirs()) { "Не удалось создать настройки APT" }
        }
        File(etc, "apt/apt.conf.d/99proot").writeText(
            "APT::Sandbox::User \"root\";\n",
        )

        val defaultDirectory = File(etc, "default")
        check(defaultDirectory.isDirectory || defaultDirectory.mkdirs()) {
            "Не удалось создать /etc/default"
        }
        File(defaultDirectory, "locale").writeText("LANG=C.UTF-8\nLC_ALL=C.UTF-8\n")
        File(etc, "locale.gen").writeText("en_US.UTF-8 UTF-8\n")
        File(etc, "timezone").writeText("Etc/UTC\n")
        val localtime = File(etc, "localtime")
        check(localtime.delete() || !localtime.exists()) {
            "Не удалось обновить /etc/localtime"
        }
        Files.createSymbolicLink(
            localtime.toPath(),
            Paths.get("/usr/share/zoneinfo/Etc/UTC"),
        )

        val policyRc = File(rootfs, "usr/sbin/policy-rc.d")
        check(policyRc.parentFile?.let { it.isDirectory || it.mkdirs() } == true) {
            "Не удалось создать /usr/sbin"
        }
        policyRc.writeText("#!/bin/sh\nexit 101\n")
        check(policyRc.setExecutable(true, false)) {
            "Не удалось сделать policy-rc.d исполняемым"
        }
    }

    fun markConfigured(filesDir: File, distribution: String = "ubuntu") {
        File(filesDir, "$MARKER.$distribution.complete").writeText("ok\n")
    }
}
