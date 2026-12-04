package eu.siacs.conversations.ui.diagnostics;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/** Numeric-only, bounded, Android-independent capture. No monitor, strings or caller objects in writes. */
public final class UiPerformanceData {
    public static final int SCHEMA = 4;
    public static final int EVENTS = 256, SLOW_EVENTS = 32, HITCH_EVENTS = 16, ACTIVE = 128;
    public static final int OPS = 128, BINS = 25;
    // Histogram upper bounds: 1 us, powers of two through ~8.4 s, then overflow.
    private static final long NS_PER_US = 1000L;
    private final AtomicLong ids;
    final UiDeepStalls deep = new UiDeepStalls(this);
    private final AtomicLong threadSequence = new AtomicLong(1);
    private final ThreadLocal<Long> threadIds = new ThreadLocal<Long>() {
        @Override protected Long initialValue() { return threadSequence.incrementAndGet(); }
    };
    private final long captureId;
    long captureId() { return captureId; }
    private long threadId(boolean main) { return main ? 1 : threadIds.get(); }
    private final AtomicLong epoch = new AtomicLong(1);
    private volatile boolean foreground;
    private volatile long activeStart;
    private final AtomicLong activeNs = new AtomicLong();
    public final long started;
    private final AtomicLongArray counts = new AtomicLongArray(OPS * 2);
    private final AtomicLongArray totals = new AtomicLongArray(OPS * 2);
    private final AtomicLongArray maxima = new AtomicLongArray(OPS * 2);
    private final AtomicLongArray histogram = new AtomicLongArray(OPS * 2 * BINS);
    private final AtomicLongArray sources = new AtomicLongArray(9);
    private final AtomicLongArray sizes = new AtomicLongArray(4);
    private final AtomicLongArray selections = new AtomicLongArray(6);
    private final AtomicLongArray linkSamples = new AtomicLongArray(4);
    private final AtomicLongArray spanOwner = new AtomicLongArray(ACTIVE);
    // start, kind, source, thread, epoch
    private final AtomicLongArray spans = new AtomicLongArray(ACTIVE * 7);
    private final Ring events = new Ring(EVENTS), slow = new Ring(SLOW_EVENTS), hitchEvents = new Ring(HITCH_EVENTS);
    private final AtomicLong dropped = new AtomicLong(), rejected = new AtomicLong();
    private final AtomicLong diagnosticFailures = new AtomicLong();
    void observationFailed() { diagnosticFailures.incrementAndGet(); }
    // Dedicated heartbeat state. It never claims an active-span slot.
    private final AtomicLong heartbeat = new AtomicLong();
    private final AtomicLong heartbeatStart = new AtomicLong(), heartbeatEpoch = new AtomicLong();
    private final AtomicLongArray hitches = new AtomicLongArray(5);
    private final AtomicLong frameCount = new AtomicLong(), firstDraw = new AtomicLong();
    private final AtomicLong frameDrops = new AtomicLong(), overBudget = new AtomicLong();
    private final AtomicLong missingFrames = new AtomicLong(), unknownBudget = new AtomicLong();
    private final AtomicLong listenerAttempts = new AtomicLong(), listenerFailures = new AtomicLong();
    private final AtomicLong rateMilliHz = new AtomicLong(), maxFrame = new AtomicLong();

    public UiPerformanceData(long started, AtomicLong ids) {
        this.started = started;
        this.ids = ids;
        this.captureId = ids.incrementAndGet();
    }

    /** Lifecycle owner calls this serially. Spans crossing a visibility boundary are rejected. */
    public void foreground(boolean value, long now) { foreground(value, now, UiDeepStalls.PAUSE); }
    public void foreground(boolean value, long now, int reason) {
        if (foreground == value) return;
        if (!value) deep.stop(now, reason);
        if (foreground) activeNs.addAndGet(Math.max(0, now - activeStart));
        foreground = false;
        epoch.incrementAndGet();
        long pending = heartbeat.get();
        if (pending > 0) heartbeat.compareAndSet(pending, 0);
        for (int i = 0; i < ACTIVE; i++) {
            long owner = spanOwner.get(i);
            if (owner > 0) spanOwner.compareAndSet(i, owner, 0);
        }
        activeStart = now;
        foreground = value;
    }

