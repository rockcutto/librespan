package eu.siacs.conversations.services;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.ContentValues;
import eu.siacs.conversations.BuildConfig;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.ui.diagnostics.UiPerformanceDiagnostics;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.MamArchiveIdentity;
import im.conversations.android.xmpp.model.stanza.Iq;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * The MUC join probe must reach the exported UI Performance report, stay there until export, keep
 * event order, and never carry identifiers or content.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class MucJoinDiagnosticsReportTest {
    private static final String[] EVENTS = {"MUC_PRESENCE_SENT", "MUC_DISCO_APPLIED",
            "MUC_DISCO_FAILED_JOIN_ANYWAY", "MUC_LIVE_STANZA", "MUC_DUPLICATE_ADMISSION"};
    private static final long REPLAY_TIME_OFFSET = 80_000L;

    @Before
    public void freshStore() {
        assumeTrue("the probe exists in DEBUG builds only", BuildConfig.DEBUG);
        MucJoinDiagnostics.clearForTest();
    }

    /** A room that advertises nothing (mam=false sid=false occupant=false): join sends history since. */
    private static MamTestHarness joinRoomAdvertisingNothing() throws Exception {
        final var h = new MamTestHarness();
        h.service.joinMuc(h.f.room);
        final Iq disco = new Iq(Iq.Type.RESULT);
        disco.addChild("query", Namespace.DISCO_INFO);
        h.service.iqs.get(h.service.iqs.size() - 1).accept(disco);
        h.f.selfPresence();
        return h;
    }

    /** Discovery fails with an error reply, so onFetchFailed joins anyway. */
    private static MamTestHarness joinWithFailedDiscovery() throws Exception {
        final var h = new MamTestHarness();
        h.service.joinMuc(h.f.room);
        h.service.iqs.get(h.service.iqs.size() - 1).accept(new Iq(Iq.Type.ERROR));
        return h;
    }

    private static Message storedDelivery(MamTestHarness h) {
        h.parser.accept(h.live(80, h.floorTime + REPLAY_TIME_OFFSET));
        final Message stored = h.service.rows.values().iterator().next();
        assertNotNull(stored);
        return stored;
    }

    /** One of everything: the five event types, from two real joins plus one parsed live stanza. */
    private static MamTestHarness recordEveryEvent() throws Exception {
        joinWithFailedDiscovery();
        final var h = joinRoomAdvertisingNothing();
        final Message stored = storedDelivery(h);
        final Message weakPeer = new Message(h.f.room, "unrelated", Message.ENCRYPTION_NONE);
        weakPeer.setTime(stored.getTimeSent() - 2_000L);
        MucJoinDiagnostics.admittedWithoutRoomId(h.f.room, stored, List.of(weakPeer));
        return h;
    }

    private static String exported() {
        final String report = UiPerformanceDiagnostics.report();
        final int start = report.indexOf("\nMUC join\n");
        assertTrue("the exported report has a MUC join section", start >= 0);
        return report.substring(start);
    }

    private static List<Long> sequence(String section) {
        final List<Long> seq = new ArrayList<>();
        final Matcher m = Pattern.compile("^seq=(\\d+) ", Pattern.MULTILINE).matcher(section);
        while (m.find()) seq.add(Long.parseLong(m.group(1)));
        return seq;
    }

    @Test
    public void emptyStoreAddsNothingToTheReport() {
        assertEquals("", MucJoinDiagnostics.report());
        assertFalse(UiPerformanceDiagnostics.report().contains("MUC join"));
    }

    @Test
    public void allFiveEventTypesAppearInTheExportedReport() throws Exception {
        recordEveryEvent();
        final String section = exported();
        for (final String event : EVENTS) assertTrue(event, section.contains(" " + event + " "));
    }

    @Test
    public void presenceRecordsTheAnchorAndTheDiscoveryStateThatDistinguishTheCauses() throws Exception {
        recordEveryEvent();
        final String section = exported();
        assertTrue(section.contains("MUC_PRESENCE_SENT"));
        // The empty room: history since a floor, discovery completed first, nothing advertised.
        assertTrue(section, section.matches("(?s).*MUC_PRESENCE_SENT join=\\d+ room=\\d+ history=since "
                + "floor_age_ms=\\S+ floor_source=ZERO .*disco=true mam=false sid=false occupant=false.*"));
        // Failed discovery: presence went out with no discovery result at all.
        assertTrue(section, section.matches("(?s).*MUC_DISCO_FAILED_JOIN_ANYWAY join=\\d+ room=\\d+ error=none disco=false.*"));
        assertTrue(section, section.matches("(?s).*MUC_DISCO_APPLIED join=\\d+ room=\\d+ presence_sent=false .*"));
        assertTrue(section, section.matches("(?s).*MUC_LIVE_STANZA join=\\d+ room=\\d+ m=\\d+ delay=true .*"
                + "wire_id=false .*client_id=true.*"));
        assertTrue(section, section.matches("(?s).*MUC_DUPLICATE_ADMISSION join=\\d+ room=\\d+ m=\\d+ reason=room_id_null "
                + ".*weak_candidates=1 cand0=\\[.*,d_ms=-2000\\].*"));
    }

    @Test
    public void eventsKeepChronologicalOrder() throws Exception {
        recordEveryEvent();
        final String section = exported();

        final List<Long> seq = sequence(section);
        assertTrue(seq.size() >= 6);
        for (int i = 1; i < seq.size(); ++i) assertTrue("seq increases", seq.get(i) > seq.get(i - 1));

        final Matcher wall = Pattern.compile("wall_ms=(\\d+) ").matcher(section);
        long previous = 0;
        while (wall.find()) {
            final long now = Long.parseLong(wall.group(1));
            assertTrue("wall clock never runs backwards within the export", now >= previous);
            previous = now;
        }

        // Causal order of the room that joined with discovery: disco, then presence, then the
        // replayed stanza, then its admission. The failed join came first of all.
        final int failed = section.indexOf("MUC_DISCO_FAILED_JOIN_ANYWAY");
        final int disco = section.indexOf("MUC_DISCO_APPLIED");
        final int presence = section.lastIndexOf("MUC_PRESENCE_SENT");
        final int live = section.indexOf("MUC_LIVE_STANZA");
        final int admission = section.indexOf("MUC_DUPLICATE_ADMISSION");
        assertTrue(failed >= 0 && failed < disco);
        assertTrue(disco < presence);
        assertTrue(presence < live);
        assertTrue(live < admission);
    }

    @Test
    public void joinEventsSurviveUnrelatedMamDiagnosticsAndAReplayBurst() throws Exception {
        final var h = recordEveryEvent();
        // 1) Unrelated MAM diagnostics fill and wrap their own 256-line buffer many times.
        for (int i = 0; i < 1_000; ++i) MamDiagnostics.archiveExtensionRejection("t_us=" + i + " event=FLOOD");
        // 2) A large replay burst wraps the per-message store of this probe.
        final var packet = h.live(80, h.floorTime + REPLAY_TIME_OFFSET);
        final var wire = MamArchiveIdentity.inspect(packet, h.f.room.getJid().asBareJid(), false);
        for (int i = 0; i < 600; ++i) {
            final Message burst = new Message(h.f.room, "burst", Message.ENCRYPTION_NONE);
            burst.setTime(h.floorTime + REPLAY_TIME_OFFSET + i);
            MucJoinDiagnostics.liveStanza(h.f.room, burst, packet, null, null, false, 0, wire, false);
        }

        final String section = exported();
        for (final String event : new String[]{"MUC_PRESENCE_SENT", "MUC_DISCO_APPLIED", "MUC_DISCO_FAILED_JOIN_ANYWAY"}) {
            assertTrue(event + " survives", section.contains(" " + event + " "));
        }
        final int liveLines = section.split("MUC_LIVE_STANZA", -1).length - 1;
        assertTrue("per-message store stays bounded: " + liveLines, liveLines <= 256);
        final Matcher dropped = Pattern.compile("dropped_messages=(\\d+)").matcher(section);
        assertTrue(dropped.find());
        assertTrue("the drop is reported, not silent", Long.parseLong(dropped.group(1)) > 300);
        assertTrue("the oldest per-message events are the ones dropped", !section.contains("MUC_DUPLICATE_ADMISSION"));
    }

    @Test
    public void staleLiveTrafficOutsideTheReplayWindowIsNotRecorded() throws Exception {
        final var h = joinRoomAdvertisingNothing();
        final var packet = h.live(80, h.floorTime);
        final var wire = MamArchiveIdentity.inspect(packet, h.f.room.getJid().asBareJid(), false);
        MucJoinDiagnostics.clearForTest();
        // A message from a room whose join was never recorded in this probe has no replay window.
        final Message late = new Message(h.f.room, "late", Message.ENCRYPTION_NONE);
        MucJoinDiagnostics.liveStanza(h.f.room, late, packet, null, null, false, 0, wire, false);
        assertEquals("", MucJoinDiagnostics.report());
    }

    @Test
    public void noIdentifierOrContentReachesTheExport() throws Exception {
        final var h = recordEveryEvent();
        final String section = exported();
        final String report = UiPerformanceDiagnostics.report();

        assertFalse("no JID of any kind", section.contains("@"));
        assertFalse(section.contains(h.f.room.getJid().asBareJid().toString()));
        assertFalse(section.contains(h.f.account.getJid().asBareJid().toString()));
        assertFalse(section.contains("conference.example"));
        assertFalse(section.contains("example"));
        assertFalse("stanza id / archive id", section.contains("archive-80") || section.contains("message-80"));
        assertFalse("message body", section.contains("synthetic 80") || section.contains("unrelated"));
        assertFalse("delay stamp", section.contains(java.time.Instant.ofEpochMilli(h.floorTime + REPLAY_TIME_OFFSET).toString()));
        for (final Message row : h.f.room.snapshotMessages()) assertNoUuid(report, row);
        for (final Message row : h.service.rows.values()) assertNoUuid(report, row);
        // Only numbers, booleans and fixed vocabulary remain on the lines.
        for (final String line : section.split("\n")) {
            if (line.startsWith("seq=")) assertTrue(line, line.matches("seq=\\d+ wall_ms=\\d+ MUC_[A-Z_]+ [A-Za-z0-9_=,.\\[\\] -]+"));
        }
    }

    private static void assertNoUuid(String report, Message row) {
        final String uuid = row.getUuid();
        if (uuid == null) return;
        assertFalse("uuid", report.contains(uuid));
        assertFalse("uuid prefix", report.contains(uuid.substring(0, 8)));
    }

    @Test
    public void errorConditionsAreReducedToAKnownClass() throws Exception {
        final var h = new MamTestHarness();
        h.service.joinMuc(h.f.room);
        MucJoinDiagnostics.joinWithoutDisco(h.f.room.getMucOptions(), "item-not-found");
        MucJoinDiagnostics.joinWithoutDisco(h.f.room.getMucOptions(), "secret-room-name@example");
        final String section = exported();
        assertTrue(section.contains("error=item-not-found"));
        assertTrue(section.contains("error=other"));
        assertFalse(section.contains("secret-room-name"));
    }
}
