package ru.prootonte

import android.graphics.Color
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.Channel
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.math.min

class VncClient(
    private val view: RemoteVncView,
    private val password: String,
) : Closeable {
    private val mutableStatus = MutableStateFlow("Отключено")
    val status: StateFlow<String> = mutableStatus
    private val mutableFrameWarning = MutableStateFlow<String?>(null)
    val frameWarning: StateFlow<String?> = mutableFrameWarning
    private var firstFrameDiagnosed = false

    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    private var closed = false

    @Volatile
    private var activeOutput: DataOutputStream? = null

    private val outputLock = Any()
    private val inputScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inputMessages = Channel<ClientInput>(Channel.UNLIMITED)

    init {
        inputScope.launch {
            for (message in inputMessages) {
                val output = activeOutput ?: continue
                try {
                    synchronized(outputLock) {
                        when (message) {
                            is ClientInput.Pointer -> {
                                output.writeByte(CLIENT_POINTER_EVENT)
                                output.writeByte(message.buttonMask)
                                output.writeShort(message.x)
                                output.writeShort(message.y)
                            }
                            is ClientInput.Key -> {
                                output.writeByte(CLIENT_KEY_EVENT)
                                output.writeByte(if (message.down) 1 else 0)
                                output.writeShort(0)
                                output.writeInt(message.keysym)
                            }
                        }
                        output.flush()
                    }
                } catch (error: IOException) {
                    Log.w(TAG, "Failed to send VNC input event", error)
                    mutableStatus.value = "Ошибка ввода: ${error.message ?: "соединение прервано"}"
                }
            }
        }
    }

    suspend fun connectAndReconnect() = withContext(Dispatchers.IO) {
        var retryDelay = INITIAL_RETRY_DELAY_MS
        while (currentCoroutineContext().isActive && !closed) {
            try {
                mutableStatus.value = "Подключение к localhost:5901"
                connectOnce()
                retryDelay = INITIAL_RETRY_DELAY_MS
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (closed || !currentCoroutineContext().isActive) break
                Log.w(TAG, "VNC connection interrupted", error)
                mutableStatus.value = "Переподключение: ${error.message ?: "соединение прервано"}"
                delay(retryDelay)
                retryDelay = (retryDelay * 2).coerceAtMost(MAX_RETRY_DELAY_MS)
            }
        }
        mutableStatus.value = "Отключено"
    }

    private suspend fun connectOnce() {
        val socket = Socket()
        activeSocket = socket
        try {
            firstFrameDiagnosed = false
            mutableFrameWarning.value = null
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress("127.0.0.1", VNC_PORT), CONNECT_TIMEOUT_MS)
            socket.soTimeout = READ_TIMEOUT_MS
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            performHandshake(input, output)
            activeOutput = output
            mutableStatus.value = "Подключено"
            while (currentCoroutineContext().isActive && !closed) {
                readServerMessage(input, output)
            }
        } finally {
            activeOutput = null
            activeSocket = null
            socket.close()
        }
    }

    private fun performHandshake(input: DataInputStream, output: DataOutputStream) {
        val serverVersion = ByteArray(PROTOCOL_VERSION_LENGTH)
        input.readFully(serverVersion)
        if (!serverVersion.toString(StandardCharsets.US_ASCII).matches(Regex("RFB 003\\.00[78]\\n"))) {
            throw IOException("Неподдерживаемая версия RFB")
        }
        output.write(PROTOCOL_VERSION)
        output.flush()

        val securityCount = input.readUnsignedByte()
        if (securityCount == 0) {
            throw IOException("VNC-сервер отклонил соединение: ${readReason(input)}")
        }
        val securityTypes = ByteArray(securityCount)
        input.readFully(securityTypes)
        val requiredSecurity = if (password.isEmpty()) SECURITY_NONE else SECURITY_VNC_AUTH
        if (requiredSecurity.toByte() !in securityTypes) {
            throw IOException(
                if (password.isEmpty()) "Сервер требует пароль VNC"
                else "Пароль задан, но сервер не предлагает VNC-аутентификацию",
            )
        }

        output.writeByte(requiredSecurity)
        output.flush()
        if (requiredSecurity == SECURITY_VNC_AUTH) {
            val challenge = ByteArray(VNC_CHALLENGE_LENGTH)
            input.readFully(challenge)
            output.write(encryptChallenge(challenge, password))
            output.flush()
        }

        val securityResult = input.readInt()
        if (securityResult != 0) {
            throw IOException(
                if (securityResult == 1) "Ошибка аутентификации VNC: ${readReason(input)}"
                else "Ошибка аутентификации VNC ($securityResult)",
            )
        }

        output.writeByte(CLIENT_INIT_SHARED)
        output.flush()
        val width = input.readUnsignedShort()
        val height = input.readUnsignedShort()
        validateDimensions(width, height)
        input.skipBytesFully(PIXEL_FORMAT_LENGTH)
        val nameLength = input.readInt().toLong() and UINT32_MASK
        if (nameLength > MAX_SERVER_NAME_BYTES) throw IOException("Имя сервера слишком длинное")
        input.skipBytesFully(nameLength.toInt())

        view.setFrameSize(width, height)
        sendPixelFormat(output)
        Log.i(TAG, "SetPixelFormat sent: 32bpp/depth24, little-endian, RGB shifts 16/8/0")
        sendEncodings(output)
        sendFramebufferRequest(output, width, height, incremental = false)
    }

    private fun readServerMessage(input: DataInputStream, output: DataOutputStream) {
        when (val messageType = input.readUnsignedByte()) {
            SERVER_FRAMEBUFFER_UPDATE -> {
                input.readUnsignedByte()
                val rectangleCount = input.readUnsignedShort()
                var resized = false
                var containsFramePixels = false
                var index = 0
                while (index < rectangleCount) {
                    val x = input.readUnsignedShort()
                    val y = input.readUnsignedShort()
                    val width = input.readUnsignedShort()
                    val height = input.readUnsignedShort()
                    val encoding = input.readInt()
                    when (encoding) {
                        ENCODING_RAW -> {
                            readRaw(input, x, y, width, height)
                            containsFramePixels = containsFramePixels || width > 0 && height > 0
                            index++
                        }
                        ENCODING_COPY_RECT -> {
                            val sourceX = input.readUnsignedShort()
                            val sourceY = input.readUnsignedShort()
                            view.copyRect(sourceX, sourceY, x, y, width, height)
                            containsFramePixels = containsFramePixels || width > 0 && height > 0
                            index++
                        }
                        ENCODING_HEXTILE -> {
                            readHextile(input, x, y, width, height)
                            containsFramePixels = containsFramePixels || width > 0 && height > 0
                            index++
                        }
                        ENCODING_DESKTOP_SIZE -> {
                            validateDimensions(width, height)
                            view.setFrameSize(width, height)
                            resized = true
                            index++
                        }
                        ENCODING_CURSOR -> {
                            readCursor(input, x, y, width, height)
                            index++
                        }
                        ENCODING_POINTER_POS -> {
                            view.setRemotePointer(x, y)
                            index++
                        }
                        ENCODING_LAST_RECT -> index = rectangleCount
                        else -> throw IOException("VNC encoding не поддерживается: $encoding")
                    }
                }
                view.redrawFrame()
                if (!firstFrameDiagnosed && containsFramePixels) {
                    val stats = view.frameStatistics()
                    val bytes = stats.totalPixels * Int.SIZE_BYTES
                    Log.i(
                        TAG,
                        "Первый полный кадр: ${stats.width}x${stats.height}, " +
                            "$bytes байт, средний RGB=${stats.averageRed}/${stats.averageGreen}/" +
                            "${stats.averageBlue}, не чёрных пикселей=" +
                            "${stats.nonBlackPixels}/${stats.totalPixels}",
                    )
                    mutableFrameWarning.value =
                        BLACK_FRAME_WARNING.takeIf { stats.nonBlackPixels == 0L }
                    firstFrameDiagnosed = true
                } else if (mutableFrameWarning.value != null && containsFramePixels) {
                    if (view.frameStatistics().nonBlackPixels > 0) {
                        Log.i(TAG, "VNC framebuffer теперь содержит цветные пиксели")
                        mutableFrameWarning.value = null
                    }
                }
                val width = view.frameWidth
                val height = view.frameHeight
                if (width > 0 && height > 0) {
                    sendFramebufferRequest(output, width, height, incremental = !resized)
                }
            }
            SERVER_SET_COLOR_MAP_ENTRIES -> {
                input.skipBytes(3)
                input.readUnsignedShort()
                val colors = input.readUnsignedShort()
                input.skipBytesFully(colors * COLOR_MAP_ENTRY_BYTES)
            }
            SERVER_BELL -> Unit
            SERVER_CUT_TEXT -> {
                input.skipBytes(3)
                val length = input.readInt().toLong() and UINT32_MASK
                if (length > MAX_SERVER_CUT_TEXT_BYTES) {
                    throw IOException("Текст из VNC-сервера слишком длинный")
                }
                input.skipBytesFully(length.toInt())
            }
            else -> throw IOException("Неизвестный тип сообщения VNC: $messageType")
        }
    }

    private fun readRaw(
        input: DataInputStream,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
    ) {
        if (width == 0 || height == 0) return
        validateRectangle(x, y, width, height)
        val rowBytes = ByteArray(width * BYTES_PER_PIXEL)
        val chunkHeight = min(RAW_ROWS_PER_CHUNK, height)
        val pixels = IntArray(width * chunkHeight)
        var row = 0
        while (row < height) {
            val rows = min(chunkHeight, height - row)
            for (chunkRow in 0 until rows) {
                input.readFully(rowBytes)
                val offset = chunkRow * width
                for (column in 0 until width) {
                    pixels[offset + column] = decodePixel(rowBytes, column * BYTES_PER_PIXEL)
                }
            }
            view.updateRect(x, y + row, width, rows, pixels)
            row += rows
        }
    }

    private fun readCursor(
        input: DataInputStream,
        hotspotX: Int,
        hotspotY: Int,
        width: Int,
        height: Int,
    ) {
        if (width == 0 || height == 0) {
            view.setRemoteCursor(null, 0, 0)
            return
        }
        if (width > MAX_CURSOR_DIMENSION || height > MAX_CURSOR_DIMENSION) {
            throw IOException("Размер курсора VNC слишком велик")
        }
        val pixels = readRawPixels(input, width, height)
        val maskStride = (width + 7) / 8
        val mask = ByteArray(maskStride * height)
        input.readFully(mask)
        val argb = IntArray(pixels.size)
        for (row in 0 until height) {
            for (column in 0 until width) {
                val visible = (
                    mask[row * maskStride + column / 8].toInt() and
                        (0x80 ushr (column % 8))
                    ) != 0
                argb[row * width + column] = if (visible) pixels[row * width + column] else 0
            }
        }
        view.setRemoteCursor(argb, width, height, hotspotX, hotspotY)
    }

    private fun readHextile(
        input: DataInputStream,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
    ) {
        if (width == 0 || height == 0) return
        validateRectangle(x, y, width, height)
        var background = Color.BLACK
        var foreground = Color.BLACK
        var tileY = 0
        while (tileY < height) {
            val tileHeight = min(HEXTILE_SIZE, height - tileY)
            var tileX = 0
            while (tileX < width) {
                val tileWidth = min(HEXTILE_SIZE, width - tileX)
                val subEncoding = input.readUnsignedByte()
                if (subEncoding and HEXTILE_RAW != 0) {
                    val pixels = readRawPixels(input, tileWidth, tileHeight)
                    view.updateRect(x + tileX, y + tileY, tileWidth, tileHeight, pixels)
                } else {
                    if (subEncoding and HEXTILE_BACKGROUND_SPECIFIED != 0) {
                        background = readPixel(input)
                    }
                    if (subEncoding and HEXTILE_FOREGROUND_SPECIFIED != 0) {
                        foreground = readPixel(input)
                    }
                    view.fillRect(x + tileX, y + tileY, tileWidth, tileHeight, background)
                    if (subEncoding and HEXTILE_ANY_SUBRECTS != 0) {
                        val subRectCount = input.readUnsignedByte()
                        repeat(subRectCount) {
                            val color = if (subEncoding and HEXTILE_SUBRECTS_COLOURED != 0) {
                                readPixel(input)
                            } else {
                                foreground
                            }
                            val xy = input.readUnsignedByte()
                            val wh = input.readUnsignedByte()
                            val subX = xy ushr 4
                            val subY = xy and 0x0f
                            val subWidth = (wh ushr 4) + 1
                            val subHeight = (wh and 0x0f) + 1
                            if (subX + subWidth > tileWidth || subY + subHeight > tileHeight) {
                                throw IOException("Неверный Hextile subrectangle")
                            }
                            view.fillRect(
                                x + tileX + subX,
                                y + tileY + subY,
                                subWidth,
                                subHeight,
                                color,
                            )
                        }
                    }
                }
                tileX += tileWidth
            }
            tileY += tileHeight
        }
    }

    private fun readRawPixels(input: DataInputStream, width: Int, height: Int): IntArray {
        val rowBytes = ByteArray(width * BYTES_PER_PIXEL)
        val pixels = IntArray(width * height)
        for (row in 0 until height) {
            input.readFully(rowBytes)
            for (column in 0 until width) {
                pixels[row * width + column] = decodePixel(rowBytes, column * BYTES_PER_PIXEL)
            }
        }
        return pixels
    }

    private fun readPixel(input: DataInputStream): Int {
        val blue = input.readUnsignedByte()
        val green = input.readUnsignedByte()
        val red = input.readUnsignedByte()
        input.readUnsignedByte()
        return opaqueArgb(red, green, blue)
    }

    private fun decodePixel(pixels: ByteArray, offset: Int): Int =
        decodeVncPixel(pixels, offset)

    private fun sendPixelFormat(output: DataOutputStream) {
        synchronized(outputLock) {
            output.writeByte(CLIENT_SET_PIXEL_FORMAT)
            output.writeByte(0)
            output.writeByte(0)
            output.writeByte(0)
            output.writeByte(BITS_PER_PIXEL)
            output.writeByte(COLOR_DEPTH)
            output.writeByte(0)
            output.writeByte(1)
            output.writeShort(COLOR_MAX)
            output.writeShort(COLOR_MAX)
            output.writeShort(COLOR_MAX)
            output.writeByte(16)
            output.writeByte(8)
            output.writeByte(0)
            output.writeByte(0)
            output.writeByte(0)
            output.writeByte(0)
            output.flush()
        }
    }

    private fun sendEncodings(output: DataOutputStream) {
        synchronized(outputLock) {
            output.writeByte(CLIENT_SET_ENCODINGS)
            output.writeByte(0)
            output.writeShort(ENCODINGS.size)
            ENCODINGS.forEach(output::writeInt)
            output.flush()
        }
    }

    private fun sendFramebufferRequest(
        output: DataOutputStream,
        width: Int,
        height: Int,
        incremental: Boolean,
    ) {
        synchronized(outputLock) {
            output.writeByte(CLIENT_FRAMEBUFFER_UPDATE_REQUEST)
            output.writeByte(if (incremental) 1 else 0)
            output.writeShort(0)
            output.writeShort(0)
            output.writeShort(width)
            output.writeShort(height)
            output.flush()
        }
    }

    fun sendPointerEvent(x: Int, y: Int, buttonMask: Int) {
        inputMessages.trySend(
            ClientInput.Pointer(
                x.coerceIn(0, MAX_FRAME_DIMENSION - 1),
                y.coerceIn(0, MAX_FRAME_DIMENSION - 1),
                buttonMask and 0xff,
            ),
        )
    }

    fun sendKeyEvent(keysym: Int, down: Boolean) {
        inputMessages.trySend(ClientInput.Key(keysym, down))
    }

    private fun readReason(input: DataInputStream): String {
        val length = input.readInt().toLong() and UINT32_MASK
        if (length > MAX_FAILURE_REASON_BYTES) throw IOException("Сообщение ошибки слишком длинное")
        val message = ByteArray(length.toInt())
        input.readFully(message)
        return message.toString(StandardCharsets.UTF_8)
    }

    private fun encryptChallenge(challenge: ByteArray, password: String): ByteArray {
        validatePassword(password)
        val key = ByteArray(8)
        password.toByteArray(StandardCharsets.US_ASCII).copyInto(key)
        key.indices.forEach { index ->
            val value = key[index].toInt() and 0xff
            key[index] = (
                ((value and 0x01) shl 7) or
                    ((value and 0x02) shl 5) or
                    ((value and 0x04) shl 3) or
                    ((value and 0x08) shl 1) or
                    ((value and 0x10) ushr 1) or
                    ((value and 0x20) ushr 3) or
                    ((value and 0x40) ushr 5) or
                    ((value and 0x80) ushr 7)
                ).toByte()
        }
        val cipher = Cipher.getInstance("DES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "DES"))
        return cipher.doFinal(challenge)
    }

    private fun validateDimensions(width: Int, height: Int) {
        if (width <= 0 || height <= 0 ||
            width > MAX_FRAME_DIMENSION || height > MAX_FRAME_DIMENSION ||
            width.toLong() * height > MAX_FRAME_PIXELS
        ) {
            throw IOException("Недопустимый размер VNC-экрана ${width}x$height")
        }
    }

    private fun validateRectangle(x: Int, y: Int, width: Int, height: Int) {
        val frameWidth = view.frameWidth
        val frameHeight = view.frameHeight
        if (x < 0 || y < 0 || x.toLong() + width > frameWidth ||
            y.toLong() + height > frameHeight
        ) {
            throw IOException("VNC прислал прямоугольник за границей экрана")
        }
    }

    override fun close() {
        closed = true
        activeOutput = null
        inputMessages.close()
        inputScope.cancel()
        try {
            activeSocket?.close()
        } catch (error: IOException) {
            Log.w(TAG, "Failed to close VNC socket", error)
        }
    }

    companion object {
        fun validatePassword(password: String) {
            if (password.isEmpty()) return
            require(password.length in MIN_VNC_PASSWORD_LENGTH..MAX_VNC_PASSWORD_BYTES) {
                "Пароль VNC должен содержать от 6 до 8 ASCII-символов"
            }
            require(password.all { it.code in 0x21..0x7e }) {
                "Пароль VNC должен содержать печатные ASCII-символы"
            }
        }

        private const val TAG = "VncClient"
        private const val VNC_PORT = 5901
        private const val BLACK_FRAME_WARNING = "Сервер передаёт чёрный кадр"
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val INITIAL_RETRY_DELAY_MS = 1_000L
        private const val MAX_RETRY_DELAY_MS = 30_000L
        private const val PROTOCOL_VERSION_LENGTH = 12
        private val PROTOCOL_VERSION = "RFB 003.008\n".toByteArray(StandardCharsets.US_ASCII)
        private const val SECURITY_NONE = 1
        private const val SECURITY_VNC_AUTH = 2
        private const val VNC_CHALLENGE_LENGTH = 16
        private const val CLIENT_INIT_SHARED = 1
        private const val PIXEL_FORMAT_LENGTH = 16
        private const val SERVER_FRAMEBUFFER_UPDATE = 0
        private const val SERVER_SET_COLOR_MAP_ENTRIES = 1
        private const val SERVER_BELL = 2
        private const val SERVER_CUT_TEXT = 3
        private const val CLIENT_SET_PIXEL_FORMAT = 0
        private const val CLIENT_SET_ENCODINGS = 2
        private const val CLIENT_FRAMEBUFFER_UPDATE_REQUEST = 3
        private const val CLIENT_KEY_EVENT = 4
        private const val CLIENT_POINTER_EVENT = 5
        private const val ENCODING_RAW = 0
        private const val ENCODING_COPY_RECT = 1
        private const val ENCODING_HEXTILE = 5
        private const val ENCODING_POINTER_POS = -232
        private const val ENCODING_CURSOR = -239
        private const val ENCODING_DESKTOP_SIZE = -223
        private const val ENCODING_LAST_RECT = -224
        private val ENCODINGS = intArrayOf(
            ENCODING_COPY_RECT,
            ENCODING_RAW,
            ENCODING_DESKTOP_SIZE,
            ENCODING_CURSOR,
            ENCODING_POINTER_POS,
            ENCODING_LAST_RECT,
        )
        private const val BITS_PER_PIXEL = 32
        private const val COLOR_DEPTH = 24
        private const val COLOR_MAX = 255
        private const val BYTES_PER_PIXEL = 4
        private const val COLOR_MAP_ENTRY_BYTES = 6
        private const val HEXTILE_SIZE = 16
        private const val HEXTILE_RAW = 1
        private const val HEXTILE_BACKGROUND_SPECIFIED = 2
        private const val HEXTILE_FOREGROUND_SPECIFIED = 4
        private const val HEXTILE_ANY_SUBRECTS = 8
        private const val HEXTILE_SUBRECTS_COLOURED = 16
        private const val RAW_ROWS_PER_CHUNK = 16
        private const val MAX_FRAME_DIMENSION = 8_192
        private const val MAX_FRAME_PIXELS = 16_000_000L
        private const val MAX_CURSOR_DIMENSION = 256
        private const val MAX_SERVER_NAME_BYTES = 1_048_576L
        private const val MAX_FAILURE_REASON_BYTES = 65_536L
        private const val MAX_SERVER_CUT_TEXT_BYTES = 1_048_576L
        private const val UINT32_MASK = 0xffff_ffffL
        private const val MIN_VNC_PASSWORD_LENGTH = 6
        private const val MAX_VNC_PASSWORD_BYTES = 8
    }

    private sealed interface ClientInput {
        data class Pointer(val x: Int, val y: Int, val buttonMask: Int) : ClientInput
        data class Key(val keysym: Int, val down: Boolean) : ClientInput
    }
}

private val RemoteVncView.frameWidth: Int
    get() = remoteWidth

private val RemoteVncView.frameHeight: Int
    get() = remoteHeight

internal fun decodeVncPixel(pixels: ByteArray, offset: Int): Int =
    opaqueArgb(
        pixels[offset + 2].toInt() and 0xff,
        pixels[offset + 1].toInt() and 0xff,
        pixels[offset].toInt() and 0xff,
    )

private fun opaqueArgb(red: Int, green: Int, blue: Int): Int =
    (0xff shl 24) or (red shl 16) or (green shl 8) or blue

private fun DataInputStream.skipBytesFully(count: Int) {
    var remaining = count
    while (remaining > 0) {
        val skipped = skipBytes(remaining)
        if (skipped > 0) {
            remaining -= skipped
        } else {
            if (read() < 0) throw EOFException("VNC-сервер преждевременно закрыл соединение")
            remaining--
        }
    }
}
