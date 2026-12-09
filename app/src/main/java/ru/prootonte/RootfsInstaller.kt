package ru.prootonte

import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.FileVisitResult
import java.nio.file.LinkOption
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.EnumSet
import java.util.zip.GZIPInputStream

data class InstallProgress(val message: String, val percent: Int? = null)

object RootfsInstaller {
    private const val ARCHIVE_NAME = "ubuntu-base-24.04.5-base-arm64.tar.gz"
    private const val ARCHIVE_SHA256 =
        "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2"
    private const val ROOTFS_DIRECTORY = "linux-rootfs"
    private val archiveUrl =
        "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/$ARCHIVE_NAME"

    fun rootfsDirectory(filesDir: File): File = File(filesDir, ROOTFS_DIRECTORY)

    internal fun supportsPosixFilePermissions(): Boolean = File.separatorChar == '/'

    fun isInstalled(filesDir: File): Boolean =
        File(rootfsDirectory(filesDir), "etc/os-release").isFile

    fun installedDistribution(filesDir: File): String? {
        val marker = File(filesDir, ROOTFS_DISTRIBUTION_MARKER)
        if (marker.isFile) return marker.readText().trim().ifEmpty { null }
        return "ubuntu".takeIf { isInstalled(filesDir) }
    }

    suspend fun install(
        filesDir: File,
        onProgress: (InstallProgress) -> Unit,
        distribution: String = "ubuntu",
    ) = withContext(Dispatchers.IO) {
        check(Build.SUPPORTED_ABIS.contains("arm64-v8a")) {
            "Требуется устройство ARM64 (arm64-v8a)"
        }
        if (distribution == "debian") {
            DebianRootfsInstaller.install(filesDir, onProgress)
            return@withContext
        }
        check(distribution == "ubuntu") { "Неподдерживаемый дистрибутив: $distribution" }
        if (installedDistribution(filesDir) == distribution) return@withContext

        val archive = File(filesDir, "$ARCHIVE_NAME.part")
        val staging = File(filesDir, "$ROOTFS_DIRECTORY.staging")
        deleteTree(staging.toPath())

        try {
            downloadArchive(archive, onProgress)
            onProgress(InstallProgress("Распаковка Ubuntu"))
            extractArchive(archive, staging.toPath())

            check(File(staging, "etc/os-release").isFile) {
                "Архив не содержит корректную файловую систему Ubuntu"
            }
            val destination = rootfsDirectory(filesDir)
            replaceRootfs(staging, destination, filesDir, distribution)
            archive.delete()
            onProgress(InstallProgress("Ubuntu установлена", 100))
        } catch (error: Exception) {
            try {
                deleteTree(staging.toPath())
            } catch (cleanupError: Exception) {
                error.addSuppressed(cleanupError)
            }
            throw error
        }
    }

    internal fun installPreparedRootfs(filesDir: File, staging: File, distribution: String) {
        check(File(staging, "etc/os-release").isFile) {
            "Архив не содержит корректную файловую систему $distribution"
        }
        replaceRootfs(staging, rootfsDirectory(filesDir), filesDir, distribution)
    }

    private fun replaceRootfs(
        staging: File,
        destination: File,
        filesDir: File,
        distribution: String,
    ) {
        val backup = File(filesDir, "$ROOTFS_DIRECTORY.backup")
        deleteTree(backup.toPath())
        if (destination.exists()) {
            Files.move(destination.toPath(), backup.toPath(), ATOMIC_MOVE)
        }
        try {
            Files.move(staging.toPath(), destination.toPath(), ATOMIC_MOVE)
            File(filesDir, ROOTFS_DISTRIBUTION_MARKER).writeText("$distribution\n")
        } catch (error: Exception) {
            try {
                deleteTree(destination.toPath())
            } catch (cleanupError: Exception) {
                error.addSuppressed(cleanupError)
            }
            if (Files.exists(backup.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.move(backup.toPath(), destination.toPath(), ATOMIC_MOVE)
                } catch (restoreError: Exception) {
                    error.addSuppressed(restoreError)
                }
            }
            throw error
        }
        deleteTree(backup.toPath())
    }

