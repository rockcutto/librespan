package eu.siacs.conversations.xmpp.xml.security

internal class XmppXmlBudget(
    private val limits: XmppXmlLimits
) {
    private var elements = 0
    private var attributes = 0
    private var tokens = 0
    private var chars = 0

    fun reset() {
        elements = 0
        attributes = 0
        tokens = 0
        chars = 0
    }

    private fun reject(): Nothing {
        throw XmlProtocolException(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT
        )
    }

    private fun consume(
        used: Int,
        amount: Int,
        ceiling: Int
    ): Int {
        if (amount < 0 || amount > ceiling - used) {
            reject()
        }
        return used + amount
    }

    fun startElement(depth: Int) {
        if (depth <= 0 || depth - 1 > limits.maxDepth) {
            reject()
        }

        if (depth <= 2) reset()

        elements = consume(
            elements, 1, limits.maxElements
        )
    }

    fun token() {
        tokens = consume(tokens, 1, limits.maxTokens)
    }

    fun attributes(count: Int, namespaces: Int) {
        if (count < 0 || namespaces < 0 ||
            count > limits.maxAttributesPerElement ||
            namespaces > limits.maxAttributesPerElement - count
        ) {
            reject()
        }

        attributes = consume(
            attributes,
            count + namespaces,
            limits.maxAttributes
        )
    }

    fun addChars(count: Int) {
        chars = consume(
            chars, count, limits.maxLogicalChars
        )
    }
}
