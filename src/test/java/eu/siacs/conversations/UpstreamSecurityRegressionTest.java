package eu.siacs.conversations;

import static org.junit.Assert.*;

import eu.siacs.conversations.crypto.XmppDomainVerifier;
import eu.siacs.conversations.xml.XmlReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34, application = android.app.Application.class)
public class UpstreamSecurityRegressionTest {
    @Test
    public void wildcardMatchesOneNonemptyLabel() {
        final var names = Collections.singletonList("*.example.org");
        assertTrue(XmppDomainVerifier.matchDomain("chat.EXAMPLE.org", names));
        assertFalse(XmppDomainVerifier.matchDomain("a.chat.example.org", names));
        assertFalse(XmppDomainVerifier.matchDomain("example.org", names));
        assertFalse(XmppDomainVerifier.matchDomain(".example.org", names));
    }

    @Test
    public void depthIsRelativeToStanza() throws IOException {
        readNested(64);
        final IOException error = assertThrows(IOException.class, () -> readNested(65));
        assertEquals("XML element depth limit exceeded", error.getMessage());
    }

    private static void readNested(int depth) throws IOException {
        final String xml = "<stream>" + "<x>".repeat(depth) + "</x>".repeat(depth) + "</stream>";
        try (XmlReader reader = new XmlReader()) {
            reader.setInputStream(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
            reader.readTag();
            reader.readElement(reader.readTag());
        }
    }
}