    private fun downloadArchive(
        destination: File,
        onProgress: (InstallProgress) -> Unit,
    ) {
        val connection = (URL(archiveUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
        }
        try {
            var offset = destination.length()
            if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
            val responseCode = connection.responseCode
            if (responseCode == 416 && offset > 0) {
                verifyArchive(destination, onProgress)
                return
            }
            check(responseCode in 200..299) {
                "Сервер Ubuntu ответил HTTP ${connection.responseCode}"
            }
            val append = offset > 0 && responseCode == HttpURLConnection.HTTP_PARTIAL
            if (offset > 0 && responseCode == HttpURLConnection.HTTP_PARTIAL) {
                val rangeStart = connection.getHeaderField("Content-Range")
                    ?.substringAfter(' ')
                    ?.substringBefore('-')
                    ?.toLongOrNull()
                check(rangeStart == offset) { "Сервер вернул неверный диапазон rootfs" }
            } else {
                offset = 0
            }
            val contentRangeTotal = connection.getHeaderField("Content-Range")
                ?.substringAfter('/')
                ?.toLongOrNull()
            val totalBytes = contentRangeTotal
                ?: connection.contentLengthLong.takeIf { it > 0 }?.plus(offset)
                ?: -1L
            if (totalBytes > 0) {
                checkAvailableSpace(destination.parentFile, (totalBytes - offset).coerceAtLeast(0))
            }
            val digest = MessageDigest.getInstance("SHA-256")
            if (append) updateDigest(destination, digest)
            var downloadedBytes = offset
            var lastReportedPercent = if (totalBytes > 0) {
                (downloadedBytes * 100 / totalBytes).toInt().coerceIn(0, 100)
            } else {
                -1
            }
            BufferedInputStream(connection.inputStream).use { input ->
                FileOutputStream(destination, append).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        checkAvailableSpace(destination.parentFile, count.toLong())
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        downloadedBytes += count
                        if (totalBytes > 0) {
                            val percent = (downloadedBytes * 100 / totalBytes)
                                .toInt()
                                .coerceIn(0, 100)
                            if (percent != lastReportedPercent) {
                                lastReportedPercent = percent
                                onProgress(InstallProgress("Загрузка Ubuntu", percent))
                            }
                        } else if (downloadedBytes % (1024 * 512) < count) {
                            onProgress(InstallProgress("Загрузка Ubuntu"))
                        }
                    }
                    output.fd.sync()
                }
            }
            if (totalBytes > 0) {
                check(downloadedBytes == totalBytes) { "Загрузка rootfs завершилась не полностью" }
            }
            onProgress(InstallProgress("Проверка контрольной суммы"))
            val actualHash = digest.toHex()
            if (actualHash != ARCHIVE_SHA256) {
                destination.delete()
                throw IOException("Контрольная сумма rootfs не совпала")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun verifyArchive(
        archive: File,
        onProgress: (InstallProgress) -> Unit,
    ) {
        onProgress(InstallProgress("Проверка загруженного rootfs"))
        val digest = MessageDigest.getInstance("SHA-256")
        updateDigest(archive, digest)
        if (digest.toHex() != ARCHIVE_SHA256) {
            archive.delete()
            throw IOException("Контрольная сумма rootfs не совпала")
        }
    }

    private fun updateDigest(file: File, digest: MessageDigest) {
        FileInputStream(file).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
    }

    private fun MessageDigest.toHex(): String =
        digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }

    internal fun extractArchive(
        archive: File,
        destination: Path,
        createHardLink: (Path, Path) -> Unit = { link, target ->
            Files.createLink(link, target)
        },
    ) {
        val root = destination.toAbsolutePath().normalize()
        Files.createDirectories(root)
        val directoryModes = linkedMapOf<Path, Int>()
        val hardLinks = mutableListOf<ArchiveLink>()
        val symbolicLinks = linkedMapOf<Path, ArchiveLink>()
        val errors = mutableListOf<String>()
        val errorCauses = mutableListOf<Exception>()
        var omittedErrors = 0

        fun recordError(entryName: String, error: Exception) {
            if (errors.size < MAX_EXTRACTION_ERRORS) {
                errors += "$entryName: ${error.message ?: error.javaClass.simpleName}"
                errorCauses += error
            } else {
                omittedErrors++
            }
        }

        FileInputStream(archive).use { fileInput ->
            GZIPInputStream(BufferedInputStream(fileInput)).use { gzipInput ->
                TarArchiveInputStream(gzipInput, Charsets.UTF_8.name()).use { tar ->
                    while (true) {
                        val entry = tar.nextTarEntry ?: break
                        if (entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO) {
                            drainEntry(tar)
                            continue
                        }
                        val outputPath = try {
                            resolveEntryPath(root, entry.name)
                        } catch (error: Exception) {
                            recordError(entry.name, error)
                            drainEntry(tar)
                            continue
                        }

                        if (outputPath == root && !entry.isDirectory) {
                            recordError(entry.name, IOException("Корневой каталог нельзя заменить записью архива"))
                            drainEntry(tar)
                            continue
                        }

                        try {
                            when {
                                entry.isDirectory -> {
                                    if (Files.exists(outputPath, LinkOption.NOFOLLOW_LINKS) &&
                                        (Files.isSymbolicLink(outputPath) ||
                                            !Files.isDirectory(outputPath, LinkOption.NOFOLLOW_LINKS))
                                    ) {
                                        deleteTree(outputPath)
                                    }
                                    Files.createDirectories(outputPath)
                                    directoryModes[outputPath] = entry.mode
                                }

                                entry.isSymbolicLink -> {
                                    symbolicLinks.remove(outputPath)
                                    symbolicLinks[outputPath] =
                                        ArchiveLink(
                                            path = outputPath,
                                            symbolicTarget = entry.linkName,
                                            entryName = entry.name,
                                        )
                                }

                                entry.isLink -> {
                                    hardLinks += ArchiveLink(
                                        path = outputPath,
                                        hardLinkTarget = resolveEntryPath(root, entry.linkName),
                                        entryName = entry.name,
                                    )
                                }

                                entry.isFile -> {
                                    if (!tar.canReadEntryData(entry)) {
                                        recordError(entry.name, IOException("Формат файла не поддерживается"))
                                        drainEntry(tar)
                                        continue
                                    }
                                    Files.createDirectories(outputPath.parent)
                                    if (Files.exists(outputPath, LinkOption.NOFOLLOW_LINKS) &&
                                        (Files.isSymbolicLink(outputPath) ||
                                            Files.isDirectory(outputPath, LinkOption.NOFOLLOW_LINKS))
                                    ) {
                                        deleteTree(outputPath)
                                    }
                                    var writeError: IOException? = null
                                    FileOutputStream(outputPath.toFile()).use { output ->
                                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                        while (true) {
                                            val count = tar.read(buffer)
                                            if (count < 0) break
                                            if (writeError == null) {
                                                try {
                                                    checkAvailableSpace(outputPath.parent.toFile(), count.toLong())
                                                    output.write(buffer, 0, count)
                                                } catch (error: IOException) {
                                                    writeError = error
                                                }
                                            }
                                        }
                                    }
                                    writeError?.let { throw it }
                                    applyMode(outputPath, entry.mode, directory = false)
                                }

                                else -> {
                                    recordError(
                                        entry.name,
                                        IOException("Неподдерживаемый тип записи tar"),
                                    )
                                    drainEntry(tar)
                                }
                            }
                        } catch (error: Exception) {
                            recordError(entry.name, error)
                            if (entry.isFile) {
                                drainEntry(tar)
                                Files.deleteIfExists(outputPath)
                            }
                        }
                    }
                }
            }
        }

        directoryModes.entries
            .sortedByDescending { it.key.nameCount }
            .forEach { (path, mode) ->
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        applyMode(path, mode, directory = true)
                    } catch (error: Exception) {
                        recordError(path.toString(), error)
                    }
                }
            }

