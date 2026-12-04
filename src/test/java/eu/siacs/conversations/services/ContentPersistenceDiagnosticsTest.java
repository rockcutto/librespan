package eu.siacs.conversations.services;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

public class ContentPersistenceDiagnosticsTest {
    @Test
    public void stackUsesCodeSymbolsWithoutPathsOrUnrecognizedFrames() {
        final var frames = new StackTraceElement[] {
                new StackTraceElement("private.customer.Chat", "room@example.test", "/private/path", 11),
                new StackTraceElement("eu.siacs.conversations.Database", "write", "/private/path", 12),
                new StackTraceElement("java.fake.Class", "id\nleak", "not exported", 13),
                new StackTraceElement("net.zetetic.database.sqlcipher.SQLiteOpenHelper",
                        "getWritableDatabase", "SQLiteOpenHelper.java", 278)
        };
        assertEquals("eu.siacs.conversations.Database.write:12"
                        + " <- net.zetetic.database.sqlcipher.SQLiteOpenHelper.getWritableDatabase:278",
                ContentPersistenceDiagnostics.symbols(frames));
    }

    @Test
    public void stackStopsAfterSevenFrames() {
        final var frames = new StackTraceElement[14];
        for (int i = 0; i < frames.length; i++) {
            frames[i] = new StackTraceElement("eu.siacs.conversations.Database", "frame" + i, "hidden", i);
        }
        final String stack = ContentPersistenceDiagnostics.symbols(frames);
        assertEquals(7, stack.split(" <- ").length);
        assertFalse(stack.contains("frame7"));
    }
}
