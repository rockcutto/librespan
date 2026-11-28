package eu.siacs.conversations.entities;

import static org.junit.Assert.*;
import android.app.Activity;
import android.app.Application;
import android.content.pm.PackageManager;
import android.os.Looper;
import eu.siacs.conversations.ui.util.SendButtonAction;
import eu.siacs.conversations.ui.util.SendButtonTool;
import eu.siacs.conversations.utils.UIHelper;
import eu.siacs.conversations.xmpp.Jid;
import java.util.concurrent.*;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class,sdk=34)
public class ConversationAttributesConcurrencyTest {
    private Conversation chat() {
        return new Conversation("chat", new Account(Jid.of("me@example.test"), ""),
                Jid.of("peer@example.test"), Conversation.MODE_SINGLE, null);
    }

    @Test public void ordinaryComposerFinishesWhileBothMonitorsRemainOwned() throws Exception {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        Shadows.shadowOf(activity.getPackageManager()).setSystemFeature(PackageManager.FEATURE_MICROPHONE,true);
        Conversation c = chat();
        c.add(new Message(c,"history",Message.ENCRYPTION_NONE));
        String hint = UIHelper.getMessageHint(activity,c);
        CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        Future<Boolean> owner = worker.submit(() -> {
            synchronized (c.getAttributesLock()) {
                synchronized (c.messages) {
                    held.countDown();
                    return release.await(5,TimeUnit.SECONDS);
                }
            }
        });
        try {
            assertTrue(held.await(5,TimeUnit.SECONDS));
            assertSame(Looper.getMainLooper(),Looper.myLooper());
            assertEquals(SendButtonAction.TEXT,SendButtonTool.getAction(activity,c,"hello"));
            assertEquals(SendButtonAction.RECORD_VOICE,SendButtonTool.getAction(activity,c,""));
            assertNull(c.getCorrectingMessage());
            assertEquals(hint,UIHelper.getMessageHint(activity,c));
            assertFalse(owner.isDone());
        } finally {
            release.countDown(); worker.shutdown();
        }
        assertTrue(owner.get(5,TimeUnit.SECONDS));
    }

    @Test public void parallelWritersPreserveUnknownValuesAndRoundTrip() throws Exception {
        Conversation c = chat();
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> a=pool.submit(()->{go.await();for(int i=0;i<100;i++)c.setAttribute("a",String.valueOf(i));return null;});
            Future<?> b=pool.submit(()->{go.await();for(int i=0;i<100;i++)c.setAttribute("b",String.valueOf(i));return null;});
            go.countDown();a.get(5,TimeUnit.SECONDS);b.get(5,TimeUnit.SECONDS);
        } finally {pool.shutdownNow();}
        String json=c.getContentValues().getAsString(Conversation.ATTRIBUTES);
        Conversation restored=new Conversation(c.getUuid(),"chat",null,c.getAccount().getUuid(),c.getJid(),
                1,Conversation.STATUS_AVAILABLE,Conversation.MODE_SINGLE,json,null);
        assertEquals(99,restored.getLongAttribute("a",-1));
        assertEquals(99,restored.getLongAttribute("b",-1));
        assertFalse(restored.setAttribute("a","99"));
        assertTrue(restored.setAttribute("a",(String)null));
        assertFalse(restored.setAttribute("a",(String)null));
    }

    @Test public void jsonCopiesCannotMutateNestedValues() throws Exception {
        Conversation c=chat();
        c.setAttribute("list",java.util.Collections.singletonList(Jid.of("peer@example.test/r")));
        JSONObject snapshot=c.getAttributes();
        snapshot.getJSONArray("list").put(0,"other");
        assertEquals("peer@example.test",c.getAttributes().getJSONArray("list").getString(0));
        snapshot.put(Conversation.ATTRIBUTE_CORRECTING_MESSAGE,"other");
        assertNull(c.getAttribute(Conversation.ATTRIBUTE_CORRECTING_MESSAGE));
    }

    @Test public void correctionUsesCurrentConversationAndResidentHistory() {
        Conversation c=chat();Activity activity=Robolectric.buildActivity(Activity.class).setup().get();
        Message first=new Message(c,"first",Message.ENCRYPTION_NONE);
        Message second=new Message(c,"second",Message.ENCRYPTION_NONE);
        c.add(first);c.add(second);c.setCorrectingMessage(first);
        assertEquals(SendButtonAction.CANCEL,SendButtonTool.getAction(activity,c,"first"));
        c.setAttribute(Conversation.ATTRIBUTE_CORRECTING_MESSAGE,second.getUuid());
        assertSame(second,c.getCorrectingMessage());
        assertEquals(SendButtonAction.TEXT,SendButtonTool.getAction(activity,c,"first"));
        assertNull(chat().getCorrectingMessage());
        c.clearMessages();assertNull(c.getCorrectingMessage());
        c.setCorrectingMessage(null);assertNull(c.getAttribute(Conversation.ATTRIBUTE_CORRECTING_MESSAGE));
    }

    @Test public void readersSeeOnlyCompleteListVersionsWhileSerializing() throws Exception {
        Conversation chat = chat();
        Jid one = Jid.of("one@example.test"), two = Jid.of("two@example.test");
        chat.setAttribute("targets", java.util.Arrays.asList(one, one));
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> writer = worker.submit(() -> {
                start.await();
                for (int i = 0; i < 200; i++) {
                    Jid value = i % 2 == 0 ? one : two;
                    chat.setAttribute("targets", java.util.Arrays.asList(value, value));
                }
                return null;
            });
            start.countDown();
            for (int i = 0; i < 200; i++) {
                org.json.JSONArray list = new JSONObject(chat.getContentValues()
                        .getAsString(Conversation.ATTRIBUTES)).getJSONArray("targets");
                assertEquals(2, list.length());
                assertEquals(list.getString(0), list.getString(1));
            }
            writer.get(5, TimeUnit.SECONDS);
        } finally { worker.shutdownNow(); }
    }

    @Test public void loadedJsonRetainsTypesAndDefaults() throws Exception {
        Conversation source = chat();
        String json = "{\"flag\":true,\"long\":9223372036854775806,\"nested\":{\"n\":1},\"nil\":null}";
        Conversation c = new Conversation(source.getUuid(), "chat", null, source.getAccount().getUuid(),
                source.getJid(), 1, Conversation.STATUS_AVAILABLE, Conversation.MODE_SINGLE, json, null);
        assertTrue(c.getBooleanAttribute("flag",false));
        assertEquals(Long.MAX_VALUE-1,c.getLongAttribute("long",0));
        assertEquals(-1,c.getLongAttribute("missing",-1));
        c.setAttribute("extra",true);
        JSONObject persisted = new JSONObject(c.getContentValues().getAsString(Conversation.ATTRIBUTES));
        assertTrue(persisted.isNull("nil"));
        assertEquals(1,persisted.getJSONObject("nested").getInt("n"));
        assertEquals(Boolean.TRUE,persisted.get("flag"));
    }
}
