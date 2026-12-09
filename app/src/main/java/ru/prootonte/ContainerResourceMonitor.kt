package ru.prootonte

import android.os.Process
import java.io.File

data class ContainerResourceSnapshot(
    val cpuPercent: Int = 0,
    val memoryBytes: Long = 0,
    val processCount: Int = 0,
    val heaviestPid: Int? = null,
)

class ContainerResourceMonitor(
    private val appPid: Int = Process.myPid(),
    private val appUid: Int = Process.myUid(),
) {
    private var previousSystemTicks: Long? = null
    private var previousProcessTicks = emptyMap<Int, Long>()

    fun sample(): ContainerResourceSnapshot {
        val processes = readProcesses()
        val systemTicks = readSystemTicks()
        val cpuPercent = previousSystemTicks?.let { previous ->
            val systemDelta = systemTicks - previous
            val containerDelta = processes.sumOf { process ->
                (process.cpuTicks - (previousProcessTicks[process.pid] ?: process.cpuTicks))
                    .coerceAtLeast(0)
            }
            if (systemDelta > 0) {
                (containerDelta.coerceAtLeast(0) * Runtime.getRuntime().availableProcessors() * 100 /
                    systemDelta).toInt().coerceIn(0, 100)
            } else {
                0
            }
        } ?: 0
        previousSystemTicks = systemTicks
        previousProcessTicks = processes.associate { it.pid to it.cpuTicks }
        return ContainerResourceSnapshot(
            cpuPercent = cpuPercent,
            memoryBytes = processes.sumOf { it.rssBytes },
            processCount = processes.size,
            heaviestPid = processes.maxByOrNull { it.rssBytes }?.pid,
        )
    }

    private fun readProcesses(): List<ProcessInfo> {
        val procDirectory = File("/proc")
        return procDirectory.listFiles().orEmpty().mapNotNull { entry ->
            val pid = entry.name.toIntOrNull() ?: return@mapNotNull null
            if (pid == appPid) return@mapNotNull null
            readProcessInfo(entry, pid)
        }
    }

    private fun readProcessInfo(directory: File, pid: Int): ProcessInfo? {
        val status = runCatching { File(directory, "status").readLines() }.getOrNull() ?: return null
        val uid = status.firstOrNull { it.startsWith("Uid:") }
            ?.substringAfter(':')
            ?.trim()
            ?.split(Regex("\\s+"))
            ?.firstOrNull()
            ?.toIntOrNull()
        if (uid != appUid) return null
        val rssBytes = status.firstOrNull { it.startsWith("VmRSS:") }
            ?.substringAfter(':')
            ?.trim()
            ?.substringBefore(' ')
            ?.toLongOrNull()
            ?.times(1024)
            ?: 0L
        val stat = runCatching { File(directory, "stat").readText() }.getOrNull() ?: return null
        val closingParenthesis = stat.lastIndexOf(')')
        if (closingParenthesis < 0) return null
        val fields = stat.substring(closingParenthesis + 1).trim().split(Regex("\\s+"))
        val cpuTicks = (fields.getOrNull(11)?.toLongOrNull() ?: 0L) +
            (fields.getOrNull(12)?.toLongOrNull() ?: 0L)
        return ProcessInfo(pid, cpuTicks, rssBytes)
    }

    private fun readSystemTicks(): Long =
        runCatching {
            File("/proc/stat").useLines { lines ->
                lines.first().split(Regex("\\s+")).drop(1).sumOf { it.toLong() }
            }
        }.getOrDefault(0L)

    private data class ProcessInfo(
        val pid: Int,
        val cpuTicks: Long,
        val rssBytes: Long,
    )
}
