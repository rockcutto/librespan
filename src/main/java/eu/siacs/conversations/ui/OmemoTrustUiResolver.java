package eu.siacs.conversations.ui;

import eu.siacs.conversations.crypto.axolotl.ContactOmemoPresentation;

import java.lang.ref.WeakReference;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;

import eu.siacs.conversations.ui.diagnostics.UiPerformanceSchema;

/** Presentation only. One instance belongs to one account's exact AxolotlService instance.
 * The lock protects bounded bookkeeping only; loaders, executors and listeners run outside it.
 * A lease is an opaque Object, never a Fragment, Activity, View, or lambda capturing one.
 */
public final class OmemoTrustUiResolver implements UiPerformanceSchema {
    public static final int CAPACITY = 8, MAX_LISTENERS = 8;
    private static final int MAX_ERROR_ATTEMPTS = 2;
    /** Numeric invalidation only, shared across old/new service objects in this process.
     * No account IDs, trust results or cryptographic material are shared here.
     */
    public static final class Revision {
        private final AtomicLong generation = new AtomicLong(1);
        private final AtomicInteger writers = new AtomicInteger();
        public void invalidatePresentation() { invalidate(); }
        private final AtomicReferenceArray<WeakReference<OmemoTrustUiResolver>> observers =
                new AtomicReferenceArray<>(MAX_LISTENERS);
        private void attach(OmemoTrustUiResolver resolver) {
            for (int i = 0; i < MAX_LISTENERS; i++) {
                WeakReference<OmemoTrustUiResolver> old = observers.get(i);
                OmemoTrustUiResolver current = old == null ? null : old.get();
                if (current == resolver) return;
                if (current == null && observers.compareAndSet(i, old, new WeakReference<>(resolver))) return;
            }
        }
        private void detach(OmemoTrustUiResolver resolver) {
            for (int i = 0; i < MAX_LISTENERS; i++) {
                WeakReference<OmemoTrustUiResolver> old = observers.get(i);
                if (old != null && old.get() == resolver) observers.compareAndSet(i, old, null);
            }
        }
        private void notifyObservers() {
            for (int i = 0; i < MAX_LISTENERS; i++) {
                WeakReference<OmemoTrustUiResolver> ref = observers.get(i);
                OmemoTrustUiResolver resolver = ref == null ? null : ref.get();
                if (resolver != null) resolver.postChanged();
            }
        }
        private void beginMutation() { writers.incrementAndGet(); generation.incrementAndGet(); notifyObservers(); }
        private void endMutation() { generation.incrementAndGet(); writers.decrementAndGet(); notifyObservers(); }
        public void invalidate() { generation.incrementAndGet(); notifyObservers(); }
    }
    private static final Revision PROCESS_REVISION = new Revision();
    public static Revision processRevision() { return PROCESS_REVISION; }

    public enum Status { PENDING, READY, ERROR }
    public interface Loader { OmemoTrustChatState load(String contact) throws Exception; }
    public enum X509 { UNKNOWN, NO, YES }
    public static final class Presentation {
        public final OmemoTrustChatState banner;
        public final X509 hint;
        public final ContactOmemoPresentation details;

        public Presentation(OmemoTrustChatState banner, X509 hint) {
            this(banner, hint, null);
        }

