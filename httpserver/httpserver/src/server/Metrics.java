package server;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Server-wide counters. Atomic because many connection threads update them at once.
 */
public final class Metrics {

    private Metrics() {
    }

    // ---- connections ----
    /** Connections currently open (being served or idle in keep-alive). */
    public static final AtomicInteger activeConnections = new AtomicInteger();
    /** Connections accepted since startup. */
    public static final AtomicLong totalConnections = new AtomicLong();
    /** Connections turned away with 503 because every worker and queue slot was taken. */
    public static final AtomicLong rejectedConnections = new AtomicLong();
    /** Requests answered since startup. */
    public static final AtomicLong totalRequests = new AtomicLong();
    /** Requests that reused an existing connection (2nd, 3rd... request on it). */
    public static final AtomicLong keepAliveReuses = new AtomicLong();

    public static String snapshot() {
        return "connections: active=" + activeConnections.get()
                + " total=" + totalConnections.get()
                + " rejected=" + rejectedConnections.get()
                + " | requests: total=" + totalRequests.get()
                + " on-reused-connections=" + keepAliveReuses.get();
    }
}
