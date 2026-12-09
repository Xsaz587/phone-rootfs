package ru.prootonte

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.util.EnumSet
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

object ContainerMaintenance {
    suspend fun backup(context: Context, filesDir: File, destination: Uri) = withContext(Dispatchers.IO) {
        val rootfs = RootfsInstaller.rootfsDirectory(filesDir)
        check(RootfsInstaller.isInstalled(filesDir)) { "Контейнер Linux не установлен" }
        val output = context.contentResolver.openOutputStream(destination, "w")
            ?: throw IOException("Не удалось открыть выбранное место для резервной копии")
        TarArchiveOutputStream(
            GZIPOutputStream(BufferedOutputStream(output)),
        ).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            addTreeToArchive(rootfs, rootfs, tar)
            tar.finish()
        }
    }

    suspend fun restore(context: Context, filesDir: File, source: Uri) = withContext(Dispatchers.IO) {
        val staging = File(filesDir, "linux-rootfs.restore")
        deleteTree(staging.toPath())
        Files.createDirectories(staging.toPath())
        try {
            val directoryModes = mutableListOf<Pair<Path, Int>>()
            val extractedPaths = mutableSetOf<Path>()
            val input = context.contentResolver.openInputStream(source)
                ?: throw IOException("Не удалось открыть резервную копию")
            TarArchiveInputStream(
                GZIPInputStream(BufferedInputStream(input)),
                Charsets.UTF_8.name(),
            ).use { tar ->
                while (true) {
                    val entry = tar.nextTarEntry ?: break
                    val target = resolveArchivePath(staging.toPath(), entry.name)
                    ensureNoSymlinkParents(staging.toPath(), target.parent)
                    if (!extractedPaths.add(target)) {
                        throw IOException("Архив содержит повторный путь: ${entry.name}")
                    }
                    when {
                        entry.isDirectory -> {
                            Files.createDirectories(target)
                            directoryModes += target to entry.mode
                        }
                        entry.isSymbolicLink -> createSafeSymlink(staging.toPath(), target, entry.linkName)
                        entry.isLink -> throw IOException("Резервная копия содержит неподдерживаемую жёсткую ссылку")
                        entry.isFile -> {
                            Files.createDirectories(target.parent)
                            Files.newOutputStream(target).use { tar.copyTo(it) }
                            applyMode(target, entry.mode)
                        }
                        else -> throw IOException("Тип записи архива не поддерживается: ${entry.name}")
                    }
                }
            }
            directoryModes.asReversed().forEach { (path, mode) -> applyMode(path, mode) }
            check(File(staging, "etc/os-release").isFile) {
                "Архив не содержит корректную файловую систему Linux"
            }
            replaceRootfs(filesDir, staging)
        } catch (error: Exception) {
            try {
                deleteTree(staging.toPath())
            } catch (cleanupError: Exception) {
                error.addSuppressed(cleanupError)
            }
            throw error
        }
    }

    suspend fun occupiedBytes(filesDir: File): Long = withContext(Dispatchers.IO) {
        val root = RootfsInstaller.rootfsDirectory(filesDir).toPath()
        if (!Files.exists(root)) return@withContext 0L
        val sharedStorage = root.resolve("sdcard").normalize()
        var total = 0L
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(
                directory: Path,
                attributes: BasicFileAttributes,
            ): FileVisitResult =
                if (directory.normalize() == sharedStorage) {
                    FileVisitResult.SKIP_SUBTREE
                } else {
                    FileVisitResult.CONTINUE
                }

            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                if (file.normalize() != sharedStorage) total += attributes.size()
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, error: IOException): FileVisitResult {
                if (file.normalize() == sharedStorage) return FileVisitResult.CONTINUE
                throw error
            }
        })
        total
    }

    suspend fun reset(filesDir: File) = withContext(Dispatchers.IO) {
        listOf(
            "linux-rootfs",
            "linux-rootfs.staging",
            "linux-rootfs.backup",
            "linux-rootfs.restore",
            "linux-rootfs.restore-previous",
            "rootfs-distribution",
            "debian-rootfs-install",
            "rootfs-bootstrap-v2.ubuntu.complete",
            "rootfs-bootstrap-v2.debian.complete",
            "ubuntu-base-24.04.5-base-arm64.tar.gz.part",
            "debian-rootfs.tar.gz.part",
            "proot-tmp",
        ).forEach { name ->
            val target = File(filesDir, name)
            if (target.exists()) deleteTree(target.toPath())
        }
    }

    private fun addTreeToArchive(root: File, file: File, tar: TarArchiveOutputStream) {
        val relative = root.toPath().relativize(file.toPath()).toString()
            .replace(File.separatorChar, '/')
        val entryName = if (relative.isEmpty()) "linux-rootfs/" else "linux-rootfs/$relative"
        val entry = if (Files.isSymbolicLink(file.toPath())) {
            TarArchiveEntry(entryName, org.apache.commons.compress.archivers.tar.TarConstants.LF_SYMLINK)
                .apply { linkName = Files.readSymbolicLink(file.toPath()).toString() }
        } else {
            TarArchiveEntry(file, entryName)
        }
        tar.putArchiveEntry(entry)
        if (file.isFile && !Files.isSymbolicLink(file.toPath())) {
            file.inputStream().use { it.copyTo(tar) }
        }
        tar.closeArchiveEntry()
        if (file.isDirectory && !Files.isSymbolicLink(file.toPath())) {
            file.listFiles()?.sortedBy(File::getName)?.forEach { child ->
                addTreeToArchive(root, child, tar)
            } ?: throw IOException("Не удалось прочитать каталог контейнера: ${file.absolutePath}")
        }
    }

    private fun resolveArchivePath(root: Path, name: String): Path {
        val normalizedName = name.replace('\\', '/')
        if (!normalizedName.startsWith(ARCHIVE_ROOT)) {
            throw IOException("Архив не является резервной копией контейнера")
        }
        val relative = normalizedName.removePrefix(ARCHIVE_ROOT).trimEnd('/')
        if (relative.isEmpty()) return root
        val relativePath = Paths.get(relative)
        if (relativePath.isAbsolute || relativePath.any { it.toString() == ".." }) {
            throw IOException("Недопустимый путь в архиве: $name")
        }
        val resolved = root.resolve(relativePath).normalize()
        if (!resolved.startsWith(root)) throw IOException("Путь архива выходит за каталог контейнера")
        return resolved
    }

    private fun ensureNoSymlinkParents(root: Path, parent: Path?) {
        var current = parent ?: return
        while (current.startsWith(root) && current != root) {
            if (Files.isSymbolicLink(current)) {
                throw IOException("Архив пытается записать данные через символическую ссылку")
            }
            current = current.parent ?: break
        }
    }

    private fun createSafeSymlink(root: Path, link: Path, linkName: String) {
        val linkTarget = Paths.get(linkName)
        val resolvedTarget = if (linkTarget.isAbsolute) {
            root.resolve(linkTarget.toString().removePrefix("/")).normalize()
        } else {
            link.parent.resolve(linkTarget).normalize()
        }
        if (!resolvedTarget.startsWith(root)) {
            throw IOException("Символическая ссылка в архиве выходит за каталог контейнера")
        }
        Files.createDirectories(link.parent)
        Files.createSymbolicLink(link, linkTarget)
    }

    private fun applyMode(path: Path, mode: Int) {
        if (!RootfsInstaller.supportsPosixFilePermissions()) return
        val permissions = EnumSet.noneOf(PosixFilePermission::class.java)
        if (mode and 0x100 != 0) permissions += PosixFilePermission.OWNER_READ
        if (mode and 0x80 != 0) permissions += PosixFilePermission.OWNER_WRITE
        if (mode and 0x40 != 0) permissions += PosixFilePermission.OWNER_EXECUTE
        if (mode and 0x20 != 0) permissions += PosixFilePermission.GROUP_READ
        if (mode and 0x10 != 0) permissions += PosixFilePermission.GROUP_WRITE
        if (mode and 0x08 != 0) permissions += PosixFilePermission.GROUP_EXECUTE
        if (mode and 0x04 != 0) permissions += PosixFilePermission.OTHERS_READ
        if (mode and 0x02 != 0) permissions += PosixFilePermission.OTHERS_WRITE
        if (mode and 0x01 != 0) permissions += PosixFilePermission.OTHERS_EXECUTE
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            permissions += PosixFilePermission.OWNER_READ
            permissions += PosixFilePermission.OWNER_WRITE
            permissions += PosixFilePermission.OWNER_EXECUTE
        } else if (mode and 0x49 != 0) {
            permissions += PosixFilePermission.OWNER_EXECUTE
        }
        Files.setPosixFilePermissions(path, permissions)
    }

    private fun replaceRootfs(filesDir: File, staging: File) {
        val rootfs = RootfsInstaller.rootfsDirectory(filesDir)
        val previous = File(filesDir, "linux-rootfs.restore-previous")
        deleteTree(previous.toPath())
        if (rootfs.exists()) {
            Files.move(rootfs.toPath(), previous.toPath(), ATOMIC_MOVE)
        }
        try {
            Files.move(staging.toPath(), rootfs.toPath(), ATOMIC_MOVE)
            val distroId = File(rootfs, "etc/os-release").useLines { lines ->
                lines.firstOrNull { it.startsWith("ID=") }?.substringAfter('=')?.trim('"')
            } ?: throw IOException("Не удалось определить дистрибутив в резервной копии")
            if (distroId !in setOf("ubuntu", "debian")) {
                throw IOException("Резервная копия содержит неподдерживаемый дистрибутив: $distroId")
            }
            File(filesDir, "rootfs-distribution").writeText("$distroId\n")
            File(filesDir, "rootfs-bootstrap-v2.ubuntu.complete").delete()
            File(filesDir, "rootfs-bootstrap-v2.debian.complete").delete()
        } catch (error: Exception) {
            try {
                deleteTree(rootfs.toPath())
            } catch (cleanupError: Exception) {
                error.addSuppressed(cleanupError)
            }
            if (previous.exists()) {
                try {
                    Files.move(previous.toPath(), rootfs.toPath(), ATOMIC_MOVE)
                } catch (restoreError: Exception) {
                    error.addSuppressed(restoreError)
                }
            }
            throw error
        }
        deleteTree(previous.toPath())
    }

    private fun deleteTree(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(
                dir: Path,
                attributes: BasicFileAttributes,
            ): FileVisitResult {
                if (RootfsInstaller.supportsPosixFilePermissions()) {
                    val permissions = Files.getPosixFilePermissions(dir, LinkOption.NOFOLLOW_LINKS)
                    permissions.add(PosixFilePermission.OWNER_READ)
                    permissions.add(PosixFilePermission.OWNER_WRITE)
                    permissions.add(PosixFilePermission.OWNER_EXECUTE)
                    Files.setPosixFilePermissions(dir, permissions)
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
                if (error != null) throw error
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private const val ARCHIVE_ROOT = "linux-rootfs/"
}