        var pendingHardLinks = hardLinks
        while (pendingHardLinks.isNotEmpty()) {
            var linkedCount = 0
            val remaining = mutableListOf<ArchiveLink>()
            pendingHardLinks.forEach { link ->
                val target = requireNotNull(link.hardLinkTarget)
                if (!Files.isRegularFile(target)) {
                    remaining += link
                } else {
                    try {
                        Files.createDirectories(link.path.parent)
                        Files.deleteIfExists(link.path)
                        try {
                            createHardLink(link.path, target)
                        } catch (linkError: Exception) {
                            try {
                                copyHardLink(target, link.path)
                            } catch (copyError: Exception) {
                                copyError.addSuppressed(linkError)
                                throw copyError
                            }
                        }
                        linkedCount++
                    } catch (error: Exception) {
                        recordError(link.entryName, error)
                    }
                }
            }
            if (linkedCount == 0) {
                remaining.forEach {
                    recordError(
                        it.entryName,
                        IOException("Целевой файл hard link не найден: ${it.hardLinkTarget}"),
                    )
                }
                break
            }
            pendingHardLinks = remaining
        }

        symbolicLinks.values.forEach { link ->
            try {
                Files.createDirectories(link.path.parent)
                deleteTree(link.path)
                Files.createSymbolicLink(link.path, Paths.get(requireNotNull(link.symbolicTarget)))
            } catch (error: Exception) {
                recordError(link.entryName, error)
            }
        }