    public boolean active() { return foreground; }
    public long epoch() { return epoch.get(); }
    public long activeDuration(long now) {
        return activeNs.get() + (foreground ? Math.max(0, now - activeStart) : 0);
    }

    public long begin(int kind, int source, boolean main, long now) { return begin(kind,source,main,now,-1); }
    public long begin(int kind, int source, boolean main, long now, long cpu) {
        if (!foreground || kind < 0 || kind >= OPS) return 0;
        long e = epoch.get();
        long id = ids.incrementAndGet();
        int slot = (int) (id & (ACTIVE - 1));
        if (!spanOwner.compareAndSet(slot, 0, -id)) { dropped.incrementAndGet(); return 0; }
        int p = slot * 7;
        spans.set(p, now); spans.set(p + 1, kind); spans.set(p + 2, safeSource(source));
        spans.set(p + 3, main ? 1 : 0); spans.set(p + 4, e);
        spans.set(p + 5, threadId(main)); spans.set(p + 6, main ? cpu : -1);
        spanOwner.set(slot, id);
        if (!foreground || epoch.get() != e) { cancel(id); return 0; }
        return id;
    }

    public int sourceOf(long id) {
        if (id == 0) return UiPerformanceSchema.OTHER;
        int slot = (int) (id & (ACTIVE - 1));
        if (spanOwner.get(slot) != id) return UiPerformanceSchema.OTHER;
        int value = (int) spans.get(slot * 7 + 2);
        return spanOwner.get(slot) == id ? value : UiPerformanceSchema.OTHER;
    }
    public void cancel(long id) {
        if (id != 0) spanOwner.compareAndSet((int) (id & (ACTIVE - 1)), id, 0);
    }

    public void end(long id, boolean main, long now) { end(id,main,now,-1); }
    public void end(long id, boolean main, long now, long cpu) {
        if (id == 0) return;
        int slot = (int) (id & (ACTIVE - 1));
        if (!spanOwner.compareAndSet(slot, id, -id)) { rejected.incrementAndGet(); return; }
        int p = slot * 7;
        long start = spans.get(p), kind = spans.get(p + 1), source = spans.get(p + 2);
        long thread = spans.get(p + 3), e = spans.get(p + 4), tid = spans.get(p + 5), cpuStart = spans.get(p + 6);
        spanOwner.set(slot, 0);
        if (!foreground || epoch.get() != e || now < start) { rejected.incrementAndGet(); return; }
        record((int) kind, (int) source, thread != 0, start, now, id, main, e, tid,
                thread != 0 && main && tid == threadId(main) && cpuStart >= 0 && cpu >= cpuStart ? cpu - cpuStart : -1);
    }

    public void point(int kind, int source, boolean main, long now) {
        if (!foreground || kind < 0 || kind >= OPS) return;
        record(kind, safeSource(source), main, now, now, ids.incrementAndGet(), main, epoch.get(), threadId(main), -1);
    }

