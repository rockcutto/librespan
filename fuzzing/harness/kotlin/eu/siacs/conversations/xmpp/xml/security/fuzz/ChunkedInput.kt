package eu.siacs.conversations.xmpp.xml.security.fuzz

/**
 * Fuzzer input layout: byte 0 (low nibble) is the number n of plan bytes, the next n bytes seed
 * a [ChunkPlan], the remainder is the XML. The layout makes every saved reproducer fully
 * determine both the document and its fragmentation.
 */
internal class ChunkedInput(val plan: ChunkPlan, val xml: ByteArray) {
    companion object {
        fun decode(data: ByteArray): ChunkedInput {
            if (data.isEmpty()) return ChunkedInput(ChunkPlan.WHOLE, data)

            val count = minOf(data[0].toInt() and 0x0F, data.size - 1)
            val seed = data.copyOfRange(1, 1 + count)
            return ChunkedInput(ChunkPlan.fromSeed(seed), data.copyOfRange(1 + count, data.size))
        }

        fun encode(seed: ByteArray, xml: ByteArray): ByteArray {
            require(seed.size <= 15)
            return byteArrayOf(seed.size.toByte()) + seed + xml
        }
    }
}
