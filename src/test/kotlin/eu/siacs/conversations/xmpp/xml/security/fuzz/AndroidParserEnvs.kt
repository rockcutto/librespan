package eu.siacs.conversations.xmpp.xml.security.fuzz

import android.util.Xml
import org.junit.Assert.assertEquals

/**
 * Environments for the Android platform parser. The default one is exactly what production
 * creates. A varied one replaces the platform parser's private read buffer by reflection, which
 * changes how far it reads ahead; a missing field is a failure, never a skip, because then the
 * claim that the standalone-parser harness mirrors production is no longer backed by a test.
 */
internal object AndroidParserEnvs {

    fun bufferField(): java.lang.reflect.Field {
        val field = try {
            Class.forName("com.android.org.kxml2.io.KXmlParser").getDeclaredField("buffer")
                .apply { isAccessible = true }
        } catch (e: ReflectiveOperationException) {
            throw AssertionError(
                "KXmlParser.buffer not found - the Android parser changed its internal layout. " +
                    "FixedBufferKXmlParser (8192) on the JVM may no longer reflect production " +
                    "read-ahead. Re-check libcore KXmlParser and update fuzzing/INVARIANTS.md.",
                e
            )
        }

        assertEquals("KXmlParser.buffer changed type", CharArray::class.java, field.type)
        val initial = (field.get(Xml.newPullParser()) as CharArray).size
        assertEquals(
            "KXmlParser default buffer is no longer $PLATFORM_PARSER_BUFFER_CHARS; " +
                "PLATFORM_PARSER_BUFFER_CHARS and INVARIANTS.md must follow",
            PLATFORM_PARSER_BUFFER_CHARS,
            initial
        )
        return field
    }

    fun env(profile: Profile, bufferSize: Int? = null): Env {
        val field = if (bufferSize != null) bufferField() else null

        return Env("android/buf${bufferSize ?: "default"}", {
            Xml.newPullParser().also { parser ->
                if (field != null) field.set(parser, CharArray(bufferSize!!))
            }
        }, profile)
    }
}