    private void record(int kind, int source, boolean main, long start, long end, long id, boolean endMain, long e, long tid, long cpu) {
        long duration = end - start;
        if (duration >= 8_000_000L) {
            try { deep.completed(new UiDeepStalls.Op(id,e,kind,source,main,tid,start,end,cpu,false)); }
            catch (RuntimeException | LinkageError ignored) { diagnosticFailures.incrementAndGet(); }
        }
        if (duration < 0 || kind < 0 || kind >= OPS) { rejected.incrementAndGet(); return; }
        int metric = kind * 2 + (main ? 1 : 0);
        counts.incrementAndGet(metric); totals.addAndGet(metric, duration); maximum(maxima, metric, duration);
        histogram.incrementAndGet(metric * BINS + bin(duration));
        sources.incrementAndGet(safeSource(source));
        // Fast bind/stage spans remain aggregates. Points and slow operations provide context.
        if (duration == 0 || duration >= 8_000_000L)
            events.add(id, kind, source, (main ? 1 : 0) | (endMain ? 2 : 0), start - started, end - started, sizes.get(0), sizes.get(1));
        if (duration > 50_000_000L) {
            slow.add(id, kind, source, (main ? 1 : 0) | (endMain ? 2 : 0), start - started, end - started, sizes.get(0), sizes.get(1));
            if (kind == UiPerformanceSchema.HEARTBEAT)
                hitchEvents.add(id, kind, source, 3, start - started, end - started, sizes.get(0), sizes.get(1));
        }
    }

    public void timelineSizes(int resident, int rows, int visible) {
        if (!foreground) return;
        if (resident >= 0) sizes.set(0, resident);
        if (rows >= 0) sizes.set(1, rows);
        if (visible >= 0) sizes.set(2, visible);
        maximum(sizes, 3, Math.max(0, resident));
    }

    /** Fixed per-capture counters; caller supplies a bounded per-thread 0..31 ticket. */
    public boolean sampleMessageLink(boolean main, int ticket) {
        if (!foreground) return false;
        int lane = main ? 1 : 0;
        linkSamples.incrementAndGet(lane);
        boolean selected = (ticket & 31) == 0;
        if (selected) linkSamples.incrementAndGet(2 + lane);
        return selected;
    }

    public void messageSelectionSize(int count, boolean main) {
        if (!foreground || count < 0) return;
        int offset = main ? 0 : 3;
        selections.set(offset, count); maximum(selections, offset + 1, count);
        selections.incrementAndGet(offset + 2);
    }

    public long offerHeartbeat(long now) { return offerHeartbeat(now,-1,-1); }
    public long offerHeartbeat(long now, long elapsed, long uptime) {
        if (!foreground || heartbeat.get() != 0) return 0;
        long e = epoch.get(), id = ids.incrementAndGet();
        if (!heartbeat.compareAndSet(0, -id)) return 0;
        heartbeatStart.set(now); heartbeatEpoch.set(e);
        deep.offer(id,e,activeMainSource(),now,elapsed,uptime);
        if (!heartbeat.compareAndSet(-id, id)) return 0;
        if (!foreground || epoch.get() != e) { cancelHeartbeat(id); return 0; }
        return id;
    }

    public void heartbeat(long id, long now) { heartbeat(id,now,-1,-1); }
    public void heartbeat(long id, long now, long elapsed, long uptime) {
        if (id == 0 || !heartbeat.compareAndSet(id, -id)) { rejected.incrementAndGet(); return; }
        try {
            long start = heartbeatStart.get(), e = heartbeatEpoch.get();
            if (!foreground || epoch.get() != e || now < start) { rejected.incrementAndGet(); return; }
            for (int i = 0; i < 5; i++) if (now - start > thresholdNs(i)) hitches.incrementAndGet(i);
            record(UiPerformanceSchema.HEARTBEAT, UiPerformanceSchema.OTHER, true, start, now, id, true, e, 1, -1);
            deep.complete(id,now,elapsed,uptime);
        } finally { heartbeat.compareAndSet(-id, 0); }
    }

    private static long thresholdNs(int i) {
        switch (i) { case 0:return 50_000_000L; case 1:return 100_000_000L;
            case 2:return 250_000_000L; case 3:return 500_000_000L; default:return 1_000_000_000L; }
    }
    public void reclassify(long id, int kind) {
        if (id == 0 || kind < 0 || kind >= OPS) return;
        int slot = (int) (id & (ACTIVE - 1));
        if (!spanOwner.compareAndSet(slot, id, -id)) return;
        spans.set(slot * 7 + 1, kind);
        spanOwner.set(slot, id);
    }

