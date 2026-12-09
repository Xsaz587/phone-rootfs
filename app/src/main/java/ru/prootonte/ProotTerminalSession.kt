package ru.prootonte

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.Closeable
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class ProotTerminalSession private constructor(private val process: Process) : Closeable {
    private val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val output = Channel<String>(Channel.UNLIMITED)
    private val commandMutex = Mutex()
    private val input = process.outputStream.bufferedWriter(StandardCharsets.UTF_8)
    private val closed = AtomicBoolean(false)

    val isAlive: Boolean
        get() = process.isAlive

    init {
        readerScope.launch {
            var readError: IOException? = null
            try {
                process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        output.send(line)
                    }
                }
            } catch (error: IOException) {
                if (!closed.get()) {
                    readError = error
                    Log.e(TAG, "Failed to read Linux shell output", error)
                }
            } finally {
                output.close(readError)
            }
        }
    }

    suspend fun execute(command: String, onOutput: suspend (String) -> Unit): Int =
        commandMutex.withLock {
            check(process.isAlive) { "Linux shell завершился; повторите команду" }
            val marker = "__PROOT_EXIT_${UUID.randomUUID()}__"
            input.write(command)
            input.newLine()
            input.write("printf '\\n$marker:%s\\n' \"\$?\"")
            input.newLine()
            input.flush()

            while (true) {
                val received = output.receiveCatching()
                val line = received.getOrNull() ?: run {
                    val cause = received.exceptionOrNull()
                    if (cause is IOException) throw cause
                    throw IOException("Linux shell закрыл вывод", cause)
                }
                if (line.startsWith("$marker:")) {
                    return@withLock line.substringAfter(':').toIntOrNull()
                        ?: throw IOException("Не удалось прочитать код завершения команды")
                }
                onOutput(line)
            }
            throw IOException("Linux shell не вернул код завершения")
        }

    override fun close() {
            if (!closed.compareAndSet(false, true)) return
        readerScope.cancel()
        output.close()
        if (process.isAlive) process.destroy()
        if (process.isAlive) process.destroyForcibly()
    }

    companion object {
        private const val TAG = "ProotTerminalSession"

        fun start(
            filesDir: java.io.File,
            nativeLibraryDir: String,
            resourceLimits: ContainerResourceLimits = ContainerResourceLimits(),
        ): ProotTerminalSession =
            ProotTerminalSession(
                ProotRunner.start(
                    filesDir,
                    nativeLibraryDir,
                    resourceLimits = resourceLimits,
                ),
            )
    }
}
