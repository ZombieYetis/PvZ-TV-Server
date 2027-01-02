package org.marshive;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Supplier;

/** Shared by the bounded dashboard HTTP workers. No database work on the settlement thread. */
final class DashboardCache<K> {
    @FunctionalInterface
    interface Query {
        String load() throws SQLException;
    }

    record Response(String revision, byte[] body, String source) {}

    private final Supplier<String> currentRevision;
    private final int maxEntries;
    private final int maxBytes;
    private final LinkedHashMap<K, byte[]> ready = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<K, FutureTask<byte[]>> pending = new HashMap<>();
    private String revision;
    private int bytes;

    DashboardCache(Supplier<String> currentRevision, int maxEntries, int maxBytes) {
        this.currentRevision = currentRevision;
        this.maxEntries = maxEntries;
        this.maxBytes = maxBytes;
    }

    Response get(K key, Query query) throws SQLException, InterruptedException {
        String snapshot;
        FutureTask<byte[]> task;
        boolean owner;
        synchronized (this) {
            snapshot = currentRevision.get();
            if (!snapshot.equals(revision)) {
                revision = snapshot;
                ready.clear();
                pending.clear();
                bytes = 0;
            }
            byte[] hit = ready.get(key);
            if (hit != null) {
                return new Response(snapshot, hit, "HIT");
            }
            task = pending.get(key);
            owner = task == null;
            if (owner) {
                task = new FutureTask<>(() -> query.load().getBytes(StandardCharsets.UTF_8));
                pending.put(key, task);
            }
        }

        // Only equal keys wait for each other. Never hold the cache lock across SQLite or HTTP I/O.
        if (owner) {
            task.run();
        }
        byte[] body = null;
        try {
            body = task.get();
            return new Response(snapshot, body, owner ? "MISS" : "SHARED");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            throw new SQLException("Dashboard query failed", e.getCause());
        } finally {
            if (owner) {
                finish(key, task, body);
            }
        }
    }

    private synchronized void finish(K key, FutureTask<byte[]> task, byte[] body) {
        // An old query may finish after a new revision has started loading the same key.
        if (!pending.remove(key, task) || body == null || body.length > maxBytes) {
            return;
        }
        ready.put(key, body);
        bytes += body.length;
        var oldest = ready.values().iterator();
        while (ready.size() > maxEntries || bytes > maxBytes) {
            bytes -= oldest.next().length;
            oldest.remove();
        }
    }
}
