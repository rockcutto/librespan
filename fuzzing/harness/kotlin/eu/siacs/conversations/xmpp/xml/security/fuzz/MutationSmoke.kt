package eu.siacs.conversations.xmpp.xml.security.fuzz

import java.util.Random

/**
 * Small, fully deterministic mutation run used to validate the oracle itself (no false alarms,
 * reproducible failures). It is not a substitute for a coverage-guided campaign.
 */
internal object MutationSmoke {
    private val dictionary = listOf(
        "<![CDATA[", "]]>", "]]]>", "<!--", "-->", "<?", "?>", "<!DOCTYPE", "&#", "&#x", ";",
        "&amp;", "&lt;", "&#1;", "&#xD800;", "&#x41;", "xmlns='", "xmlns:p='", "p:k='", "'", "\"",
        ">", "<", "/>", "</", "\u0000", "\u0001", "\t\r\n", "Ð\u0096", "ð\u009F\u0098\u0080",
        "í \u0080", "À\u0080", "ÿ"
    ).map { it.toByteArray(Charsets.ISO_8859_1) }

    class Failure(val iteration: Int, val reproducer: ByteArray, val error: Throwable)

    /** Returns the first failure, or null. [reproducer] is in [ChunkedInput] layout. */
    fun run(
        checker: Checker,
        seeds: List<ByteArray>,
        iterations: Int,
        rngSeed: Long
    ): Failure? {
        val random = Random(rngSeed)

        for (iteration in 0 until iterations) {
            var data = seeds[random.nextInt(seeds.size)].copyOf()

            repeat(1 + random.nextInt(4)) { data = mutate(data, random) }
            if (data.size > 4096) data = data.copyOf(4096)

            val planSeed = ByteArray(random.nextInt(8)).also { random.nextBytes(it) }

            try {
                checker.checkInput(data, ChunkPlan.FUZZ + ChunkPlan.fromSeed(planSeed))
            } catch (t: Throwable) {
                return Failure(iteration, ChunkedInput.encode(planSeed, data), t)
            }
        }

        return null
    }

    private fun mutate(data: ByteArray, random: Random): ByteArray {
        if (data.isEmpty()) return dictionary[random.nextInt(dictionary.size)]

        val at = random.nextInt(data.size)

        return when (random.nextInt(6)) {
            0 -> data.also { it[at] = random.nextInt(256).toByte() }
            1 -> data.copyOfRange(0, at) + data.copyOfRange(minOf(data.size, at + 1 + random.nextInt(4)), data.size)
            2 -> data.copyOfRange(0, at) + dictionary[random.nextInt(dictionary.size)] + data.copyOfRange(at, data.size)
            3 -> data.copyOfRange(0, at) + data.copyOfRange(at, minOf(data.size, at + 1 + random.nextInt(24))) +
                data.copyOfRange(at, data.size)
            4 -> data.copyOfRange(0, at)
            else -> data.also { it[at] = (it[at].toInt() xor (1 shl random.nextInt(8))).toByte() }
        }
    }
}
