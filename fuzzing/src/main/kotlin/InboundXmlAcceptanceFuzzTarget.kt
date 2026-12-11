package eu.siacs.conversations.xmpp.xml.security.fuzz

import com.code_intelligence.jazzer.api.FuzzedDataProvider

/** A separate Jazzer target whose inputs select well-formed, bounded XMPP streams. */
object InboundXmlAcceptanceFuzzTarget {
    private val production = object : ProductionCalls {
        override fun <T> call(block: () -> T): T = AcceptSideEffectHooks.duringAcceptance { block() }
    }
    private val checker = Checker(Env("kxml2", { FixedBufferKXmlParser() }, Profile.NORMAL, production))

    @JvmStatic
    fun fuzzerTestOneInput(data: FuzzedDataProvider) {
        val stream = StanzaGrammar.generate { bound -> data.consumeInt(0, bound - 1) }
        val plans = ChunkPlan.FUZZ + ChunkPlan.fromSeed(data.consumeBytes(8))
        stream.check(checker, plans)
    }
}
