package eu.siacs.conversations.services;

import android.os.Looper;
import android.os.SystemClock;
import eu.siacs.conversations.BuildConfig;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.regex.Pattern;

/** Debug-only timing. Export accepts fixed stages, process-local counters and code symbols. */
public final class ContentPersistenceDiagnostics {
    public enum Stage {
        XMPP_INBOUND, MAM_RESULT, MAM_DEADLINE, MAM_WRITE_DEADLINE, MAM_FIN_TIMEOUT, MAM_DISPATCH, MAM_CHECKPOINT,
        SERVICE_TIMER, SERVICE_ACCOUNT_STATE, SERVICE_NETWORK_RECOVERY, SERVICE_SM_TIMEOUT,
        SERVICE_CONNECT_TIMEOUT, SERVICE_VISIBLE_TEXT_RETRY, SERVICE_MUC_PREFLIGHT,
        SERVICE_OWN_EDIT_RETRY, SERVICE_PUSH_RECONNECT,
        SERVICE_INIT_WAIT, SERVICE_INIT_HOLD, REPOSITORY_WAIT, REPOSITORY_HOLD,
        COORDINATOR_WAIT, COORDINATOR_HOLD, ATTRIBUTES_WAIT, ATTRIBUTES_HOLD,
        SCS_METADATA_WRITE, SCS_RESERVE, SCS_STORE_BEGIN, SCS_JOURNAL_WRITE, SCS_STORE_WRITE,
        SCS_PREPARE_COMMIT, SCS_STORE_COMMIT, SCS_PUBLICATION, SCS_VERIFY,
        SCS_RECOVERY_SCAN, SCS_RECOVER_PUBLICATION, SCS_RECOVER_ORIGINAL, SCS_STORE_RECOVERY,
        DB_WRITABLE, DB_READABLE, DB_POST_KEY, DB_CONFIGURE, DB_CREATE, DB_UPGRADE, DB_OPEN,
        DB_TX_BEGIN, DB_TX_BODY, DB_TX_END,
        SEARCH_REPAIR_TX_BEGIN, SEARCH_REPAIR_TX_HOLD, SEARCH_REPAIR_TX_BODY, SEARCH_REPAIR_TX_END,
        MESSAGE_MONITOR_WAIT, MESSAGE_MONITOR_HOLD
    }

    private static final long SLOW_MS = 1_000;
    private static final long LATE_MS = 500;
    private static final long CRITICAL_MS = 10_000;
    private static final int MAX_SECTION_CHARS = 96 * 1024;
    private static final int MAX_SAMPLES_PER_TICK = 4;
    private static final int MAX_FRAMES = 7;
    private static final Pattern CODE_SYMBOL = Pattern.compile("[A-Za-z0-9_$.<>-]+");

    private ContentPersistenceDiagnostics() {}

    /** Process-lifetime search timings, separate from the bounded slow-span ring. */
    public enum SearchStage {
        TOKENIZE_SYNC, TOKENIZE_REPAIR, HMAC_BATCH_SYNC, HMAC_BATCH_REPAIR,
        HMAC_WAIT, HMAC_CALL, SQL_SYNC, SQL_REPAIR, REPAIR_READ_VERIFY,
        SCS_PUBLISH_TOTAL, SCS_VERIFY_TOTAL,
        REPAIR_SELECTED, REPAIR_WRITTEN, REPAIR_REJECTED, REPAIR_FAILED,
        REPAIR_COMMIT_ADMITTED, REPAIR_COMMIT_OBSERVED_REVOKED,
        INITIAL_DEFERRED, INITIAL_WAKE_FAILED,
        SQL_REPAIR_TX_BEGIN, SQL_REPAIR_TX_BODY, SQL_REPAIR_TX_END
    }