    public void cancelHeartbeat(long id) {
        if (id != 0) heartbeat.compareAndSet(id, 0);
    }
    public long pendingHeartbeat() { return Math.max(0, heartbeat.get()); }

    public void displayRate(long milliHz) { if (foreground) rateMilliHz.set(Math.max(0, milliHz)); }

    public void listenerAttached(boolean success) {
        listenerAttempts.incrementAndGet(); if (!success) listenerFailures.incrementAndGet();
    }
    public void frame(long expectedEpoch, long duration, long budget, boolean first, int lost,
                      long milliHz, long now) {
        if (!foreground || expectedEpoch != epoch.get()) { rejected.incrementAndGet(); return; }
        if (duration >= 0 && now - duration < activeStart) { rejected.incrementAndGet(); return; }
        frameDrops.addAndGet(Math.max(0, lost)); rateMilliHz.set(Math.max(0, milliHz));
        if (duration < 0) { missingFrames.incrementAndGet(); return; }
        frameCount.incrementAndGet(); maximum(maxFrame, duration);
        if (budget <= 0) unknownBudget.incrementAndGet();
        if (first) { firstDraw.incrementAndGet(); return; }
        record(UiPerformanceSchema.FRAME, UiPerformanceSchema.OTHER, false,
                now - duration, now, ids.incrementAndGet(), false, expectedEpoch, threadId(false), -1);
        if (budget > 0 && duration > budget) {
            overBudget.incrementAndGet();
            record(UiPerformanceSchema.FRAME_OVERRUN, UiPerformanceSchema.OTHER, false,
                    now - (duration - budget), now, ids.incrementAndGet(), false, expectedEpoch, threadId(false), -1);
        }
    }

    private int activeMainSource() {
        long newest=0; int result=UiPerformanceSchema.OTHER;
        for(int i=0;i<ACTIVE;i++) {
            long id=spanOwner.get(i); int p=i*7;
            if(id>newest && spans.get(p+3)==1 && spans.get(p+4)==epoch.get()) {
                int source=(int)spans.get(p+2);
                if(spanOwner.get(i)==id) {newest=id;result=source;}
            }
        }
        return result;
    }

    UiDeepStalls.Op[] activeOperations(long now) {
        UiDeepStalls.Op[] result = new UiDeepStalls.Op[ACTIVE]; int n=0;
        for (int i=0;i<ACTIVE;i++) {
            long id=spanOwner.get(i); if(id<=0) continue;
            int p=i*7; long start=spans.get(p), e=spans.get(p+4), tid=spans.get(p+5);
            int kind=(int)spans.get(p+1), source=(int)spans.get(p+2); boolean main=spans.get(p+3)!=0;
            if(spanOwner.get(i)==id && e==epoch.get()) result[n++]=new UiDeepStalls.Op(id,e,kind,source,main,tid,start,now,-1,true);
        }
        return java.util.Arrays.copyOf(result,n);
    }

    static int bin(long ns) {
        long us = Math.max(1, (ns + NS_PER_US - 1) / NS_PER_US);
        return Math.min(BINS - 1, 64 - Long.numberOfLeadingZeros(us - 1));
    }
    static long upperNs(int bin) { return bin >= BINS - 1 ? Long.MAX_VALUE : (1L << bin) * NS_PER_US; }
    private static int safeSource(int source) { return source >= 0 && source < 9 ? source : 8; }
    private static void maximum(AtomicLongArray values, int index, long candidate) {
        long old = values.get(index);
        while (candidate > old) {
            if (values.compareAndSet(index, old, candidate)) return;
            old = values.get(index);
        }
    }
    private static void maximum(AtomicLong value, long candidate) {
        long old = value.get();
        while (candidate > old) {
            if (value.compareAndSet(old, candidate)) return;
            old = value.get();
        }
    }

