package io.github.weellio.x80

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProtocolTest {
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun videoCommands() {
        assertArrayEquals(hex("cc 5a 01 82 02 36 b7"), Protocol.VIDEO_START)
        assertArrayEquals(hex("cc 5a 01 82 02 37 b6"), Protocol.VIDEO_STOP)
    }

    @Test
    fun idleFrame() {
        assertArrayEquals(
            hex("66 14 80 80 80 80 00 02 00 00 80 80 80 80 00 00 00 00 02 99"),
            Protocol.controlFrame(0x80, 0x80, 0x80, 0x80, 0)
        )
    }

    @Test
    fun flagsAndHeadless() {
        assertArrayEquals(
            hex("66 14 80 80 80 80 01 02 00 00 80 80 80 80 00 00 00 00 03 99"),
            Protocol.controlFrame(0x80, 0x80, 0x80, 0x80, Protocol.FLAG_TAKEOFF)
        )
        assertArrayEquals(
            hex("66 14 80 80 80 80 80 02 00 00 80 80 80 80 00 00 00 00 82 99"),
            Protocol.controlFrame(0x80, 0x80, 0x80, 0x80, Protocol.FLAG_LAND)
        )
        assertArrayEquals(
            hex("66 14 80 80 c0 80 00 03 00 00 80 80 80 80 00 00 00 00 43 99"),
            Protocol.controlFrame(0x80, 0x80, 0xC0, 0x80, 0, Protocol.MODE_BASE or Protocol.MODE_HEADLESS)
        )
    }

    @Test
    fun batteryReports() {
        val volts = hex("66 26 00 00 00 00 00 00 00 26")
        assertEquals(3.8f, Protocol.battery(volts, volts.size)!!, 0.001f)
        val percent = hex("66 0f 00 4b 00 00 00 00 00 00 00 00 00 4b 99")
        assertEquals(-75f, Protocol.battery(percent, percent.size)!!, 0.001f)
        val other = hex("01 02 03 04 05 06 07 08 09 0a")
        assertNull(Protocol.battery(other, other.size))
    }

    @Test
    fun stickScaling() {
        assertEquals(0x80, Protocol.stick(0f, 1f))
        assertEquals(0xFF, Protocol.stick(1f, 1f))
        assertEquals(0x01, Protocol.stick(-1f, 1f))
        assertEquals(0xC0, Protocol.stick(1f, 0.5f))
        assertEquals(0xFF, Protocol.stick(5f, 1f))
    }

    private fun packets(frameId: Int, jpeg: ByteArray, chunk: Int = 1468): List<ByteArray> {
        val parts = jpeg.toList().chunked(chunk)
        return parts.mapIndexed { i, part ->
            byteArrayOf(frameId.toByte(), if (i == parts.size - 1) 1 else 0, (i + 1).toByte(), 0) +
                part.toByteArray()
        }
    }

    private fun fakeJpeg(size: Int): ByteArray {
        val j = ByteArray(size) { (it * 7).toByte() }
        j[0] = 0xFF.toByte(); j[1] = 0xD8.toByte()
        j[size - 2] = 0xFF.toByte(); j[size - 1] = 0xD9.toByte()
        return j
    }

    @Test
    fun assemblesAFrame() {
        val jpeg = fakeJpeg(90_000)
        val a = VideoAssembler()
        var out: ByteArray? = null
        for (p in packets(7, jpeg)) out = a.push(p, p.size) ?: out
        assertArrayEquals(jpeg, out)
        assertEquals(1, a.framesOk)
        assertEquals(0, a.framesDropped)
    }

    @Test
    fun dropsAFrameWithAMissingPacket() {
        val a = VideoAssembler()
        val first = packets(1, fakeJpeg(20_000)).toMutableList()
        first.removeAt(3)
        for (p in first) assertNull(a.push(p, p.size))
        assertEquals(1, a.framesDropped)

        val jpeg = fakeJpeg(30_000)
        var out: ByteArray? = null
        for (p in packets(2, jpeg)) out = a.push(p, p.size) ?: out
        assertArrayEquals(jpeg, out)
        assertEquals(1, a.framesOk)
    }

    @Test
    fun rejectsDataThatIsNotAJpeg() {
        val a = VideoAssembler()
        val p = byteArrayOf(1, 1, 1, 0, 1, 2, 3, 4, 5, 6)
        assertNull(a.push(p, p.size))
        assertEquals(1, a.framesDropped)
    }
}