    private static final class SearchState {
        static final java.util.concurrent.atomic.AtomicLongArray counts =
                new java.util.concurrent.atomic.AtomicLongArray(SearchStage.values().length);
        static final java.util.concurrent.atomic.AtomicLongArray totals =
                new java.util.concurrent.atomic.AtomicLongArray(SearchStage.values().length);
        static final java.util.concurrent.atomic.AtomicLongArray maxima =
                new java.util.concurrent.atomic.AtomicLongArray(SearchStage.values().length);
    }

    public static long searchStart() {
        return BuildConfig.DEBUG ? System.nanoTime() : 0L;
    }

    public static void searchEnd(SearchStage stage, long start) {
        if (!BuildConfig.DEBUG || start == 0L) return;
        final int i = stage.ordinal();
        final long elapsed = Math.max(0L, System.nanoTime() - start);
        SearchState.counts.incrementAndGet(i);
        SearchState.totals.addAndGet(i, elapsed);
        long previous = SearchState.maxima.get(i);
        while (elapsed > previous && !SearchState.maxima.compareAndSet(i, previous, elapsed)) {
            previous = SearchState.maxima.get(i);
        }
    }

    public static void searchCount(SearchStage stage, int count) {
        if (BuildConfig.DEBUG && count > 0) SearchState.counts.addAndGet(stage.ordinal(), count);
    }

    private record DatabaseConfiguration(boolean walRequested, boolean walApi, String journalMode,
                                         int poolLimit, long foreignKeys, long secureDelete,
                                         long synchronous) {}

    public static void recordDatabaseConfiguration(boolean walRequested, boolean walApi,
            String mode, int poolLimit, long foreignKeys, long secureDelete, long synchronous) {
        if (!BuildConfig.DEBUG) return;
        // Accept only fixed journal labels; never export arbitrary database-returned text.
        final String journalMode = switch (mode == null ? "" : mode.toLowerCase(java.util.Locale.ROOT)) {
            case "wal" -> "wal";
            case "delete" -> "delete";
            case "truncate" -> "truncate";
            case "persist" -> "persist";
            case "memory" -> "memory";
            case "off" -> "off";
            default -> "unknown";
        };
        State.databaseConfiguration = new DatabaseConfiguration(walRequested, walApi, journalMode,
                poolLimit, foreignKeys, secureDelete, synchronous);
    }

    private static void appendDatabaseConfiguration(StringBuilder out) {
        final var config = State.databaseConfiguration;
        if (config == null) return;
        out.append("SQLCIPHER_CONFIG wal_requested=").append(config.walRequested)
                .append(" wal_api=").append(config.walApi)
                .append(" journal_mode=").append(config.journalMode)
                .append(" pool_limit=").append(config.poolLimit)
                .append(" foreign_keys=").append(config.foreignKeys)
                .append(" secure_delete=").append(config.secureDelete)
                .append(" synchronous=").append(config.synchronous).append('\n');
    }

    private static void appendSearchReport(StringBuilder out) {
        out.append("Secure search cost (process lifetime; non-transactional; ns)\n");
        for (final SearchStage stage : SearchStage.values()) {
            final int i = stage.ordinal();
            final long count = SearchState.counts.get(i);
            if (count == 0L) continue;
            out.append(stage.name()).append(" n=").append(count)
                    .append(" total_ns=").append(SearchState.totals.get(i))
                    .append(" max_ns=").append(SearchState.maxima.get(i)).append('\n');
        }
    }