        public Presentation(OmemoTrustChatState banner, X509 hint, ContactOmemoPresentation details) {
            this.details = details;
            this.banner = banner;
            this.hint = hint;
        }
    }
    public interface PresentationLoader { Presentation load(String contact) throws Exception; }
    public interface Listener { void onOmemoUiTrustChanged(); }
    public interface Trace {
        long begin(int kind);
        void end(long token);
        void point(int kind);
        Trace NONE = new Trace() {
            public long begin(int kind) { return 0; }
            public void end(long token) {}
            public void point(int kind) {}
        };
    }
    public static final class Snapshot {
        private final OmemoTrustUiResolver owner;
        private final String contact;
        private final Object lease;
        public final long generation;
        public final Status status;
        public final OmemoTrustChatState state;
        public final X509 hint;
        public final ContactOmemoPresentation details;
        private final Presentation result;
        private Snapshot(OmemoTrustUiResolver owner, String contact, Object lease,
                         long generation, Status status, Presentation result) {
            this.result = result;
            this.details = result.details;
            this.owner = owner; this.contact = contact; this.lease = lease;
            this.generation = generation; this.status = status; this.state = result.banner; this.hint = result.hint;
        }
    }
    /** Main-owned UI identities; only its separate plain lease ever enters background work. */
    public static final class Target {
        private final Object conversation, account, crypto, backend, viewOwner;
        public final String contact;
        public final Object lease = new Object();
        public Target(Object conversation, Object account, Object crypto, Object backend, Object viewOwner, String contact) {
            this.conversation = conversation; this.account = account; this.crypto = crypto;
            this.backend = backend; this.viewOwner = viewOwner; this.contact = contact;
        }
        public boolean matches(Object conversation, Object account, Object crypto, Object backend, Object viewOwner) {
            return this.conversation == conversation && this.account == account && this.crypto == crypto
                    && this.backend == backend && this.viewOwner == viewOwner && viewOwner != null;
        }
        public boolean canPublish(Object conversation, Object account, Object crypto, Object backend, Object viewOwner,
                                  boolean foreground, boolean unlocked, boolean privacyAllowed, boolean omemo) {
            return foreground && unlocked && privacyAllowed && omemo
                    && matches(conversation, account, crypto, backend, viewOwner);
        }
    }

    private static final class Entry {
        final String contact;
        Object lease;
        Snapshot snapshot;
        boolean pending;
        int attempts;
        Entry(String contact) { this.contact = contact; }
    }
    private static final class Work {
        final Entry entry;
        final Object lease;
        final long generation;
        long queueToken;
        Work(Entry entry, Object lease, long generation) {
            this.entry = entry; this.lease = lease; this.generation = generation;
        }
    }

    private final Object lock = new Object();
    private final Executor worker, main;
    private final PresentationLoader loader;
    private final Trace trace;
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(CAPACITY, .75f, true);
    @SuppressWarnings("unchecked")
    private final WeakReference<Listener>[] listeners = new WeakReference[MAX_LISTENERS];
    private final AtomicInteger listenerCount = new AtomicInteger(), writers;
    private final AtomicLong generation;
    private final Revision revision;
    private final AtomicBoolean notificationPending = new AtomicBoolean();
    private final Runnable notification = this::dispatchChanges;
    private volatile boolean closed;
    private Work active;

    /** worker MUST enqueue onto the owner's bounded OMEMO UI read executor; main MUST post to main. */
    public OmemoTrustUiResolver(Executor worker, Executor main, Loader loader, Trace trace) {
        this(worker, main, loader, trace, new Revision());
    }
    public OmemoTrustUiResolver(Executor worker, Executor main, Loader loader, Trace trace, Revision revision) {
        this(revision, worker, main, contact -> {
            OmemoTrustChatState state = loader.load(contact);
            return state == null ? null : new Presentation(state, X509.UNKNOWN);
        }, trace);
    }
    public OmemoTrustUiResolver(Revision revision, Executor worker, Executor main, PresentationLoader loader, Trace trace) {
        this.worker = worker; this.main = main; this.loader = loader; this.trace = trace;
        this.revision = revision; this.generation = revision.generation; this.writers = revision.writers;
    }

