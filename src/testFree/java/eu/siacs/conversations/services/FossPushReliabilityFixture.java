package eu.siacs.conversations.services;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.xmpp.Jid;
import im.conversations.android.xmpp.model.stanza.Iq;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import javax.crypto.spec.SecretKeySpec;
import org.robolectric.RuntimeEnvironment;

/** Real store, AES-GCM and preferences; only the platform key source and commit result are controlled. */
final class FossPushReliabilityFixture {
    final Context context = RuntimeEnvironment.getApplication();
    final AtomicInteger failures = new AtomicInteger(), commits = new AtomicInteger(), failAt = new AtomicInteger();
    final SharedPreferences raw = context.getSharedPreferences("push-test-" + UUID.randomUUID(), 0);
    final SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(
            SharedPreferences.class.getClassLoader(), new Class<?>[]{SharedPreferences.class}, (p, m, a) -> {
                if (!m.getName().equals("edit")) return invoke(m, raw, a);
                SharedPreferences.Editor real = raw.edit();
                return Proxy.newProxyInstance(SharedPreferences.Editor.class.getClassLoader(),
                        new Class<?>[]{SharedPreferences.Editor.class}, (e, method, args) -> {
                    if (method.getName().equals("commit")) {
                        commits.incrementAndGet();
                        boolean committed = real.commit(); // Android-style memory change even on failure.
                        if (commits.get()==failAt.get()) return false;
                        if (failures.get() > 0) { failures.decrementAndGet(); return false; }
                        return committed;
                    }
                    Object result = invoke(method, real, args);
                    return result instanceof SharedPreferences.Editor ? e : result;
                });
            });
    final FossPushStore.KeySource keys = create -> new SecretKeySpec(new byte[16], "AES");
    final FossPushStore store = new FossPushStore(prefs, keys);
    static Object invoke(java.lang.reflect.Method m, Object o, Object[] a) throws Throwable {
        try { return m.invoke(o, a); } catch (InvocationTargetException e) { throw e.getCause(); }
    }
    FossPushStore other() { return new FossPushStore(prefs, keys); }
    FossPushStore.Record ready() { return ready("fixture-account"); }
    FossPushStore.Record ready(String uuid) {
        FossPushStore.Record r = new FossPushStore.Record();
        r.accountUuid = uuid; r.generation = "generation-1";
        r.confirmedGeneration = r.generation; r.subscriptionOwner="subscription-"+UUID.randomUUID(); r.enabled = true; r.phase = "connected";
        r.mode = "external"; r.distributor = "test.distributor";
        r.token = "test-token-"+UUID.randomUUID();
        r.endpoint = "https://push.example.test/fixture"; r.service = "push.example.test";
        r.node = "node"; r.secret = "secret"; r.publicKey = "public";
        r.privateKey = "private"; r.auth = "auth"; r.renewConfirmedAt = 1;
        store.write(r); return r;
    }
    static class Online extends Account {
        boolean online = true;
        Online() { super(Jid.of("fixture@example.test/device"), "fixture"); }
        @Override public boolean isOnlineAndConnected() { return online; }
    }
    static class Service extends XmppConnectionService {
        final List<Iq> requests = new ArrayList<>();
        final List<Consumer<Iq>> callbacks = new ArrayList<>();
        boolean sendFailure;
        Account boundAccount;
        @Override public Account findAccountByUuid(String uuid) { return boundAccount!=null && boundAccount.getUuid().equals(uuid)?boundAccount:null; }
        @Override public eu.siacs.conversations.generator.IqGenerator getIqGenerator() { return new eu.siacs.conversations.generator.IqGenerator(this); }
        Service() { attachBaseContext(RuntimeEnvironment.getApplication()); }
        @Override public void sendIqPacket(Account a, Iq request, Consumer<Iq> callback, Long timeout) {
            if (sendFailure) throw new IllegalStateException("controlled send failure");
            requests.add(request); callbacks.add(callback);
        }
        Iq result(int index) { Iq result = new Iq(Iq.Type.RESULT); result.setId(requests.get(index).getId()); return result; }
    }
}
