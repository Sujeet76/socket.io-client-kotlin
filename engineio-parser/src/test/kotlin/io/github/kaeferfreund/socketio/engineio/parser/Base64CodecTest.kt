package io.github.kaeferfreund.socketio.engineio.parser

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.Base64
import kotlin.random.Random

/** [Base64Codec.encode] replaces `java.util.Base64` (Android API 26) and must match it byte for byte. */
class Base64CodecTest {
    @Test
    fun matchesJavaUtilBase64() {
        val random = Random(24)
        for (size in 0..300) {
            repeat(20) {
                val bytes = random.nextBytes(size)
                val encoded = Base64Codec.encode(bytes)
                assertEquals(Base64.getEncoder().encodeToString(bytes), encoded, "size=$size")
                assertArrayEquals(bytes, Base64Codec.decodeLenient(encoded))
            }
        }
    }

    @Test
    fun encodesEveryByteValue() {
        val bytes = ByteArray(256) { it.toByte() }
        assertEquals(Base64.getEncoder().encodeToString(bytes), Base64Codec.encode(bytes))
    }
}