    public Snapshot request(String contact, Object lease, boolean retryError) {
        if (contact == null || lease == null) throw new IllegalArgumentException("UI target required");
        trace.point(OMEMO_UI_REQUEST);
        final Snapshot result; final Work next;
        boolean hit = false, coalesced = false;
        synchronized (lock) {
            long version = generation.get();
            if (closed) return snapshot(contact, lease, version, Status.ERROR, OmemoTrustChatState.UNAVAILABLE);
            Entry e = entries.get(contact);
            if (e == null) {
                if (entries.size() == CAPACITY) entries.remove(entries.entrySet().iterator().next().getKey());
                e = new Entry(contact); entries.put(contact, e);
            }
            boolean fresh = e.snapshot != null && e.snapshot.generation == version;
            boolean sameLease = e.lease == lease;
            if (!fresh) {
                e.attempts = 0;
                e.snapshot = snapshot(contact, lease, version, Status.PENDING, OmemoTrustChatState.CHECKING);
                e.pending = true;
            } else if (!sameLease) {
                e.snapshot = snapshot(contact, lease, version, e.snapshot.status, e.snapshot.result);
                if (e.snapshot.status == Status.PENDING) e.pending = true;
            }
            e.lease = lease;
            if (e.snapshot.status == Status.ERROR && retryError && e.attempts < MAX_ERROR_ATTEMPTS) {
                e.snapshot = snapshot(contact, lease, version, Status.PENDING, OmemoTrustChatState.CHECKING);
                e.pending = true;
            }
            if (writers.get() != 0) {
                if (e.snapshot.status != Status.PENDING)
                    e.snapshot = snapshot(contact, lease, version, Status.PENDING, OmemoTrustChatState.CHECKING);
                e.pending = true;
            }
            hit = e.snapshot.status != Status.PENDING;
            coalesced = !hit && active != null;
            result = e.snapshot;
            next = reserveLocked();
        }
        if (hit) trace.point(OMEMO_UI_CACHE_HIT);
        if (coalesced) trace.point(OMEMO_UI_COALESCED);
        execute(next);
        return result;
    }

    public boolean isCurrent(Snapshot snapshot, String contact, Object lease) {
        if (snapshot == null || closed || writers.get() != 0 || snapshot.owner != this
                || snapshot.lease != lease || !snapshot.contact.equals(contact)
                || snapshot.generation != generation.get()) return false;
        synchronized (lock) {
            Entry e = entries.get(contact);
            return e != null && e.lease == lease && e.snapshot == snapshot
                    && !closed && writers.get() == 0 && snapshot.generation == generation.get();
        }
    }
    public boolean isClosed() { return closed; }

    public long revisionStamp() { return generation.get(); }

    public boolean isStableRevision(long stamp) {
        return !closed && writers.get() == 0 && generation.get() == stamp;
    }

    public void release(String contact, Object lease) {
        if (contact == null || lease == null) return;
        synchronized (lock) {
            Entry e = entries.get(contact);
            if (e != null && e.lease == lease) { e.lease = null; e.pending = false; }
        }
    }

    /** These boundaries never acquire the bookkeeping lock or touch storage. */
    public void beginMutation() { revision.beginMutation(); }
    public void endMutation() { revision.endMutation(); }
    public void invalidate() { revision.invalidate(); }

    public void addListener(Listener listener) {
        synchronized (lock) {
            if (closed) return;
            int free = -1;
            for (int i = 0; i < listeners.length; i++) {
                Listener current = listeners[i] == null ? null : listeners[i].get();
                if (current == listener) return;
                if (current == null && free < 0) free = i;
            }
            if (free >= 0) { listeners[free] = new WeakReference<>(listener); listenerCount.set(1); }
        }
        if (!closed && listenerCount.get() != 0) revision.attach(this);
        if (closed || listenerCount.get() == 0) revision.detach(this);
    }
    public void removeListener(Listener listener) {
        synchronized (lock) {
            int count = 0;
            for (int i = 0; i < listeners.length; i++) {
                Listener current = listeners[i] == null ? null : listeners[i].get();
                if (current == null || current == listener) listeners[i] = null; else count++;
            }
            listenerCount.set(count);
        }
        if (listenerCount.get() == 0) revision.detach(this);
    }
    public void close() {
        closed = true;
        revision.detach(this);
        synchronized (lock) {
            entries.clear();
            for (int i = 0; i < listeners.length; i++) listeners[i] = null;
            listenerCount.set(0);
        }
    }
    int cachedTargets() { synchronized (lock) { return entries.size(); } }

