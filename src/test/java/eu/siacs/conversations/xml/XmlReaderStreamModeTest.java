package eu.siacs.conversations.xml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import eu.siacs.conversations.xmpp.xml.security.XmlProtocolException;
import eu.siacs.conversations.xmpp.xml.security.XmlStreamErrorCondition;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** Covers the strict stream mode of {@link XmlReader} and its separation from fragment parsing. */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class XmlReaderStreamModeTest {
    private static final String HEADER =
            "<stream:stream xmlns='jabber:client'"
                    + " xmlns:stream='http://etherx.jabber.org/streams'>";

    private static ByteArrayInputStream utf8(final String xml) {
        return new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8));
    }

    private static XmlReader open(final XmlReader reader, final String xml) throws IOException {
        reader.setInputStream(utf8(xml));
        return reader;
    }

    @Test
    public void fragmentReaderKeepsReadingStoredPayloadsWithTextAtTheTopLevel() throws Exception {
        // Message.fromCursor and XmlElementReader parse trusted fragments, not XMPP streams.
        final Element element =
                XmlElementReader.read("<body xmlns='jabber:client'>hello</body>".getBytes(StandardCharsets.UTF_8));
        assertEquals("body", element.getName());
        assertEquals("hello", element.getContent());
    }

    @Test
    public void strictStreamModeRejectsTopLevelTextThatAFragmentReaderAccepts() throws Exception {
        final XmlReader strict = open(new XmlReader(true), "<body xmlns='jabber:client'>hello</body>");
        final Tag start = strict.readTag();
        assertNotNull(start);
        try {
            strict.readTag();
            fail("stream-level text must be rejected in strict stream mode");
        } catch (final XmlProtocolException e) {
            assertEquals(XmlStreamErrorCondition.NOT_WELL_FORMED, e.getCondition());
        }
    }

    @Test
    public void fragmentReaderStillAcceptsConstructsTheStrictLayerRestricts() throws Exception {
        final XmlReader legacy = open(new XmlReader(), HEADER + "<a><!-- c --><b/></a></stream:stream>");
        int tags = 0;
        while (legacy.readTag() != null) tags++;
        assertTrue(tags > 0);
    }

    @Test
    public void strictAndLegacyModesProduceIdenticalElementsForWellFormedStanzas() throws Exception {
        final String[] stanzas = {
            "<message type='chat' to='a@b'><body>Hello &amp; &lt;world&gt; &#65;</body></message>",
            "<message><encrypted xmlns='eu.siacs.conversations.axolotl'>"
                    + "<header sid='1'><key rid='2'>QUJD</key><iv>QUJD</iv></header>"
                    + "<payload>QUJDRA==</payload></encrypted></message>",
            "<presence from='r@e/u'><x xmlns='http://jabber.org/protocol/muc#user'>"
                    + "<item affiliation='member' role='participant'/></x></presence>",
            "<message><result xmlns='urn:xmpp:mam:2' id='1'><forwarded xmlns='urn:xmpp:forward:0'>"
                    + "<delay xmlns='urn:xmpp:delay' stamp='2026-12-08T12:00:00Z'/>"
                    + "<message xmlns='jabber:client'><body><![CDATA[a <b> c]]> d</body></message>"
                    + "</forwarded></result></message>",
            "<iq type='result' id='x'/>"
        };
        final StringBuilder stream = new StringBuilder(HEADER);
        for (final String stanza : stanzas) stream.append(stanza);
        stream.append("</stream:stream>");

        final XmlReader legacy = open(new XmlReader(), stream.toString());
        final XmlReader strict = open(new XmlReader(true), stream.toString());
        assertNotNull(legacy.readTag());
        assertNotNull(strict.readTag());

        for (final String stanza : stanzas) {
            final Element expected = legacy.readElement(legacy.readTag());
            final Element actual = strict.readElement(strict.readTag());
            assertEquals(stanza, expected.toString(), actual.toString());
            assertEquals(expected.getAttributes(), actual.getAttributes());
            assertEquals(expected.getContent(), actual.getContent());
        }
        assertTrue(legacy.readTag().isEnd("stream"));
        assertTrue(strict.readTag().isEnd("stream"));
    }

    @Test
    public void strictModeRejectsOversizedNestingWhileBuildingAnElementTree() throws Exception {
        final StringBuilder xml = new StringBuilder(HEADER);
        for (int i = 0; i < 100; i++) xml.append("<a>");
        final XmlReader strict = open(new XmlReader(true), xml.toString());
        assertNotNull(strict.readTag());
        try {
            strict.readElement(strict.readTag());
            fail("expected depth rejection");
        } catch (final XmlProtocolException e) {
            assertEquals(XmlStreamErrorCondition.RESOURCE_CONSTRAINT, e.getCondition());
        }
    }

    @Test
    public void strictModeSurfacesRestrictedXmlAsATypedIOException() throws Exception {
        final XmlReader strict = open(new XmlReader(true), HEADER + "<message><?pi x?></message>");
        assertNotNull(strict.readTag());
        assertNotNull(strict.readTag());
        try {
            strict.readTag();
            fail("expected restricted-xml");
        } catch (final IOException e) {
            assertTrue(e instanceof XmlProtocolException);
            assertEquals(
                    XmlStreamErrorCondition.RESTRICTED_XML,
                    ((XmlProtocolException) e).getCondition());
        }
    }

    @Test
    public void strictModeReportsInvalidUtf8AsUnsupportedEncoding() throws Exception {
        final byte[] head = (HEADER + "<body>").getBytes(StandardCharsets.UTF_8);
        final byte[] data = new byte[head.length + 3];
        System.arraycopy(head, 0, data, 0, head.length);
        data[head.length] = (byte) 0xC0;
        data[head.length + 1] = (byte) 0x80;
        data[head.length + 2] = '<';
        final XmlReader strict = new XmlReader(true);
        strict.setInputStream(new ByteArrayInputStream(data));
        try {
            final List<Tag> read = new ArrayList<>();
            Tag tag;
            while ((tag = strict.readTag()) != null) read.add(tag);
            fail("expected unsupported-encoding");
        } catch (final XmlProtocolException e) {
            assertEquals(XmlStreamErrorCondition.UNSUPPORTED_ENCODING, e.getCondition());
        }
    }

    @Test
    public void closedStrictReaderReturnsNullAndResetNeedsAnInputStream() throws Exception {
        final XmlReader strict = open(new XmlReader(true), HEADER);
        assertNotNull(strict.readTag());
        strict.close();
        assertNull(strict.readTag());
        try {
            strict.reset();
            fail("reset after close must fail");
        } catch (final IOException expected) {
            assertFalse(expected instanceof XmlProtocolException);
        }
    }

    @Test
    public void afterAFatalErrorNeitherTagsNorElementsAreDeliveredAnyMore() throws Exception {
        final XmlReader strict =
                open(
                        new XmlReader(true),
                        HEADER + "<message><body>ok</body><!-- x --><late/></message><next/>");
        assertNotNull(strict.readTag());
        final Tag message = strict.readTag();
        try {
            strict.readElement(message);
            fail("the stanza contains a comment");
        } catch (final XmlProtocolException e) {
            assertEquals(XmlStreamErrorCondition.RESTRICTED_XML, e.getCondition());
        }

        // Neither the rest of the invalid stanza nor the following stanza may be read.
        for (int i = 0; i < 3; i++) {
            try {
                final Tag tag = strict.readTag();
                fail("tag delivered after a fatal error: " + (tag == null ? "end" : tag.getName()));
            } catch (final XmlProtocolException e) {
                assertEquals(XmlStreamErrorCondition.RESTRICTED_XML, e.getCondition());
            }
        }
        try {
            strict.readElement(message);
            fail("element delivered after a fatal error");
        } catch (final XmlProtocolException e) {
            assertEquals(XmlStreamErrorCondition.RESTRICTED_XML, e.getCondition());
        }
    }

    @Test
    public void aNewStreamOnTheSameReaderStartsClean() throws Exception {
        final XmlReader strict = open(new XmlReader(true), HEADER + "<message><!-- x --></message>");
        assertNotNull(strict.readTag());
        try {
            strict.readElement(strict.readTag());
            fail("expected restricted-xml");
        } catch (final XmlProtocolException expected) {
            // fatal for this stream
        }

        strict.setInputStream(utf8(HEADER + "<iq id='1'/></stream:stream>"));
        assertNotNull(strict.readTag());
        assertEquals("1", strict.readElement(strict.readTag()).getAttribute("id"));
        assertTrue(strict.readTag().isEnd("stream"));
    }
}
