package ru.prootonte

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.zip.GZIPOutputStream

class RootfsInstallerTest {
    @Test
    fun appliesDebianLayerWhiteoutsAndOpaqueDirectories() {
        val temp = Files.createTempDirectory("debian-layer-test")
        val root = temp.resolve("root")
        val lowerLayer = temp.resolve("lower.tar.gz").toFile()
        val upperLayer = temp.resolve("upper.tar.gz").toFile()
        try {
            writeLayer(
                lowerLayer,
                mapOf(
                    "etc/obsolete" to "remove me",
                    "var/cache/old" to "old cache",
                    "var/cache/keep" to "opaque replacement",
                ),
            )
            DebianRootfsInstaller.applyLayer(
                lowerLayer,
                root,
                "application/vnd.oci.image.layer.v1.tar+gzip",
            )
            writeLayer(
                upperLayer,
                mapOf(
                    "etc/.wh.obsolete" to "",
                    "var/cache/.wh..wh..opq" to "",
                    "var/cache/current" to "new cache",
                ),
            )
            DebianRootfsInstaller.applyLayer(
                upperLayer,
                root,
                "application/vnd.oci.image.layer.v1.tar+gzip",
            )

            assertFalse(Files.exists(root.resolve("etc/obsolete")))
            assertFalse(Files.exists(root.resolve("var/cache/old")))
            assertFalse(Files.exists(root.resolve("var/cache/keep")))
            assertEquals("new cache", String(Files.readAllBytes(root.resolve("var/cache/current"))))
        } finally {
            Files.walk(temp).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
    }

    @Test
    fun rejectsArchivePathTraversal() {
        val root = Files.createTempDirectory("rootfs-path-test")
        try {
            assertThrows(IOException::class.java) {
                RootfsInstaller.resolveEntryPath(root, "../outside")
            }
        } finally {
            Files.deleteIfExists(root)
        }
    }

    @Test
    fun extractsDirectoriesFilesHardLinksAndSymbolicLinks() {
        val temp = Files.createTempDirectory("rootfs-test")
        val archive = temp.resolve("rootfs.tar.gz").toFile()
        val root = temp.resolve("staging")
        try {
            writeTar(archive)
            val extractionError = try {
                RootfsInstaller.extractArchive(archive, root) { _, _ ->
                    throw IOException("hard link is unavailable")
                }
                null
            } catch (error: Exception) {
                error
            }

            val original = root.resolve("usr/bin/perl")
            val hardLink = root.resolve("usr/bin/perl5.38.2")
            val symbolicLink = root.resolve("usr/bin/perl-current")
            assertTrue(Files.isDirectory(root.resolve("usr/bin")))
            assertEquals("perl-binary", String(Files.readAllBytes(original)))
            assertEquals("perl-binary", String(Files.readAllBytes(hardLink)))
            if (Files.isSymbolicLink(symbolicLink)) {
                assertEquals("perl", Files.readSymbolicLink(symbolicLink).toString())
                assertEquals(null, extractionError)
            } else {
                assertTrue(System.getProperty("os.name").orEmpty().startsWith("Windows"))
                assertTrue(extractionError?.message?.contains("perl-current") == true)
            }
            assertEquals("данные", String(Files.readAllBytes(root.resolve("usr/share/данные.txt"))))
            assertEquals(
                "long-name",
                String(Files.readAllBytes(root.resolve("usr/share/${"x".repeat(120)}.txt"))),
            )

            if (Files.getFileStore(original).supportsFileAttributeView("posix")) {
                assertTrue(
                    Files.getPosixFilePermissions(hardLink)
                        .contains(PosixFilePermission.OWNER_READ),
                )
                assertTrue(
                    Files.getPosixFilePermissions(hardLink)
                        .contains(PosixFilePermission.OWNER_EXECUTE),
                )
            }
        } finally {
            Files.deleteIfExists(archive.toPath())
            Files.walk(temp).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
    }

    private fun writeTar(archive: File) {
        GZIPOutputStream(archive.outputStream()).use { gzip ->
            TarArchiveOutputStream(gzip).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)

                fun directory(name: String) {
                    val entry = TarArchiveEntry(name).apply {
                        mode = 0x1ed
                    }
                    tar.putArchiveEntry(entry)
                    tar.closeArchiveEntry()
                }

                fun file(name: String, data: ByteArray, mode: Int = 0x1a4) {
                    val entry = TarArchiveEntry(name).apply {
                        size = data.size.toLong()
                        this.mode = mode
                    }
                    tar.putArchiveEntry(entry)
                    tar.write(data)
                    tar.closeArchiveEntry()
                }

                directory("usr/")
                directory("usr/bin/")
                directory("usr/share/")

                val hardLink = TarArchiveEntry("usr/bin/perl5.38.2", TarConstants.LF_LINK).apply {
                    linkName = "usr/bin/perl"
                    mode = 0x1a4
                }
                tar.putArchiveEntry(hardLink)
                tar.closeArchiveEntry()
                file("usr/bin/perl", "perl-binary".toByteArray(), mode = 0x1ed)

                val symbolicLink = TarArchiveEntry(
                    "usr/bin/perl-current",
                    TarConstants.LF_SYMLINK,
                ).apply {
                    linkName = "perl"
                }
                tar.putArchiveEntry(symbolicLink)
                tar.closeArchiveEntry()
                file("usr/share/данные.txt", "данные".toByteArray())
                file("usr/share/${"x".repeat(120)}.txt", "long-name".toByteArray())
            }
        }
    }

    private fun writeLayer(archive: File, entries: Map<String, String>) {
        GZIPOutputStream(archive.outputStream()).use { gzip ->
            TarArchiveOutputStream(gzip).use { tar ->
                entries.forEach { (name, value) ->
                    val data = value.toByteArray()
                    val entry = TarArchiveEntry(name).apply {
                        size = data.size.toLong()
                        mode = 0x1a4
                    }
                    tar.putArchiveEntry(entry)
                    tar.write(data)
                    tar.closeArchiveEntry()
                }
            }
        }
    }
}