    /** Only explicit UI report actions call this, on a worker. Atomic fields are not a transaction. */
    public String report(long now) { return report(now,false); }
    public String report(long now, boolean extended) {
        StringBuilder out = new StringBuilder(20000);
        out.append("LibreSpan UI Performance\nschema=").append(SCHEMA)
                .append(" data=measured percentiles=histogram-upper-bounds snapshot=non-transactional\n")
                .append("capture_id=").append(captureId).append(" epoch=").append(epoch.get()).append("\n")
                .append("capture_active_ms=").append(activeDuration(now) / 1_000_000L)
                .append(" foreground=").append(foreground).append("\n")
                .append("time_base=System.nanoTime;frame_budget=deadline_if_available_else_display;frame_time=vsync_api26_else_callback_approx\n")
                .append("thread=caller_except_HEARTBEAT_target_MAIN_and_FRAME_listener_BG\n")
                .append("display_millihz=").append(rateMilliHz.get()).append("\n")
                .append("coverage=messenger-only;diagnostic-page-and-report-work=excluded;bind=all;lock=selected;message-links=1-in-32-per-thread;sql=selected-trust-mam-scs;events=slow+last-context;stack-sampling=500/1000/3000ms\n")
                .append("frame_listener_attach_attempts=").append(listenerAttempts.get()).append(" failures=").append(listenerFailures.get()).append("\n")
                .append("storage=256-context+32-slow+16-hitches+128-active+10-worst+10-operations+10-frames+256-deep-context;dropped_spans=").append(dropped.get())
                .append(" diagnostic_failures=").append(diagnosticFailures.get()).append(" rejected_stale_or_invalid=").append(rejected.get()).append(" heartbeat_probe_ms=250 heartbeat_state=dedicated\n")
                .append("context_contention_drops=").append(events.lost.get()).append(" slow_contention_drops=").append(slow.lost.get()).append("\n")
                .append("Main Thread Responsiveness\nthreshold_gt_ms=50,100,250,500,1000 counts=");
        for (int i = 0; i < 5; i++) out.append(hitches.get(i)).append(i == 4 ? '\n' : ',');
        String details = deep.report(now,extended);
        if (extended) {
            out.append("report=extended-worst-stalls limit_chars=400000\n").append(details);
            fullAggregates(out);
            return bounded(out.toString(),400000);
        }
        out.append("heartbeat_pending=").append(pendingHeartbeat() != 0).append(" categories_are_not_ANR=true\n")
                .append(bounded(details,6500))
                .append("Frame Performance\nframes=").append(frameCount.get()).append(" first_draw=").append(firstDraw.get())
                .append(" over_budget_non_first=").append(overBudget.get()).append(" listener_reports_lost=").append(frameDrops.get())
                .append(" unavailable_budget=").append(unknownBudget.get()).append(" unavailable_duration=").append(missingFrames.get()).append(" max_all_ns=").append(maxFrame.get())
                .append("\nframe_histogram_excludes_first_draw=true\n")
                .append("Refresh Pipeline\ndisplayed_resident_last=").append(sizes.get(0)).append(" displayed_resident_max=").append(sizes.get(3))
                .append(" adapter_rows=").append(sizes.get(1)).append(" visible_rows=").append(sizes.get(2)).append("\n")
                .append("source_event_counts=");
        for (int i = 0; i < 9; i++) out.append(UiPerformanceSchema.sourceName(i)).append(':').append(sources.get(i)).append(' ');
        out.append("\nmetric_fields=kind lane(M=main,B=background) n=count ns=total/max q~=p50/p95/p99 upper_ns;inf=overflow;na=concurrent\n");
        for (int group = 0; group < 9; group++) {
            int groupStart=out.length();
            out.append(UiPerformanceSchema.groupName(group)).append('\n');
            if (group == 2) out.append("message_selection_main_last/max/n=").append(selections.get(0)).append('/').append(selections.get(1)).append('/').append(selections.get(2))
                    .append(" background_last/max/n=").append(selections.get(3)).append('/').append(selections.get(4)).append('/').append(selections.get(5)).append('\n');
            if (group == 6) out.append("message_link_sampling=1-in-32-per-thread;timings=selected-only;no-extrapolation;calls_BG/MAIN=")
                    .append(linkSamples.get(0)).append('/').append(linkSamples.get(1)).append(" selected_BG/MAIN=")
                    .append(linkSamples.get(2)).append('/').append(linkSamples.get(3)).append('\n');
            for (int kind = 0; kind < OPS; kind++) {
                if (UiPerformanceSchema.group(kind) != group) continue;
                for (int thread = 0; thread < 2; thread++) {
                    int m = kind * 2 + thread;
                    long count = counts.get(m);
                    if (count == 0) continue;
                    out.append(UiPerformanceSchema.name(kind)).append(thread == 1 ? " M" : " B")
                            .append(" n=").append(count);
                    if (totals.get(m) != 0 || maxima.get(m) != 0) {
                        out.append(" ns=").append(totals.get(m)).append('/').append(maxima.get(m)).append(" q~=");
                        appendBound(out, percentile(m, count, 50)); out.append('/');
                        appendBound(out, percentile(m, count, 95)); out.append('/');
                        appendBound(out, percentile(m, count, 99));
                    }
                    out.append('\n');
                }
            }
            if(out.length()-groupStart>850) {
                String compact=bounded(out.substring(groupStart),850);
                out.setLength(groupStart); out.append(compact);
            }
        }
        out.append("Slow Operations\n");
        int[] ranked = new int[10]; long[] top = new long[10];
        for (int m = 0; m < OPS * 2; m++) {
            long value = maxima.get(m);
            for (int rank = 0; rank < 10; rank++) if (value > top[rank]) {
                for (int r = 9; r > rank; r--) { top[r] = top[r - 1]; ranked[r] = ranked[r - 1]; }
                top[rank] = value; ranked[rank] = m; break;
            }
        }
        for (int r = 0; r < 10 && top[r] > 0; r++)
            out.append(UiPerformanceSchema.name(ranked[r] / 2)).append((ranked[r] & 1) == 1 ? " MAIN" : " BG")
                    .append(" max_ns=").append(top[r]).append(" n=").append(counts.get(ranked[r])).append('\n');
        out.append("Recent Main Thread Delays\n");
        hitchEvents.append(out, Math.min(18500, out.length() + 1400), 8);
        out.append("Slow Events\nfields=id,kind,source,thread,start_relative_ns,end_relative_ns,duration_ns,resident,rows\n");
        slow.append(out, Math.min(19500, out.length() + 2400), 16);
        out.append("Recent Context\n"); events.append(out, Math.min(19500, out.length() + 1600), 24);
        out.append("Active Operations\n");
        for (int i = 0; i < ACTIVE && out.length() < 19500; i++) {
            long id = spanOwner.get(i); int p = i * 7;
            if (id > 0) {
                long start = spans.get(p), kind = spans.get(p + 1), thread = spans.get(p + 3);
                if (spanOwner.get(i) == id)
                    out.append(id).append(' ').append(UiPerformanceSchema.name((int) kind)).append(thread == 1 ? " MAIN " : " BG ")
                            .append("start_relative_ns=").append(start - started).append("\n");
            }
        }
        out.append("report_limit_chars=20000;event_export=up-to-8-hitches-16-slow-24-context;notify_duration_is_not_frame_duration=true\n");
        return bounded(out.toString(),20000);
    }

