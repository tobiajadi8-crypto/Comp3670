package server;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Builds the ExecutorService chosen by threading_model in server.properties:
 * a fixed thread pool, or a new thread for every connection.
 */
public final class ConnectionExecutors {

    private ConnectionExecutors() {
    }

    public static ExecutorService create(ServerConfig config) {
        if (config.getThreadingModel().equals("per_connection")) {
            return threadPerConnection();
        }
        return fixedPool(config.getThreadPoolSize(), config.getQueueSize());
    }

    public static ExecutorService fixedPool(int threads, int queueSize) {
        // A queue of size 0 means "no waiting at all": reject as soon as all workers are busy.
        BlockingQueue<Runnable> queue = queueSize == 0
                ? new SynchronousQueue<>()
                : new ArrayBlockingQueue<>(queueSize);
        return new ThreadPoolExecutor(
                threads, threads,              // fixed size: core = max
                0L, TimeUnit.MILLISECONDS,     // idle workers are never removed
                queue,
                namedThreads("worker"),
                new ThreadPoolExecutor.AbortPolicy()); // full -> RejectedExecutionException
    }

    /** A new thread for every connection; threads are never reused. */
    public static ExecutorService threadPerConnection() {
        return new ThreadPoolExecutor(
                0, Integer.MAX_VALUE,
                0L, TimeUnit.MILLISECONDS,
                new SynchronousQueue<Runnable>(),
                namedThreads("conn"));
    }

    /** Readable thread names: worker-1, worker-2... */
    private static ThreadFactory namedThreads(String prefix) {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, prefix + "-" + n.incrementAndGet());
            t.setDaemon(false);
            return t;
        };
    }
}
