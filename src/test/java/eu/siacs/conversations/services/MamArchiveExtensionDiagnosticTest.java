package eu.siacs.conversations.services;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import eu.siacs.conversations.xml.Element;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

public class MamArchiveExtensionDiagnosticTest {
    @Test
    public void outputIsSingleLineWithDepthAndNamesOnly() {
        final var root = new Element("extension", "urn:example:custom:0");
        root.setAttribute("z", "private-name");
        root.setAttribute("id", "private-id\nevent=FAKE");
        root.addChild("item", "urn:example:items").setAttribute("xml:lang", "private-lang")
                .addChild("label").setContent("private-text");
        root.addChild("encrypted", "urn:xmpp:omemo:2")
                .addChild("private-crypto-child").setContent("private-encrypted-text");
        root.addChild("item", "https://private@example.test/private-path")
                .addChild("private-child");
        root.addChild("note\nevent=FAKE").setAttribute("from@private.test", "private-value");

        assertEquals("event=ARCHIVE_PERSISTENCE reason=EXTENSION xml=0:{urn:example:custom:0}extension[id,z]"
                + " 1:{urn:example:items}item[xml:lang] 2:{}label[] 1:[redacted] 1:[redacted]"
                + " 1:{}[redacted][[redacted]]", MamArchiveExtensionDiagnostic.describe(root));
    }

    @Test
    public void oversizedTreesAndAttributeListsAreTruncated() {
        final var root = new Element("extension", "urn:example:custom:0");
        for (int i = 0; i < 20; i++) root.setAttribute("attr" + i, "private-value");
        final var leaf = root.addChild("one").addChild("two").addChild("three");
        leaf.addChild("too-deep");
        for (int i = 0; i < 50; i++) root.addChild("child" + i);
        final var line = MamArchiveExtensionDiagnostic.describe(root);
        assertTrue(line.contains("3:{}three[]"));
        assertFalse(line.contains("too-deep"));
        assertFalse(line.contains("child8"));
        assertFalse(line.contains("private-value"));
        assertTrue(line.endsWith(" truncated=true"));
    }

    @Test
    public void fullLineFitsTheByteLimit() {
        final var root = new Element("r".repeat(64), "urn:example:" + "n".repeat(110));
        for (int i = 0; i < 6; i++) root.setAttribute("a".repeat(63) + i, "private-value");
        for (int i = 0; i < 20; i++) root.addChild("c".repeat(64), "urn:example:" + "n".repeat(110));
        final var line = MamArchiveExtensionDiagnostic.describe(root);
        assertTrue(line.contains("a".repeat(63) + "0"));
        assertTrue(line.endsWith(" truncated=true"));
        assertTrue(line.getBytes(StandardCharsets.UTF_8).length <= MamArchiveExtensionDiagnostic.MAX_LINE_BYTES);
    }
}
