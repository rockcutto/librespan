package eu.siacs.conversations.crypto.axolotl;

import static eu.siacs.conversations.crypto.axolotl.OmemoTrustPresentationTest.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import eu.siacs.conversations.R;
import eu.siacs.conversations.databinding.ActivityContactDetailsBinding;
import eu.siacs.conversations.entities.Contact;
import eu.siacs.conversations.security.applock.AppLockController;
import eu.siacs.conversations.ui.ContactDetailsActivity;
import eu.siacs.conversations.ui.util.AvatarWorkerTask;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.utils.XmppUri;
import eu.siacs.conversations.services.XmppConnectionService;
import java.util.List;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.LooperMode;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 28, manifest = Config.NONE,
        shadows = ContactOmemoAsyncTest.NoAvatar.class)
@LooperMode(LooperMode.Mode.PAUSED)
public class ContactOmemoAsyncTest {
    @Implements(AvatarWorkerTask.class)
    public static class NoAvatar {
        @Implementation
        protected static void loadAvatar(eu.siacs.conversations.services.AvatarService.Avatarable item,
                                         android.widget.ImageView image, int size) {}
    }

    @Test public void profilePaintsWhileMetadataIsBlockedAndCoalescesRequests() throws Exception {
        var active = key();
        var inactive = key();
        var bad = key();
        try (var e = new Env((account, db) -> {
            db.put(account, PEER, active, FingerprintStatus.createActiveVerified(true));
            db.put(account, PEER, inactive, FingerprintStatus.createActiveTrusted().toInactive());
            db.put(account, PEER, bad, FingerprintStatus.createActiveTrusted());
            db.db.execSQL("UPDATE identities SET trust='COMPROMISED' WHERE fingerprint=?",
                    new Object[]{fp(bad)});
        })) {
            e.session(1, active);
            e.session(2, inactive);
            e.session(3, bad);
            final int normalizations = e.db.normalizations.get();
            e.db.beforeNormalize = () -> fail("Presentation attempted trust normalization");
            var profile = Robolectric.buildActivity(ContactDetailsActivity.class).get();
            profile.setTheme(R.style.Theme_Conversations3);
            set(e.service, XmppConnectionService.class, "accounts", List.of(e.account));
            profile.xmppConnectionService = e.service;
            profile.xmppConnectionServiceBound = true;
            AppLockController.setEnabledAfterAuthentication(profile, false);
            var binding = ActivityContactDetailsBinding.inflate(LayoutInflater.from(profile));
            profile.getWindow().setContentView(binding.getRoot());
            set(profile, ContactDetailsActivity.class, "binding", binding);
            Contact contact = e.account.getRoster().getContact(Jid.of(PEER));
            set(profile, ContactDetailsActivity.class, "contact", contact);
            set(profile, ContactDetailsActivity.class, "contactOmemoForeground", true);
            set(profile, ContactDetailsActivity.class, "messageFingerprint", fp(active));
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            AtomicInteger loads = new AtomicInteger();
            e.db.beforeIdentityRead = () -> {
                assertNotSame(Looper.getMainLooper(), Looper.myLooper());
                loads.incrementAndGet();
                entered.countDown();
                await(release);
            };
            try {
                invoke(profile, "populateView");
                await(entered);
                assertEquals(contact.getDisplayName(), binding.detailsContactName.getText().toString());
                assertEquals(profile.getString(R.string.trust_ux_summary_loading),
                        binding.encryptionStatus.getText().toString());
                for (int i = 0; i < 32; i++) invoke(profile, "requestContactOmemo");
                assertEquals(1, loads.get());
                release.countDown();
                e.drainWorker();
                shadowOf(Looper.getMainLooper()).idle();
                assertEquals(1, loads.get());
                assertEquals(1, binding.detailsContactKeys.getChildCount());
                assertEquals(FingerprintStatus.Trust.VERIFIED_X509,
                        ((FingerprintStatus) binding.detailsContactKeys.getChildAt(0)
                                .getTag(R.id.TAG_FINGERPRINT_STATUS)).getTrust());
                assertEquals(View.VISIBLE, binding.showInactiveDevices.getVisibility());
                set(profile, ContactDetailsActivity.class, "showInactiveOmemo", true);
                invoke(profile, "requestContactOmemo");
                assertEquals(2, binding.detailsContactKeys.getChildCount());
                assertEquals(normalizations, e.db.normalizations.get());

                e.db.beforeIdentityRead = () -> { throw new IllegalStateException("fixture read error"); };
                e.crypto.getContactUiTrustResolver().invalidate();
                invoke(profile, "requestContactOmemo");
                e.drainWorker();
                shadowOf(Looper.getMainLooper()).idle();
                assertEquals(profile.getString(R.string.trust_ux_summary_unavailable),
                        binding.encryptionStatus.getText().toString());
                assertEquals(0, binding.detailsContactKeys.getChildCount());

                var replacement = key();
                e.db.put(e.account, PEER, replacement, FingerprintStatus.createActiveTrusted());
                e.session(1, replacement);
                set(profile, ContactDetailsActivity.class, "qrSelectedAccountUuid", e.account.getUuid());
                set(profile, ContactDetailsActivity.class, "qrSelectedDeviceId", 1);
                set(profile, ContactDetailsActivity.class, "qrSelectedFingerprint", fp(active));
                Method verify = ContactDetailsActivity.class.getDeclaredMethod("processFingerprintVerification", XmppUri.class);
                verify.setAccessible(true);
                verify.invoke(profile, new XmppUri("xmpp:" + PEER + "?omemo-sid-1=" + fp(active).substring(2)));
                assertFalse(e.db.getFingerprintStatus(e.account, fp(replacement)).isVerified());
                assertNull(get(profile, ContactDetailsActivity.class, "qrSelectedFingerprint"));
            } finally {
                release.countDown();
                set(profile, ContactDetailsActivity.class,
                        "contactOmemoForeground", false);
                invoke(profile, "requestContactOmemo");
                profile.finish();
            }
        }
    }