    private void fullAggregates(StringBuilder out) {
        out.append("Existing Aggregates\n");
        for(int group=0;group<9;group++) {
            if(group==5) out.append("SQLite/SQLCipher Breakdown\n");
            if(group==1) out.append("Refresh Breakdown\n");
            out.append(UiPerformanceSchema.groupName(group)).append('\n');
            for(int kind=0;kind<OPS;kind++) if(UiPerformanceSchema.group(kind)==group) {
                for(int lane=0;lane<2;lane++) {
                    int m=kind*2+lane;long n=counts.get(m);if(n==0) continue;
                    out.append(UiPerformanceSchema.name(kind)).append(lane==1?" M":" B").append(" n=").append(n)
                            .append(" ns=").append(totals.get(m)).append('/').append(maxima.get(m)).append(" q~=");
                    appendBound(out,percentile(m,n,50));out.append('/');
                    appendBound(out,percentile(m,n,95));out.append('/');
                    appendBound(out,percentile(m,n,99));out.append('\n');
                }
            }
        }
        out.append("Lifecycle Breakdown\nforeground=").append(foreground).append(" epoch=").append(epoch.get())
                .append(" cross_epoch_spans=rejected;fragment_start_stop=foreground_only\n");
    }

    static String bounded(String text,int limit) {
        if(text.length()<=limit) return text;
        int cut=text.lastIndexOf('\n',Math.max(0,limit-100));
        if(cut<0) cut=0;
        return text.substring(0,cut+1)+"truncated=true omitted_chars="+(text.length()-cut-1)+"; extended_worst_stalls_available=true\n";
    }

