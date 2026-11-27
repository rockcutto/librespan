package eu.siacs.conversations.utils;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** One lazy, idle-expiring read worker per backend. Never runs rejected work on its caller.
 * Queue ownership lets retired crypto services discard their queued (not active SQL) jobs.
 */
public final class OmemoUiTrustExecutor implements AutoCloseable {
    public static final int QUEUE_CAPACITY = 8;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(QUEUE_CAPACITY), task -> new Thread(task, "OmemoUiTrust"),
            new ThreadPoolExecutor.AbortPolicy());
    private volatile boolean closed;
    private final class Owned implements Runnable {
        final Object owner;
        final Runnable task;
        Owned(Object owner, Runnable task) { this.owner = owner; this.task = task; }
        public void run() { if (!closed) task.run(); }
    }
    public OmemoUiTrustExecutor() { executor.allowCoreThreadTimeOut(true); }
    public synchronized void execute(Object owner, Runnable task) throws RejectedExecutionException {
        if (closed) throw new RejectedExecutionException("OMEMO UI owner closed");
        executor.execute(new Owned(owner, task));
    }
    public void cancel(Object owner) {
        for (Runnable task : executor.getQueue())
            if (task instanceof Owned && ((Owned) task).owner == owner) executor.remove(task);
    }
    public synchronized void close() {
        closed = true;
        // Do not interrupt a SQLCipher call. Closed resolver rejects its eventual completion.
        executor.getQueue().clear();
        executor.shutdown();
    }
}
