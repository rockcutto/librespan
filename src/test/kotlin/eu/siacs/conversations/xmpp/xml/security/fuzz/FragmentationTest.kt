package eu.siacs.conversations.xmpp.xml.security.fuzz

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The harness has to cut input exactly as its plan says, or the oracle proves nothing. */
class FragmentationTest {

    private val data = ByteArray(10) { (it + 1).toByte() }

    @Test
    fun availableIsAlwaysZeroSoTheDecoderNeverReadsAhead() {
        // StreamDecoder asks available() whether it may read more bytes before returning chars.
        // Reporting the remaining bytes would change the read pattern behind the plan's back.
        val stream = FragmentingInputStream(data, ChunkPlan.WHOLE)

        assertEquals(0, stream.available())
        stream.read(ByteArray(3), 0, 3)
        assertEquals(0, stream.available())
        stream.read(ByteArray(100), 0, 100)
        assertEquals(0, stream.available())
        assertEquals(-1, stream.read(ByteArray(1), 0, 1))
        assertEquals(0, stream.available())
    }

    @Test
    fun readsFollowThePlanCyclically() {
        val stream = FragmentingInputStream(data, ChunkPlan.pattern(1, 2, 3))
        val buffer = ByteArray(100)

        val sizes = ArrayList<Int>()
        while (true) {
            val count = stream.read(buffer, 0, buffer.size)
            if (count < 0) break
            sizes.add(count)
        }

        assertEquals(listOf(1, 2, 3, 1, 2, 1), sizes)
    }

    @Test
    fun aRequestSmallerThanThePlannedSizeWins() {
        val stream = FragmentingInputStream(data, ChunkPlan.fixed(8))
        assertEquals(3, stream.read(ByteArray(3), 0, 3))
    }

    @Test
    fun theBytesAreDeliveredIntactInOrder() {
        for (plan in ChunkPlan.STANDARD + ChunkPlan.WHOLE) {
            val stream = FragmentingInputStream(data, plan)
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(4)
            var count = stream.read(buffer, 0, buffer.size)
            while (count >= 0) {
                out.write(buffer, 0, count)
                count = stream.read(buffer, 0, buffer.size)
            }
            assertArrayEquals(plan.toString(), data, out.toByteArray())
        }
    }

    @Test
    fun zeroLengthReadsAndBoundsAreHonoured() {
        val stream = FragmentingInputStream(data, ChunkPlan.fixed(2))
        assertEquals(0, stream.read(ByteArray(4), 0, 0))

        for ((off, len) in listOf(-1 to 1, 0 to -1, 3 to 2)) {
            try {
                stream.read(ByteArray(4), off, len)
                fail("expected IndexOutOfBoundsException for off=$off len=$len")
            } catch (_: IndexOutOfBoundsException) {
            }
        }
    }

    @Test
    fun aMultiByteCharacterStraddlesReadsAndStillDecodes() {
        val text = "aЖ€😀z"
        val bytes = text.toByteArray(Charsets.UTF_8)

        for (size in 1..bytes.size) {
            val reader = strictUtf8Reader(FragmentingInputStream(bytes, ChunkPlan.fixed(size)))
            assertEquals("read size $size", text, reader.readText())
        }
    }

    @Test
    fun aSurrogatePairCanBeSplitAcrossCharReads() {
        val text = "x😀y"
        val reader = FragmentingReader(text, ChunkPlan.fixed(1))
        val buffer = CharArray(8)

        val received = StringBuilder()
        var reads = 0
        while (true) {
            val count = reader.read(buffer, 0, buffer.size)
            if (count < 0) break
            assertEquals(1, count)
            received.append(buffer, 0, count)
            reads++
        }

        assertEquals(text, received.toString())
        assertEquals(4, reads)
    }

    @Test
    fun plansFromTheSameSeedAreIdenticalAndNeverEmpty() {
        val seed = ByteArray(15) { (it * 37 + 5).toByte() }

        val first = ChunkPlan.fromSeed(seed).cursor()
        val second = ChunkPlan.fromSeed(seed).cursor()
        repeat(40) {
            val size = first.next()
            assertEquals(size, second.next())
            assertTrue(size >= 1)
        }

        assertEquals(ChunkPlan.WHOLE, ChunkPlan.fromSeed(ByteArray(0)))
        for (value in 0..255) {
            assertTrue(ChunkPlan.fromSeed(byteArrayOf(value.toByte())).cursor().next() >= 1)
        }
    }

    @Test
    fun aPlanWithANonPositiveSizeIsRefused() {
        for (build in listOf({ ChunkPlan.fixed(0) }, { ChunkPlan.pattern(1, -2) })) {
            try {
                build()
                fail("expected IllegalArgumentException")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun chunkedInputRoundTripsAndToleratesATruncatedPlan() {
        val xml = "<s/>".toByteArray()
        val seed = byteArrayOf(1, 2, 3)

        val decoded = ChunkedInput.decode(ChunkedInput.encode(seed, xml))
        assertArrayEquals(xml, decoded.xml)
        assertEquals(ChunkPlan.fromSeed(seed).toString(), decoded.plan.toString())

        // The length nibble claims 15 plan bytes but only 2 exist: no exception, empty document.
        val truncated = ChunkedInput.decode(byteArrayOf(15, 4, 4))
        assertEquals(0, truncated.xml.size)
        assertEquals(0, ChunkedInput.decode(ByteArray(0)).xml.size)
    }
}
