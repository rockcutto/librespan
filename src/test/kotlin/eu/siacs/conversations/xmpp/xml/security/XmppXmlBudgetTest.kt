package eu.siacs.conversations.xmpp.xml.security

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class XmppXmlBudgetTest {

    private val limits = XmppXmlLimits(
        maxDepth = 3,
        maxElements = 4,
        maxAttributesPerElement = 5,
        maxAttributes = 8,
        maxTokens = 6,
        maxMarkupChars = 2,
        maxTokenInputChars = 4,
        maxLogicalChars = 10,
        maxFrameInputChars = 20
    )

    private fun rejected(block: () -> Unit) {
        try {
            block()
        } catch (e: XmlProtocolException) {
            assertEquals(
                XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
                e.condition
            )
            return
        }
        fail("expected resource-constraint")
    }

    @Test
    fun depthAllowsStreamPlusMaxDepthLevels() {
        val budget = XmppXmlBudget(limits)

        // depth 1 is the stream element; maxDepth levels may nest below it.
        for (depth in 1..4) budget.startElement(depth)
        rejected { budget.startElement(5) }
    }

    @Test
    fun nonPositiveDepthIsRejected() {
        rejected { XmppXmlBudget(limits).startElement(0) }
        rejected { XmppXmlBudget(limits).startElement(-1) }
    }

    @Test
    fun elementBudgetResetsAtEachStanza() {
        val budget = XmppXmlBudget(limits)

        repeat(10) {
            budget.startElement(2)
            budget.startElement(3)
            budget.startElement(3)
            budget.startElement(3)
        }

        budget.startElement(2)
        repeat(3) { budget.startElement(3) }
        rejected { budget.startElement(3) }
    }

    @Test
    fun tokenBudgetBoundary() {
        val budget = XmppXmlBudget(limits)

        repeat(6) { budget.token() }
        rejected { budget.token() }

        budget.reset()
        budget.token()
    }

    @Test
    fun charBudgetBoundaryAndOverflow() {
        val budget = XmppXmlBudget(limits)

        budget.addChars(10)
        rejected { budget.addChars(1) }

        val fresh = XmppXmlBudget(limits)
        fresh.addChars(3)
        rejected { fresh.addChars(Int.MAX_VALUE) }
        rejected { fresh.addChars(-1) }
    }

    @Test
    fun attributeBudgetCountsNamespaceDeclarations() {
        XmppXmlBudget(limits).attributes(5, 0)
        XmppXmlBudget(limits).attributes(2, 3)

        rejected { XmppXmlBudget(limits).attributes(6, 0) }
        rejected { XmppXmlBudget(limits).attributes(3, 3) }
        rejected { XmppXmlBudget(limits).attributes(-1, 0) }
        rejected { XmppXmlBudget(limits).attributes(0, -1) }
        rejected { XmppXmlBudget(limits).attributes(Int.MAX_VALUE, Int.MAX_VALUE) }
    }

    @Test
    fun totalAttributeBudgetIsPerStanza() {
        val budget = XmppXmlBudget(limits)

        budget.startElement(2)
        budget.attributes(5, 0)
        budget.attributes(3, 0)
        rejected { budget.attributes(1, 0) }

        budget.startElement(2)
        budget.attributes(5, 0)
    }
}
