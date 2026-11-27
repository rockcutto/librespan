package eu.siacs.conversations.ui;

import static org.junit.Assert.*;
import android.app.Application;
import android.content.Intent;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.xmpp.Jid;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 28, manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
public class ConversationFragmentOmemoUiLifecycleTest {
    public static class Fragment extends ConversationFragment {
        int sends;
        @Override protected void sendMessage(Message message) { sends++; }
    }
    @Test public void returningFromChatKeyReviewAfterViewRetirementPreservesDraftAndNeverSends() throws Exception {
        Fragment fragment = new Fragment();
        Account account = new Account(Jid.of("owner@example.test"), "fixed-test-password");
        Conversation conversation = new Conversation("test", account, Jid.of("peer@example.test"), Conversation.MODE_SINGLE, null);
        conversation.setDraftMessage("fixed saved draft");
        Field current = ConversationFragment.class.getDeclaredField("conversation"); current.setAccessible(true); current.set(fragment, conversation);
        Field code = ConversationFragment.class.getDeclaredField("REQUEST_TRUST_KEYS_CHAT_UI"); code.setAccessible(true);
        Method result = ConversationFragment.class.getDeclaredMethod("handlePositiveActivityResult", int.class, Intent.class); result.setAccessible(true);
        result.invoke(fragment, code.getInt(null), new Intent());
        // A send attempt would also dereference the deliberately retired/null editor in this path.
        assertEquals(0, fragment.sends); assertEquals("fixed saved draft", conversation.getDraftMessage());
        Field resolver = ConversationFragment.class.getDeclaredField("omemoUiTrustResolver"); resolver.setAccessible(true);
        assertNull(resolver.get(fragment));
    }
}
