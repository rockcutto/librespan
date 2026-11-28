package eu.siacs.conversations.persistance;

import static org.junit.Assert.*;

import android.os.Looper;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.xmpp.Jid;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class DraftAttributesPersistenceContentionTest {
    @Test public void settersFinishWhileOrdinaryWriteIsBlocked() throws Exception {
        assertSettersFinish(false);
    }

    @Test public void settersFinishWhileCheckedWriteIsBlocked() throws Exception {
        assertSettersFinish(true);
    }

    private void assertSettersFinish(boolean checked) throws Exception {
        final CountDownLatch insideWrite = new CountDownLatch(1);
        final CountDownLatch settersDone = new CountDownLatch(1);
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        final Account account = new Account(Jid.of("owner@example.test"), "");
        final Conversation room = new Conversation("test", account, Jid.of("room@example.test"),
                Conversation.MODE_MULTI, null);
        final DatabaseBackendImpl driver = new DatabaseBackendImpl(
                RuntimeEnvironment.getApplication(), "synthetic-test-key") {
            @Override int updateConversationRow(Conversation.AttributeWrite write) {
                insideWrite.countDown();
                try {
                    // Bound the failure path so the baseline cannot hang the test process.
                    assertTrue("Persistence returned before the setters finished",
                            settersDone.await(5, TimeUnit.SECONDS));
                    return 1;
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }
        };
        try {
            Future<?> persisted = worker.submit(() -> {
                if (checked) {
                    assertTrue(room.persistMucRecoveryAnchor(null, driver::updateConversationForMam));
                } else {
                    driver.updateConversation(room);
                }
            });
            assertTrue(insideWrite.await(5, TimeUnit.SECONDS));
            assertSame(Looper.getMainLooper(), Looper.myLooper());
            assertTrue(room.setNextMessage("draft"));
            assertTrue(room.setAttribute("other", "new"));
            assertTrue(room.getLongAttribute("next_message_timestamp", 0) > 0);
            assertFalse(room.getAttributes().has("next_message"));
            settersDone.countDown();
            persisted.get(5, TimeUnit.SECONDS);
        } finally {
            settersDone.countDown();
            worker.shutdownNow();
        }
    }
}
