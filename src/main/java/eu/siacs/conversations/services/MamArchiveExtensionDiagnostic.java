package eu.siacs.conversations.services;

import eu.siacs.conversations.xml.Element;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Locale;
import java.util.regex.Pattern;

final class MamArchiveExtensionDiagnostic {
    static final int MAX_LINE_BYTES = 768;
    private static final int MAX_DEPTH = 3;
    private static final int MAX_NODES = 12;
    private static final int MAX_ATTRIBUTES = 6;
    private static final int MAX_NAME_LENGTH = 64;
    private static final int MAX_NAMESPACE_LENGTH = 128;
    private static final String TRUNCATED = " truncated=true";
    private static final String REDACTED = "[redacted]";

    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9._:-]*");
    // Omit userinfo, query strings, escapes, and content-bearing schemes such as data: and xmpp:.
    private static final Pattern NAMESPACE = Pattern.compile(
            "(?:https?://[A-Za-z0-9._~-]+|(?:urn|jabber):[A-Za-z0-9._~-]+)[A-Za-z0-9._~:/#-]*");

    private final StringBuilder line = new StringBuilder("event=ARCHIVE_PERSISTENCE reason=EXTENSION xml=");
    private int nodes;
    private boolean truncated;

    private MamArchiveExtensionDiagnostic() {}

    static String describe(Element extension) {
        final var diagnostic = new MamArchiveExtensionDiagnostic();
        diagnostic.append(extension, 0);
        if (diagnostic.truncated) diagnostic.line.append(TRUNCATED);
        return diagnostic.line.toString();
    }

    // Preorder with a depth prefix. All emitted characters are ASCII, so length is also byte size.
    private boolean append(Element element, int depth) {
        if (nodes >= MAX_NODES) {
            truncated = true;
            return false;
        }
        final String namespace = element.getNamespace();
        final boolean omit = omitSubtree(namespace);
        final String node = (nodes == 0 ? "" : " ") + depth + ":"
                + (omit ? REDACTED : "{" + (namespace == null ? "" : namespace) + "}"
                        + safeName(element.getName()) + attributes(element));
        if (line.length() + node.length() + TRUNCATED.length() > MAX_LINE_BYTES) {
            truncated = true;
            return false;
        }
        line.append(node);
        nodes++;
        if (omit) return true;
        if (depth == MAX_DEPTH) {
            if (!element.getChildren().isEmpty()) truncated = true;
            return true;
        }
        for (final Element child : element.getChildren()) {
            if (!append(child, depth + 1)) return false;
        }
        return true;
    }

    private String attributes(Element element) {
        final var names = new ArrayList<String>(MAX_ATTRIBUTES);
        for (final String name : element.getAttributes().keySet()) {
            // XmlReader stores the resolved namespace in this synthetic attribute.
            if ("xmlns".equals(name)) continue;
            if (names.size() == MAX_ATTRIBUTES) {
                truncated = true;
                break;
            }
            names.add(name.startsWith("xmlns:") ? REDACTED : safeName(name));
        }
        Collections.sort(names);
        return "[" + String.join(",", names) + "]";
    }

    private static String safeName(String name) {
        return name != null && name.length() <= MAX_NAME_LENGTH && NAME.matcher(name).matches() ? name : REDACTED;
    }

    private static boolean omitSubtree(String namespace) {
        if (namespace == null || namespace.isEmpty()) return false;
        if (namespace.length() > MAX_NAMESPACE_LENGTH || !NAMESPACE.matcher(namespace).matches()) return true;
        final String normalized = namespace.toLowerCase(Locale.ROOT);
        return normalized.contains("omemo") || normalized.contains("axolotl");
    }
}
