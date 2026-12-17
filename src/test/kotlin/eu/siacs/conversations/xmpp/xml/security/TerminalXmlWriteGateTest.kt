package eu.siacs.conversations.xmpp.xml.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.Writer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TerminalXmlWriteGateTest {

    private class Recording : Writer() {
        private val out = StringBuffer()
        @Volatile var flushes = 0

        override fun write(cbuf: CharArray, off: Int, len: Int) {
            out.append(cbuf, off, len)
        }

        override fun flush() {
            flushes++
        }

        override fun close() = Unit
        override fun toString() = out.toString()
    }

    private fun frame(condition: String) =
        "<stream:error><$condition " +
            "xmlns='urn:ietf:params:xml:ns:xmpp-streams'/>" +
            "</stream:error></stream:stream>"

    @Test
    fun writesPassThroughAndFlushOnlyWhenAsked() {
        val gate = TerminalXmlWriteGate()
        val writer = Recording()

        gate.write(writer, "<a/>", false)
        assertEquals(0, writer.flushes)
        gate.write(writer, "<b/>", true)

        assertEquals("<a/><b/>", writer.toString())
        assertEquals(1, writer.flushes)
        assertFalse(gate.isTerminal())
    }

    @Test
    fun terminalErrorIsASingleWellFormedStreamErrorThatClosesTheStream() {
        for (condition in XmlStreamErrorCondition.values()) {
            val gate = TerminalXmlWriteGate()
            val writer = Recording()

            assertTrue(gate.terminate(writer, condition))
            assertEquals(frame(condition.wireName), writer.toString())
            assertTrue(gate.isTerminal())
        }
    }

    @Test
    fun wireNamesMatchRfc6120StreamErrorConditions() {
        assertEquals("restricted-xml", XmlStreamErrorCondition.RESTRICTED_XML.wireName)
        assertEquals("not-well-formed", XmlStreamErrorCondition.NOT_WELL_FORMED.wireName)
        assertEquals("unsupported-encoding", XmlStreamErrorCondition.UNSUPPORTED_ENCODING.wireName)
        assertEquals("resource-constraint", XmlStreamErrorCondition.RESOURCE_CONSTRAINT.wireName)
    }

    @Test
    fun noWriteIsAcceptedAfterTermination() {
        val gate = TerminalXmlWriteGate()
        val writer = Recording()
        gate.terminate(writer, XmlStreamErrorCondition.NOT_WELL_FORMED)
        val before = writer.toString()

        try {
            gate.write(writer, "<late/>", true)
            fail("expected IOException")
        } catch (_: IOException) {
        }

        assertEquals(before, writer.toString())
    }

    @Test
    fun terminationHappensOnlyOnce() {
        val gate = TerminalXmlWriteGate()
        val writer = Recording()

        assertTrue(gate.terminate(writer, XmlStreamErrorCondition.RESTRICTED_XML))
        assertFalse(gate.terminate(writer, XmlStreamErrorCondition.NOT_WELL_FORMED))

        assertEquals(frame("restricted-xml"), writer.toString())
    }

    @Test
    fun terminatingWithoutAWriterStillSealsTheGate() {
        val gate = TerminalXmlWriteGate()

        assertFalse(gate.terminate(null, XmlStreamErrorCondition.RESTRICTED_XML))
        assertTrue(gate.isTerminal())

        try {
            gate.write(Recording(), "<a/>", true)
            fail("expected IOException")
        } catch (_: IOException) {
        }
    }

    @Test
    fun failingWriterReportsNotSentButStillSealsTheGate() {
        val broken = object : Writer() {
            override fun write(cbuf: CharArray, off: Int, len: Int) {
                throw IOException("broken pipe")
            }

            override fun flush() = Unit
            override fun close() = Unit
        }
        val gate = TerminalXmlWriteGate()

        assertFalse(gate.terminate(broken, XmlStreamErrorCondition.RESTRICTED_XML))
        assertTrue(gate.isTerminal())
    }

    /** A write that never returns must not stall the reader thread that reports the error. */
    @Test
    fun blockedWriterTimesOutAndNeverEmitsAFrameInsideItsStanza() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val out = StringBuffer()
        val blocking = object : Writer() {
            override fun write(cbuf: CharArray, off: Int, len: Int) {
                entered.countDown()
                while (!release.await(50, TimeUnit.MILLISECONDS)) Unit
                out.append(cbuf, off, len)
            }

            override fun flush() = Unit
            override fun close() = Unit
        }
        val gate = TerminalXmlWriteGate()
        val executor = Executors.newSingleThreadExecutor()

        try {
            val stanza = executor.submit { gate.write(blocking, "<message/>", true) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            val started = System.nanoTime()
            val sent = gate.terminate(blocking, XmlStreamErrorCondition.RESOURCE_CONSTRAINT)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000

            assertFalse(sent)
            assertTrue("terminate blocked for ${elapsedMs}ms", elapsedMs < 2_000)

            release.countDown()
            stanza.get(5, TimeUnit.SECONDS)
            Thread.sleep(200)

            // The in-flight stanza completed intact and no error frame followed it.
            assertEquals("<message/>", out.toString())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun concurrentWritersNeverInterleaveWithTheTerminalFrame() {
        val gate = TerminalXmlWriteGate()
        val writer = Recording()
        val executor = Executors.newFixedThreadPool(8)
        val go = CountDownLatch(1)
        val stanza = "<message><body>${"x".repeat(200)}</body></message>"

        try {
            val tasks = (0 until 8).map {
                executor.submit {
                    go.await()
                    try {
                        repeat(500) { gate.write(writer, stanza, it % 7 == 0) }
                    } catch (_: IOException) {
                        // Expected once the gate is sealed.
                    }
                }
            }

            go.countDown()
            Thread.sleep(5)
            assertTrue(gate.terminate(writer, XmlStreamErrorCondition.NOT_WELL_FORMED))
            tasks.forEach { it.get(10, TimeUnit.SECONDS) }

            val text = writer.toString()
            val terminal = frame("not-well-formed")

            // Whole stanzas, then exactly one frame, then nothing.
            assertTrue(text.endsWith(terminal))
            val body = text.removeSuffix(terminal)
            assertEquals("", body.replace(stanza, ""))
        } finally {
            executor.shutdownNow()
        }
    }
}
