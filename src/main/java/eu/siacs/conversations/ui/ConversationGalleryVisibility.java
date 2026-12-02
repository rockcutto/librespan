package eu.siacs.conversations.ui;

import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import eu.siacs.conversations.persistance.DatabaseBackend;
import eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1;
import eu.siacs.conversations.xmpp.Jid;

/** Availability for the selected chat. Selection and rendering are owned by the UI thread. */
final class ConversationGalleryVisibility {

    private final Executor ui;
    private final Executor worker;
    private final Runnable render;
    private volatile Target target;
    private boolean checking;
    private long visibleGeneration;

    ConversationGalleryVisibility(final Executor ui, final Executor worker, final Runnable render) {
        this.ui = ui;
        this.worker = worker;
        this.render = render;
    }

    void select(
            final Object owner,
            final DatabaseBackend database,
            final String account,
            final Jid jid,
            final Predicate<BooleanSupplier> probe) {
        final Target previous = target;
        if (previous != null && previous.owner == owner && previous.database == database
                && previous.account.equals(account) && previous.jid.equals(jid)) {
            return;
        }
        unsubscribe(previous);
        final Target selected = new Target(owner, database, account, jid, probe);
        target = selected;
        visibleGeneration = 0;
        database.addAttachmentChangeListener(selected);
        SecureContentCryptoSessionRuntimeV1.addPresentationInvalidationListener(selected.invalidated);
        checkIfNeeded();
    }

    void clear() {
        final Target previous = target;
        target = null;
        visibleGeneration = 0;
        unsubscribe(previous);
        render.run();
    }

    boolean isVisibleFor(final Object owner) {
        final Target selected = target;
        return selected != null
                && selected.owner == owner
                && visibleGeneration != 0
                && SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(visibleGeneration);
    }

    private void unsubscribe(final Target previous) {
        if (previous != null) {
            previous.database.removeAttachmentChangeListener(previous);
            SecureContentCryptoSessionRuntimeV1.removePresentationInvalidationListener(previous.invalidated);
        }
    }

    private void checkIfNeeded() {
        render.run();
        final Target selected = target;
        if (selected == null || checking) {
            return;
        }
        final long revision = selected.revision.get();
        final long generation = SecureContentCryptoSessionRuntimeV1.presentationGeneration();
        if (selected.startedRevision == revision && selected.startedGeneration == generation) {
            return;
        }
        selected.startedRevision = revision;
        selected.startedGeneration = generation;
        checking = true;
        final BooleanSupplier ownsRequest =
                () -> target == selected && selected.revision.get() == revision;
        final BooleanSupplier isCurrent = () -> ownsRequest.getAsBoolean()
                && SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation);
        worker.execute(() -> {
            boolean available = false;
            try {
                if (ownsRequest.getAsBoolean()) {
                    available = selected.probe.test(isCurrent);
                }
            } finally {
                final boolean found = available;
                ui.execute(() -> {
                    checking = false;
                    if (isCurrent.getAsBoolean()) {
                        visibleGeneration = found ? generation : 0;
                    }
                    checkIfNeeded();
                });
            }
        });
    }

    private final class Target implements DatabaseBackend.AttachmentChangeListener {
        private final Object owner;
        private final DatabaseBackend database;
        private final String account;
        private final Jid jid;
        private final Predicate<BooleanSupplier> probe;
        private final AtomicLong revision = new AtomicLong();
        private final AtomicBoolean posted = new AtomicBoolean();
        private final Runnable invalidated = this::invalidate;
        private long startedRevision = -1;
        private long startedGeneration;

        private Target(
                final Object owner,
                final DatabaseBackend database,
                final String account,
                final Jid jid,
                final Predicate<BooleanSupplier> probe) {
            this.owner = owner;
            this.database = database;
            this.account = account;
            this.jid = jid;
            this.probe = probe;
        }

        @Override
        public void onAttachmentsChanged(final String account, final Jid jid) {
            if ((account == null || account.equals(this.account))
                    && (jid == null || jid.equals(this.jid))) {
                invalidate();
            }
        }

        private void invalidate() {
            revision.incrementAndGet();
            if (posted.compareAndSet(false, true)) {
                ui.execute(() -> {
                    posted.set(false);
                    if (target == this) {
                        checkIfNeeded();
                    }
                });
            }
        }
    }
}
