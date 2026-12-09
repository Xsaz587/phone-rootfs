package ru.prootonte

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

class PcmAudioReceiver : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var clientSocket: Socket? = null

    fun start() {
        scope.launch {
            try {
                ServerSocket().use { server ->
                    server.reuseAddress = true
                    server.bind(
                        InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT),
                    )
                    serverSocket = server
                    while (scope.isActive) {
                        server.accept().use { client ->
                            clientSocket = client
                            try {
                                play(client)
                            } catch (error: IOException) {
                                if (scope.isActive) {
                                    Log.w(TAG, "PCM audio client disconnected", error)
                                }
                            } finally {
                                clientSocket = null
                            }
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: IOException) {
                if (scope.isActive) Log.e(TAG, "Local audio receiver stopped", error)
            } finally {
                serverSocket = null
            }
        }
    }

    private fun play(client: Socket) {
        val minimumBufferSize = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        check(minimumBufferSize > 0) { "Android не поддерживает поток PCM" }

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minimumBufferSize, BUFFER_SIZE))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        try {
            track.play()
            client.getInputStream().use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (scope.isActive) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    var written = 0
                    while (written < count) {
                        val result = track.write(
                            buffer,
                            written,
                            count - written,
                            AudioTrack.WRITE_BLOCKING,
                        )
                        if (result < 0) {
                            throw IOException("AudioTrack завершился с кодом $result")
                        }
                        written += result
                    }
                }
            }
        } finally {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.stop()
            track.release()
        }
    }

    override fun close() {
        scope.cancel()
        try {
            clientSocket?.close()
        } catch (error: IOException) {
            Log.w(TAG, "Failed to close PCM audio client", error)
        }
        try {
            serverSocket?.close()
        } catch (error: IOException) {
            Log.w(TAG, "Failed to close PCM audio socket", error)
        }
    }

    companion object {
        private const val TAG = "PcmAudioReceiver"
        private const val PORT = 4714
        private const val SAMPLE_RATE = 44_100
        private const val BUFFER_SIZE = 8_192
    }
}
