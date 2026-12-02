package eu.siacs.conversations.ui;

import static eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1.presentationGeneration;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import eu.siacs.conversations.persistance.DatabaseBackend;
import eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1;
import eu.siacs.conversations.xmpp.Jid;

/** Activity-scoped availability. Only the selected chat has a renderer or a scheduled probe. */
final class ConversationGalleryVisibility {

    private final Executor ui;
    private final Executor worker;
    private final Object state = new Object();
    private final Map<Chat, Boolean> confirmed = new HashMap<>();
    private final AtomicBoolean refreshPosted = new AtomicBoolean();
    private final Runnable privacyListener = this::postRefresh;
    private Subscription subscription;
    private Target target;
    private long confirmedGeneration;
    private boolean checking;
    private volatile boolean destroyed;

    ConversationGalleryVisibility(final Executor ui, final Executor worker) {
        this.ui = ui;
        this.worker = worker;
    }

    void select(
            final Object owner,
            final DatabaseBackend database,
            final String account,
            final Jid jid,
            final Function<BooleanSupplier, Boolean> probe,
            final Runnable render) {
        if (destroyed) {
            return;
        }
        subscribe(database);
        final var chat = new Chat(account, jid);
        synchronized (state) {
            if (target != null && target.owner == owner && target.chat.equals(chat)) {
                return;
            }
            final var selected = new Target(owner, chat, probe, render);
            final long generation = presentationGeneration();
            if (SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation)
                    && confirmedGeneration == generation) {
                final Boolean available = confirmed.get(chat);
                if (available != null) {
                    selected.startedRevision = selected.revision;
                    selected.startedGeneration = generation;
                    selected.visibleGeneration = available ? generation : 0;
                }
            }
            target = selected;
        }
        refresh();
    }

    void detach(final Object owner) {
        synchronized (state) {
            if (target != null && target.owner == owner) {
                target = null;
            }
        }
    }

    void destroy() {
        destroyed = true;
        final Subscription previous;
        synchronized (state) {
            previous = subscription;
            subscription = null;
            target = null;
            confirmed.clear();
        }
        if (previous != null) {
            previous.database.removeAttachmentChangeListener(previous);
            SecureContentCryptoSessionRuntimeV1.removePresentationInvalidationListener(privacyListener);
        }
    }

    boolean isVisibleFor(final Object owner, final String account, final Jid jid) {
        synchronized (state) {
            return target != null
                    && target.owner == owner
                    && target.chat.account.equals(account)
                    && target.chat.jid.equals(jid)
                    && target.visibleGeneration != 0
                    && SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(
                            target.visibleGeneration);
        }
    }

    private void subscribe(final DatabaseBackend database) {
        final Subscription previous;
        final Subscription next;
        synchronized (state) {
            previous = subscription;
            if (previous != null && previous.database == database) {
                return;
            }
            next = new Subscription(database);
            subscription = next;
            target = null;
            confirmed.clear();
        }
        if (previous != null) {
            previous.database.removeAttachmentChangeListener(previous);
        } else {
            SecureContentCryptoSessionRuntimeV1.addPresentationInvalidationListener(privacyListener);
        }
        database.addAttachmentChangeListener(next);
    }

    private void refresh() {
        final Target selected;
        final Check check;
        synchronized (state) {
            final long generation = presentationGeneration();
            if (confirmedGeneration != generation) {
                confirmed.clear();
                confirmedGeneration = generation;
            }
            selected = target;
            if (selected == null) {
                return;
            }
            if (checking || (selected.startedRevision == selected.revision
                    && selected.startedGeneration == generation)) {
                check = null;
            } else {
                selected.startedRevision = selected.revision;
                selected.startedGeneration = generation;
                checking = true;
                check = new Check(selected.token, selected.revision, generation, selected.probe);
            }
        }
        selected.render.run();
        if (check != null) {
            worker.execute(() -> runCheck(check));
        }
    }

    private void runCheck(final Check check) {
        final BooleanSupplier isCurrent = () -> owns(check)
                && SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(check.generation);
        Boolean available = null;
        try {
            if (owns(check)) {
                available = check.probe.apply(isCurrent);
            }
        } finally {
            final Boolean result = available;
            ui.execute(() -> finishCheck(check, result));
        }
    }

    private boolean owns(final Check check) {
        synchronized (state) {
            return ownsLocked(check);
        }
    }

    private boolean ownsLocked(final Check check) {
        return target != null && target.token == check.token && target.revision == check.revision;
    }

    private void finishCheck(final Check check, final Boolean result) {
        synchronized (state) {
            checking = false;
            if (ownsLocked(check)
                    && SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(check.generation)) {
                if (result != null) {
                    confirmed.put(target.chat, result);
                }
                target.visibleGeneration = Boolean.TRUE.equals(result) ? check.generation : 0;
            }
        }
        refresh();
    }

    private void postRefresh() {
        // The privacy runtime calls this under its monitor. Visibility is already fenced by
        // the new generation, and rendering is posted without acquiring the controller lock.
        if (!destroyed && refreshPosted.compareAndSet(false, true)) {
            ui.execute(() -> {
                refreshPosted.set(false);
                refresh();
            });
        }
    }

    private record Chat(String account, Jid jid) {
        private boolean matches(final String account, final Jid jid) {
            return (account == null || account.equals(this.account))
                    && (jid == null || jid.equals(this.jid));
        }
    }

    // The worker retains a token and a service probe, with no reference to the fragment.
    private record Check(Object token, long revision, long generation,
                         Function<BooleanSupplier, Boolean> probe) {}

    private static final class Target {
        private final Object owner;
        private final Chat chat;
        private final Object token = new Object();
        private final Function<BooleanSupplier, Boolean> probe;
        private final Runnable render;
        private long revision;
        private long startedRevision = -1;
        private long startedGeneration;
        private long visibleGeneration;

        private Target(
                final Object owner, final Chat chat,
                final Function<BooleanSupplier, Boolean> probe, final Runnable render) {
            this.owner = owner;
            this.chat = chat;
            this.probe = probe;
            this.render = render;
        }
    }

    private final class Subscription implements DatabaseBackend.AttachmentChangeListener {
        private final DatabaseBackend database;

        private Subscription(final DatabaseBackend database) {
            this.database = database;
        }

        @Override
        public void onAttachmentsChanged(final String account, final Jid jid) {
            synchronized (state) {
                if (subscription != this) {
                    return;
                }
                if (account != null && jid != null) {
                    confirmed.remove(new Chat(account, jid));
                } else {
                    confirmed.keySet().removeIf(chat -> chat.matches(account, jid));
                }
                if (target == null || !target.chat.matches(account, jid)) {
                    return;
                }
                // A reopened chat must recheck. The current menu can wait for the updated result.
                target.revision++;
            }
            postRefresh();
        }
    }
}
