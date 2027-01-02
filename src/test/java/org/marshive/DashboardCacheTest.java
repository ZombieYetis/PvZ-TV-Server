package org.marshive;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class DashboardCacheTest {
    @Test(timeout = 10000)
    public void concurrentReadersShareOnlyTheSameRevisionAndKey() throws Exception {
        var revision = new AtomicReference<>("v1");
        var readers = new CountDownLatch(2);
        var cache = new DashboardCache<String>(() -> {
            readers.countDown();
            return revision.get();
        }, 4, 64);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> cache.get("cards", () -> {
                started.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                return "old";
            }));
            assertTrue(started.await(3, TimeUnit.SECONDS));
            var second = workers.submit(() -> cache.get("cards", () -> {
                throw new AssertionError("duplicate query");
            }));
            assertTrue(readers.await(3, TimeUnit.SECONDS));
            assertEquals("MISS", cache.get("decks", () -> "other").source());
            revision.set("v2");
            var current = cache.get("cards", () -> "new");
            assertEquals("v2", current.revision());
            assertEquals("MISS", current.source());
            release.countDown();
            assertEquals("MISS", first.get().source());
            assertEquals("SHARED", second.get().source());
            assertSame(first.get().body(), second.get().body());
            assertEquals("v1", second.get().revision());
            assertSame(current.body(), cache.get("cards", () -> "wrong").body());
            assertEquals("MISS", cache.get("decks", () -> "changed").source());
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    public void errorsAndOversizedResultsAreNotKept() throws Exception {
        var cache = new DashboardCache<String>(() -> "v1", 2, 4);
        assertThrows(SQLException.class, () -> cache.get("a", () -> { throw new SQLException("busy"); }));
        assertEquals("MISS", cache.get("a", () -> "large").source());
        var recovered = cache.get("a", () -> "ok");
        assertEquals("MISS", recovered.source());
        assertEquals("ok", new String(recovered.body(), StandardCharsets.UTF_8));
        assertEquals("HIT", cache.get("a", () -> "bad").source());
    }

    @Test
    public void leastRecentlyUsedResultsAreEvictedByCountAndEncodedSize() throws Exception {
        var cache = new DashboardCache<String>(() -> "v1", 2, 4);
        cache.get("a", () -> "a");
        cache.get("b", () -> "b");
        assertEquals("HIT", cache.get("a", () -> "a").source());
        cache.get("c", () -> "c");
        assertEquals("HIT", cache.get("a", () -> "a").source());
        assertEquals("MISS", cache.get("b", () -> "1234").source());
        assertEquals("MISS", cache.get("a", () -> "a").source());
        assertEquals("MISS", cache.get("b", () -> "1234").source());
    }
}
