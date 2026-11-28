package eu.siacs.conversations.ui;

import static org.junit.Assert.*;
import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import eu.siacs.conversations.R;
import eu.siacs.conversations.entities.Account;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

@RunWith(RobolectricTestRunner.class)
@Config(application=Application.class, manifest=Config.NONE, sdk=28)
@LooperMode(LooperMode.Mode.PAUSED)
public class OmemoComposerHintPublicationTest {
    @Test public void blockedReadLeavesRealComposerUsableAndOnlyCurrentGenerationCanUpgrade() throws Exception {
        try (OmemoBannerAntiFlickerTest.Env e = new OmemoBannerAntiFlickerTest.Env()) {
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            AtomicInteger reads = new AtomicInteger();
            ExecutorService worker = Executors.newSingleThreadExecutor();
            Handler main = new Handler(Looper.getMainLooper());
            OmemoTrustUiResolver resolver = new OmemoTrustUiResolver(new OmemoTrustUiResolver.Revision(),
                    worker, main::post, name -> {
                        reads.incrementAndGet();
                        entered.countDown();
                        if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("barrier");
                        return new OmemoTrustUiResolver.Presentation(OmemoTrustChatState.HIDDEN,
                                OmemoTrustUiResolver.X509.YES);
                    }, OmemoTrustUiResolver.Trace.NONE);
            try {
                OmemoBannerAntiFlickerTest.Crypto crypto = new OmemoBannerAntiFlickerTest.Crypto(
                        e.account, e.service, e.worker) {
                    @Override public OmemoTrustUiResolver getUiTrustResolver() { return resolver; }
                };
                e.owners.add(crypto);
                OmemoBannerAntiFlickerTest.set(e.account, Account.class, "axolotlService", crypto);
                e.binding.textinput.setText("draft");
                e.binding.textinput.setSelection(2);
                e.fragment.updateChatMsgHint();
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                e.update();
                e.fragment.updateChatMsgHint();
                assertEquals(e.host.getString(R.string.send_omemo_message), e.binding.textinput.getHint().toString());
                assertFalse(rendered(e));
                release.countDown();
                worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
                e.advance(0);
                assertTrue(rendered(e));
                assertEquals(1, reads.get());
                assertEquals("draft", e.binding.textinput.getText().toString());
                assertEquals(2, e.binding.textinput.getSelectionStart());
                assertEquals(0, e.service.historyLoads);
                e.conversation.setAttribute(eu.siacs.conversations.entities.Conversation.ATTRIBUTE_CORRECTING_MESSAGE, "editing");
                e.update();
                assertFalse(rendered(e));
                e.conversation.setAttribute(eu.siacs.conversations.entities.Conversation.ATTRIBUTE_CORRECTING_MESSAGE, (String) null);
                e.update();
                assertTrue(rendered(e));
                resolver.beginMutation();
                try {
                    e.advance(0);
                    assertFalse(rendered(e));
                } finally { resolver.endMutation(); }
            } finally {
                release.countDown();
                resolver.close();
                worker.shutdownNow();
            }
        }
    }

    private boolean rendered(OmemoBannerAntiFlickerTest.Env e) throws Exception {
        return (Boolean) OmemoBannerAntiFlickerTest.get(e.fragment, ConversationFragment.class, "omemoComposerX509");
    }
}
