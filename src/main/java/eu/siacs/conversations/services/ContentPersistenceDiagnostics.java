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
        XMPP_INBOUND, XMPP_SCS_WORKER, MAM_RESULT, MAM_DEADLINE, MAM_WRITE_DEADLINE, MAM_FIN_TIMEOUT, MAM_DISPATCH, MAM_CHECKPOINT,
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
        MESSAGE_MONITOR_WAIT, MESSAGE_MONITOR_HOLD,
        SEARCH_REPAIR_RUN, SEARCH_REPAIR_DB_ACQUIRE, SEARCH_REPAIR_ELIGIBILITY,
        SEARCH_REPAIR_TOKEN_INSERT, DB_PRIORITY_WRITE,
        SCS_METADATA_PREFS_COMMIT, SCS_INITIAL_TEXT_RESERVE
    }

    private static final long SLOW_MS = 1_000;
    private static final long LATE_MS = 500;
    private static final long CRITICAL_MS = 10_000;
    private static final long HEARTBEAT_GAP_MS = 2_500;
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
        SQL_REPAIR_TX_BEGIN, SQL_REPAIR_TX_BODY, SQL_REPAIR_TX_END,
        SQL_REPAIR_DB_ACQUIRE, SQL_REPAIR_ELIGIBILITY, SQL_REPAIR_TOKEN_INSERT,
        REPAIR_PRIORITY_YIELD, REPAIR_PRIORITY_BACKOFF, REPAIR_SLOW_SLICE_BACKOFF
    }

    private static final class SearchState {
        static final java.util.concurrent.atomic.AtomicLongArray counts =
                new java.util.concurrent.atomic.AtomicLongArray(SearchStage.values().length);
        static final java.util.concurrent.atomic.AtomicLongArray totals =
                new java.util.concurrent.atomic.AtomicLongArray(SearchStage.values().length);
        static final java.util.concurrent.atomic.AtomicLongArray maxima =
                new java.util.concurrent.atomic.AtomicLongArray(SearchStage.values().length);
    }

    /**
     * Process-lifetime per-{@link Stage} timing aggregate (count / total / max / log2 histogram).
     * Percentiles are read back from the histogram, so they carry only power-of-two precision, but
     * this is enough to decompose a publication into its dominant stages without retaining payloads.
     */
    private static final class StageState {
        static final int BUCKETS = 48;
        static final java.util.concurrent.atomic.AtomicLongArray counts =
                new java.util.concurrent.atomic.AtomicLongArray(Stage.values().length);
        static final java.util.concurrent.atomic.AtomicLongArray totals =
                new java.util.concurrent.atomic.AtomicLongArray(Stage.values().length);
        static final java.util.concurrent.atomic.AtomicLongArray maxima =
                new java.util.concurrent.atomic.AtomicLongArray(Stage.values().length);
        static final java.util.concurrent.atomic.AtomicLongArray histogram =
                new java.util.concurrent.atomic.AtomicLongArray(Stage.values().length * BUCKETS);

        private StageState() {}

        static void record(final Stage stage, final long nanos) {
            final int i = stage.ordinal();
            final long clamped = Math.max(0L, nanos);
            counts.incrementAndGet(i);
            totals.addAndGet(i, clamped);
            long previous = maxima.get(i);
            while (clamped > previous && !maxima.compareAndSet(i, previous, clamped)) {
                previous = maxima.get(i);
            }
            final int bucket = clamped == 0L
                    ? 0
                    : Math.min(63 - Long.numberOfLeadingZeros(clamped), BUCKETS - 1);
            histogram.incrementAndGet(i * BUCKETS + bucket);
        }

        /** Lower bound of the histogram bucket containing the {@code q} quantile, in nanoseconds. */
        static long percentile(final Stage stage, final double q) {
            final int i = stage.ordinal();
            final long total = counts.get(i);
            if (total <= 0L) return 0L;
            final long target = (long) Math.ceil(total * q);
            long cumulative = 0L;
            for (int b = 0; b < BUCKETS; b++) {
                cumulative += histogram.get(i * BUCKETS + b);
                if (cumulative >= target) return 1L << b;
            }
            return 1L << (BUCKETS - 1);
        }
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

    private record DatabaseRuntime(long busyTimeout, long autoCheckpoint, String sqlite, String cipher) {}

    public static void recordDatabaseRuntime(long busyTimeout, long autoCheckpoint, String sqlite, String cipher) {
        if (!BuildConfig.DEBUG) return;
        State.databaseRuntime = new DatabaseRuntime(busyTimeout, autoCheckpoint,
                numericVersion(sqlite), numericVersion(cipher));
    }

    private static String numericVersion(String value) {
        if (value == null) return "unknown";
        final var match = Pattern.compile("^[0-9]{1,3}(?:\\.[0-9]{1,3}){1,3}").matcher(value);
        return match.find() ? match.group() : "unknown";
    }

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
        final var runtime = State.databaseRuntime;
        if (runtime != null) {
            out.append("SQLCIPHER_RUNTIME scope=on_open_connection_sample")
                    .append(" busy_timeout_ms=").append(runtime.busyTimeout)
                    .append(" wal_autocheckpoint_pages=").append(runtime.autoCheckpoint)
                    .append(" sqlite=").append(runtime.sqlite).append(" cipher=").append(runtime.cipher).append('\n');
        }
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

    private static void appendStageReport(StringBuilder out) {
        out.append("Stage timing (process lifetime; ns; median/p95 are log2 histogram lower bounds)\n");
        for (final Stage stage : Stage.values()) {
            final int i = stage.ordinal();
            final long count = StageState.counts.get(i);
            if (count == 0L) continue;
            out.append(stage.name()).append(" n=").append(count)
                    .append(" total_ns=").append(StageState.totals.get(i))
                    .append(" max_ns=").append(StageState.maxima.get(i))
                    .append(" median_ns=").append(StageState.percentile(stage, 0.5))
                    .append(" p95_ns=").append(StageState.percentile(stage, 0.95)).append('\n');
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
        // Bounded FIN-gate decisions; one line per FIN, capturing the wait and its drivers.
        static final AtomicLong finGateCount = new AtomicLong();
        static final AtomicReferenceArray<Finished> finGateHistory = new AtomicReferenceArray<>(64);
        static volatile DatabaseConfiguration databaseConfiguration;
        static volatile DatabaseRuntime databaseRuntime;
        static volatile Heartbeat heartbeat;
        static final AtomicLong heartbeatTicks = new AtomicLong();
        static final AtomicLong heartbeatGapCount = new AtomicLong();
        static final AtomicReferenceArray<Finished> heartbeatGaps = new AtomicReferenceArray<>(16);
        static volatile Finished longestAwakeGap;
        static volatile long maxAwakeGap;
        static volatile long samplerLastUptime;
        static volatile long samplerMaxGapUptime;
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
            // Only selected SQL writer calls are additionally observed on MAIN. Sampling is on BG.
            if (Looper.myLooper() == Looper.getMainLooper()
                    && stage != Stage.DB_PRIORITY_WRITE && stage != Stage.DB_TX_BEGIN) return null;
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
        // Independent of the stack sampler: no stack reads, SQL, locks, binder or wake lock.
        // If both workers stop while uptime advances, process suspension/starvation is possible.
        try {
            State.heartbeat = readHeartbeat();
            Executors.newSingleThreadScheduledExecutor(work -> {
                final var thread = new Thread(work, "content-persistence-heartbeat");
                thread.setDaemon(true);
                return thread;
            }).scheduleWithFixedDelay(ContentPersistenceDiagnostics::heartbeatTick, 1, 1, TimeUnit.SECONDS);
        } catch (RuntimeException | LinkageError unavailable) {
            State.drops.incrementAndGet();
        }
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

    private record Heartbeat(long elapsed, long uptime, long processCpu) {}
    private record RepairProcessState(long elapsed, boolean uiForeground, int importance) {}

    private static long processCpuTime() {
        try {
            return android.os.Process.getElapsedCpuTime();
        } catch (RuntimeException | LinkageError unavailable) {
            return -1;
        }
    }

    private static long cpuDelta(long before, long after) {
        return before < 0 || after < before ? -1 : after - before;
    }

    private static Heartbeat readHeartbeat() {
        return new Heartbeat(SystemClock.elapsedRealtime(), SystemClock.uptimeMillis(), processCpuTime());
    }

    private static void heartbeatTick() {
        try {
            final var previous = State.heartbeat;
            final var now = readHeartbeat();
            State.heartbeat = now;
            State.heartbeatTicks.incrementAndGet();
            if (previous == null) return;
            final long elapsed = now.elapsed - previous.elapsed;
            final long awake = Math.max(0, now.uptime - previous.uptime);
            if (elapsed < HEARTBEAT_GAP_MS && awake < HEARTBEAT_GAP_MS) return;
            final long index = State.heartbeatGapCount.getAndIncrement();
            final var gap = new Finished(index, now.elapsed,
                    "PROCESS_HEARTBEAT_GAP start_elapsed_ms=" + previous.elapsed
                            + " end_elapsed_ms=" + now.elapsed + " elapsed_ms=" + elapsed
                            + " uptime_ms=" + awake + " suspend_est_ms=" + Math.max(0, elapsed - awake)
                            + " process_cpu_ms=" + cpuDelta(previous.processCpu, now.processCpu));
            State.heartbeatGaps.set((int) (index % State.heartbeatGaps.length()), gap);
            if (awake > State.maxAwakeGap) {
                State.maxAwakeGap = awake;
                State.longestAwakeGap = gap;
            }
        } catch (RuntimeException | LinkageError unavailable) {
            State.drops.incrementAndGet();
        }
    }

    private static RepairProcessState repairProcessState(java.util.function.BooleanSupplier foreground) {
        try {
            final var info = new android.app.ActivityManager.RunningAppProcessInfo();
            android.app.ActivityManager.getMyMemoryState(info);
            return new RepairProcessState(SystemClock.elapsedRealtime(), foreground.getAsBoolean(), info.importance);
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    public static Span beginSearchRepairRun(java.util.function.BooleanSupplier foreground) {
        if (!BuildConfig.DEBUG) return null;
        final var span = begin(Stage.SEARCH_REPAIR_RUN);
        if (span != null) span.repairStart = repairProcessState(foreground);
        return span;
    }

    public static void endSearchRepairRun(Span span, java.util.function.BooleanSupplier foreground) {
        if (span == null) return;
        try {
            span.repairEnd = repairProcessState(foreground);
        } finally {
            end(span);
        }
    }

    public static Span beginSearchInsert(int ordinal, int count) {
        final var span = begin(Stage.SEARCH_REPAIR_TOKEN_INSERT);
        if (span != null) {
            span.tokenOrdinal = ordinal;
            span.tokenCount = count;
        }
        return span;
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
        private final long nanoStart;
        private final boolean main = Looper.myLooper() == Looper.getMainLooper();
        private final long processCpu;
        private final Heartbeat heartbeatAtStart;
        private final Stage stage;
        private final Object monitor;
        private final long pass, attempt;
        private final Ticket ticket;
        private volatile int slot;
        private volatile Sample sample;
        private volatile Sample firstSample;
        private volatile int sampleCount;
        private volatile int tokenOrdinal, tokenCount;
        private volatile RepairProcessState repairStart, repairEnd;

        private Span(Stage stage, Object monitor, long pass, long attempt, Ticket ticket) {
            this.nanoStart = System.nanoTime();
            this.stage = stage;
            this.monitor = monitor;
            this.pass = pass != 0 ? pass : parent == null ? 0 : parent.pass;
            this.attempt = attempt != 0 ? attempt : parent == null ? 0 : parent.attempt;
            this.ticket = ticket;
            final boolean repair = stage == Stage.SEARCH_REPAIR_RUN || stage == Stage.SEARCH_REPAIR_TX_HOLD;
            this.processCpu = repair ? processCpuTime() : -1;
            this.heartbeatAtStart = repair ? State.heartbeat : null;
        }

        @Override public void close() {
            try {
                final long endElapsed = SystemClock.elapsedRealtime();
                final long endUptime = SystemClock.uptimeMillis();
                final long late = ticket == null ? 0 : elapsed - ticket.elapsed - ticket.delay;
                final long duration = endElapsed - elapsed;
                StageState.record(stage, System.nanoTime() - nanoStart);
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
                    .append(" main=").append(main).append(" parent=").append(parent == null ? 0 : parent.id)
                    .append(" pass=").append(pass).append(" io=").append(attempt)
                    .append(" start_elapsed_ms=").append(elapsed).append(" start_uptime_ms=").append(uptime)
                    .append(" elapsed_ms=").append(elapsedMs).append(" uptime_ms=").append(uptimeMs)
                    .append(" suspend_est_ms=").append(Math.max(0, elapsedMs - uptimeMs))
                    .append(" cpu_ms=").append(cpuMs < 0 ? "unknown" : Long.toString(cpuMs))
                    .append(" incomplete=").append(incomplete);
            if (ticket != null) ticket.append(out, elapsed, uptime);
            if (monitor != null) out.append(" monitor=").append(Integer.toUnsignedString(System.identityHashCode(monitor)));
            if (tokenOrdinal > 0) {
                out.append(" token_ordinal=").append(tokenOrdinal).append(" token_count=").append(tokenCount);
            }
            if (processCpu >= 0) {
                out.append(" process_cpu_ms=").append(cpuDelta(processCpu, processCpuTime()));
                final var tick = State.heartbeat;
                if (heartbeatAtStart != null) out.append(" heartbeat_start_elapsed_ms=").append(heartbeatAtStart.elapsed);
                if (tick != null) out.append(" heartbeat_latest_elapsed_ms=").append(tick.elapsed)
                        .append(" heartbeat_age_uptime_ms=").append(Math.max(0, nowUptime - tick.uptime));
            }
            appendRepairProcessState(out, "start", repairStart);
            appendRepairProcessState(out, "end", repairEnd);
            final var first = firstSample;
            if (first != null) {
                out.append(" samples=").append(sampleCount).append(" first_sample_elapsed_ms=").append(first.elapsed)
                        .append(" first_state=").append(first.state).append(" first_site=").append(first.site)
                        .append(" first_stack=").append(first.stack);
            }
            final var observed = sample;
            if (observed != null) {
                out.append(" sample_elapsed_ms=").append(observed.elapsed).append(" state=").append(observed.state)
                        .append(" observed_site=").append(observed.site)
                        .append(" observed_holder_thread=").append(observed.holder);
                if (observed.site == Site.SQLCIPHER_POOL || observed.site == Site.SQLCIPHER_NATIVE) {
                    // Candidate stages overlap the sample; SQLCipher connection ownership is not proven.
                    out.append(" sql_tx_candidates=").append(observed.sqlCandidates);
                }
                out.append(" stack=").append(observed.stack);
            }
            return out.toString();
        }

        private static void appendRepairProcessState(StringBuilder out, String phase, RepairProcessState state) {
            if (state == null) return;
            out.append(" process_").append(phase).append("_elapsed_ms=").append(state.elapsed)
                    .append(" ui_").append(phase).append("_foreground=").append(state.uiForeground)
                    .append(" process_").append(phase).append("_importance=").append(state.importance);
        }

        private String role() {
            if (main) return "MAIN_DB_WRITER";
            if (parent != null) return parent.role();
            return switch (stage) {
                case XMPP_INBOUND, MAM_RESULT -> "XMPP_READER";
                case XMPP_SCS_WORKER -> "XMPP_SCS_WORKER";
                case MAM_CHECKPOINT -> "DB_WRITER";
                case SEARCH_REPAIR_RUN, SEARCH_REPAIR_DB_ACQUIRE, SEARCH_REPAIR_ELIGIBILITY,
                        SEARCH_REPAIR_TOKEN_INSERT, SEARCH_REPAIR_TX_BEGIN, SEARCH_REPAIR_TX_HOLD,
                        SEARCH_REPAIR_TX_BODY, SEARCH_REPAIR_TX_END -> "SECURE_SEARCH_REPAIR";
                case DB_PRIORITY_WRITE -> "DB_WRITER";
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

    private enum Site { JAVA_MONITOR, SQLCIPHER_HELPER, SQLCIPHER_POOL, SQLCIPHER_NATIVE, OTHER }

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
            final long uptime = SystemClock.uptimeMillis();
            if (State.samplerLastUptime != 0) {
                State.samplerMaxGapUptime = Math.max(State.samplerMaxGapUptime, uptime - State.samplerLastUptime);
            }
            State.samplerLastUptime = uptime;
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
                final String sqlCandidates = site == Site.SQLCIPHER_POOL || site == Site.SQLCIPHER_NATIVE
                        ? sqlTransactionCandidates(spans, span) : "none";
                final var observed = new Sample(now, state, site, holder, sqlCandidates, symbols(frames));
                if (span.firstSample == null) span.firstSample = observed;
                span.sample = observed;
                span.sampleCount++;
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
            if ("net.zetetic.database.sqlcipher.SQLiteConnection".equals(frame.getClassName())
                    && frame.getMethodName().startsWith("native")) return Site.SQLCIPHER_NATIVE;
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

    /**
     * Records one MAM FIN-gate decision into the bounded report ring. Called exactly once per FIN,
     * after it is actually processed (inline or on the worker), so wait_ms is the true receive→
     * process gap and last_write_to_fin_ms captures any residual scheduling delay.
     */
    public static void recordMamFinGate(long waitMs, boolean deferred, int pending, int queueDepth,
            long lastWriteToFinMs) {
        if (!BuildConfig.DEBUG) return;
        try {
            final long index = State.finGateCount.getAndIncrement();
            final var record = new Finished(index, SystemClock.elapsedRealtime(),
                    "mam_fin_gate path=" + (deferred ? "DEFERRED" : "INLINE")
                            + " fin_wait_ms=" + waitMs
                            + " pending=" + pending
                            + " scs_queue_depth=" + queueDepth
                            + " last_write_to_fin_ms=" + lastWriteToFinMs);
            State.finGateHistory.accumulateAndGet((int) (index % State.finGateHistory.length()), record,
                    (previous, next) -> previous == null || previous.index < next.index ? next : previous);
        } catch (RuntimeException | LinkageError unavailable) {
            State.drops.incrementAndGet();
        }
    }

    private static void appendHeartbeatReport(StringBuilder out, long uptime) {
        final var tick = State.heartbeat;
        out.append("PROCESS_HEARTBEAT interval_ms=1000 gap_threshold_ms=").append(HEARTBEAT_GAP_MS)
                .append(" ticks=").append(State.heartbeatTicks.get())
                .append(" last_elapsed_ms=").append(tick == null ? -1 : tick.elapsed)
                .append(" current_age_uptime_ms=").append(tick == null ? -1 : Math.max(0, uptime - tick.uptime))
                .append(" max_awake_gap_ms=").append(State.maxAwakeGap)
                .append(" sampler_last_uptime_ms=").append(State.samplerLastUptime)
                .append(" sampler_max_gap_uptime_ms=").append(State.samplerMaxGapUptime)
                .append(" gaps_overwritten=").append(Math.max(0, State.heartbeatGapCount.get() - State.heartbeatGaps.length()))
                .append(" freeze_proof=false").append('\n');
        final var gaps = snapshot(State.heartbeatGaps);
        gaps.sort(Comparator.comparingLong(Finished::elapsed).reversed());
        final var worst = State.longestAwakeGap;
        if (worst != null && gaps.stream().noneMatch(gap -> gap.index == worst.index)) {
            appendLine(out, worst.line);
        }
        for (final var gap : gaps) appendLine(out, gap.line);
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
        appendStageReport(out);
        appendHeartbeatReport(out, uptime);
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
        out.append("MAM FIN gate coverage=one_record_per_fin overwritten=")
                .append(Math.max(0, State.finGateCount.get() - State.finGateHistory.length()))
                .append('\n');
        final var finGates = snapshot(State.finGateHistory);
        finGates.sort(Comparator.comparingLong(Finished::elapsed).reversed());
        for (final var record : finGates) if (!appendLine(out, record.line)) omitted++;
        return out.append("export_omitted=").append(omitted).append('\n').toString();
    }

    private static boolean appendLine(StringBuilder out, String line) {
        if (out.length() + line.length() + 32 > MAX_SECTION_CHARS) return false;
        out.append(line).append('\n');
        return true;
    }
}
