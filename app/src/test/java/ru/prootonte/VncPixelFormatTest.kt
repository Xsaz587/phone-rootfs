package ru.prootonte

import org.junit.Assert.assertEquals
import org.junit.Test

class VncPixelFormatTest {
    @Test
    fun decodesLittleEndianBgrxAsOpaqueArgb() {
        val pixel = byteArrayOf(0x33, 0x22, 0x11, 0x00)

        assertEquals(0xff112233.toInt(), decodeVncPixel(pixel, 0))
    }

    @Test
    fun preservesBlackAsOpaquePixel() {
        val pixel = byteArrayOf(0x00, 0x00, 0x00, 0x00)

        assertEquals(0xff000000.toInt(), decodeVncPixel(pixel, 0))
    }
}
