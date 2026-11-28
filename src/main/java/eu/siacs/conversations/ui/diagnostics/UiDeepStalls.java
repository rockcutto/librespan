package eu.siacs.conversations.ui.diagnostics;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;

/** Bounded diagnostic objects only. Producers never wait for the observer or formatter. */
final class UiDeepStalls implements UiPerformanceSchema {
    static final long MS = 1_000_000L, MIN = 500 * MS, CONTEXT = 250 * MS;
    static final long[] OFFSETS = {500 * MS, 1000 * MS, 3000 * MS};
    static final int KEEP = 10, HISTORY = 256, CONTEXT_LIMIT = 24, DEPTH = 24;
    static final int PAUSE = 1, SCREEN = 2, STOP = 3, POST_FAILED = 4;
    interface Clock { long nano(); long elapsed(); long uptime(); }
    interface StackSource {
        boolean allowed();
        boolean onMain();
        Thread.State state();
        StackTraceElement[] stack();
    }
    static final class Op {
        final long id, epoch, thread, start, end, cpu;
        final int kind, source;
        final boolean main, active;
        Op(long id, long epoch, int kind, int source, boolean main, long thread,
           long start, long end, long cpu, boolean active) {
            this.id=id; this.epoch=epoch; this.kind=kind; this.source=source; this.main=main;
            this.thread=thread; this.start=start; this.end=end; this.cpu=cpu; this.active=active;
        }
        long duration() { return Math.max(0, end-start); }
    }
    static final class Sample {
        final long planned, actual, finished;
        final Thread.State state;
        final StackTraceElement[] frames;
        final int status; // 0 observed; 1 missed; 2 raced completion/epoch; 3 failed; 4 MAIN refused.
        Sample(long planned, long actual, long finished, Thread.State state, StackTraceElement[] frames, int status) {
            this.planned=planned; this.actual=actual; this.finished=finished;
            this.state=state; this.frames=frames; this.status=status;
        }
    }
    static final class Stall {
        final Op op;
        final boolean heartbeat;
        final long elapsedStart, uptimeStart;
        volatile long elapsedEnd=-1, uptimeEnd=-1;
        // 0 pending, positive completion time. Incomplete is a separate reason, never an aggregate.
        final AtomicLong end = new AtomicLong();
        volatile int reason;
        volatile boolean completedEnriched;
        final AtomicInteger claims = new AtomicInteger();
        final AtomicReferenceArray<Sample> samples = new AtomicReferenceArray<>(3);
        final AtomicReference<Op[]> context = new AtomicReference<>(new Op[0]);
        final AtomicLong contextLost = new AtomicLong();
        Stall(Op op, boolean heartbeat, long elapsed, long uptime) {
            this.op=op; this.heartbeat=heartbeat; elapsedStart=elapsed; uptimeStart=uptime;
        }
        long finish() { long e=end.get(); return e == 0 ? op.end : e; }
        long duration() { return Math.max(0, finish()-op.start); }
    }
    private final UiPerformanceData owner;
    private final AtomicReference<Stall[]> worst = new AtomicReference<>(new Stall[0]);
    private final AtomicReference<Stall[]> operations = new AtomicReference<>(new Stall[0]);
    private final AtomicReference<Stall[]> frames = new AtomicReference<>(new Stall[0]);
    private static final class History {
        final long sequence; final Op op;
        History(long sequence,Op op) {this.sequence=sequence;this.op=op;}
    }
    private final AtomicReferenceArray<History> history = new AtomicReferenceArray<>(HISTORY);
    private final AtomicLong sequence = new AtomicLong(), overwritten = new AtomicLong(), lost = new AtomicLong();
    private final AtomicLong evicted = new AtomicLong(), notRetained = new AtomicLong(), sampleFailures = new AtomicLong();
    private volatile Stall pending, incomplete;
    private volatile long lastTick, maxTickLate;

