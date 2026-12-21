package pub.miku.neuralstem.player

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** v0.4.24 / D-1：磁盘 stem 索引的 JSON 编解码。 */
class StemResultIndexCodecTest {
    @Test
    fun `roundtrip keeps order label and absolute path`() {
        val stems = listOf(
            Triple("vocals", "人声", File("/cache/v.wav")),
            Triple("accompaniment", "伴奏", File("/cache/a.wav")),
        )
        val back = decodeStemIndex(encodeStemIndex(stems))
        assertEquals(stems, back)
        assertEquals("/cache/v.wav", back!![0].third.absolutePath)
    }

    @Test
    fun `bad or empty json returns null`() {
        assertNull(decodeStemIndex("not-json"))
        assertNull(decodeStemIndex("[]"))
        assertNull(decodeStemIndex("{}"))
        assertNull(decodeStemIndex(""))
    }
}
