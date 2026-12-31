package org.marshive;

import org.junit.Test;

import java.io.File;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class HostedMatchStartupTest {
    @Test public void queuedAndFailedStartsReturnTheirSlots() throws Exception {
        // Isolate the process-wide limits and exercise launch failure without installing Lawn.
        Path dir = Files.createTempDirectory(Path.of("target"), "startup-test-").toAbsolutePath();
        Path log = dir.resolve("test.log");
        ProcessBuilder builder = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/java").getPath(),
                "-Dpvz.match.limit=2", "-Dpvz.match.startup.limit=1", "-Djava.io.tmpdir=" + dir,
                "-cp", System.getProperty("java.class.path"), HostedMatchStartupTest.class.getName());
        builder.environment().put("PVZ_MATCH_ENGINE", dir.resolve("missing-engine").toString());
        builder.environment().put("PVZ_MATCH_ASSETS", dir.toString());
        Process child = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(20, TimeUnit.SECONDS));
            if (child.exitValue() != 0) {
                fail(new String(Files.readAllBytes(log), java.nio.charset.StandardCharsets.UTF_8));
            }
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly().waitFor();
            }
        }
    }

    private static Room room(int id) throws Exception {
        return room(id, () -> {});
    }

    private static Room room(int id, Runnable onLaunch) throws Exception {
        RoomManager manager = new RoomManager(0);
        ClientHandler host = new ClientHandler(SocketChannel.open(), manager, 0, 0, 0, "test");
        Room r = new Room(id, "[VS]A", host, HostedMatch.VERSION) {
            @Override public String getName() {
                onLaunch.run(); // Called when the worker prepares its environment.
                return super.getName();
            }
        };
        r.setGuest(new ClientHandler(SocketChannel.open(), manager, 0, 0, 0, "test"));
        return r;
    }

    public static void main(String[] args) throws Exception {
        try (Selector selector = Selector.open()) {
            Room cancelled = room(1), expired = room(2), next = room(3);
            assertTrue(HostedMatch.start(cancelled, selector, "B"));
            assertTrue(HostedMatch.start(expired, selector, "B"));
            assertFalse(HostedMatch.start(next, selector, "B"));
            HostedMatch removed = cancelled.match;
            removed.disconnected(cancelled.getGuest(), null, "B");
            removed.finish("duplicate close");
            assertNull(cancelled.match);
            assertTrue(HostedMatch.start(next, selector, "B"));
            CountDownLatch lastStarted = new CountDownLatch(1);
            Room last = room(4, lastStarted::countDown);
            assertFalse(HostedMatch.start(last, selector, "B"));
            HostedMatch.tick(System.currentTimeMillis() + 21_000);
            assertNull(expired.match);
            assertNull(next.match);
            assertTrue(next.getHost().isClosed());

            // A missing executable must not strand the next room behind the single launch slot.
            CountDownLatch firstStarted = new CountDownLatch(1);
            CountDownLatch proceed = new CountDownLatch(1);
            Room first = room(5, () -> {
                firstStarted.countDown();
                try {
                    if (!proceed.await(8, TimeUnit.SECONDS)) {
                        throw new AssertionError("launch gate timeout");
                    }
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            });
            assertTrue(HostedMatch.start(first, selector, "B"));
            assertTrue(HostedMatch.start(last, selector, "B"));
            HostedMatch.tick(System.currentTimeMillis());
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
            HostedMatch.tick(System.currentTimeMillis());
            assertFalse(lastStarted.await(250, TimeUnit.MILLISECONDS));
            proceed.countDown();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while ((first.match != null || last.match != null) && System.nanoTime() < until) {
                HostedMatch.tick(System.currentTimeMillis());
                selector.select(50);
            }
            assertNull(first.match);
            assertNull(last.match);
            assertEquals(0, lastStarted.getCount());
            assertTrue(last.getGuest().isClosed());
        }
    }
}