    @Test public void replacedFingerprintInvalidatesWorkerAndKeepsChangedWarning() throws Exception {
        var first = key();
        var replacement = key();
        try (var e = new Env((account, db) -> {
            db.put(account, PEER, first, FingerprintStatus.createActiveTrusted());
            db.put(account, PEER, replacement, FingerprintStatus.createActiveTrusted());
        })) {
            e.session(4, first);
            var resolver = e.crypto.getContactUiTrustResolver();
            Object lease = new Object();
            resolver.request(PEER, lease, false);
            e.drainWorker();
            assertEquals(OmemoTrustUxStore.State.NEW,
                    resolver.request(PEER, lease, false).details.devices.get(0).uxState);

            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            AtomicBoolean firstRead = new AtomicBoolean(true);
            e.db.afterStatusRead = (fingerprint, status) -> {
                if (fp(first).equals(fingerprint) && firstRead.compareAndSet(true, false)) {
                    entered.countDown();
                    await(release);
                }
            };
            try {
                resolver.invalidate();
                var obsolete = resolver.request(PEER, lease, false);
                await(entered);
                e.session(4, replacement);
                assertFalse(resolver.isCurrent(obsolete, PEER, lease));
                resolver.release(PEER, lease);
                release.countDown();
                e.drainWorker();
                assertFalse(resolver.isCurrent(obsolete, PEER, lease));
                Object reopened = new Object();
                resolver.request(PEER, reopened, false);
                e.drainWorker();
                var current = resolver.request(PEER, reopened, false);
                assertEquals(fp(replacement), current.details.devices.get(0).fingerprint);
                assertEquals(OmemoTrustUxStore.State.CHANGED, current.details.devices.get(0).uxState);
                assertFalse(e.crypto.verifyContactFingerprint(Jid.of(PEER), 4, fp(first)));
                assertFalse(e.db.getFingerprintStatus(e.account, fp(replacement)).isVerified());
            } finally {
                release.countDown();
            }
        }
    }

    private static void invoke(ContactDetailsActivity profile, String name) throws Exception {
        Method method = ContactDetailsActivity.class.getDeclaredMethod(name);
        method.setAccessible(true);
        method.invoke(profile);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue("worker barrier timed out", latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }
}