    UiDeepStalls(UiPerformanceData owner) { this.owner=owner; }
    void offer(long id, long epoch, int source, long now, long elapsed, long uptime) {
        pending = new Stall(new Op(id,epoch,HEARTBEAT,source,true,1,now,now,-1,false),true,elapsed,uptime);
    }
    void complete(long id, long now, long elapsed, long uptime) {
        Stall s=pending;
        if (s == null || s.op.id != id || s.op.epoch != owner.epoch()) return;
        s.elapsedEnd=elapsed; s.uptimeEnd=uptime;
        if (!s.end.compareAndSet(0,now)) return;
        if (s.duration() >= MIN) retain(worst,s);
    }
    void stop(long now, int reason) {
        Stall s=pending;
        if (s != null && s.end.get()==0 && now-s.op.start>=MIN) {
            if (s.end.compareAndSet(0,now)) { s.reason=reason; enrich(s,now); if(incomplete!=null) evicted.incrementAndGet(); incomplete=s; }
        }
        pending=null; lastTick=0;
    }
    void completed(Op op) {
        if (op.epoch != owner.epoch() || !owner.active()) return;
        if (op.duration() >= 8*MS) {
            long n=sequence.getAndIncrement(); int slot=(int)(n%HISTORY);
            History old=history.get(slot);
            // A late producer must not overwrite a newer event. ID is process-local and monotonic.
            if (old != null && old.sequence > n || !history.compareAndSet(slot,old,new History(n,op))) lost.incrementAndGet();
            else if (old != null) overwritten.incrementAndGet();
        }
        // Finish previously captured active operations even long after the stall/window.
        for(Stall s:worst.get()) updateCompletion(s,op);
        Stall current=pending; if(current!=null) updateCompletion(current,op);
        Stall partial=incomplete; if(partial!=null) updateCompletion(partial,op);
        if (op.duration()<MIN || op.kind==HEARTBEAT || op.kind==FRAME_OVERRUN) return;
        Stall s=new Stall(op,false,-1,-1); s.end.set(op.end);
        retain(op.kind==FRAME ? frames : operations,s);
    }
    private void updateCompletion(Stall s,Op op) {
        if(op.epoch!=s.op.epoch) return;
        if(op.duration()>=MIN && overlaps(s,op)) {addContext(s,op);return;}
        for(Op c:s.context.get()) if(c.id==op.id && c.active) {addContext(s,op);return;}
    }
    private void retain(AtomicReference<Stall[]> target, Stall candidate) {
        // Constant bounded work on a producer, including MAIN; no lock, queue, formatting or sorting.
        for (int attempt=0; attempt<4; attempt++) {
            Stall[] old=target.get(); int at=0;
            while (at<old.length && (old[at].duration()>candidate.duration()
                    || old[at].duration()==candidate.duration() && old[at].op.id<candidate.op.id)) at++;
            if (at>=KEEP) { notRetained.incrementAndGet(); return; }
            Stall[] next=new Stall[Math.min(KEEP,old.length+1)];
            System.arraycopy(old,0,next,0,at); next[at]=candidate;
            if (at+1<next.length) System.arraycopy(old,at,next,at+1,next.length-at-1);
            if (target.compareAndSet(old,next)) { if(old.length==KEEP) evicted.incrementAndGet(); return; }
        }
        lost.incrementAndGet();
    }
    /** Existing observer thread only; sources are injectable for deterministic production-mechanism tests. */
    void tick(Clock clock, StackSource source) {
        long now=clock.nano();
        if (lastTick!=0) maxTickLate=Math.max(maxTickLate,Math.max(0,now-lastTick-250*MS));
        lastTick=now;
        for (Stall s:worst.get()) if(now<=s.finish()+CONTEXT || !s.completedEnriched) enrich(s,now);
        Stall s=pending;
        if (s==null || !owner.active() || s.op.epoch!=owner.epoch()) return;
        if (s.end.get()!=0) { markMissed(s,s.finish(),now); return; }
        if (now-s.op.start<MIN) return;
        enrich(s,now);
        int latest=-1;
        for(int i=0;i<3;i++) if(now-s.op.start>=OFFSETS[i] && (s.claims.get() & (1<<i))==0) latest=i;
        if(latest<0) return;
        // A late observer cannot recreate earlier stacks. Do not take a burst of identical samples.
        for(int i=0;i<latest;i++) if(claim(s,i)) s.samples.set(i,new Sample(s.op.start+OFFSETS[i],now,now,null,new StackTraceElement[0],1));
        if(!claim(s,latest)) return;
        long planned=s.op.start+OFFSETS[latest], actual=clock.nano();
        if(!valid(s,source)) { s.samples.set(latest,new Sample(planned,actual,actual,null,new StackTraceElement[0],2)); return; }
        if(source.onMain()) { s.samples.set(latest,new Sample(planned,actual,actual,null,new StackTraceElement[0],4)); return; }
        try {
            Thread.State state=source.state();
            StackTraceElement[] trace=safeFrames(source.stack()); // No collector/business locks are held.
            long finished=clock.nano();
            boolean certain=valid(s,source);
            s.samples.set(latest,new Sample(planned,actual,finished,state,trace,certain?0:2));
        } catch(RuntimeException | LinkageError failure) {
            sampleFailures.incrementAndGet();
            s.samples.set(latest,new Sample(planned,actual,clock.nano(),null,new StackTraceElement[0],3));
        }
    }
    private boolean valid(Stall s, StackSource source) {
        return source.allowed() && owner.active() && owner.epoch()==s.op.epoch
                && owner.pendingHeartbeat()==s.op.id && s.end.get()==0 && pending==s;
    }
    private static boolean claim(Stall s,int i) {
        int bit=1<<i, old=s.claims.get();
        return (old&bit)==0 && s.claims.compareAndSet(old,old|bit);
    }
    private void markMissed(Stall s,long end) { markMissed(s,end,-1); }
    private void markMissed(Stall s,long end,long observed) {
        for(int i=0;i<3;i++) if(end-s.op.start>=OFFSETS[i] && claim(s,i))
            s.samples.set(i,new Sample(s.op.start+OFFSETS[i],observed,observed,null,new StackTraceElement[0],1));
    }
    private static StackTraceElement[] safeFrames(StackTraceElement[] raw) {
        int size=Math.min(DEPTH,raw.length); StackTraceElement[] result=new StackTraceElement[size];
        for(int i=0;i<size;i++) {
            StackTraceElement f=raw[i];
            result[i]=new StackTraceElement(symbol(f.getClassName()),symbol(f.getMethodName()),null,
                    f.isNativeMethod()?-2:f.getLineNumber());
        }
        return result;
    }
    private static String symbol(String s) {
        // No source paths, file names, thread names, exception text, values or parameters.
        if(s==null || s.length()>160) return "redacted";
        for(int i=0;i<s.length();i++) {
            char c=s.charAt(i);
            if(!(Character.isJavaIdentifierPart(c)||c=='.'||c=='<'||c=='>')) return "redacted";
        }
        return s;
    }
    private void enrich(Stall s,long now) {
        for(int i=0;i<HISTORY;i++) { History h=history.get(i); if(h!=null) addContext(s,h.op); }
        for(Stall other:operations.get()) addContext(s,other.op);
        for(Op op:owner.activeOperations(now)) addContext(s,op);
        if(s.end.get()!=0) s.completedEnriched=true;
    }
    private void addContext(Stall s,Op op) {
        long end=s.end.get()==0?Long.MAX_VALUE:s.finish();
        if(op==null || op.id==s.op.id || op.kind==FRAME || op.kind==FRAME_OVERRUN || op.epoch!=s.op.epoch
                || op.end<s.op.start-CONTEXT || end!=Long.MAX_VALUE && op.start>end+CONTEXT) return;
        Op[] old=s.context.get(); int found=-1;
        for(int i=0;i<old.length;i++) if(old[i].id==op.id) {found=i;break;}
        if(found>=0 && !old[found].active) return;
        int at=found>=0?found:old.length;
        if(at==CONTEXT_LIMIT) {
            // Prefer the long intervals that motivated this investigation over incidental short work.
            at=0; for(int i=1;i<old.length;i++) if(old[i].duration()<old[at].duration()) at=i;
            if(op.duration()<=old[at].duration()) {s.contextLost.incrementAndGet();return;}
            s.contextLost.incrementAndGet();
        }
        Op[] next=Arrays.copyOf(old,Math.min(CONTEXT_LIMIT,old.length+(found<0 && old.length<CONTEXT_LIMIT?1:0)));
        next[at]=op;
        if(!s.context.compareAndSet(old,next)) s.contextLost.incrementAndGet();
    }
    /** Worker formatter. Resolve retained active spans against late completions before export. */
    String report(long now,boolean extended) {
        StringBuilder out=new StringBuilder();
        out.append("Worst Stalls\ncompleted_heartbeat_top=10 ties=earlier-id; intervals=relative_ns; main_cpu_delta=unknown_for_heartbeat\n");
        out.append("deep_storage history_overwritten=").append(overwritten.get()).append(" bounded_write_drops=").append(lost.get())
                .append(" ranked_evictions=").append(evicted.get()).append(" not_top10=").append(notRetained.get())
                .append(" sampling_failures=").append(sampleFailures.get()).append(" watchdog_tick_late_max_ns=").append(maxTickLate).append('\n');
        for(Stall s:worst.get()) { markMissed(s,s.finish()); summary(out,s); } // All ten identities survive compact export before any stacks.
        out.append("Stack Samples\n");
        for(Stall s:worst.get()) {enrich(s,now);markMissed(s,s.finish());append(out,s,extended);}
        Stall partial=incomplete;
        if(partial!=null) {enrich(partial,now);markMissed(partial,partial.finish());append(out,partial,extended);}
        out.append("Correlated Background Operations\noverlap_is_not_causation=true; context_window_ms=250; context_limit=24; active_end=last_observation\n");
        for(Stall s:operations.get()) {
            boolean covered=false;
            for(Stall hb:worst.get()) for(Op c:hb.context.get()) if(c.id==s.op.id) {covered=true;break;}
            if(!covered) append(out,s,extended);
        }
        out.append("Extreme Frames (not proof of MAIN blocking)\n");
        for(Stall s:frames.get()) append(out,s,false);
        out.append("Diagnostic Coverage and Limitations\n")
                .append("history_overwritten=").append(overwritten.get()).append(" bounded_write_drops=").append(lost.get())
                .append(" ranked_evictions=").append(evicted.get()).append(" not_top10=").append(notRetained.get())
                .append(" sampling_failures=").append(sampleFailures.get()).append(" watchdog_tick_late_max_ns=").append(maxTickLate).append('\n')
                .append("classification=unresolved;state_and_stack=observation_only;monitor_owner=unknown;binder_gc_scheduler=not_proven\n")
                .append("clocks=nanoTime_ns,elapsedRealtime_ns,uptime_ms;only_deltas_are_comparable;CPU=calling_MAIN_span_only\n")
                .append("context_complete=false (bounded selected instrumentation); samples=maximum_3; symbols_only; frame_separate=true\n");
        return out.toString();
    }
    private boolean overlaps(Stall s,Op op) { return op.epoch==s.op.epoch && op.start<=s.finish() && op.end>=s.op.start; }
    private void summary(StringBuilder out,Stall s) {
        Op op=s.op; int count=0,stacks=0;
        for(int i=0;i<3;i++) { Sample sample=s.samples.get(i); if(sample!=null) {count++;if(sample.frames.length>0)stacks++;} }
        out.append("STALL id=").append(op.id).append(" session=").append(owner.captureId()).append(" epoch=").append(op.epoch)
                .append(" kind=").append(UiPerformanceSchema.name(op.kind)).append(" main=").append(op.main)
                .append(" source=").append(UiPerformanceSchema.sourceName(op.source)).append(" thread=").append(op.thread)
                .append(" start_ns=").append(op.start-owner.started).append(" end_ns=").append(s.finish()-owner.started)
                .append(" duration_ns=").append(s.duration()).append(" incomplete=").append(s.reason!=0)
                .append(" reason=").append(s.reason).append(" samples=").append(stacks).append(" attempts=").append(count).append(" context_complete=false\n");
        out.append("clock elapsed_delta_ns=").append(delta(s.elapsedStart,s.elapsedEnd)).append(" uptime_delta_ms=")
                .append(delta(s.uptimeStart,s.uptimeEnd)).append(" main_cpu_delta_ns=").append(op.cpu<0?"unknown":Long.toString(op.cpu)).append('\n');
    }
    private void append(StringBuilder out,Stall s,boolean extended) {
        summary(out,s); Op op=s.op;
        for(int i=0;i<3;i++) {
            Sample sample=s.samples.get(i); if(sample==null) continue;
            out.append("SAMPLE scheduled_ns=").append(sample.planned-owner.started).append(" actual_ns=")
                    .append(sample.actual<0?-1:sample.actual-owner.started).append(" late_ns=")
                    .append(sample.actual<0?-1:Math.max(0,sample.actual-sample.planned))
                    .append(" sampling_cost_ns=").append(sample.actual<0?-1:sample.finished-sample.actual)
                    .append(" status=").append(sample.status==0?"observed":sample.status==1?"missed_sample":sample.status==2?"uncertain_race":sample.status==4?"MAIN_refused":"sampling_failed")
                    .append(" state=").append(sample.state==null?"unknown":sample.state.name()).append('\n');
            int depth=extended?sample.frames.length:Math.min(4,sample.frames.length);
            for(int f=0;f<depth;f++) {
                StackTraceElement e=sample.frames[f];out.append("  ").append(e.getClassName()).append('.').append(e.getMethodName())
                        .append(':').append(e.getLineNumber()).append(e.isNativeMethod()?" native":"").append('\n');
            }
            if(depth<sample.frames.length) out.append("  stack_frames_omitted=").append(sample.frames.length-depth).append('\n');
        }
        Op[] context=s.context.get(); int max=extended?context.length:Math.min(2,context.length);
        for(int i=0;i<max;i++) {
            Op c=context[i]; out.append(overlaps(s,c)?"OVERLAP ":c.end<op.start?"BEFORE ":"AFTER ")
                    .append("id=").append(c.id).append(" kind=").append(UiPerformanceSchema.name(c.kind))
                    .append(" source=").append(UiPerformanceSchema.sourceName(c.source)).append(" thread=").append(c.thread)
                    .append(c.main?" MAIN":" BG").append(" epoch=").append(c.epoch)
                    .append(" start_ns=").append(c.start-owner.started).append(" end_ns=").append(c.end-owner.started)
                    .append(" duration_ns=").append(c.duration()).append(" main_cpu_delta_ns=").append(c.cpu<0?"unknown":Long.toString(c.cpu))
                    .append(" active_at_observation=").append(c.active).append('\n');
        }
        out.append("context_omitted=").append(context.length-max).append(" context_drops=").append(s.contextLost.get()).append('\n');
    }
    private static String delta(long start,long end) {return start<0||end<start?"unknown":Long.toString(end-start);}
}