    private Snapshot snapshot(String contact, Object lease, long version, Status status, OmemoTrustChatState state) {
        return snapshot(contact, lease, version, status, new Presentation(state, X509.UNKNOWN));
    }
    private Snapshot snapshot(String contact, Object lease, long version, Status status, Presentation result) {
        return new Snapshot(this, contact, lease, version, status, result);
    }
    private Work reserveLocked() {
        if (closed || active != null || writers.get() != 0) return null;
        for (Entry e : entries.values()) if (e.pending && e.lease != null) {
            e.pending = false;
            active = new Work(e, e.lease, generation.get());
            return active;
        }
        return null;
    }
    private void execute(Work work) {
        if (work == null) return;
        work.queueToken = trace.begin(OMEMO_UI_QUEUE);
        try { worker.execute(() -> run(work)); }
        catch (RuntimeException ignored) { trace.end(work.queueToken); finish(work, null, true); }
    }
    private void run(Work work) {
        trace.end(work.queueToken);
        boolean valid;
        synchronized (lock) { valid = ownsLocked(work) && writers.get() == 0 && work.generation == generation.get(); }
        if (!valid) { finish(work, null, false); return; }
        long started = trace.begin(OMEMO_UI_WORK);
        Presentation state = null; boolean failed = false;
        try {
            state = loader.load(work.entry.contact);
            if (state == null) failed = true;
        } catch (Exception ignored) { failed = true; }
        finally { trace.end(started); }
        finish(work, state, failed);
    }
    private boolean ownsLocked(Work work) {
        return !closed && active == work && entries.get(work.entry.contact) == work.entry
                && work.entry.lease == work.lease;
    }
    private void finish(Work work, Presentation state, boolean failed) {
        final Work next; boolean stale;
        synchronized (lock) {
            if (active != work) return;
            stale = !ownsLocked(work) || work.generation != generation.get() || writers.get() != 0 || (!failed && state == null);
            active = null;
            if (!closed && entries.get(work.entry.contact) == work.entry && work.entry.lease == work.lease) {
                Entry e = work.entry;
                if (!stale) {
                    if (failed) e.attempts++; else e.attempts = 0;
                    e.snapshot = snapshot(e.contact, e.lease, work.generation,
                            failed ? Status.ERROR : Status.READY, failed ? new Presentation(OmemoTrustChatState.UNAVAILABLE, X509.UNKNOWN) : state);
                    e.pending = false;
                } else {
                    long now = generation.get();
                    if (e.snapshot == null || e.snapshot.generation != now) e.attempts = 0;
                    e.snapshot = snapshot(e.contact, e.lease, now, Status.PENDING, OmemoTrustChatState.CHECKING);
                    e.pending = true;
                }
            }
            next = reserveLocked();
        }
        if (stale) trace.point(OMEMO_UI_STALE); else if (failed) trace.point(OMEMO_UI_ERROR);
        postChanged(); execute(next);
    }
    private void postChanged() {
        if (closed || listenerCount.get() == 0 || !notificationPending.compareAndSet(false, true)) return;
        try { main.execute(notification); }
        catch (RuntimeException ignored) { notificationPending.set(false); }
    }
    private void dispatchChanges() {
        notificationPending.set(false);
        @SuppressWarnings("unchecked") WeakReference<Listener>[] current = new WeakReference[MAX_LISTENERS];
        synchronized (lock) { System.arraycopy(listeners, 0, current, 0, current.length); }
        for (WeakReference<Listener> ref : current) {
            Listener listener = ref == null ? null : ref.get();
            if (!closed && listener != null) listener.onOmemoUiTrustChanged();
        }
    }
}
