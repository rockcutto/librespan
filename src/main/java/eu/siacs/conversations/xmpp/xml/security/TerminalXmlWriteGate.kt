package eu.siacs.conversations.xmpp.xml.security

import java.io.IOException
import java.io.Writer
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class TerminalXmlWriteGate {

    private val terminal = AtomicBoolean(false)
    private val lock = ReentrantLock()

    fun isTerminal(): Boolean = terminal.get()

    @Throws(IOException::class)
    fun write(writer: Writer, xml: String, flush: Boolean) {
        ensureOpen()

        lock.withLock {
            ensureOpen()
            writer.write(xml)

            if (flush) {
                writer.flush()
            }
        }
    }

    private fun ensureOpen() {
        if (terminal.get()) {
            throw IOException("XML stream terminated")
        }
    }

    fun terminate(
        writer: Writer?,
        condition: XmlStreamErrorCondition
    ): Boolean {
        if (!terminal.compareAndSet(false, true)) {
            return false
        }

        if (writer == null) {
            return false
        }

        val frame = "<stream:error>" +
            "<${condition.wireName} " +
            "xmlns='urn:ietf:params:xml:ns:xmpp-streams'/>" +
            "</stream:error></stream:stream>"

        val task = FutureTask<Boolean> {
            lock.lockInterruptibly()
            try {
                if (Thread.currentThread().isInterrupted) {
                    false
                } else {
                    writer.write(frame)
                    writer.flush()
                    true
                }
            } finally {
                lock.unlock()
            }
        }

        Thread(task, "xmpp-xml-terminal").apply {
            isDaemon = true
            start()
        }

        return try {
            task.get(250, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            false
        } catch (_: ExecutionException) {
            false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } finally {
            task.cancel(true)
        }
    }
}
