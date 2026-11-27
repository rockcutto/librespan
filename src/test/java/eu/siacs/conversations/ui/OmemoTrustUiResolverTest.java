package eu.siacs.conversations.ui;

import static org.junit.Assert.*;
import java.lang.reflect.Field;
import java.lang.ref.Reference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/** Deterministic component tests: explicit worker/main queues, no sleep or timing thresholds. */
public class OmemoTrustUiResolverTest {
    static final class Queue implements Executor {
        final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        int maximum;
        public void execute(Runnable task) { tasks.add(task); maximum = Math.max(maximum, tasks.size()); }
        void next() { assertFalse(tasks.isEmpty()); tasks.remove().run(); }
        void drain() { int budget = 64; while (!tasks.isEmpty()) { assertTrue("unbounded task chain", budget-- > 0); next(); } }
    }
    static final class Fixture {
        final Queue worker = new Queue(), main = new Queue();
        final AtomicInteger reads = new AtomicInteger();
        OmemoTrustChatState next = OmemoTrustChatState.TRUST_REQUIRED;
        Runnable during;
        boolean fail;
        final OmemoTrustUiResolver resolver = new OmemoTrustUiResolver(worker, main, contact -> {
            reads.incrementAndGet(); Runnable callback = during; during = null;
            if (callback != null) callback.run();
            if (fail) throw new IllegalStateException("fixed test read failure");
            return next;
        }, OmemoTrustUiResolver.Trace.NONE);
        OmemoTrustUiResolver.Snapshot request(String contact, Object lease) { return resolver.request(contact, lease, false); }
    }
    @Test public void coldLookupQueuesWorkWithoutCallingLoader() {
        Fixture f = new Fixture(); Object lease = new Object();
        OmemoTrustUiResolver.Snapshot s = f.request("A", lease);
        assertEquals(0, f.reads.get()); assertEquals(1, f.worker.tasks.size());
        assertEquals(OmemoTrustUiResolver.Status.PENDING, s.status);
        assertEquals(OmemoTrustChatState.CHECKING, s.state);
    }
    @Test public void oneHundredRefreshesCoalesceIntoOneReadThenUseImmutableSnapshot() {
        Fixture f = new Fixture(); Object lease = new Object();
        OmemoTrustUiResolver.Snapshot first = f.request("A", lease);
        for (int i = 0; i < 100; i++) assertSame(first, f.request("A", lease));
        assertEquals(1, f.worker.tasks.size()); f.worker.next();
        OmemoTrustUiResolver.Snapshot ready = f.request("A", lease);
        for (int i = 0; i < 100; i++) assertSame(ready, f.request("A", lease));
        assertEquals(1, f.reads.get()); assertTrue(f.worker.tasks.isEmpty());
        assertEquals(OmemoTrustChatState.TRUST_REQUIRED, ready.state);
    }
    @Test public void resultNotificationOnlyLooksUpBannerAndDoesNotCreateRefreshLoop() {
        Fixture f = new Fixture(); Object lease = new Object(); AtomicInteger publications = new AtomicInteger();
        OmemoTrustUiResolver.Listener listener = () -> {
            if (f.request("A", lease).status == OmemoTrustUiResolver.Status.READY) publications.incrementAndGet();
        };
        f.resolver.addListener(listener); f.request("A", lease); f.worker.next(); f.main.drain();
        assertEquals(1, publications.get()); assertEquals(1, f.reads.get());
        assertTrue(f.worker.tasks.isEmpty()); assertTrue(f.main.tasks.isEmpty());
        Reference.reachabilityFence(listener);
    }
    @Test public void slowAResultCannotPublishIntoB() {
        Fixture f = new Fixture(); Object a = new Object(), b = new Object();
        final Object[] current = {a}; List<OmemoTrustChatState> published = new ArrayList<>();
        OmemoTrustUiResolver.Listener listener = () -> {
            OmemoTrustUiResolver.Snapshot s = f.request("B", current[0]);
            if (s.status == OmemoTrustUiResolver.Status.READY && f.resolver.isCurrent(s, "B", current[0])) published.add(s.state);
        };
        f.resolver.addListener(listener); f.request("A", a);
        f.during = () -> { f.resolver.release("A", a); current[0] = b; f.request("B", b); };
        f.next = OmemoTrustChatState.HIDDEN; f.worker.next(); f.main.drain();
        assertTrue(published.isEmpty());
        f.next = OmemoTrustChatState.NO_ACTIVE_KEYS; f.worker.next(); f.main.drain();
        assertEquals(List.of(OmemoTrustChatState.NO_ACTIVE_KEYS), published);
        Reference.reachabilityFence(listener);
    }
    @Test public void aToBToARequiresNewLeaseEvenWhenContactNameMatches() {
        Fixture f = new Fixture(); Object oldA = new Object(), b = new Object(), newA = new Object();
        f.request("A", oldA);
        f.during = () -> {
            f.resolver.release("A", oldA); f.request("B", b); f.resolver.release("B", b);
            f.request("A", newA);
        };
        f.next = OmemoTrustChatState.HIDDEN; f.worker.next();
        assertEquals(OmemoTrustUiResolver.Status.PENDING, f.request("A", newA).status);
        f.next = OmemoTrustChatState.TRUST_REQUIRED; f.worker.next();
        assertEquals(OmemoTrustChatState.TRUST_REQUIRED, f.request("A", newA).state);
        assertEquals(2, f.reads.get());
    }
    @Test public void mutationDuringReadRejectsOldSuccessAndComputesCurrentGeneration() {
        Fixture f = new Fixture(); Object lease = new Object(); f.request("A", lease);
        f.during = () -> { f.resolver.beginMutation(); f.resolver.endMutation(); };
        f.next = OmemoTrustChatState.HIDDEN; f.worker.next();
        assertEquals(OmemoTrustChatState.CHECKING, f.request("A", lease).state);
        assertEquals(1, f.worker.tasks.size());
        f.next = OmemoTrustChatState.TRUST_REQUIRED; f.worker.next();
        assertEquals(OmemoTrustChatState.TRUST_REQUIRED, f.request("A", lease).state);
    }
    @Test public void pendingWriterInvalidatesReadySnapshotWithoutBlockingOrStartingRead() {
        Fixture f = new Fixture(); Object lease = new Object(); f.next = OmemoTrustChatState.HIDDEN;
        f.request("A", lease); f.worker.next(); OmemoTrustUiResolver.Snapshot old = f.request("A", lease);
        f.resolver.beginMutation();
        try {
            assertFalse(f.resolver.isCurrent(old, "A", lease));
            for (int i = 0; i < 100; i++) assertEquals(OmemoTrustChatState.CHECKING, f.request("A", lease).state);
            assertTrue(f.worker.tasks.isEmpty());
        } finally { f.resolver.endMutation(); }
        f.request("A", lease); f.worker.next(); assertEquals(2, f.reads.get());
    }
    @Test public void replacementServiceCannotAcceptOldSnapshotOrOldCompletion() {
        Fixture old = new Fixture(), replacement = new Fixture(); Object lease = new Object();
        OmemoTrustUiResolver.Snapshot pending = old.request("A", lease);
        old.during = () -> { old.resolver.close(); replacement.request("A", lease); };
        old.worker.next(); replacement.worker.next();
        OmemoTrustUiResolver.Snapshot fresh = replacement.request("A", lease);
        assertFalse(old.resolver.isCurrent(pending, "A", lease));
        assertFalse(replacement.resolver.isCurrent(pending, "A", lease));
        assertTrue(replacement.resolver.isCurrent(fresh, "A", lease));
    }
    @Test public void lateWriteFromClosedServiceInvalidatesTheReplacementThroughSharedRevision() {
        OmemoTrustUiResolver.Revision revision = new OmemoTrustUiResolver.Revision();
        Queue oldWorker = new Queue(), newWorker = new Queue(), main = new Queue();
        OmemoTrustUiResolver old = new OmemoTrustUiResolver(oldWorker, main, name -> OmemoTrustChatState.HIDDEN, OmemoTrustUiResolver.Trace.NONE, revision);
        OmemoTrustUiResolver replacement = new OmemoTrustUiResolver(newWorker, main, name -> OmemoTrustChatState.TRUST_REQUIRED, OmemoTrustUiResolver.Trace.NONE, revision);
        Object lease = new Object();
        OmemoTrustUiResolver.Listener listener = () -> replacement.request("A", lease, false);
        replacement.addListener(listener);
        replacement.request("A", lease, false); newWorker.next(); main.drain();
        OmemoTrustUiResolver.Snapshot ready = replacement.request("A", lease, false);
        old.close(); old.beginMutation();
        assertFalse(replacement.isCurrent(ready, "A", lease));
        main.drain(); assertTrue(newWorker.tasks.isEmpty());
        old.endMutation(); main.drain(); assertEquals(1, newWorker.tasks.size());
        newWorker.next(); main.drain();
        assertEquals(OmemoTrustChatState.TRUST_REQUIRED, replacement.request("A", lease, false).state);
        assertFalse(replacement.isClosed()); Reference.reachabilityFence(listener);
    }
    @Test public void destroyedViewReleasesLeaseAndWeakListenerBeforeQueuedDelivery() {
        Fixture f = new Fixture(); Object lease = new Object(); AtomicInteger touches = new AtomicInteger();
        OmemoTrustUiResolver.Listener listener = touches::incrementAndGet;
        f.resolver.addListener(listener); f.request("A", lease);
        f.during = () -> { f.resolver.removeListener(listener); f.resolver.release("A", lease); };
        f.worker.next(); f.main.drain(); assertEquals(0, touches.get());
        assertTrue(f.worker.tasks.isEmpty());
    }
    @Test public void oneHundredKeyChangesKeepOnlyOneCurrentRecomputation() {
        Fixture f = new Fixture(); Object lease = new Object(); AtomicInteger notices = new AtomicInteger();
        OmemoTrustUiResolver.Listener listener = notices::incrementAndGet;
        f.resolver.addListener(listener); f.request("A", lease);
        f.during = () -> { for (int i = 0; i < 100; i++) { f.resolver.beginMutation(); f.resolver.endMutation(); } };
        f.worker.next(); assertEquals(1, f.worker.tasks.size()); assertEquals(1, f.main.tasks.size());
        f.worker.next(); f.main.drain();
        assertEquals(2, f.reads.get()); assertEquals(1, f.worker.maximum);
        assertEquals(OmemoTrustUiResolver.Status.READY, f.request("A", lease).status);
        assertEquals(1, notices.get()); Reference.reachabilityFence(listener);
    }
    @Test public void failureIsUnavailableAndNeverNoActiveKeysOrTrustedSuccess() {
        Fixture f = new Fixture(); f.fail = true; Object lease = new Object();
        f.request("A", lease); f.worker.next(); OmemoTrustUiResolver.Snapshot error = f.request("A", lease);
        assertEquals(OmemoTrustUiResolver.Status.ERROR, error.status);
        assertEquals(OmemoTrustChatState.UNAVAILABLE, error.state);
        assertNotEquals(OmemoTrustChatState.NO_ACTIVE_KEYS, error.state);
        assertNotEquals(OmemoTrustChatState.HIDDEN, error.state);
    }
    @Test public void temporaryFailureAllowsOneExplicitEventDrivenRetry() {
        Fixture f = new Fixture(); f.fail = true; Object lease = new Object();
        f.request("A", lease); f.worker.next();
        for (int i = 0; i < 100; i++) f.request("A", lease);
        assertTrue(f.worker.tasks.isEmpty());
        f.fail = false; f.resolver.request("A", lease, true); f.worker.next();
        assertEquals(2, f.reads.get()); assertEquals(OmemoTrustUiResolver.Status.READY, f.request("A", lease).status);
    }
    @Test public void persistentFailureDoesNotPollOrLoopAcrossRefreshes() {
        Fixture f = new Fixture(); f.fail = true; Object lease = new Object();
        f.request("A", lease); f.worker.next(); f.resolver.request("A", lease, true); f.worker.next();
        for (int i = 0; i < 100; i++) f.resolver.request("A", lease, true);
        f.main.drain(); assertTrue(f.worker.tasks.isEmpty()); assertEquals(2, f.reads.get());
    }
    @Test public void cancelledOldWorkCannotStealNewWorkOrSpendItsErrorRetryBudget() {
        Fixture f = new Fixture(); Object old = new Object(), current = new Object();
        f.request("A", old); f.resolver.release("A", old); f.request("A", current);
        f.worker.next(); assertEquals(0, f.reads.get()); assertEquals(1, f.worker.tasks.size());
        f.fail = true; f.worker.next(); f.fail = false;
        f.resolver.request("A", current, true); f.worker.next();
        assertEquals(OmemoTrustUiResolver.Status.READY, f.request("A", current).status);
        assertEquals(2, f.reads.get());
    }
    @Test public void duplicateOldCompletionCannotReleaseTheReplacementWork() {
        Fixture f = new Fixture(); Object old = new Object(), current = new Object();
        f.request("A", old); Runnable obsolete = f.worker.tasks.remove();
        f.resolver.release("A", old); f.request("A", current);
        obsolete.run(); assertEquals(1, f.worker.tasks.size());
        obsolete.run(); assertEquals(1, f.worker.tasks.size());
        f.worker.next(); assertEquals(1, f.reads.get());
        OmemoTrustUiResolver.Snapshot ready = f.request("A", current);
        assertEquals(OmemoTrustUiResolver.Status.READY, ready.status);
        assertTrue(f.resolver.isCurrent(ready, "A", current));
    }
    @Test public void protectedPresentationIsDistinctFromSuccessAndReadFailure() {
        Fixture f = new Fixture(); Object lease = new Object(); f.next = OmemoTrustChatState.PROTECTED;
        f.request("A", lease); f.worker.next(); OmemoTrustUiResolver.Snapshot snapshot = f.request("A", lease);
        assertEquals(OmemoTrustUiResolver.Status.READY, snapshot.status);
        assertEquals(OmemoTrustChatState.PROTECTED, snapshot.state);
        assertNotEquals(OmemoTrustChatState.HIDDEN, snapshot.state);
        assertNotEquals(OmemoTrustChatState.NO_ACTIVE_KEYS, snapshot.state);
        for (int i = 0; i < 100; i++) f.request("A", lease);
        assertEquals(1, f.reads.get()); assertTrue(f.worker.tasks.isEmpty());
    }
    @Test public void cacheAndPendingWorkStayBoundedAcrossManyTargets() {
        Fixture f = new Fixture(); Object previous = null; String prior = null;
        for (int i = 0; i < 1000; i++) {
            if (previous != null) f.resolver.release(prior, previous);
            prior = "peer-" + i; previous = new Object(); f.request(prior, previous);
            assertTrue(f.resolver.cachedTargets() <= OmemoTrustUiResolver.CAPACITY);
            assertEquals(1, f.worker.tasks.size());
        }
        f.worker.drain(); assertEquals(1, f.reads.get()); f.resolver.close();
        assertEquals(0, f.resolver.cachedTargets());
    }
    @Test public void targetGateRejectsChangedAccountBackendViewModeBackgroundAndLock() {
        Object conversation = new Object(), account = new Object(), crypto = new Object(), backend = new Object(), view = new Object();
        OmemoTrustUiResolver.Target t = new OmemoTrustUiResolver.Target(conversation, account, crypto, backend, view, "A");
        assertTrue(t.canPublish(conversation, account, crypto, backend, view, true, true, true, true));
        for (int i = 0; i < 5; i++) {
            Object[] identity = {conversation, account, crypto, backend, view}; identity[i] = new Object();
            assertFalse(t.canPublish(identity[0], identity[1], identity[2], identity[3], identity[4], true, true, true, true));
        }
        assertFalse(t.canPublish(conversation, account, crypto, backend, null, true, true, true, true));
        for (int i = 0; i < 4; i++) {
            boolean[] allowed = {true, true, true, true}; allowed[i] = false;
            assertFalse(t.canPublish(conversation, account, crypto, backend, view, allowed[0], allowed[1], allowed[2], allowed[3]));
        }
    }
    @Test public void privacyInvalidationRejectsQueuedReadyResultEvenWithoutUiDelivery() {
        Fixture f = new Fixture(); Object lease = new Object(); f.request("A", lease); f.worker.next();
        OmemoTrustUiResolver.Snapshot ready = f.request("A", lease); f.resolver.invalidate();
        assertFalse(f.resolver.isCurrent(ready, "A", lease));
        assertEquals(OmemoTrustChatState.CHECKING, f.request("A", lease).state);
    }
    @Test public void presentationEpochRetiresReadyStateBeforeAnyMainDelivery() {
        Queue worker = new Queue(), main = new Queue();
        OmemoTrustUiResolver.Revision revision = new OmemoTrustUiResolver.Revision();
        OmemoTrustUiResolver resolver = new OmemoTrustUiResolver(worker, main, name -> OmemoTrustChatState.HIDDEN, OmemoTrustUiResolver.Trace.NONE, revision);
        Object lease = new Object(); resolver.request("A", lease, false); worker.next();
        OmemoTrustUiResolver.Snapshot ready = resolver.request("A", lease, false);
        revision.invalidatePresentation();
        assertFalse(resolver.isCurrent(ready, "A", lease));
        assertEquals(OmemoTrustChatState.CHECKING, resolver.request("A", lease, false).state);
    }
    @Test public void jobsAndSnapshotsContainNoUiObjectOrKeyField() throws Exception {
        Class<?> work = Class.forName(OmemoTrustUiResolver.class.getName() + "$Work");
        for (Class<?> c : new Class<?>[]{work, OmemoTrustUiResolver.Snapshot.class}) for (Field field : c.getDeclaredFields()) {
            String name = field.getType().getName();
            assertFalse(name.contains("Fragment") || name.contains("Activity") || name.contains("View") || name.contains("IdentityKey") || name.equals("[B"));
            assertNotEquals(OmemoTrustUiResolver.Target.class, field.getType());
        }
    }
}
