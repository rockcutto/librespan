package eu.siacs.conversations.xmpp.xml.security.testchunks

import java.io.InputStream
import java.io.Reader

/**
 * Deterministic description of how input is cut into reads. A plan is a cyclic list of maximum
 * read sizes; every read returns `min(requested, planned, remaining)` units, so the same plan
 * and the same data always produce the same sequence of reads.
 */
internal class ChunkPlan private constructor(
    val name: String,
    private val sizes: IntArray
) {
    init {
        require(sizes.isNotEmpty() && sizes.all { it >= 1 }) { "chunk sizes must be positive" }
    }

    inner class Cursor {
        private var index = 0

        fun next(): Int {
            val size = sizes[index]
            index = (index + 1) % sizes.size
            return size
        }
    }

    fun cursor() = Cursor()

    override fun toString() = name

    companion object {
        val WHOLE = ChunkPlan("whole", intArrayOf(Int.MAX_VALUE))

        fun fixed(size: Int) = ChunkPlan("fixed-$size", intArrayOf(size))

        fun pattern(vararg sizes: Int) =
            ChunkPlan("pattern-" + sizes.joinToString(","), sizes.copyOf())

        /**
         * Plans from fuzzer bytes. Low two bits pick the size class so that single units,
         * short runs, multi-hundred runs and sizes straddling the 8192 read-ahead chunk of the
         * parser are all reachable.
         */
        fun fromSeed(seed: ByteArray): ChunkPlan {
            if (seed.isEmpty()) return WHOLE

            val sizes = IntArray(seed.size) {
                val b = seed[it].toInt() and 0xFF
                val v = b ushr 2
                when (b and 3) {
                    0 -> 1
                    1 -> 1 + v % 8
                    2 -> 1 + v * 4
                    else -> 8160 + v
                }
            }

            return ChunkPlan("seed-" + sizes.joinToString(","), sizes)
        }

        /** Cheaper matrix for fuzzing; a plan decoded from the input is added to it. */
        val FUZZ: List<ChunkPlan> = listOf(
            fixed(1),
            fixed(3),
            fixed(8193),
            pattern(1, 8191, 2, 8193, 3)
        )

        /** The fixed matrix replayed over every corpus file and structured case. */
        val STANDARD: List<ChunkPlan> = listOf(
            fixed(1),
            fixed(2),
            fixed(3),
            fixed(5),
            fixed(7),
            fixed(64),
            fixed(8191),
            fixed(8192),
            fixed(8193),
            pattern(1, 2, 3, 5, 8, 13, 21, 34),
            pattern(1, 8191, 2, 8193, 3)
        )
    }
}

/** Raw bytes before UTF-8 decoding, so multi-byte sequences can straddle read boundaries. */
internal class FragmentingInputStream(
    private val data: ByteArray,
    plan: ChunkPlan
) : InputStream() {
    private val cursor = plan.cursor()
    private var position = 0

    /**
     * Always 0, on purpose. `StreamDecoder` consults `available()` to decide whether to read more
     * bytes before returning chars, so reporting the remaining bytes would change the read pattern
     * and make the plan, not the plan alone, determine how the input is cut.
     */
    override fun available(): Int = 0

    override fun read(): Int =
        if (position >= data.size) -1 else data[position++].toInt() and 0xFF

    override fun read(buffer: ByteArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || off > buffer.size - len) {
            throw IndexOutOfBoundsException()
        }
        if (len == 0) return 0
        if (position >= data.size) return -1

        val count = minOf(len, cursor.next(), data.size - position)
        System.arraycopy(data, position, buffer, off, count)
        position += count
        return count
    }
}

/** Decoded UTF-16 code units, so surrogate pairs can straddle read boundaries. */
internal class FragmentingReader(
    private val text: String,
    plan: ChunkPlan
) : Reader() {
    private val cursor = plan.cursor()
    private var position = 0

    override fun read(buffer: CharArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || off > buffer.size - len) {
            throw IndexOutOfBoundsException()
        }
        if (len == 0) return 0
        if (position >= text.length) return -1

        val count = minOf(len, cursor.next(), text.length - position)
        text.toCharArray(buffer, off, position, position + count)
        position += count
        return count
    }

    override fun close() = Unit
}
