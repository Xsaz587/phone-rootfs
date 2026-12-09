package ru.prootonte

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.Comparator
import java.util.EnumSet
import java.util.zip.GZIPInputStream

internal object DebianRootfsInstaller {
    private const val REGISTRY = "https://registry-1.docker.io/v2/library/debian"
    private const val MANIFEST_ACCEPT =
        "application/vnd.oci.image.index.v1+json, application/vnd.oci.image.manifest.v1+json, " +
            "application/vnd.docker.distribution.manifest.list.v2+json, " +
            "application/vnd.docker.distribution.manifest.v2+json"

    suspend fun install(
        filesDir: File,
        onProgress: (InstallProgress) -> Unit,
    ) = withContext(Dispatchers.IO) {
        if (RootfsInstaller.installedDistribution(filesDir) == "debian") return@withContext

        val workDir = File(filesDir, "debian-rootfs-install")
        check(workDir.isDirectory || workDir.mkdirs()) { "Не удалось создать каталог установки Debian" }
        val staging = File(filesDir, "linux-rootfs.staging")
        val token = fetchToken()
        val rootManifest = fetchManifest("bookworm", token)
        val rootJson = JSONObject(rootManifest.body)
        val selectedManifest = selectArm64Manifest(rootJson)
        val manifest = if (selectedManifest == null) {
            rootJson
        } else {
            fetchManifest(selectedManifest, token).let { JSONObject(it.body) }
        }
        val manifestId = selectedManifest ?: rootManifest.digest
        val layers = manifest.getJSONArray("layers")
        val stateFile = File(workDir, "applied-layers")
        val previousId = File(workDir, "manifest-id").takeIf { it.isFile }?.readText()
        if (previousId != manifestId) {
            RootfsInstaller.deleteTree(staging.toPath())
            stateFile.delete()
            File(workDir, "manifest-id").writeText(manifestId)
        }
        Files.createDirectories(staging.toPath())
        var appliedLayers = stateFile.readText().toIntOrNull()?.coerceIn(0, layers.length()) ?: 0
        val totalBytes = (0 until layers.length())
            .sumOf { layers.getJSONObject(it).optLong("size").coerceAtLeast(0) }
            .coerceAtLeast(1)
        var completedBytes = (0 until appliedLayers)
            .sumOf { layers.getJSONObject(it).optLong("size").coerceAtLeast(0) }

        for (index in appliedLayers until layers.length()) {
            val layer = layers.getJSONObject(index)
            val digest = layer.getString("digest")
            val blob = File(workDir, digest.substringAfter(':') + ".blob")
            onProgress(InstallProgress("Загрузка Debian: слой ${index + 1}/${layers.length()}"))
            downloadBlob(digest, token, blob, onProgress = { received, expected ->
                val percent = ((completedBytes + received) * 100 / totalBytes)
                    .toInt().coerceIn(0, 99)
                onProgress(
                    InstallProgress(
                        "Загрузка Debian: слой ${index + 1}/${layers.length()}",
                        percent,
                    ),
                )
            })
            onProgress(InstallProgress("Распаковка Debian: слой ${index + 1}/${layers.length()}"))
            applyLayer(blob, staging.toPath(), layer.optString("mediaType"))
            completedBytes += layer.optLong("size").coerceAtLeast(0)
            appliedLayers = index + 1
            stateFile.writeText(appliedLayers.toString())
        }

        check(File(staging, "etc/os-release").isFile) {
            "Образ Debian не содержит корректную файловую систему"
        }
        RootfsInstaller.installPreparedRootfs(filesDir, staging, "debian")
        RootfsInstaller.deleteTree(workDir.toPath())
        onProgress(InstallProgress("Debian установлена", 100))
    }

    private data class ManifestResponse(val body: String, val digest: String)

    private fun fetchToken(): String {
        val url =
            "https://auth.docker.io/token?service=registry.docker.io&scope=repository%3Alibrary%2Fdebian%3Apull"
        val json = JSONObject(readResponse(URL(url).openConnection() as HttpURLConnection))
        return json.getString("token")
    }

