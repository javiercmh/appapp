package com.wynh.appapp.bridge

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class AsyncFileChannelTest {
    private fun frame(header: String, body: String = "{}", declared: Int? = null): ByteArray {
        val head = header.toByteArray()
        val bytes = body.toByteArray()
        return ByteBuffer.allocate(4 + head.size + bytes.size).putInt(declared ?: head.size).put(head).put(bytes).array()
    }

    @Test fun parsesAWellFormedFrameAndLocatesTheBody() {
        val bytes = frame("""{"id":"a1","doc":"d","gen":"0","seq":1,"path":"data/x.json"}""", "{\"é\":1}")
        val header = AsyncFileChannel.parseHeader(bytes)!!
        assertEquals("a1", header.id)
        assertEquals("d", header.document)
        assertEquals("0", header.generation)
        assertEquals(1, header.sequence)
        assertEquals("data/x.json", header.path)
        assertEquals("{\"é\":1}", String(bytes, header.bodyOffset, bytes.size - header.bodyOffset))
    }

    @Test fun rejectsMalformedFrames() {
        val bad = listOf(
            ByteArray(3),
            frame("""{"id":"a1","doc":"d","gen":"0","seq":1,"path":"x"}""", declared = 10_000),
            frame("""{"id":"a1","doc":"d","gen":"0","seq":1,"path":"x"}""", declared = 1),
            frame("not json"),
            frame("""{"doc":"d","gen":"0","seq":1,"path":"x"}"""),
            frame("""{"id":"","doc":"d","gen":"0","seq":1,"path":"x"}"""),
            frame("""{"id":"a1","doc":"d","gen":"0","seq":0,"path":"x"}"""),
            frame("""{"id":"a1","doc":"d","gen":"0","seq":"1","path":"x"}"""),
            frame("""{"id":"a1","doc":"d","gen":"0","seq":1,"path":7}"""),
            frame("""{"id":"a1","gen":"0","seq":1,"path":"x"}"""),
            frame("""{"id":"a1","doc":"d","seq":1,"path":"x"}""")
        )
        for (bytes in bad) assertNull(AsyncFileChannel.parseHeader(bytes))
    }
}
