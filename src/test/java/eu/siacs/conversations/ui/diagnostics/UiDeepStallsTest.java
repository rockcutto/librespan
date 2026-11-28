package eu.siacs.conversations.ui.diagnostics;

import static org.junit.Assert.*;
import static eu.siacs.conversations.ui.diagnostics.UiPerformanceSchema.*;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import org.junit.Test;

/** Tests the production collector/watchdog with controlled time and sampling, never sleeping. */
public class UiDeepStallsTest {
    static final long MS=1_000_000L;
    static class Time implements UiDeepStalls.Clock {
        long now=1, elapsed=1, uptime=0;
        public long nano(){return now;}
        public long elapsed(){return elapsed;}
        public long uptime(){return uptime;}
        void at(long ms){now=ms*MS;elapsed=now;uptime=ms;}
    }
    static class Source implements UiDeepStalls.StackSource {
        boolean allowed=true,main; int calls; Runnable during;
        RuntimeException failure;
        StackTraceElement[] frames={new StackTraceElement("safe.Worker","execute","private-path-and-secret",42)};
        public boolean allowed(){return allowed;}
        public boolean onMain(){return main;}
        public Thread.State state(){return Thread.State.WAITING;}
        public StackTraceElement[] stack(){calls++;if(during!=null)during.run();if(failure!=null)throw failure;return frames;}
    }
    static class Capture {
        final Time clock=new Time(); final Source source=new Source();
        final UiPerformanceData data=new UiPerformanceData(0,new AtomicLong());
        Capture(){data.foreground(true,0);}
        long offer(long ms){clock.at(ms);return data.offerHeartbeat(clock.nano(),clock.elapsed(),clock.uptime());}
        void tick(long ms){clock.at(ms);data.deep.tick(clock,source);}
        void finish(long id,long ms){clock.at(ms);data.heartbeat(id,clock.nano(),clock.elapsed(),clock.uptime());}
        String report(){return data.report(clock.now,true);}
        @SuppressWarnings("unchecked") UiDeepStalls.Stall[] worst()throws Exception{
            Field f=UiDeepStalls.class.getDeclaredField("worst");f.setAccessible(true);
            return ((AtomicReference<UiDeepStalls.Stall[]>)f.get(data.deep)).get();
        }
        long operation(int kind,boolean main,long start,long end){long id=data.begin(kind,OTHER,main,start*MS);data.end(id,main,end*MS);return id;}
    }
    @Test public void sixSecondStallSurvivesOneThousandShorterStalls()throws Exception{
        Capture c=new Capture();long first=c.offer(1);c.finish(first,6001);
        for(int i=0;i<1000;i++){long start=7000+i*1000;long id=c.offer(start);c.finish(id,start+600);}
        assertEquals(first,c.worst()[0].op.id);assertEquals(6000*MS,c.worst()[0].duration());
    }
    @Test public void onlyTenLongestCompletedHeartbeatsAreKept()throws Exception{
        Capture c=new Capture();for(int i=0;i<20;i++){long start=1+i*30000;long id=c.offer(start);c.finish(id,start+500+i*100);}
        assertEquals(10,c.worst().length);assertEquals(2400*MS,c.worst()[0].duration());assertEquals(1500*MS,c.worst()[9].duration());
    }
    @Test public void tiesRetainEarlierNumericIds()throws Exception{
        Capture c=new Capture();long first=0;
        for(int i=0;i<11;i++){long id=c.offer(1+i*1000);if(i==0)first=id;c.finish(id,501+i*1000);}
        assertEquals(first,c.worst()[0].op.id);assertEquals(10,c.worst().length);
        for(int i=1;i<10;i++)assertTrue(c.worst()[i-1].op.id<c.worst()[i].op.id);
    }
    @Test public void lateEpochCannotCompleteCurrentHeartbeat()throws Exception{
        Capture c=new Capture();long old=c.offer(1);c.data.foreground(false,100*MS);c.data.foreground(true,200*MS);
        long current=c.offer(201);c.finish(old,900);assertEquals(current,c.data.pendingHeartbeat());assertEquals(0,c.worst().length);
        c.finish(current,901);assertEquals(current,c.worst()[0].op.id);
    }
    @Test public void incompleteObservationDoesNotEnterHeartbeatPercentiles()throws Exception{
        Capture c=new Capture();c.offer(1);c.tick(501);c.data.foreground(false,2001*MS);
        assertEquals(0,c.worst().length);String report=c.data.report(2001*MS);
        assertTrue(report.contains("incomplete=true"));assertTrue(report.contains("reason=1"));assertFalse(report.contains("HEARTBEAT M n="));
    }
    @Test public void lessThanFiveHundredMillisecondsNeverSamples(){Capture c=new Capture();long id=c.offer(1);c.tick(500);c.finish(id,500);assertEquals(0,c.source.calls);}
    @Test public void oneStallHasAtMostThreeSamples()throws Exception{
        Capture c=new Capture();long id=c.offer(1);for(long t:new long[]{501,751,1001,1251,3001,4001,5001})c.tick(t);c.finish(id,6001);
        assertEquals(3,c.source.calls);assertEquals(3,c.worst()[0].samples.length());
    }
    @Test public void samplerRefusesMainThread()throws Exception{
        Capture c=new Capture();c.source.main=true;long id=c.offer(1);c.tick(501);c.finish(id,601);
        assertEquals(0,c.source.calls);assertEquals(4,c.worst()[0].samples.get(0).status);
    }
    @Test public void heartbeatFinishingDuringStackAcquisitionIsUncertain()throws Exception{
        Capture c=new Capture();long id=c.offer(1);c.source.during=()->c.finish(id,550);c.tick(501);
        assertEquals(2,c.worst()[0].samples.get(0).status);assertTrue(c.report().contains("uncertain_race"));
    }
    @Test public void observerRunningAfterCompletionRecordsMissedInsteadOfSampling()throws Exception{
        Capture c=new Capture();long id=c.offer(1);c.finish(id,6001);c.tick(6100);
        assertEquals(0,c.source.calls);for(int i=0;i<3;i++)assertEquals(1,c.worst()[0].samples.get(i).status);
    }
    @Test public void pauseCancelsRemainingAttempts(){Capture c=new Capture();c.offer(1);c.tick(501);c.data.foreground(false,600*MS);c.tick(3001);assertEquals(1,c.source.calls);}
    @Test public void staleCallbackCannotPublishIntoAnotherCapture()throws Exception{
        AtomicLong ids=new AtomicLong();UiPerformanceData old=new UiPerformanceData(0,ids);old.foreground(true,0);long id=old.offerHeartbeat(1);
        old.foreground(false,100);UiPerformanceData next=new UiPerformanceData(200,ids);next.foreground(true,200);long current=next.offerHeartbeat(201);
        next.heartbeat(id,900*MS);assertEquals(current,next.pendingHeartbeat());assertFalse(next.report(900*MS,true).contains("duration_ns=899999999"));
    }
    @Test public void overlappingMainAndBackgroundOperationsShareStallContext(){
        Capture c=new Capture();long sql=c.data.begin(TRUST_SQL,OTHER,false,1*MS);long refresh=c.data.begin(FRAGMENT_REFRESH_BODY,MESSAGE,true,10*MS);
        long id=c.offer(20);c.tick(520);c.finish(id,700);c.data.end(sql,false,710*MS);c.data.end(refresh,true,720*MS);
        String report=c.report();assertTrue(report.contains("OVERLAP id="+sql+" kind=TRUST_SQL"));assertTrue(report.contains("OVERLAP id="+refresh+" kind=FRAGMENT_REFRESH_BODY"));
    }
    @Test public void disjointIntervalsAreNotLabeledOverlap(){
        Capture c=new Capture();long sql=c.operation(TRUST_SQL,false,1,100);long id=c.offer(2000);c.tick(2500);c.finish(id,2700);
        assertFalse(c.report().contains("OVERLAP id="+sql+" "));
    }
    @Test public void activeOperationCompletingLongAfterStallUpdatesRetainedContext(){
        Capture c=new Capture();long sql=c.data.begin(TRUST_SQL,OTHER,false,1*MS);long id=c.offer(10);c.tick(510);c.finish(id,610);
        c.data.end(sql,false,8000*MS);for(int i=0;i<1000;i++)c.operation(BIND_TEXT,false,9000+i*10,9009+i*10);
        String report=c.report();assertTrue(report.contains("OVERLAP id="+sql+" kind=TRUST_SQL"));assertTrue(report.contains("end_ns=8000000000 duration_ns=7999000000 main_cpu_delta_ns=unknown active_at_observation=false"));
    }
    @Test public void activeSlotReuseCannotSubstituteAnOperationId(){
        Capture c=new Capture();long old=c.data.begin(TRUST_SQL,OTHER,false,1*MS);long hb=c.offer(2);c.tick(502);c.data.end(old,false,503*MS);
        for(int i=0;i<UiPerformanceData.ACTIVE*2;i++)c.operation(BIND_TEXT,false,504+i*10,513+i*10);
        c.finish(hb,4000);assertTrue(c.report().contains("OVERLAP id="+old+" kind=TRUST_SQL"));
    }
    @Test public void activeStorageOverflowIsExplicit(){
        Capture c=new Capture();for(int i=0;i<UiPerformanceData.ACTIVE+1;i++)c.data.begin(TRUST_SQL,OTHER,false,1);
        long id=c.offer(2);c.tick(502);c.finish(id,602);assertTrue(c.data.report(603*MS).contains("dropped_spans=1"));assertTrue(c.report().contains("context_complete=false"));
    }
    @Test public void differentBackgroundThreadsReceiveDifferentNumericIds()throws Exception{
        Capture c=new Capture();Thread one=new Thread(()->c.operation(TRUST_SQL,false,1,601),"private-jid-one");
        Thread two=new Thread(()->c.operation(DB_READABLE,false,602,1202),"private-jid-two");one.start();one.join();two.start();two.join();
        String report=c.report();assertTrue(report.contains("thread=2"));assertTrue(report.contains("thread=3"));assertFalse(report.contains("private-jid"));
    }
    @Test public void mainCpuDeltaComesFromItsOwnSpan(){
        Capture c=new Capture();long id=c.data.begin(FRAGMENT_REFRESH_BODY,OTHER,true,MS,10);c.data.end(id,true,601*MS,1010);
        assertTrue(c.report().contains("main_cpu_delta_ns=1000"));
    }
    @Test public void backgroundCpuIsNeverReportedAsMainCpu(){
        Capture c=new Capture();long id=c.data.begin(TRUST_SQL,OTHER,false,MS,10);c.data.end(id,false,601*MS,1010);
        assertFalse(c.report().contains("main_cpu_delta_ns=1000"));
    }
    @Test public void crossThreadCompletionLeavesCpuUnknown(){
        Capture c=new Capture();long id=c.data.begin(REFRESH_QUEUE,OTHER,false,MS,10);c.data.end(id,true,601*MS,1010);
        assertTrue(c.report().contains("main_cpu_delta_ns=unknown"));
    }
    @Test public void allTenStallSummariesPrecedeCompactStackBudget()throws Exception{
        Capture c=new Capture();for(int i=0;i<10;i++){long start=1+i*10000;long id=c.offer(start);c.tick(start+500);c.tick(start+1000);c.tick(start+3000);c.finish(id,start+6000);}
        String report=c.data.report(c.clock.now);assertTrue(report.length()<=20000);
        String summaries=report.substring(report.indexOf("Worst Stalls"),report.indexOf("Stack Samples"));
        for(UiDeepStalls.Stall s:c.worst())assertTrue(summaries.contains("STALL id="+s.op.id+" "));
    }
    @Test public void exportedStackCannotContainSourcePathsOrThrowableMessages(){
        Capture c=new Capture();long id=c.offer(1);c.tick(501);c.finish(id,601);
        String report=c.report();assertTrue(report.contains("safe.Worker.execute:42"));assertFalse(report.contains("private-path-and-secret"));
        assertFalse(report.contains("http://"));assertFalse(report.contains("@example"));
    }
    @Test public void stackDepthIsBounded()throws Exception{
        Capture c=new Capture();c.source.frames=new StackTraceElement[1000];for(int i=0;i<1000;i++)c.source.frames[i]=new StackTraceElement("safe.C","m","not-exported",i);
        long id=c.offer(1);c.tick(501);c.finish(id,601);assertEquals(UiDeepStalls.DEPTH,c.worst()[0].samples.get(0).frames.length);
    }
    @Test public void samplingFailureDoesNotEscapeOrExportItsMessage(){
        Capture c=new Capture();c.source.failure=new IllegalStateException("secret-user-value");long id=c.offer(1);c.tick(501);c.finish(id,601);
        assertTrue(c.report().contains("sampling_failed"));assertFalse(c.report().contains("secret-user-value"));
    }
    @Test public void epochChangeDuringSamplingIsNeverCertain(){
        Capture c=new Capture();long id=c.offer(1);c.source.during=()->{c.data.foreground(false,550*MS);c.data.foreground(true,551*MS);};c.tick(501);c.finish(id,600);
        assertTrue(c.report().contains("uncertain_race"));assertFalse(c.report().contains("status=observed"));
    }
    @Test public void exactlyFiveHundredMillisecondsIsRetainedButThresholdCountRemainsStrict()throws Exception{
        Capture c=new Capture();long id=c.offer(1);c.tick(501);c.finish(id,501);assertEquals(1,c.worst().length);
        assertTrue(c.data.report(502*MS).contains("counts=1,1,1,0,0"));
    }
    @Test public void historyAndRankingStayBoundedInLongSession()throws Exception{
        Capture c=new Capture();for(int i=0;i<20000;i++)c.operation(TRUST_SQL,false,i*10,i*10+9);
        Field field=UiDeepStalls.class.getDeclaredField("history");field.setAccessible(true);assertEquals(UiDeepStalls.HISTORY,((AtomicReferenceArray<?>)field.get(c.data.deep)).length());
        assertTrue(c.report().contains("history_overwritten=19744"));assertTrue(c.data.report(c.clock.now).length()<=20000);
    }
    @Test public void queueDelayAndExecutionAreSeparateIntervals(){
        Capture c=new Capture();c.operation(REFRESH_QUEUE,false,1,1001);c.operation(REFRESH_RUN,true,1001,1011);
        String report=c.data.report(1012*MS);assertTrue(report.contains("REFRESH_LATEST_REQUEST_TO_RUN B n=1 ns=1000000000/1000000000"));
        assertTrue(report.contains("REFRESH_RUN M n=1 ns=10000000/10000000"));
    }
    @Test public void clockDeltasRemainSeparateAndDoNotAssertACause(){
        Capture c=new Capture();long id=c.offer(1);c.clock.at(601);c.data.heartbeat(id,601*MS,9001*MS,501);
        String report=c.report();assertTrue(report.contains("elapsed_delta_ns=9000000000 uptime_delta_ms=500"));assertTrue(report.contains("classification=unresolved"));
    }
    @Test public void extremeFrameDoesNotBecomeAHeartbeatBlock()throws Exception{
        Capture c=new Capture();c.data.frame(c.data.epoch(),1000*MS,16*MS,false,0,60000,1100*MS);
        assertEquals(0,c.worst().length);assertFalse(c.data.report(1200*MS).contains("HEARTBEAT M n="));assertTrue(c.report().contains("Extreme Frames (not proof of MAIN blocking)"));
    }
    @Test public void lateObserverDoesNotTakeABurstOfIdenticalStacks()throws Exception{
        Capture c=new Capture();long id=c.offer(1);c.tick(3101);c.finish(id,4001);assertEquals(1,c.source.calls);
        assertEquals(1,c.worst()[0].samples.get(0).status);assertEquals(1,c.worst()[0].samples.get(1).status);assertEquals(0,c.worst()[0].samples.get(2).status);
    }
    @Test public void excludedObservationSourceCannotReadMainStack(){Capture c=new Capture();c.source.allowed=false;c.offer(1);c.tick(501);assertEquals(0,c.source.calls);}
}