    private fun fetchManifest(reference: String, token: String): ManifestResponse {
        val connection = (URL("$REGISTRY/manifests/$reference").openConnection() as HttpURLConnection)
            .apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Accept", MANIFEST_ACCEPT)
            }
        try {
            val body = readResponse(connection)
            val calculatedDigest = "sha256:${sha256(body.toByteArray(StandardCharsets.UTF_8))}"
            val digest = connection.getHeaderField("Docker-Content-Digest")
                ?: calculatedDigest
            check(digest == calculatedDigest) {
                "Контрольная сумма манифеста Debian не совпала"
            }
            return ManifestResponse(body, digest)
        } finally {
            connection.disconnect()
        }
    }

    private fun selectArm64Manifest(index: JSONObject): String? {
        val manifests = index.optJSONArray("manifests") ?: return null
        for (i in 0 until manifests.length()) {
            val descriptor = manifests.getJSONObject(i)
            val platform = descriptor.optJSONObject("platform") ?: continue
            if (platform.optString("os") == "linux" &&
                platform.optString("architecture") == "arm64"
            ) {
                return descriptor.getString("digest")
            }
        }
        throw IOException("В образе Debian нет варианта для Linux ARM64")
    }

    private fun downloadBlob(
        digest: String,
        token: String,
        destination: File,
        onProgress: (Long, Long) -> Unit,
        allowRestart: Boolean = true,
    ) {
        val expectedHash = digest.substringAfter(':')
        if (destination.isFile && sha256(destination) == expectedHash) return
        val partial = File(destination.parentFile, "${destination.name}.part")
        val connection = (URL("$REGISTRY/blobs/$digest").openConnection() as HttpURLConnection)
            .apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("Authorization", "Bearer $token")
            }
        try {
            val offset = partial.length()
            if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
            val response = connection.responseCode
            if (response == 416 && offset > 0) {
                if (sha256(partial) == expectedHash) {
                    if (destination.exists()) destination.delete()
                    check(partial.renameTo(destination)) { "Не удалось сохранить слой Debian" }
                    return
                }
                partial.delete()
                if (allowRestart) {
                    downloadBlob(digest, token, destination, onProgress, allowRestart = false)
                    return
                }
                throw IOException("Незавершённый слой Debian повреждён; повторите загрузку")
            }
            check(response in 200..299) { "Не удалось скачать слой Debian: HTTP $response" }
            val append = offset > 0 && response == HttpURLConnection.HTTP_PARTIAL
            if (append) {
                val rangeStart = connection.getHeaderField("Content-Range")
                    ?.substringAfter(' ')
                    ?.substringBefore('-')
                    ?.toLongOrNull()
                check(rangeStart == offset) { "Сервер вернул неверный диапазон слоя Debian" }
            }
            val start = if (append) offset else 0L
            val expectedSize = connection.getHeaderField("Content-Range")
                ?.substringAfter('/')
                ?.toLongOrNull()
                ?: connection.contentLengthLong.takeIf { it >= 0 }?.plus(start)
                ?: -1L
            if (expectedSize > 0) {
                checkAvailableSpace(partial.parentFile, (expectedSize - start).coerceAtLeast(0))
            }
            val digestBuilder = MessageDigest.getInstance("SHA-256")
            if (append) updateDigest(partial, digestBuilder)
            var received = start
            BufferedInputStream(connection.inputStream).use { input ->
                FileOutputStream(partial, append).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        checkAvailableSpace(partial.parentFile, count.toLong())
                        output.write(buffer, 0, count)
                        digestBuilder.update(buffer, 0, count)
                        received += count
                        onProgress(received, expectedSize)
                    }
                    output.fd.sync()
                }
            }
            check(expectedSize < 0 || received == expectedSize) {
                "Загрузка слоя Debian завершилась не полностью"
            }
            if (digestBuilder.digest().toHex() != expectedHash) {
                partial.delete()
                if (allowRestart) {
                    downloadBlob(digest, token, destination, onProgress, allowRestart = false)
                    return
                }
                throw IOException("Контрольная сумма слоя Debian не совпала: $digest")
            }
            if (destination.exists()) destination.delete()
            check(partial.renameTo(destination)) { "Не удалось сохранить слой Debian" }
        } finally {
            connection.disconnect()
        }
    }

    internal fun applyLayer(archive: File, root: Path, mediaType: String) {
        Files.createDirectories(root)
        val directoryModes = mutableListOf<Pair<Path, Int>>()
        val hardLinks = mutableListOf<Pair<Path, Path>>()
        val symbolicLinks = linkedMapOf<Path, String>()
        FileInputStream(archive).use { raw ->
            val buffered = BufferedInputStream(raw)
            buffered.mark(2)
            val first = buffered.read()
            val second = buffered.read()
            buffered.reset()
            val input = if (mediaType.contains("gzip") || (first == 0x1f && second == 0x8b)) {
                GZIPInputStream(buffered)
            } else {
                buffered
            }
            TarArchiveInputStream(input, Charsets.UTF_8.name()).use { tar ->
                while (true) {
                    val entry = tar.nextTarEntry ?: break
                    val outputPath = resolveEntryPath(root, entry.name)
                    if (outputPath == root && !entry.isDirectory) {
                        throw IOException("Недопустимый корневой элемент слоя Debian: ${entry.name}")
                    }
                    val name = outputPath.fileName?.toString().orEmpty()
                    if (name.startsWith(".wh.")) {
                        if (name == ".wh..wh..opq") clearDirectory(outputPath.parent)
                        else deletePath(outputPath.resolveSibling(name.removePrefix(".wh.")))
                        continue
                    }
                    when {
                        entry.isDirectory -> {
                            if (Files.exists(outputPath, LinkOption.NOFOLLOW_LINKS) &&
                                (Files.isSymbolicLink(outputPath) ||
                                    !Files.isDirectory(outputPath, LinkOption.NOFOLLOW_LINKS))
                            ) {
                                deletePath(outputPath)
                            }
                            Files.createDirectories(outputPath)
                            directoryModes += outputPath to entry.mode
                        }
                        entry.isSymbolicLink -> {
                            symbolicLinks.remove(outputPath)
                            symbolicLinks[outputPath] = entry.linkName
                        }
                        entry.isLink -> {
                            hardLinks += outputPath to resolveEntryPath(root, entry.linkName)
                        }
                        entry.isFile -> {
                            check(tar.canReadEntryData(entry)) {
                                "Формат файла слоя Debian не поддерживается: ${entry.name}"
                            }
                            Files.createDirectories(outputPath.parent)
                            if (Files.exists(outputPath, LinkOption.NOFOLLOW_LINKS) &&
                                (Files.isSymbolicLink(outputPath) ||
                                    Files.isDirectory(outputPath, LinkOption.NOFOLLOW_LINKS))
                            ) {
                                deletePath(outputPath)
                            }
                            FileOutputStream(outputPath.toFile()).use { output ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                while (true) {
                                    val count = tar.read(buffer)
                                    if (count < 0) break
                                    checkAvailableSpace(outputPath.parent.toFile(), count.toLong())
                                    output.write(buffer, 0, count)
                                }
                            }
                            applyMode(outputPath, entry.mode, directory = false)
                        }
                    }
                }
            }
        }
        directoryModes.sortedByDescending { it.first.nameCount }
            .forEach { (path, mode) -> applyMode(path, mode, directory = true) }

        var pendingHardLinks = hardLinks
        while (pendingHardLinks.isNotEmpty()) {
            var linkedCount = 0
            val remaining = mutableListOf<Pair<Path, Path>>()
            pendingHardLinks.forEach { (link, target) ->
                if (!Files.isRegularFile(target)) {
                    remaining += link to target
                } else {
                    Files.createDirectories(link.parent)
                    deletePath(link)
                    try {
                        Files.createLink(link, target)
                    } catch (linkError: Exception) {
                        try {
                            RootfsInstaller.copyHardLink(target, link)
                        } catch (copyError: Exception) {
                            copyError.addSuppressed(linkError)
                            throw copyError
                        }
                    }
                    linkedCount++
                }
            }
            if (linkedCount == 0) {
                val unresolved = remaining.first()
                throw IOException(
                    "Не найдена цель hard link слоя Debian: ${unresolved.second}",
                )
            }
            pendingHardLinks = remaining
        }
        symbolicLinks.forEach { (link, target) ->
            Files.createDirectories(link.parent)
            deletePath(link)
            Files.createSymbolicLink(link, Paths.get(target))
        }
    }

    private fun resolveEntryPath(root: Path, name: String): Path {
        return RootfsInstaller.resolveEntryPath(root, name)
    }

    private fun deletePath(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isDirectory(path) && !Files.isSymbolicLink(path)) {
            RootfsInstaller.deleteTree(path)
        } else {
            Files.deleteIfExists(path)
        }
    }

    private fun clearDirectory(path: Path?) {
        if (path == null || !Files.isDirectory(path)) return
        Files.list(path).use { children -> children.forEach(::deletePath) }
    }

    private fun applyMode(path: Path, mode: Int, directory: Boolean) {
        if (!RootfsInstaller.supportsPosixFilePermissions()) return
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
        modes.forEach { (bit, permission) -> if (mode and bit != 0) permissions += permission }
        if (directory) {
            permissions += PosixFilePermission.OWNER_READ
            permissions += PosixFilePermission.OWNER_WRITE
            permissions += PosixFilePermission.OWNER_EXECUTE
        } else if (mode and 0x49 != 0) {
            permissions += PosixFilePermission.OWNER_EXECUTE
        }
        Files.setPosixFilePermissions(path, permissions)
    }

    private fun readResponse(connection: HttpURLConnection): String {
        connection.connectTimeout = 20_000
        connection.readTimeout = 60_000
        try {
            val response = connection.responseCode
            check(response in 200..299) { "Сервер образов Debian ответил HTTP $response" }
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun checkAvailableSpace(directory: File?, requiredBytes: Long) {
        if (directory != null && requiredBytes > 0 && directory.usableSpace < requiredBytes) {
            throw IOException("Недостаточно свободного места для установки Debian")
        }
    }

    private fun sha256(file: File): String =
        FileInputStream(file).use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
            digest.digest().toHex()
        }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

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

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun MessageDigest.toHex(): String = digest().toHex()
}
