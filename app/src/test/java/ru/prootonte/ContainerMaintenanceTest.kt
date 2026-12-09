package ru.prootonte

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ContainerMaintenanceTest {
    @Test
    fun occupiedBytesExcludesSharedStorageMount() = runBlocking {
        val filesDir = Files.createTempDirectory("container-size-test").toFile()
        try {
            val rootfs = File(filesDir, "linux-rootfs")
            File(rootfs, "usr").mkdirs()
            File(rootfs, "usr/app-data").writeBytes(ByteArray(12))
            File(rootfs, "sdcard").mkdirs()
            File(rootfs, "sdcard/user-data").writeBytes(ByteArray(128))

            assertEquals(12L, ContainerMaintenance.occupiedBytes(filesDir))
        } finally {
            filesDir.deleteRecursively()
        }
    }
}
