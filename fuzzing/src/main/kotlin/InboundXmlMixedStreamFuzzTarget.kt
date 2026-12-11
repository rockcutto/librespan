package eu.siacs.conversations.xmpp.xml.security.fuzz

import com.code_intelligence.jazzer.api.FuzzedDataProvider

/** Generates XMPP streams that must stop at a forbidden construct inside a message. */
object InboundXmlMixedStreamFuzzTarget {
    private val production = object : ProductionCalls {
        override fun <T> call(block: () -> T): T = AcceptSideEffectHooks.duringAcceptance { block() }
    }
    private val checker = Checker(Env("kxml2", { FixedBufferKXmlParser() }, Profile.NORMAL, production))

    @JvmStatic
    fun fuzzerTestOneInput(data: FuzzedDataProvider) {
        val plans = ChunkPlan.FUZZ + ChunkPlan.fromSeed(data.consumeBytes(8))
        StanzaGrammar.checkMixed(checker, plans) { bound -> data.consumeInt(0, bound - 1) }
    }
}