    // No diagnostic state, worker, stack reads or clocks on release paths.
    private static final class State {
        static final AtomicLong ids = new AtomicLong();
        static final AtomicLong drops = new AtomicLong();
        static final AtomicLong completed = new AtomicLong();
        static final AtomicLong criticalCompleted = new AtomicLong();
        static final AtomicLong threads = new AtomicLong();
        static final AtomicBoolean samplerStarted = new AtomicBoolean();
        static final ThreadLocal<Long> threadNumber = ThreadLocal.withInitial(threads::incrementAndGet);
        static final ThreadLocal<Span> current = new ThreadLocal<>();
        static final AtomicReferenceArray<Span> active = new AtomicReferenceArray<>(96);
        static final AtomicReferenceArray<Ticket> pending = new AtomicReferenceArray<>(48);
        static final AtomicReferenceArray<Finished> history = new AtomicReferenceArray<>(48);
        static final AtomicReferenceArray<Finished> critical = new AtomicReferenceArray<>(24);
        // Independent, bounded context for transactions shorter than the slow-span threshold.
        static final AtomicLong sqlTransactions = new AtomicLong();
        static final AtomicReferenceArray<Finished> sqlHistory = new AtomicReferenceArray<>(64);
        static volatile DatabaseConfiguration databaseConfiguration;
    }

    public static Span begin(Stage stage) {
        return begin(stage, null);
    }

    public static Span begin(Stage stage, Object monitor) {
        return begin(stage, monitor, 0, 0, null);
    }

    static Span mamResult(long pass, long attempt) {
        return begin(Stage.MAM_RESULT, null, pass, attempt, null);
    }