        if (errors.isNotEmpty()) {
            val omitted = if (omittedErrors == 0) "" else "\n... и ещё $omittedErrors ошибок"
            val error = IOException(
                "Распаковка завершилась с ${errors.size + omittedErrors} ошибками:\n" +
                    errors.joinToString("\n") { "- $it" } + omitted,
            )
            errorCauses.forEach(error::addSuppressed)
            throw error
        }
    }

    internal fun copyHardLink(target: Path, destination: Path) {
        try {
            Files.copy(target, destination, StandardCopyOption.COPY_ATTRIBUTES)
        } catch (copyAttributesError: Exception) {
            try {
                Files.deleteIfExists(destination)
            } catch (cleanupError: Exception) {
                copyAttributesError.addSuppressed(cleanupError)
                throw copyAttributesError
            }
            Files.copy(target, destination)
        }
        if (supportsPosixFilePermissions()) {
            Files.setPosixFilePermissions(
                destination,
                Files.getPosixFilePermissions(target),
            )
        }
    }

    private data class ArchiveLink(
        val path: Path,
        val hardLinkTarget: Path? = null,
        val symbolicTarget: String? = null,
        val entryName: String,
    )

    internal fun resolveEntryPath(root: Path, entryName: String): Path {
        val archiveRoot = root.toAbsolutePath().normalize()
        val relativeName = entryName.removePrefix("./").trimStart('/', '\\')
        val relativePath = Paths.get(relativeName)
        if (relativePath.isAbsolute || relativePath.any { it.toString() == ".." }) {
            throw IOException("Недопустимый путь в архиве: $entryName")
        }
        val parts = relativePath.map(Path::toString)
        val pending = ArrayDeque(parts)
        var current = archiveRoot
        var symlinkDepth = 0
        while (pending.isNotEmpty()) {
            val component = pending.removeFirst()
            if (component.isEmpty() || component == ".") continue
            val next = current.resolve(component).normalize()
            if (!next.startsWith(archiveRoot)) {
                throw IOException("Недопустимый путь в архиве: $entryName")
            }
            if (pending.isNotEmpty() && Files.isSymbolicLink(next)) {
                val target = Files.readSymbolicLink(next)
                val targetPath = if (target.isAbsolute) {
                    archiveRoot.resolve(target.toString().trimStart('/', '\\'))
                } else {
                    next.parent.resolve(target)
                }.normalize()
                if (!targetPath.startsWith(archiveRoot)) {
                    throw IOException("Путь проходит через ссылку за пределы rootfs: $entryName")
                }
                if (++symlinkDepth > MAX_SYMLINK_DEPTH) {
                    throw IOException("Слишком много символических ссылок: $entryName")
                }
                val targetParts = archiveRoot.relativize(targetPath).map(Path::toString)
                targetParts.asReversed().forEach(pending::addFirst)
                current = archiveRoot
            } else {
                current = next
            }
        }
        if (!current.startsWith(archiveRoot) || current == archiveRoot.parent) {
            throw IOException("Недопустимый путь в архиве: $entryName")
        }
        return current
    }

    private fun drainEntry(tar: TarArchiveInputStream) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (tar.read(buffer) >= 0) Unit
    }

    private fun checkAvailableSpace(directory: File?, requiredBytes: Long) {
        if (directory == null || requiredBytes <= 0) return
        if (directory.usableSpace < requiredBytes) {
            throw IOException("Недостаточно свободного места для установки Linux")
        }
    }

    private fun applyMode(path: Path, mode: Int, directory: Boolean) {
        if (!supportsPosixFilePermissions()) return
        val permissions = EnumSet.noneOf(PosixFilePermission::class.java)
        val modes = arrayOf(
            0x100 to PosixFilePermission.OWNER_READ,
            0x80 to PosixFilePermission.OWNER_WRITE,
            0x40 to PosixFilePermission.OWNER_EXECUTE,
            0x20 to PosixFilePermission.GROUP_READ,
            0x10 to PosixFilePermission.GROUP_WRITE,
            0x8 to PosixFilePermission.GROUP_EXECUTE,
            0x4 to PosixFilePermission.OTHERS_READ,
            0x2 to PosixFilePermission.OTHERS_WRITE,
            0x1 to PosixFilePermission.OTHERS_EXECUTE,
        )
        modes.forEach { (bit, permission) ->
            if (mode and bit != 0) permissions.add(permission)
        }
        if (directory) {
            permissions.add(PosixFilePermission.OWNER_READ)
            permissions.add(PosixFilePermission.OWNER_WRITE)
            permissions.add(PosixFilePermission.OWNER_EXECUTE)
        } else if (mode and 0x49 != 0) {
            permissions.add(PosixFilePermission.OWNER_EXECUTE)
        }
        Files.setPosixFilePermissions(path, permissions)
    }

    internal fun deleteTree(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(
                directory: Path,
                attributes: BasicFileAttributes,
            ): FileVisitResult {
                if (supportsPosixFilePermissions()) {
                    val permissions = Files.getPosixFilePermissions(
                        directory,
                        LinkOption.NOFOLLOW_LINKS,
                    )
                    permissions.add(PosixFilePermission.OWNER_READ)
                    permissions.add(PosixFilePermission.OWNER_WRITE)
                    permissions.add(PosixFilePermission.OWNER_EXECUTE)
                    Files.setPosixFilePermissions(directory, permissions)
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(directory: Path, error: IOException?): FileVisitResult {
                if (error != null) throw error
                Files.delete(directory)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private const val ROOTFS_DISTRIBUTION_MARKER = "rootfs-distribution"
    private const val MAX_EXTRACTION_ERRORS = 100
    private const val MAX_SYMLINK_DEPTH = 40
}