    private long percentile(int metric, long count, int percentage) {
        long target = (count * percentage + 99) / 100, sum = 0;
        for (int b = 0; b < BINS; b++) {
            sum += histogram.get(metric * BINS + b);
            if (sum >= target) return upperNs(b);
        }
        return -1;
    }
    private static void appendBound(StringBuilder out, long value) {
        if (value < 0) out.append("na");
        else if (value == Long.MAX_VALUE) out.append("inf");
        else out.append(value);
    }

    private static final class Ring {
        private final int capacity;
        private final AtomicLong sequence = new AtomicLong(), lost = new AtomicLong();
        private final AtomicLongArray owners, values;
        Ring(int capacity) {
            this.capacity = capacity;
            owners = new AtomicLongArray(capacity); values = new AtomicLongArray(capacity * 8);
        }
        void add(long id, int kind, int source, int thread, long start, long end, long resident, long rows) {
            long seq = sequence.incrementAndGet(); int slot = (int) ((seq - 1) % capacity);
            long old = owners.get(slot);
            if (old < 0 || old >= seq || !owners.compareAndSet(slot, old, -seq)) { lost.incrementAndGet(); return; } // Never wait for another writer.
            int p = slot * 8;
            values.set(p, id); values.set(p + 1, kind); values.set(p + 2, source);
            values.set(p + 3, thread); values.set(p + 4, start); values.set(p + 5, end);
            values.set(p + 6, resident); values.set(p + 7, rows);
            owners.set(slot, seq);
        }
        void append(StringBuilder out, int limit, int maximumEvents) {
            long last = sequence.get();
            for (long seq = Math.max(1, last - Math.min(capacity, maximumEvents) + 1); seq <= last && out.length() < limit; seq++) {
                int slot = (int) ((seq - 1) % capacity), p = slot * 8;
                if (owners.get(slot) != seq) continue;
                long id = values.get(p), kind = values.get(p + 1), source = values.get(p + 2);
                long thread = values.get(p + 3), start = values.get(p + 4), end = values.get(p + 5);
                long resident = values.get(p + 6), rows = values.get(p + 7);
                if (owners.get(slot) != seq) continue;
                out.append(id).append(' ').append(UiPerformanceSchema.name((int) kind)).append(' ')
                        .append(UiPerformanceSchema.sourceName((int) source)).append(' ')
                        .append(thread == 3 ? "MAIN" : thread == 0 ? "BG" : thread == 1 ? "MAIN->BG" : "BG->MAIN")
                        .append(' ').append(start).append(' ').append(end).append(' ').append(end - start)
                        .append(' ').append(resident).append(' ').append(rows).append('\n');
            }
        }
    }
}