    private static Span begin(Stage stage, Object monitor, long pass, long attempt, Ticket ticket) {
        if (!BuildConfig.DEBUG) return null;
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) return null;
            final var span = new Span(stage, monitor, pass, attempt, ticket);
            span.slot = register(State.active, span);
            if (span.slot < 0) return null;
            State.current.set(span);
            startSampler();
            return span;
        } catch (RuntimeException | LinkageError unavailable) {
            State.drops.incrementAndGet();
            return null;
        }
    }

    private static void startSampler() {
        if (!State.samplerStarted.compareAndSet(false, true)) return;
        try {
            Executors.newSingleThreadScheduledExecutor(work -> {
                final var thread = new Thread(work, "content-persistence-diagnostics");
                thread.setDaemon(true);
                return thread;
            }).scheduleWithFixedDelay(ContentPersistenceDiagnostics::sample, 1, 1, TimeUnit.SECONDS);
        } catch (RuntimeException | LinkageError unavailable) {
            State.drops.incrementAndGet();
        }
    }

    public static void end(Span span) {
        if (span != null) span.close();
    }

    public static final class Span implements AutoCloseable {
        private final Span parent = State.current.get();
        private final Thread worker = Thread.currentThread();
        private final long thread = State.threadNumber.get();
        private final long id = State.ids.incrementAndGet();
        private final long elapsed = SystemClock.elapsedRealtime();
        private final long uptime = SystemClock.uptimeMillis();
        private final long cpu = SystemClock.currentThreadTimeMillis();
        private final Stage stage;
        private final Object monitor;
        private final long pass, attempt;
        private final Ticket ticket;
        private volatile int slot;
        private volatile Sample sample;

        private Span(Stage stage, Object monitor, long pass, long attempt, Ticket ticket) {
            this.stage = stage;
            this.monitor = monitor;
            this.pass = pass != 0 ? pass : parent == null ? 0 : parent.pass;
            this.attempt = attempt != 0 ? attempt : parent == null ? 0 : parent.attempt;
            this.ticket = ticket;
        }

        @Override public void close() {
            try {
                final long endElapsed = SystemClock.elapsedRealtime();
                final long endUptime = SystemClock.uptimeMillis();
                final long late = ticket == null ? 0 : elapsed - ticket.elapsed - ticket.delay;
                final long duration = endElapsed - elapsed;
                if (duration >= 50 && isSqlTransactionContext(stage)) {
                    final long index = State.sqlTransactions.getAndIncrement();
                    final var record = new Finished(index, endElapsed,
                            "sql_tx_context op=" + id + " stage=" + stage + " thread=" + thread
                                    + " parent=" + (parent == null ? 0 : parent.id)
                                    + " start_elapsed_ms=" + elapsed + " end_elapsed_ms=" + endElapsed
                                    + " elapsed_ms=" + duration);
                    State.sqlHistory.accumulateAndGet((int) (index % State.sqlHistory.length()), record,
                            (previous, next) -> previous == null || previous.index < next.index ? next : previous);
                }
                if (duration >= SLOW_MS || late >= LATE_MS) {
                    final boolean critical = duration >= CRITICAL_MS || late >= CRITICAL_MS;
                    final var ring = critical ? State.critical : State.history;
                    final long index = (critical ? State.criticalCompleted : State.completed).getAndIncrement();
                    final var record = new Finished(index, endElapsed, render(endElapsed, endUptime,
                            Math.max(0, SystemClock.currentThreadTimeMillis() - cpu), false));
                    final int position = (int) (index % ring.length());
                    ring.accumulateAndGet(position, record,
                            (previous, next) -> previous == null || previous.index < next.index ? next : previous);
                }
            } catch (RuntimeException | LinkageError unavailable) {
                State.drops.incrementAndGet();
            } finally {
                State.active.compareAndSet(slot, this, null);
                if (parent == null) State.current.remove();
                else State.current.set(parent);
            }
        }

        private String render(long nowElapsed, long nowUptime, long cpuMs, boolean incomplete) {
            final long elapsedMs = Math.max(0, nowElapsed - elapsed);
            final long uptimeMs = Math.max(0, nowUptime - uptime);
            final var out = new StringBuilder("op=").append(id).append(" stage=").append(stage)
                    .append(" thread=").append(thread).append(" role=").append(role())
                    .append(" parent=").append(parent == null ? 0 : parent.id)
                    .append(" pass=").append(pass).append(" io=").append(attempt)
                    .append(" start_elapsed_ms=").append(elapsed).append(" start_uptime_ms=").append(uptime)
                    .append(" elapsed_ms=").append(elapsedMs).append(" uptime_ms=").append(uptimeMs)
                    .append(" suspend_est_ms=").append(Math.max(0, elapsedMs - uptimeMs))
                    .append(" cpu_ms=").append(cpuMs < 0 ? "unknown" : Long.toString(cpuMs))
                    .append(" incomplete=").append(incomplete);
            if (ticket != null) ticket.append(out, elapsed, uptime);
            if (monitor != null) out.append(" monitor=").append(Integer.toUnsignedString(System.identityHashCode(monitor)));
            final var observed = sample;
            if (observed != null) {
                out.append(" sample_elapsed_ms=").append(observed.elapsed).append(" state=").append(observed.state)
                        .append(" observed_site=").append(observed.site)
                        .append(" observed_holder_thread=").append(observed.holder);
                if (observed.site == Site.SQLCIPHER_POOL) {
                    // Candidate stages overlap the sample; SQLCipher connection ownership is not proven.
                    out.append(" sql_tx_candidates=").append(observed.sqlCandidates);
                }
                out.append(" stack=").append(observed.stack);
            }
            return out.toString();
        }

        private String role() {
            if (parent != null) return parent.role();
            return switch (stage) {
                case XMPP_INBOUND, MAM_RESULT -> "XMPP_READER";
                case MAM_CHECKPOINT -> "DB_WRITER";
                case SEARCH_REPAIR_TX_BEGIN, SEARCH_REPAIR_TX_HOLD, SEARCH_REPAIR_TX_BODY,
                        SEARCH_REPAIR_TX_END -> "SECURE_SEARCH_REPAIR";
                case SERVICE_TIMER, SERVICE_ACCOUNT_STATE, SERVICE_NETWORK_RECOVERY, SERVICE_SM_TIMEOUT,
                        SERVICE_CONNECT_TIMEOUT, SERVICE_VISIBLE_TEXT_RETRY, SERVICE_MUC_PREFLIGHT,
                        SERVICE_OWN_EDIT_RETRY, SERVICE_PUSH_RECONNECT, MAM_DEADLINE, MAM_WRITE_DEADLINE,
                        MAM_FIN_TIMEOUT, MAM_DISPATCH -> "SERVICE_SCHEDULER";
                default -> "BACKGROUND";
            };
        }
    }

    static final class Ticket {
        private final long id = State.ids.incrementAndGet();
        private final long elapsed = SystemClock.elapsedRealtime();
        private final long uptime = SystemClock.uptimeMillis();
        private final long delay, pass, attempt;
        private final Stage stage;
        private volatile WeakReference<Future<?>> future;
        private int slot;

        private Ticket(Stage stage, long delay, long pass, long attempt) {
            this.stage = stage;
            this.delay = delay;
            this.pass = pass;
            this.attempt = attempt;
        }

        private void append(StringBuilder out, long nowElapsed, long nowUptime) {
            final long elapsedMs = Math.max(0, nowElapsed - elapsed);
            final long uptimeMs = Math.max(0, nowUptime - uptime);
            out.append(" ticket=").append(id).append(" requested_ms=").append(delay)
                    .append(" queue_elapsed_ms=").append(elapsedMs).append(" queue_uptime_ms=").append(uptimeMs)
                    .append(" queue_late_uptime_ms=").append(Math.max(0, uptimeMs - delay))
                    .append(" queue_suspend_est_ms=").append(Math.max(0, elapsedMs - uptimeMs));
        }
    }

    static Ticket ticket(Stage stage, long delay, long pass, long attempt) {
        if (!BuildConfig.DEBUG) return null;
        try {
            final var ticket = new Ticket(stage, delay, pass, attempt);
            pruneCancelledTickets();
            ticket.slot = register(State.pending, ticket);
            return ticket;
        } catch (RuntimeException | LinkageError unavailable) {
            State.drops.incrementAndGet();
            return null;
        }
    }

    static void scheduled(Ticket ticket, Future<?> future) {
        if (ticket == null) return;
        if (future == null) remove(ticket);
        else ticket.future = new WeakReference<>(future);
    }

    static Runnable timed(Ticket ticket, Runnable work) {
        if (ticket == null) return work;
        return () -> {
            remove(ticket);
            try (var span = begin(ticket.stage, null, ticket.pass, ticket.attempt, ticket)) {
                work.run();
            }
        };
    }

    static Runnable worker(Stage stage, Runnable work) {
        if (!BuildConfig.DEBUG) return work;
        return () -> {
            try (var span = begin(stage)) {
                work.run();
            }
        };
    }

    private static <T> int register(AtomicReferenceArray<T> slots, T item) {
        for (int i = 0; i < slots.length(); i++) {
            if (slots.get(i) == null && slots.compareAndSet(i, null, item)) return i;
        }
        State.drops.incrementAndGet();
        return -1;
    }

    private static void remove(Ticket ticket) {
        if (ticket.slot >= 0) State.pending.compareAndSet(ticket.slot, ticket, null);
    }

    private static void pruneCancelledTickets() {
        for (int i = 0; i < State.pending.length(); i++) {
            final var ticket = State.pending.get(i);
            if (ticket == null || ticket.future == null) continue;
            final var task = ticket.future.get();
            if (task == null || task.isCancelled()) remove(ticket);
        }
    }

    private enum Site { JAVA_MONITOR, SQLCIPHER_HELPER, SQLCIPHER_POOL, OTHER }

    private record Sample(long elapsed, Thread.State state, Site site, long holder,
                          String sqlCandidates, String stack) {}
    private record Finished(long index, long elapsed, String line) {}

    private static boolean isSqlTransactionContext(Stage stage) {
        return stage == Stage.DB_TX_BODY || stage == Stage.DB_TX_END
                || stage == Stage.SEARCH_REPAIR_TX_HOLD;
    }

    private static String sqlTransactionCandidates(ArrayList<Span> spans, Span waiter) {
        final var result = new StringBuilder();
        int count = 0;
        for (final var candidate : spans) {
            if (candidate.worker == waiter.worker || !isSqlTransactionContext(candidate.stage)
                    || State.active.get(candidate.slot) != candidate) continue;
            if (count++ == 6) { result.append(",more"); break; }
            if (result.length() > 0) result.append(',');
            result.append(candidate.thread).append(':').append(candidate.id).append(':').append(candidate.stage);
        }
        return result.length() == 0 ? "none" : result.toString();
    }

    private static void sample() {
        try {
            pruneCancelledTickets();
            final long now = SystemClock.elapsedRealtime();
            final var spans = snapshot(State.active);
            final var leaves = new IdentityHashMap<Thread, Span>();
            for (final var span : spans) {
                if (now - span.elapsed < SLOW_MS) continue;
                final var seen = leaves.get(span.worker);
                if (seen == null || span.id > seen.id) leaves.put(span.worker, span);
            }
            final var candidates = new ArrayList<>(leaves.values());
            candidates.sort(Comparator.comparingLong(span -> span.sample == null ? 0 : span.sample.elapsed));
            int sampled = 0;
            for (final var span : candidates) {
                if (sampled >= MAX_SAMPLES_PER_TICK) break;
                if (State.active.get(span.slot) != span) continue;
                final Thread.State state = span.worker.getState();
                final var frames = span.worker.getStackTrace();
                final Site site = observedSite(span.stage, state, frames);
                if (State.active.get(span.slot) != span) continue;
                long holder = 0;
                if (site == Site.JAVA_MONITOR && span.monitor != null) {
                    for (final var candidate : spans) {
                        if (candidate.worker != span.worker && candidate.monitor == span.monitor
                                && isHold(candidate.stage) && State.active.get(candidate.slot) == candidate) {
                            holder = candidate.thread;
                            break;
                        }
                    }
                }
                final String sqlCandidates = site == Site.SQLCIPHER_POOL
                        ? sqlTransactionCandidates(spans, span) : "none";
                span.sample = new Sample(now, state, site, holder, sqlCandidates, symbols(frames));
                sampled++;
            }
        } catch (RuntimeException | LinkageError unavailable) {
            State.drops.incrementAndGet();
        }
    }

    private static Site observedSite(Stage stage, Thread.State state, StackTraceElement[] frames) {
        if (state == Thread.State.BLOCKED && switch (stage) {
            case REPOSITORY_WAIT, COORDINATOR_WAIT, ATTRIBUTES_WAIT, SERVICE_INIT_WAIT,
                    MESSAGE_MONITOR_WAIT -> true;
            default -> false;
        }) return Site.JAVA_MONITOR;
        boolean helperEntry = false;
        for (final var frame : frames) {
            if ("net.zetetic.database.sqlcipher.SQLiteConnectionPool".equals(frame.getClassName())
                    && frame.getMethodName().equals("waitForConnection")) return Site.SQLCIPHER_POOL;
            if ("net.zetetic.database.sqlcipher.SQLiteOpenHelper".equals(frame.getClassName())) {
                if (frame.getMethodName().equals("getDatabaseLocked")) return Site.SQLCIPHER_HELPER;
                if (frame.getMethodName().equals("getWritableDatabase")
                        || frame.getMethodName().equals("getReadableDatabase")) helperEntry = true;
            }
        }
        return helperEntry && state == Thread.State.BLOCKED ? Site.JAVA_MONITOR : Site.OTHER;
    }

    private static boolean isHold(Stage stage) {
        return switch (stage) {
            case REPOSITORY_HOLD, COORDINATOR_HOLD, ATTRIBUTES_HOLD, SERVICE_INIT_HOLD,
                    DB_CONFIGURE, DB_CREATE, DB_UPGRADE, DB_OPEN, MESSAGE_MONITOR_HOLD -> true;
            default -> false;
        };
    }

    static String symbols(StackTraceElement[] frames) {
        final var out = new StringBuilder();
        int count = 0;
        for (final var frame : frames) {
            final var type = frame.getClassName();
            if (!type.startsWith("eu.siacs.conversations.") && !type.startsWith("net.zetetic.database.")
                    && !type.startsWith("java.") && !type.startsWith("android.")
                    && !type.startsWith("dalvik.")) continue;
            final String symbol = type + "." + frame.getMethodName();
            if (symbol.length() > 140 || !CODE_SYMBOL.matcher(symbol).matches()) continue;
            if (count++ > 0) out.append(" <- ");
            out.append(symbol);
            if (frame.getLineNumber() > 0) out.append(':').append(frame.getLineNumber());
            if (count == MAX_FRAMES) break;
        }
        return out.length() == 0 ? "unavailable" : out.toString();
    }

    private static <T> ArrayList<T> snapshot(AtomicReferenceArray<T> slots) {
        final var items = new ArrayList<T>();
        for (int i = 0; i < slots.length(); i++) {
            final var item = slots.get(i);
            if (item != null) items.add(item);
        }
        return items;
    }

    public static String report() {
        if (!BuildConfig.DEBUG) return "";
        try {
            return snapshotReport();
        } catch (RuntimeException | LinkageError unavailable) {
            return "\nContent persistence liveness\nstatus=unavailable\n";
        }
    }

    private static String snapshotReport() {
        final long elapsed = SystemClock.elapsedRealtime();
        final long uptime = SystemClock.uptimeMillis();
        final var out = new StringBuilder("\nContent persistence liveness\n");
        out.append("threshold_ms=").append(SLOW_MS).append(" late_ms=").append(LATE_MS)
                .append(" dropped=").append(State.drops.get())
                .append(" completed_overwritten=").append(Math.max(0, State.completed.get() - State.history.length()))
                .append(" critical_overwritten=").append(Math.max(0, State.criticalCompleted.get() - State.critical.length()))
                .append('\n');
        appendDatabaseConfiguration(out);
        appendSearchReport(out);
        pruneCancelledTickets();
        for (final var ticket : snapshot(State.pending)) {
            if (elapsed - ticket.elapsed - ticket.delay < LATE_MS) continue;
            out.append("stage=").append(ticket.stage).append(" pass=").append(ticket.pass)
                    .append(" io=").append(ticket.attempt).append(" status=PENDING");
            ticket.append(out, elapsed, uptime);
            out.append('\n');
        }
        int omitted = 0;
        final var active = snapshot(State.active);
        active.sort(Comparator.comparingLong((Span span) -> span.sample == null ? Long.MAX_VALUE : span.sample.elapsed)
                .thenComparingLong(span -> span.elapsed));
        for (final var span : active) {
            if (elapsed - span.elapsed >= SLOW_MS && !appendLine(out, span.render(elapsed, uptime, -1, true))) omitted++;
        }
        final var critical = snapshot(State.critical);
        critical.sort(Comparator.comparingLong(Finished::elapsed).reversed());
        for (final var record : critical) if (!appendLine(out, record.line)) omitted++;
        final var completed = snapshot(State.history);
        completed.sort(Comparator.comparingLong(Finished::elapsed).reversed());
        for (final var record : completed) if (!appendLine(out, record.line)) omitted++;
        out.append("SQLCipher transaction context coverage=selected_background_operations overlap_is_not_ownership=true")
                .append(" overwritten=").append(Math.max(0, State.sqlTransactions.get() - State.sqlHistory.length()))
                .append('\n');
        final var transactions = snapshot(State.sqlHistory);
        transactions.sort(Comparator.comparingLong(Finished::elapsed).reversed());
        for (final var record : transactions) if (!appendLine(out, record.line)) omitted++;
        return out.append("export_omitted=").append(omitted).append('\n').toString();
    }

    private static boolean appendLine(StringBuilder out, String line) {
        if (out.length() + line.length() + 32 > MAX_SECTION_CHARS) return false;
        out.append(line).append('\n');
        return true;
    }
}
