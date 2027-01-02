package org.marshive;

import org.junit.Test;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;

public class ServerIntegrationTest {
    private enum Rejoin { IN_TURN, TOGETHER, RETRY, TIMEOUT, ONLY_SECOND_RETURNS, ABANDONED }

    @Test public void hostedVersus() throws Exception {
        playHosted(Rejoin.IN_TURN);
    }

    @Test public void hostedTimeout() throws Exception {
        playHosted(Rejoin.TIMEOUT);
    }

    @Test public void hostedBothReconnect() throws Exception {
        playHosted(Rejoin.TOGETHER);
    }

    @Test public void hostedRetryAfterInterruptedJoin() throws Exception {
        playHosted(Rejoin.RETRY);
    }

    @Test public void hostedOnlySecondReturns() throws Exception {
        playHosted(Rejoin.ONLY_SECOND_RETURNS);
    }

    @Test public void hostedBothAbsent() throws Exception {
        playHosted(Rejoin.ABANDONED);
    }

    private void playHosted(Rejoin scenario) throws Exception {
        org.junit.Assume.assumeTrue(HostedMatch.enabled());
        int base = availableBase();
        Path directory = Files.createTempDirectory(Path.of("target"), "hosted-").toAbsolutePath();
        Process server = startServer(base, directory, "--metrics-versions=3238,3239");
        try {
            awaitReady(base, server);
            assertEquals("ERR", metrics(base, "SETTLE|hosted-external|1001|PLANT_WIN|100||bg=0&netplay_version=3238\n"));
            assertEquals("ERR", metrics(base, "SETTLE|external|1001|PLANT_WIN|100||bg=0&netplay_version=3239\n"));
            ProcessHandle worker;
            try (Socket first = connect(base); Socket second = connect(base)) {
                first.setSoTimeout(45000);
                second.setSoTimeout(45000);
                first.getOutputStream().write(ByteBuffer.allocate(27).put((byte) 1).put((byte) 5)
                        .put("[VS]A".getBytes(StandardCharsets.UTF_8)).putInt(HostedMatch.VERSION).putLong(1).putLong(2).array());
                int room = ByteBuffer.wrap(frame(first, 0x81)).getInt();
                second.getOutputStream().write(ByteBuffer.allocate(27).put((byte) 3).putInt(room)
                        .putInt(HostedMatch.VERSION).put((byte) 1).put((byte) 'B').putLong(3).putLong(4).array());
                assertEquals(1, frame(second, 0x83)[0]);
                first.getOutputStream().write(5);
                byte[] epoch = frame(first, 0x85);
                assertArrayEquals(epoch, frame(second, 0x85));
                byte[] ready = ByteBuffer.allocate(5).put((byte) 11).put(epoch).array();
                first.getOutputStream().write(ready);
                second.getOutputStream().write(ready);
                assertEquals(0, frame(first, 0x8B)[4]);
                assertEquals(1, frame(second, 0x8B)[4]);
                Path engine = Path.of(System.getenv("PVZ_MATCH_ENGINE")).toRealPath();
                worker = server.children().filter(p -> p.info().command().map(Path::of).filter(engine::equals).isPresent())
                        .findFirst().orElseThrow(() -> new AssertionError("Missing match worker"));
                first.getOutputStream().write(new byte[]{10,4,76,0}); // Day
                for (Socket player : List.of(first, second)) {
                    assertEquals(76, until(player, 9)[2]);
                    until(player, 21); // sides unlocked
                }
                first.getOutputStream().write(new byte[]{19,3,1}); // room owner is zombie
                second.getOutputStream().write(new byte[]{19,3,0});
                for (Socket player : List.of(first, second)) {
                    assertEquals(2, until(player, 15)[2]);
                }
                first.getOutputStream().write(new byte[]{13,3,9}); // quick battle
                for (Socket player : List.of(first, second)) {
                    until(player, 160);
                }
                first.getOutputStream().write(new byte[]{34,6,100,0,100,0,36,6,100,0,100,0});
                until(first, 39);
                second.getOutputStream().write(new byte[]{1,4,11,0});
                assertEquals(11, until(second, 2, 37, 39)[2]);
                if (scenario == Rejoin.TIMEOUT) {
                    second.close();
                    assertEquals(RelayReconnect.WAITING, until(first, RelayReconnect.CONTROL)[3]);
                    awaitForfeit(first, 0);
                } else if (scenario == Rejoin.IN_TURN) {
                    try (Socket back0 = connect(base); Socket back1 = connect(base)) {
                        first.getOutputStream().write(new byte[]{52,3,1}); // pause
                        for (Socket player : List.of(first, second)) {
                            assertEquals(1, until(player, 53)[2]);
                        }
                        // Rejoining a paused match must wake the worker and broadcast a single resume.
                        reconnectHosted(first, second, back0, room, 0);
                        for (Socket player : List.of(back0, second)) {
                            assertEquals(0, until(player, 53)[2]);
                        }
                        reconnectHosted(second, back0, back1, room, 1);
                        back0.getOutputStream().write(new byte[]{54,2,54,2});
                        for (Socket player : List.of(back0, back1)) {
                            assertEquals(1, until(player, 55)[2]);
                        }
                    }
                } else {
                    first.close();
                    second.close();
                    reconnectBoth(base, room, worker, scenario);
                }
                try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("data/pvz_metrics.db"));
                     var st = db.createStatement(); var rows = st.executeQuery("SELECT room_id,winner,settle_id FROM match_results")) {
                    if (scenario == Rejoin.ABANDONED) {
                        assertFalse(rows.next());
                        return;
                    }
                    assertTrue(rows.next());
                    assertEquals(room, rows.getInt(1));
                    assertEquals(scenario == Rejoin.TIMEOUT ? "ZOMBIE" : "PLANT", rows.getString(2));
                    assertTrue(rows.getString(3).startsWith("hosted-"));
                    assertFalse(rows.next());
                }
            }
            worker.onExit().get(5, TimeUnit.SECONDS);
        } finally {
            server.destroy();
            if (!server.waitFor(5, TimeUnit.SECONDS)) {
                server.destroyForcibly();
            }
        }
    }

    private void awaitForfeit(Socket player, int winner) throws Exception {
        player.setSoTimeout(20000);
        for (int i = 0; i < 5; i++) {
            Thread.sleep(10_000);
            player.getOutputStream().write(RelayReconnect.control(RelayReconnect.PING, 0, 0, 0, 0));
            assertEquals(RelayReconnect.PONG, until(player, RelayReconnect.CONTROL)[2]);
        }
        assertEquals(RelayReconnect.RESUME, until(player, RelayReconnect.CONTROL)[2]);
        assertEquals(winner, until(player, 55)[2]);
    }

    private void reconnectBoth(int base, int room, ProcessHandle worker, Rejoin scenario) throws Exception {
        try (Socket back1 = connect(base); Socket back0 = connect(base)) {
            awaitPinned(back1, room, 1);
            awaitPinned(back0, room, 0);
            if (scenario == Rejoin.ABANDONED) {
                worker.onExit().get(70, TimeUnit.SECONDS);
                back0.getOutputStream().write(2);
                assertEquals(0, frame(back0, 0x82)[0]);
                return;
            }
            // Lobby identity is a sorting hint, not a way to claim a different seat.
            joinHosted(back1, room, 2);
            assertEquals(3, frame(back1, 0x91)[0]);
            joinHosted(back1, room, 1);
            byte[] result = frame(back1, 0x91);
            if (scenario == Rejoin.ONLY_SECOND_RETURNS) {
                restoreHosted(back1, null, 1, result);
                awaitForfeit(back1, 1);
                return;
            }
            // Seat zero remains pinned during seat one's handshake.
            awaitPinned(back0, room, 0);
            joinHosted(back0, room, 0);
            if (scenario == Rejoin.RETRY) {
                back0.getOutputStream().write(2); // Confirm the queued join was processed.
                frame(back0, 0x82);
                back1.close();
                restoreHosted(back0, null, 0, frame(back0, 0x91));
                try (Socket retry = connect(base)) {
                    awaitPinned(retry, room, 1);
                    joinHosted(retry, room, 1);
                    restoreHosted(retry, back0, 1, frame(retry, 0x91));
                    concedeAndCheck(back0, retry);
                }
            } else {
                restoreHosted(back1, null, 1, result);
                restoreHosted(back0, back1, 0, frame(back0, 0x91));
                concedeAndCheck(back0, back1);
            }
        }
    }

    private void concedeAndCheck(Socket back0, Socket back1) throws IOException {
        back0.getOutputStream().write(new byte[]{54,2});
        for (Socket player : List.of(back0, back1)) {
            assertEquals(1, until(player, 55)[2]);
        }
    }

    private void reconnectHosted(Socket old, Socket other, Socket back, int room, int seat) throws IOException {
        old.close();
        byte[] waiting = until(other, RelayReconnect.CONTROL);
        assertEquals(RelayReconnect.WAITING, waiting[3]);
        joinHosted(back, room, seat);
        restoreHosted(back, other, seat, frame(back, 0x91));
    }

    private void awaitPinned(Socket player, int room, int seat) throws Exception {
        for (int attempt = 0; attempt < 30; attempt++) {
            player.getOutputStream().write(ByteBuffer.allocate(17).put((byte) 0x14)
                    .putLong(seat * 2L + 1).putLong(seat * 2L + 2).array());
            ByteBuffer list = ByteBuffer.wrap(frame(player, 0x82));
            if (list.get() == 1) {
                assertEquals(room, list.getInt());
                int flags = list.get() & 0xC0;
                assertEquals(HostedMatch.VERSION, list.getInt());
                int length = Byte.toUnsignedInt(list.get());
                list.position(list.position() + length);
                if (list.remaining() == 5) {
                    assertEquals(64, flags);
                    assertEquals(0x14, list.get());
                    assertEquals(room, list.getInt());
                    return;
                }
            }
            Thread.sleep(100);
        }
        fail("Room not pinned for seat " + seat);
    }

    private void joinHosted(Socket back, int room, int seat) throws IOException {
        back.getOutputStream().write(ByteBuffer.allocate(25).put((byte) 0x12).putInt(room).putInt(HostedMatch.VERSION)
                .putLong(seat * 2L + 1).putLong(seat * 2L + 2).array());
    }

    private void restoreHosted(Socket back, Socket other, int seat, byte[] result) throws IOException {
        assertEquals(0, result[0]);
        int epoch = RelayReconnect.intAt(result, 5), transfer = RelayReconnect.intAt(result, 9);
        if (other != null) {
            assertArrayEquals(RelayReconnect.control(RelayReconnect.STATE, RelayReconnect.ATTACHING, epoch, transfer, 0),
                    until(other, RelayReconnect.CONTROL));
        }
        back.getOutputStream().write(ByteBuffer.allocate(9).put((byte) 0x13).putInt(epoch).putInt(transfer).array());
        assertEquals(seat, frame(back, 0x92)[8]);
        byte[] begin = until(back, RelayReconnect.BEGIN);
        int expected = RelayReconnect.intAt(begin, 14), hash = 0x811c9dc5, count = 0;
        assertTrue(expected > 0);
        for (;;) {
            byte[] chunk = rawEvent(back);
            if ((chunk[0] & 255) == RelayReconnect.END) {
                break;
            }
            assertEquals(RelayReconnect.CHUNK, chunk[0] & 255);
            assertEquals(count, RelayReconnect.intAt(chunk, 10));
            count += chunk.length - 16;
            for (int i = 16; i < chunk.length; ++i) {
                hash = (hash ^ (chunk[i] & 255)) * 16777619;
            }
        }
        assertEquals(expected, count);
        assertEquals(RelayReconnect.intAt(begin, 18), hash);
        back.getOutputStream().write(RelayReconnect.control(RelayReconnect.LOADED, 0, epoch, transfer, 1));
        if (other == null) {
            assertArrayEquals(RelayReconnect.control(RelayReconnect.STATE, RelayReconnect.WAITING, epoch, transfer, 0),
                    until(back, RelayReconnect.CONTROL));
            return;
        }
        for (Socket player : List.of(back, other)) {
            assertArrayEquals(RelayReconnect.control(RelayReconnect.RESUME, RelayReconnect.NONE, epoch, transfer, 0),
                    until(player, RelayReconnect.CONTROL));
        }
    }

    private byte[] until(Socket player, int type, int... forbidden) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try {
            while (System.nanoTime() < deadline) {
                byte[] event = rawEvent(player);
                for (int other : forbidden) {
                    assertNotEquals(other, event[0] & 255);
                }
                if ((event[0] & 255) == type) {
                    return event;
                }
            }
        } catch (IOException e) { throw new IOException("Waiting for event " + type, e); }
        throw new IOException("Missing event " + type);
    }

    @Test public void dashboardCountsDistinctEventsAndIncludesUnrankedDecksInTotals() throws Exception {
        int base = availableBase();
        int port = base + 4000;
        Path directory = Files.createTempDirectory(Path.of("target"), "dashboard-sql-").toAbsolutePath();
        Process process = startServer(base, directory, "--metrics-versions=3229");
        try {
            awaitReady(base, process);
            String meta = "|bg=0&addon_ep=0&addon_ban=1&netplay_version=3229\n";
            String filters = "?mode=DAY&side=PLANT&ban_mode=true&netplay_version=3229";
            assertEquals("OK", metrics(base, "SETTLE|duplicates|1|PLANT_WIN|100|"
                    + "0,P,K,0;1,P,K,0;2,P,B,0;3,P,B,0" + meta));
            assertEquals("OK", metrics(base, "SETTLE|bans|2|ZOMBIE_WIN|100|0,P,B,2" + meta));
            assertEquals("OK", metrics(base, "SETTLE|other-side|3|ZOMBIE_WIN|100|0,Z,K,62" + meta));
            assertEquals("OK", metrics(base, "SETTLE|no-events|4|PLANT_WIN|100|" + meta));
            String cards = httpGet(port, "/api/card-stats" + filters);
            assertTrue(cards, cards.contains("\"card_id\":0,\"picked\":1,\"banned\":1,\"won\":1,\"win_rate\":1.000000,"
                    + "\"pick_rate\":0.500000,\"ban_rate\":0.500000,\"target_rate\":1.000000"));
            assertTrue(cards, cards.contains("\"card_id\":2,\"picked\":0,\"banned\":1,\"won\":0,\"win_rate\":0.000000,"
                    + "\"pick_rate\":0.000000,\"ban_rate\":0.500000,\"target_rate\":0.000000"));
            assertEquals("{\"items\":[],\"total_plays\":0}", httpGet(port, "/api/top-decks" + filters));

            // Twelve distinct decks without usage records and one repeat with an off-deck usage.
            String picks = "0,P,K,0;1,P,K,1;2,P,K,2;3,P,K,3;4,P,K,";
            for (int id = 4; id < 16; id++) {
                assertEquals("OK", metrics(base, "SETTLE|deck-" + id + "|5|PLANT_WIN|100|" + picks + id + meta));
            }
            assertEquals("OK", metrics(base, "SETTLE|repeat|6|ZOMBIE_WIN|100|" + picks + "4"
                    + meta.replace("bg=0", "bg=0&plant_use=5:99,1:90,3:10")));
            String decks = httpGet(port, "/api/top-decks" + filters);
            assertEquals(decks, 10, decks.split("\"card_keys\"", -1).length - 1);
            assertTrue(decks, decks.endsWith("\"total_plays\":13}"));
            assertTrue(decks, decks.contains("\"core_en\":\"WALL_NUTPEASHOOTER\",\"plays\":2,\"wins\":1,\"win_rate\":0.500000"));
            assertTrue(decks, decks.contains("\"core_en\":\"PEASHOOTERCHERRY_BOMB\""));
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }
    }

    @Test public void dashboardDeckStatsPromoteAndRecountReturningDecks() throws Exception {
        int base = availableBase();
        int port = base + 4000;
        Path directory = Files.createTempDirectory(Path.of("target"), "dashboard-decks-").toAbsolutePath();
        String path = "/api/top-decks?side=PLANT&mode=DAY";
        String selected = path + "&netplay_version=3229";
        String picks = "|100|0,P,K,0;1,P,K,1;2,P,K,2;3,P,K,3;4,P,K,";
        String meta = "|bg=0&addon_ban=0&addon_ep=0&netplay_version=3229&plant_use=";
        String outsider = "PLANT:0|PLANT:1|PLANT:2|PLANT:3|PLANT:14\"";
        Process process = startServer(base, directory, "--metrics-versions=3229,3235");
        try {
            awaitReady(base, process);
            for (int id = 4; id < 14; id++) {
                assertEquals("OK", metrics(base, "SETTLE|seed-" + id + "|1|PLANT_WIN" + picks + id + meta + "0:3\n"));
            }
            assertEquals("OK", metrics(base, "SETTLE|outside|1|ZOMBIE_WIN" + picks + 14 + meta + "3:40,1:500,7:999\n"));
            String initial = cachedGet(port, selected, "MISS");
            assertFalse(initial, initial.contains(outsider));
            assertTrue(initial, initial.endsWith("\"total_plays\":11}"));
            assertEquals(initial, cachedGet(port, path, "MISS"));
            assertEquals("OK", metrics(base, "SETTLE|other-version|1|PLANT_WIN" + picks + 14
                    + meta.replace("3229", "3235") + "0:200\n"));
            assertEquals(initial, cachedGet(port, selected, "MISS"));
            assertTrue(cachedGet(port, path, "MISS").contains("\"core_en\":\"PEASHOOTERWALL_NUT\""));

            String rising = "SETTLE|rising|1|PLANT_WIN" + picks + 14 + meta + "2:30\n";
            assertEquals("OK", metrics(base, rising));
            String promoted = cachedGet(port, selected, "MISS");
            assertTrue(promoted, promoted.contains(outsider));
            assertTrue(promoted, promoted.contains("\"core_en\":\"WALL_NUTCHERRY_BOMB\",\"plays\":2,\"wins\":1"));
            assertEquals("OK_DUP", metrics(base, rising));
            assertEquals(promoted, cachedGet(port, selected, "HIT"));

            // A second batch changes both the core order and the win rate of the current leader.
            assertEquals("OK", metrics(base, "SETTLE|tie|1|ZOMBIE_WIN" + picks + 14 + meta + "2:10\n"));
            String tied = cachedGet(port, selected, "MISS");
            assertTrue(tied, tied.contains("\"core_en\":\"CHERRY_BOMBWALL_NUT\",\"plays\":3,\"wins\":1,\"win_rate\":0.333333"));
            assertTrue(tied, tied.endsWith("\"total_plays\":13}"));
            // The last deck by lexical tie-break lost its spot. Its earlier usage must still count.
            String returning = "PLANT:0|PLANT:1|PLANT:2|PLANT:3|PLANT:9\"";
            assertFalse(tied, tied.contains(returning));
            assertEquals("OK", metrics(base, "SETTLE|returning|1|PLANT_WIN" + picks + 9 + meta + "2:2\n"));
            String returned = cachedGet(port, selected, "MISS");
            assertTrue(returned, returned.contains(returning));
            assertTrue(returned, returned.contains("\"core_en\":\"PEASHOOTERCHERRY_BOMB\",\"plays\":2,\"wins\":2"));
            // Force eviction and verify that a cold read of exactly the same data agrees.
            for (int i = 1; i <= 65; i++) {
                httpGet(port, path + "&netplay_version=" + i);
            }
            assertEquals(returned, cachedGet(port, selected, "MISS"));
            // A large backlog falls back to a complete ranking, including every unranked play.
            for (int id = 4; id < 37; id++) {
                assertEquals("OK", metrics(base, "SETTLE|bulk-" + id + "|1|PLANT_WIN" + picks + id + meta + "0:1\n"));
            }
            String bulk = cachedGet(port, selected, "MISS");
            assertTrue(bulk, bulk.endsWith("\"total_plays\":47}"));
            assertTrue(bulk, bulk.contains("\"plays\":4,\"wins\":2"));
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }
    }

    @Test public void dashboardCardStatsAdvanceOnlyAfterCompleteBatches() throws Exception {
        int base = availableBase();
        int port = base + 4000;
        Path directory = Files.createTempDirectory(Path.of("target"), "dashboard-cards-").toAbsolutePath();
        String path = "/api/card-stats?side=ZOMBIE&mode=DAY";
        String selected = path + "&netplay_version=3235";
        String all;
        Process process = startServer(base, directory, "--metrics-versions=3229,3235");
        try {
            awaitReady(base, process);
            String meta = "|bg=0&addon_ban=0&addon_ep=0&netplay_version=3235\n";
            assertEquals("OK", metrics(base, "SETTLE|empty|1|PLANT_WIN|100|0,P,K,0" + meta));
            assertEquals("{\"items\":[]}", cachedGet(port, path, "MISS"));
            assertEquals("{\"items\":[]}", cachedGet(port, selected, "MISS"));
            // Same numeric ID in different categories, with duplicate picks and equal win rates.
            String first = "SETTLE|same-id|2|ZOMBIE_WIN|100|0,Z,K,8192;1,Z,K,4096;2,Z,K,8192" + meta;
            assertEquals("OK", metrics(base, first));
            String initial = cachedGet(port, path, "MISS");
            assertEquals(initial, cachedGet(port, selected, "MISS"));
            String special = "\"card_category\":\"SPECIAL\",\"card_id\":0,\"picked\":1,\"banned\":0,\"won\":1";
            String zombie = "\"card_category\":\"ZOMBIE\",\"card_id\":0,\"picked\":1,\"banned\":0,\"won\":1";
            assertTrue(initial, initial.contains(special) && initial.indexOf(special) < initial.indexOf(zombie));
            assertEquals("OK_DUP", metrics(base, first));
            assertEquals("OK", metrics(base, "SETTLE|older|3|PLANT_WIN|100|0,Z,B,61;1,Z,B,61"
                    + meta.replace("3235", "3229")));
            assertEquals(initial, cachedGet(port, selected, "MISS"));
            assertEquals("OK", metrics(base, "SETTLE|loss|4|PLANT_WIN|100|0,Z,K,4096;1,Z,B,4096" + meta));
            all = cachedGet(port, path, "MISS");
            assertTrue(all, all.contains("\"picked\":2,\"banned\":2,\"won\":1,\"win_rate\":0.500000,"
                    + "\"pick_rate\":0.666667,\"ban_rate\":0.666667,\"target_rate\":1.000000"));
            assertTrue(all, all.contains(zombie));
            String filtered = cachedGet(port, selected, "MISS");
            assertTrue(filtered, filtered.contains("\"picked\":2,\"banned\":1,\"won\":1,\"win_rate\":0.500000,"
                    + "\"pick_rate\":1.000000,\"ban_rate\":0.500000,\"target_rate\":0.500000"));

            // A bad category after a valid event must not leave a half-counted batch on retry.
            assertEquals("OK", metrics(base, "SETTLE|retry|5|ZOMBIE_WIN|100|0,Z,K,8192;1,Z,K,4096" + meta));
            try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("data/pvz_metrics.db"));
                 var st = db.createStatement()) {
                String retry = " WHERE match_id=(SELECT id FROM match_results WHERE settle_id='retry') AND seq=0";
                assertEquals(1, st.executeUpdate("UPDATE match_card_events SET card_category='ZZ_INVALID'" + retry));
                assertHttpStatus(port, path, 503);
                assertEquals(1, st.executeUpdate("UPDATE match_card_events SET card_category='ZOMBIE'" + retry));
            }
            all = cachedGet(port, path, "MISS");
            assertTrue(all, all.contains("\"picked\":3,\"banned\":2,\"won\":2,\"win_rate\":0.666667"));
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }
        process = startServer(base, directory, "--metrics-versions=3229,3235");
        try {
            awaitReady(base, process);
            assertEquals(all, cachedGet(port, path, "MISS"));
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }
    }

    @Test public void dashboardCachesNormalizedFiltersUntilVisibleCommit() throws Exception {
        int base = availableBase();
        int port = base + 4000;
        Path directory = Files.createTempDirectory(Path.of("target"), "dashboard-cache-").toAbsolutePath();
        Process process = startServer(base, directory, "--metrics-versions=3229");
        try {
            awaitReady(base, process);
            String first = "SETTLE|first|1|PLANT_WIN|100||plant_name=First&netplay_version=3229\n";
            assertEquals("OK", metrics(base, first));
            var endpoints = List.of("/api/versions", "/api/recent-matches", "/api/top-decks", "/api/card-stats");
            for (String endpoint : endpoints) {
                String body = cachedGet(port, endpoint, "MISS");
                assertEquals(body, cachedGet(port, endpoint + "?mode=day&ban_mode=off&extra_packet=0&side=plant&netplay_version=all", "HIT"));
            }
            cachedGet(port, "/api/recent-matches?side=zombie&mode=NIGHT", "HIT");
            cachedGet(port, "/api/recent-matches?netplay_version=3229", "MISS");
            for (String filter : List.of("side=zombie", "mode=NIGHT", "extra_packet=on", "ban_mode=1", "netplay_version=3229")) {
                cachedGet(port, "/api/card-stats?" + filter, "MISS");
            }
            assertEquals("OK_DUP", metrics(base, first));
            assertEquals("OK", metrics(base, "SETTLE|hidden|2|PLANT_WIN|100||game_mode=SHUFFLE&netplay_version=3229\n"));
            for (String endpoint : endpoints) {
                cachedGet(port, endpoint, "HIT");
            }
            assertEquals("OK", metrics(base, first.replace("first", "second").replace("First", "Second")));
            for (String endpoint : endpoints) {
                String fresh = cachedGet(port, endpoint, "MISS");
                assertEquals(fresh, cachedGet(port, endpoint, "HIT"));
            }
            assertTrue(httpGet(port, "/api/recent-matches").contains("Second"));
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }
    }

    private String cachedGet(int port, String path, String expected) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        connection.setConnectTimeout(1000);
        connection.setReadTimeout(5000);
        try (InputStream input = connection.getInputStream()) {
            assertEquals(path, expected, connection.getHeaderField("X-Dashboard-Cache"));
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } finally { connection.disconnect(); }
    }

    @Test public void dashboardOnlySignalsCommittedVisibleSettlements() throws Exception {
        int base = availableBase();
        int port = base + 4000;
        Path directory = Files.createTempDirectory(Path.of("target"), "dashboard-").toAbsolutePath();
        Process process = startServer(base, directory, "--metrics-versions=3229");
        try {
            awaitReady(base, process);
            String first = "SETTLE|first|1|PLANT_WIN|100||netplay_version=3229\n";
            assertEquals("OK", metrics(base, first));
            String revision = dashboardRevision(port);
            String stream = "/api/stream?since=" + revision;
            String idle = "retry: 15000\n\n";
            assertEquals(idle, httpGet(port, stream));
            assertEquals("OK_DUP", metrics(base, first));
            for (String mode : List.of("CLASSIC", "SHUFFLE")) {
                assertEquals("OK", metrics(base, "SETTLE|" + mode + "|2|PLANT_WIN|100||game_mode=" + mode + "&netplay_version=3229\n"));
            }
            try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("data/pvz_metrics.db"));
                 var st = db.createStatement()) {
                st.execute("CREATE TRIGGER fail_event BEFORE INSERT ON match_card_events BEGIN SELECT RAISE(ABORT,'rollback'); END");
                assertEquals("ERR", metrics(base, "SETTLE|failed|3|PLANT_WIN|100|0,P,K,0|netplay_version=3229\n"));
            }
            assertEquals(idle, httpGet(port, stream));
            assertEquals(revision, dashboardRevision(port));

            // Multiple commits during a disconnect collapse into one notification.
            assertEquals("OK", metrics(base, first.replace("first", "second")));
            assertEquals("OK", metrics(base, first.replace("first", "third")));
            String latest = dashboardRevision(port);
            assertNotEquals(revision, latest);
            String update = "retry: 15000\nid: " + latest + "\nevent: settle\ndata: 1\n\n";
            assertEquals(update, httpGet(port, stream));
            assertEquals(idle, httpGet(port, stream, latest));
            assertEquals(update, httpGet(port, "/api/stream?since=" + latest, "previous-server"));
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }
    }

    private String dashboardRevision(int port) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/api/versions").openConnection();
        connection.setConnectTimeout(1000);
        connection.setReadTimeout(5000);
        try {
            assertEquals(200, connection.getResponseCode());
            String revision = connection.getHeaderField("X-Dashboard-Revision");
            assertNotNull(revision);
            return revision;
        } finally { connection.disconnect(); }
    }

    @Test public void serverSurvivesMalformedTrafficAndStillRelaysGames() throws Exception {
        int base = availableBase();
        Path directory = Files.createTempDirectory(Path.of("target"), "server-integration-").toAbsolutePath();
        Path log = directory.resolve("server.log");
        Process process = startServer(base, directory, "--metrics-versions=3229");
        try {
            awaitReady(base, process);
            // Churn must release IP connection slots rather than exhausting the per-IP limit.
            for (int i = 0; i < 300; i++) query(base);

            try (Socket bad = connect(base + 3000)) {
                try {
                    bad.getOutputStream().write(new byte[ResourceLimits.MAX_SETTLEMENT_BYTES + 1]);
                    assertEquals(-1, bad.getInputStream().read());
                } catch (SocketException expectedClose) {
                    // A reset is also a valid rejection of an oversized request.
                }
            }
            assertEquals("ERR", metrics(base, "SETTLE|broken\n"));
            String settlement = "SETTLE|integration-test|1|PLANT_WIN|100|0,P,K,0|plant_name=Test&netplay_version=3229\n";
            assertEquals("OK", metrics(base, settlement));
            assertEquals("OK_DUP", metrics(base, settlement));
            assertEquals("OK", metrics(base, "SETTLE|event-limit|1|PLANT_WIN|100|"
                    + "0,P,K,0;".repeat(512) + "|plant_name=Test&netplay_version=3229\n"));
            assertEquals("ERR", metrics(base, "SETTLE|over-event-limit|1|PLANT_WIN|100|"
                    + "0,P,K,0;".repeat(513) + "|plant_name=TooManyEvents&netplay_version=3229\n"));
            for (String version : List.of("", "&netplay_version=3228", "&netplay_version=3307",
                    "&netplay_version=3307&netplay_version=3229")) {
                assertEquals("ERR", metrics(base, "SETTLE|rejected-version|1|PLANT_WIN|100|0,P,K,0"
                        + "|plant_name=WrongVersion" + version + "\n"));
            }
            assertEquals("ERR", metrics(base, "SETTLE|1|PLANT_WIN|100|0,P,K,0\n"));

            String stream = httpGet(base + 4000, "/api/stream");
            assertTrue(stream.contains("retry: 15000"));
            assertTrue(stream.contains("event: settle"));
            String recentMatches = httpGet(base + 4000, "/api/recent-matches");
            assertTrue(recentMatches.contains("Test"));
            assertFalse(recentMatches.contains("WrongVersion"));
            assertFalse(recentMatches.contains("TooManyEvents"));
            verifyExtendedCardStatistics(base);
            verifyModeSettlements(base, directory);
            verifyVersionStatistics(base, directory);
            rejectControlFlood(base);
            relayRoundTrip(base);
            reconnectRoundTrip(base);
            query(base);
            assertTrue(process.isAlive());
            assertFalse(Files.readString(log).contains("OutOfMemoryError"));
        } catch (Throwable error) {
            throw new AssertionError("Server log:\n" + Files.readString(log), error);
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }
    }

    @Test public void nativeAndLegacyCardIdsShareStatistics() throws Exception {
        int base = availableBase();
        Path directory = Files.createTempDirectory(Path.of("target"), "metrics-card-ids-").toAbsolutePath();
        Process process = startServer(base, directory, "--metrics-versions=3227,3229,3232,3233,3234,3235");
        try {
            awaitReady(base, process);
            int door = 0x20000000 | 6;
            int shortDoor = 0x2000 | 6;
            int controlledDoor = 0x4000 | 6;
            int backupDancer = 0x20000000 | 9;
            int invalid = 0x60000000 | 6;
            String legacy = "bg=0&netplay_version=3227&game_mode=NORMAL&plant_use=200:3&zombie_use=6:4,52:2";
            String nativeIds = "bg=0&netplay_version=3229&game_mode=NORMAL&plant_use=48:5&zombie_use="
                    + door + ":7,50:3,9:2&card_id_format=native";
            assertEquals("OK", metrics(base, "SETTLE|old-cards|1|ZOMBIE_WIN|100|0,P,K,200;1,Z,K,69|" + legacy + "\n"));
            assertEquals("OK", metrics(base, "SETTLE|native-cards|1|ZOMBIE_WIN|100|0,Z,K,48;1,P,K," + door
                    + ";2,P,K," + backupDancer + ";3,Z,B," + invalid + "|" + nativeIds + "\n"));
            assertEquals("OK", metrics(base, "SETTLE|short-cards|1|ZOMBIE_WIN|100|0,Z,K," + shortDoor
                    + ";1,P,K,6;2,P,K,60;3,P,K,61;5,Z,K,75;6,Z,B," + (0x6000 | 6)
                    + "|bg=0&netplay_version=3233&game_mode=NORMAL&plant_use=6:4,60:1&zombie_use=" + shortDoor + ":3,75:2\n"));
            assertEquals("OK", metrics(base, "SETTLE|controlled-cards|1|ZOMBIE_WIN|100|0,Z,K," + controlledDoor
                    + "|bg=0&netplay_version=3233&card_id_format=native&game_mode=NORMAL\n"));
            assertEquals("OK", metrics(base, "SETTLE|previous-width|1|PLANT_WIN|100|0,P,K,60;1,P,K,61;2,Z,K," + door
                    + "|bg=0&netplay_version=3232&card_id_format=native\n"));
            assertEquals("OK", metrics(base, "SETTLE|classic-card|1|ZOMBIE_WIN|100|0,Z,K,73|"
                    + "bg=0&netplay_version=3229&game_mode=LEGACY&card_id_format=native\n"));

            assertEquals("OK", metrics(base, "SETTLE|previous-cards|1|PLANT_WIN|100|0,P,K,48;1,P,K,60;2,P,B,61;3,Z,K," + shortDoor
                    + ";4,Z,K,76;5,Z,B,4096;6,Z,K,77|bg=0&netplay_version=3234&card_id_format=native&plant_use=48:2,60:3,61:4&zombie_use="
                    + shortDoor + ":5,76:3,77:2\n"));
            assertEquals("OK", metrics(base, "SETTLE|legacy-graves|1|ZOMBIE_WIN|100|0,Z,K,61;1,Z,K,91;2,Z,K,113|"
                    + "bg=0&netplay_version=3227&zombie_use=61:1,91:1,113:100\n"));
            assertEquals("OK", metrics(base, "SETTLE|fixed-graves|1|ZOMBIE_WIN|100|0,Z,K,4096;1,Z,K,4097;2,Z,K,62|"
                    + "bg=0&netplay_version=3235&zombie_use=4096:4,4097:6,62:100\n"));

            String filters = "&extra_packet=false&ban_mode=false&mode=DAY";
            String zombies = httpGet(base + 4000, "/api/card-stats?side=ZOMBIE" + filters);
            assertTrue(zombies, zombies.contains("\"card_category\":\"ZOMBIE\",\"card_id\":6,\"picked\":6,\"banned\":0,\"won\":4"));
            String plants = httpGet(base + 4000, "/api/card-stats?side=PLANT" + filters);
            assertTrue(plants, plants.contains("\"card_category\":\"PLANT\",\"card_id\":6,\"picked\":1"));
            assertTrue(plants, plants.contains("\"card_category\":\"PLANT\",\"card_id\":60"));
            assertTrue(plants, plants.contains("\"card_category\":\"PLANT\",\"card_id\":61"));
            assertTrue(plants, plants.contains("\"card_category\":\"PLANT\",\"card_id\":48"));
            assertTrue(zombies, zombies.contains("\"card_category\":\"SPECIAL\",\"card_id\":0,\"picked\":3,\"banned\":0,\"won\":3"));
            assertTrue(zombies, zombies.contains("\"card_category\":\"SPECIAL\",\"card_id\":1,\"picked\":3,\"banned\":0,\"won\":2"));
            assertFalse(zombies, zombies.contains("\"card_category\":\"SPECIAL\",\"card_id\":2,"));
            assertFalse(zombies, zombies.contains("\"card_category\":\"SPECIAL\",\"card_id\":113,"));
            assertTrue(zombies, zombies.contains("\"seed_en\":\"SCREEN_DOOR_ZOMBIE\""));
            assertTrue(zombies, zombies.contains("\"card_category\":\"ZOMBIE\",\"card_id\":9,"));
            assertFalse(zombies, zombies.contains("\"card_id\":" + invalid + ","));
            assertFalse(plants, plants.contains("\"seed_type\""));
            try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("data/pvz_metrics.db"));
                 var statement = db.createStatement();
                 var rows = statement.executeQuery("SELECT card_category, card_id, SUM(use_count) AS used "
                         + "FROM match_card_usage GROUP BY card_category, card_id ORDER BY card_category, card_id")) {
                String[] categories = {"PLANT", "PLANT", "PLANT", "PLANT", "SPECIAL", "SPECIAL", "ZOMBIE", "ZOMBIE", "ZOMBIE"};
                int[][] totals = {{6, 4}, {48, 10}, {60, 4}, {61, 4}, {0, 7}, {1, 10}, {6, 19}, {9, 2}, {50, 5}};
                for (int i = 0; i < totals.length; i++) {
                    assertTrue(rows.next());
                    assertEquals(categories[i], rows.getString("card_category"));
                    assertEquals(totals[i][0], rows.getInt("card_id"));
                    assertEquals(totals[i][1], rows.getInt("used"));
                }
                assertFalse(rows.next());
            }
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }
    }

    @Test public void acceptsPlayerHostedSettlementVersionsByDefault() throws Exception {
        int base = availableBase();
        Path directory = Files.createTempDirectory(Path.of("target"), "metrics-default-versions-").toAbsolutePath();
        Process process = startServer(base, directory);
        try {
            awaitReady(base, process);
            for (int version : List.of(3227, 3235, 3238)) {
                assertEquals("OK", metrics(base,
                        "SETTLE|default-" + version + "|1|PLANT_WIN|100||netplay_version=" + version + "\n"));
            }
            assertEquals("ERR", metrics(base, "SETTLE|external|1|PLANT_WIN|100||netplay_version=3239\n"));
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }
    }

    @Test public void acceptsAdditionalExplicitlyConfiguredSettlementVersions() throws Exception {
        int base = availableBase();
        Path directory = Files.createTempDirectory(Path.of("target"), "metrics-version-allowlist-").toAbsolutePath();
        Process process = startServer(base, directory, "--metrics-versions=3229,3307");
        try {
            awaitReady(base, process);
            for (int version : List.of(3227, 3229, 3307, 3228, 3238)) {
                assertEquals(version == 3229 || version == 3307 ? "OK" : "ERR", metrics(base,
                        "SETTLE|allowlist-" + version + "|1|PLANT_WIN|100||netplay_version=" + version + "\n"));
            }
            try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("data/pvz_metrics.db"));
                 var statement = db.createStatement();
                 var rows = statement.executeQuery("SELECT netplay_version FROM match_results ORDER BY netplay_version")) {
                assertTrue(rows.next());
                assertEquals(3229, rows.getLong(1));
                assertTrue(rows.next());
                assertEquals(3307, rows.getLong(1));
                assertFalse(rows.next());
            }
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }
    }

    @Test public void migratesPreviouslyCategorizedPlantIdsOnlyOnce() throws Exception {
        verifyCategorizedCardMigration(0);
        verifyCategorizedCardMigration(1);
    }

    private void verifyCategorizedCardMigration(int schemaVersion) throws Exception {
        Path directory = Files.createTempDirectory(Path.of("target"), "metrics-categorized-upgrade-").toAbsolutePath();
        String settlement = "SETTLE|historical|1|PLANT_WIN|100||netplay_version=3227\n";
        int base = availableBase();
        Process process = startServer(base, directory);
        try {
            awaitReady(base, process);
            assertEquals("OK", metrics(base, settlement));
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }

        String dbUrl = "jdbc:sqlite:" + directory.resolve("data/pvz_metrics.db");
        try (var db = java.sql.DriverManager.getConnection(dbUrl); var st = db.createStatement()) {
            st.execute("PRAGMA user_version=" + schemaVersion);
            int iceberg = schemaVersion == 0 ? 200 : 48;
            int chili = schemaVersion == 0 ? 212 : 60;
            int snapdragon = schemaVersion == 0 ? 213 : 61;
            st.execute("INSERT INTO match_card_events(match_id,seq,side,event_type,card_category,card_id,created_at) VALUES "
                    + "(1,0,'PLANT','PICK','PLANT'," + iceberg + ",'old'),(1,1,'PLANT','BAN','PLANT'," + chili + ",'old'),"
                    + "(1,2,'PLANT','PICK','PLANT'," + snapdragon + ",'old'),(1,3,'ZOMBIE','PICK','SPECIAL',61,'old'),"
                    + "(1,4,'ZOMBIE','PICK','SPECIAL',91,'old')");
            st.execute("INSERT INTO match_card_usage(match_id,side,card_category,card_id,use_count,created_at) VALUES "
                    + "(1,'PLANT','PLANT'," + snapdragon + ",5,'old'),(1,'ZOMBIE','SPECIAL',61,2,'old'),"
                    + "(1,'ZOMBIE','SPECIAL',91,3,'old')");
            st.execute("INSERT INTO card_stats VALUES ('PLANT',61,"
                    + (schemaVersion == 0 ? "2,0,2" : "5,2,3") + ",'2026-11-01'),"
                    + "('SPECIAL',61,1,0,0,'2026-10-01'),('SPECIAL',91,1,0,1,'2026-10-01')");
            if (schemaVersion == 0) st.execute("INSERT INTO card_stats VALUES ('PLANT',213,3,2,1,'2026-10-01')");
            st.execute("INSERT INTO match_decks VALUES (1,'PLANT','PLANT:" + iceberg + "|PLANT:" + snapdragon + "','old'),"
                    + "(1,'ZOMBIE','ZOMBIE:0|SPECIAL:61|SPECIAL:91','old')");
        }

        for (int restart = 0; restart < 2; restart++) {
            base = availableBase();
            process = startServer(base, directory);
            try {
                awaitReady(base, process);
                assertEquals("OK_DUP", metrics(base, settlement));
                try (var db = java.sql.DriverManager.getConnection(dbUrl); var st = db.createStatement()) {
                    assertSqlRows(st, "SELECT card_category,card_id,event_type FROM match_card_events ORDER BY seq",
                            "PLANT:48:PICK", "PLANT:60:BAN", "PLANT:61:PICK", "SPECIAL:0:PICK", "SPECIAL:1:PICK");
                    assertSqlRows(st, "SELECT card_category,card_id,use_count FROM match_card_usage ORDER BY card_category,card_id",
                            "PLANT:61:5", "SPECIAL:0:2", "SPECIAL:1:3");
                    assertSqlRows(st, "SELECT card_category,card_id,picked,banned,won,updated_at FROM card_stats ORDER BY card_category,card_id",
                            "PLANT:61:5:2:3:2026-11-01", "SPECIAL:0:1:0:0:2026-10-01", "SPECIAL:1:1:0:1:2026-10-01");
                    assertSqlRows(st, "SELECT deck_ids FROM match_decks ORDER BY side", "PLANT:48|PLANT:61", "ZOMBIE:0|SPECIAL:0|SPECIAL:1");
                    assertSqlRows(st, "PRAGMA user_version", "2");
                }
            } catch (Throwable error) {
                throw new AssertionError("Server log:\n" + Files.readString(directory.resolve("server.log")), error);
            } finally {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            }
        }
    }

    private static void assertSqlRows(java.sql.Statement st, String sql, String... expected) throws Exception {
        List<String> actual = new ArrayList<>();
        try (var rows = st.executeQuery(sql)) {
            int columns = rows.getMetaData().getColumnCount();
            while (rows.next()) {
                StringJoiner row = new StringJoiner(":");
                for (int i = 1; i <= columns; i++) row.add(rows.getString(i));
                actual.add(row.toString());
            }
        }
        assertEquals(sql, List.of(expected), actual);
    }

    @Test public void upgradesAnExistingDatabaseWithoutLosingMatchesAndCanRestart() throws Exception {
        verifyLegacySchemaUpgrade(0);
    }

    @Test public void upgradesLegacyCardTablesEvenWithAnAlreadySetSchemaVersion() throws Exception {
        verifyLegacySchemaUpgrade(2);
    }

    private void verifyLegacySchemaUpgrade(int schemaVersion) throws Exception {
        Path directory = Files.createTempDirectory(Path.of("target"), "server-version-upgrade-").toAbsolutePath();
        Files.createDirectories(directory.resolve("data"));
        String dbUrl = "jdbc:sqlite:" + directory.resolve("data/pvz_metrics.db");
        try (java.sql.Connection conn = java.sql.DriverManager.getConnection(dbUrl);
             java.sql.Statement st = conn.createStatement()) {
            st.execute("PRAGMA user_version=" + schemaVersion);
            // The deployed table before version reporting was added.
            st.execute("CREATE TABLE match_results (id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "settle_id TEXT NOT NULL UNIQUE,room_id INTEGER NOT NULL,winner TEXT NOT NULL,"
                    + "duration_text TEXT NOT NULL DEFAULT '00:00',bg TEXT NOT NULL DEFAULT 'UNKNOWN',"
                    + "battle_type TEXT NOT NULL DEFAULT 'UNKNOWN',game_mode TEXT NOT NULL DEFAULT 'NORMAL',"
                    + "extra_packet TEXT NOT NULL DEFAULT 'false',extended_seeds TEXT NOT NULL DEFAULT 'false',"
                    + "ban_mode TEXT NOT NULL DEFAULT 'false',balance_patch TEXT NOT NULL DEFAULT 'false',"
                    + "mower_loss INTEGER NOT NULL DEFAULT 0,target_loss INTEGER NOT NULL DEFAULT 0,"
                    + "sunflower_loss INTEGER NOT NULL DEFAULT 0,grave_loss INTEGER NOT NULL DEFAULT 0,"
                    + "plant_name TEXT NOT NULL DEFAULT '',zombie_name TEXT NOT NULL DEFAULT '',finished_at TEXT NOT NULL)");
            st.execute("INSERT INTO match_results(settle_id,room_id,winner,plant_name,finished_at) "
                    + "VALUES('before-version',1,'PLANT','Historical','2026-10-01T00:00:00Z')");
            st.execute("UPDATE match_results SET bg='DAY' WHERE id=1");
            st.execute("CREATE TABLE match_card_events (id INTEGER PRIMARY KEY AUTOINCREMENT, match_id INTEGER NOT NULL, "
                    + "seq INTEGER NOT NULL, side TEXT NOT NULL, event_type TEXT NOT NULL, seed_type INTEGER NOT NULL, "
                    + "seed_name TEXT NOT NULL DEFAULT 'UnknownSeed', created_at TEXT NOT NULL)");
            st.execute("CREATE INDEX idx_events_match_side_type_seed ON match_card_events(match_id,side,event_type,seed_type)");
            st.execute("CREATE TABLE match_card_usage (id INTEGER PRIMARY KEY AUTOINCREMENT, match_id INTEGER NOT NULL, "
                    + "side TEXT NOT NULL, seed_type INTEGER NOT NULL, seed_name TEXT NOT NULL DEFAULT 'UnknownSeed', "
                    + "use_count INTEGER NOT NULL, created_at TEXT NOT NULL)");
            st.execute("CREATE TABLE card_stats (seed_type INTEGER PRIMARY KEY, picked INTEGER NOT NULL DEFAULT 0, "
                    + "banned INTEGER NOT NULL DEFAULT 0, won INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL)");
            st.execute("CREATE TABLE match_decks (match_id INTEGER NOT NULL, side TEXT NOT NULL, "
                    + "deck_ids TEXT NOT NULL, created_at TEXT NOT NULL, PRIMARY KEY(match_id, side))");
            st.execute("INSERT INTO match_card_events(match_id,seq,side,event_type,seed_type,created_at) VALUES "
                    + "(1,0,'PLANT','PICK',6,'old'),(1,1,'ZOMBIE','PICK',69,'old'),(1,2,'ZOMBIE','BAN',69,'old')");
            st.execute("INSERT INTO match_card_usage(match_id,side,seed_type,use_count,created_at) VALUES "
                    + "(1,'PLANT',6,2,'old'),(1,'ZOMBIE',6,5,'old'),(1,'ZOMBIE',52,3,'old')");
            st.execute("INSERT INTO card_stats VALUES (6,1,0,1,'old'),(69,1,1,0,'old')");
            st.execute("INSERT INTO match_decks VALUES (1,'ZOMBIE','61|62|64|67|69','old'),"
                    + "(1,'PLANT','0,3,4,8,35','old')");
        }
        for (int restart = 0; restart < 2; restart++) {
            int base = availableBase();
            Process process = startServer(base, directory, "--metrics-versions=3233");
            try {
                awaitReady(base, process);
                assertEquals(restart == 0 ? "OK" : "OK_DUP", metrics(base,
                        "SETTLE|after-version|1|ZOMBIE_WIN|100|0,P,K,6;1,Z,K,75;2,Z,K,8192;3,Z,K,8194;4,Z,K,8193;5,Z,K,8198"
                                + "|bg=0&game_mode=NORMAL&netplay_version=3233&zombie_use=8198:7\n"));
                assertEquals("{\"items\":[3233]}", httpGet(base + 4000, "/api/versions"));
                assertTrue(httpGet(base + 4000, "/api/recent-matches").contains("Historical"));
                assertFalse(httpGet(base + 4000, "/api/recent-matches?netplay_version=3233").contains("Historical"));
                String filters = "&extra_packet=false&ban_mode=false&mode=DAY";
                String zombies = httpGet(base + 4000, "/api/card-stats?side=ZOMBIE" + filters);
                assertTrue(zombies, zombies.contains("\"card_category\":\"ZOMBIE\",\"card_id\":6,\"picked\":2,\"banned\":1,\"won\":1"));
                String decks = httpGet(base + 4000, "/api/top-decks?side=ZOMBIE" + filters);
                assertTrue(decks, decks.contains("\"card_keys\":\"ZOMBIE:0|ZOMBIE:1|ZOMBIE:2|ZOMBIE:6|SPECIAL:0\""));
                assertFalse(decks, decks.contains("\"deck_ids\""));
                String plantDecks = httpGet(base + 4000, "/api/top-decks?side=PLANT" + filters);
                assertTrue(plantDecks, plantDecks.contains("\"card_keys\":\"PLANT:0|PLANT:3|PLANT:4|PLANT:8|PLANT:35\""));
                assertTrue(decks, decks.contains("\"plays\":2,\"wins\":1"));
                try (var conn = java.sql.DriverManager.getConnection(dbUrl); var st = conn.createStatement()) {
                    try (var rs = st.executeQuery("SELECT settle_id,netplay_version FROM match_results ORDER BY id")) {
                        assertTrue(rs.next());
                        assertEquals("before-version", rs.getString(1));
                        assertEquals(0, rs.getLong(2));
                        assertTrue(rs.next());
                        assertEquals("after-version", rs.getString(1));
                        assertEquals(3233, rs.getLong(2));
                        assertFalse(rs.next());
                    }
                    try (var rs = st.executeQuery("SELECT picked,banned,won FROM card_stats WHERE card_id=6 ORDER BY card_category")) {
                        for (int[] totals : new int[][]{{2, 0, 1}, {2, 1, 1}}) {
                            assertTrue(rs.next());
                            for (int i = 0; i < totals.length; i++) assertEquals(totals[i], rs.getInt(i + 1));
                        }
                        assertFalse(rs.next());
                    }
                    try (var rs = st.executeQuery("SELECT SUM(use_count) FROM match_card_usage "
                            + "WHERE card_category='ZOMBIE' AND card_id=6")) {
                        assertTrue(rs.next());
                        assertEquals(12, rs.getInt(1));
                    }
                    try (var rs = st.executeQuery("SELECT SUM(use_count) FROM match_card_usage "
                            + "WHERE card_category='ZOMBIE' AND card_id=50")) {
                        assertTrue(rs.next());
                        assertEquals(3, rs.getInt(1));
                    }
                }
            } catch (Throwable error) {
                throw new AssertionError("Server log:\n" + Files.readString(directory.resolve("server.log")), error);
            } finally {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            }
        }
    }

    @Test public void roomNamesAreMaskedInListsJoinResponsesAndLogs() throws Exception {
        for (boolean custom : new boolean[]{false, true}) {
            int base = availableBase();
            Path directory = Files.createTempDirectory(Path.of("target"), "server-room-names-").toAbsolutePath();
            if (custom) {
                Files.createDirectories(directory.resolve("words"));
                Files.writeString(directory.resolve("words/custom.txt"), "\uFEFFtest,坏词\r\n");
            }
            Process process = startServer(base, directory, custom ? new String[]{"--sensitive-words-dir=words"} : new String[0]);
            try {
                awaitReady(base, process);
                try (Socket host = connect(base); Socket viewer = connect(base); Socket otherHost = connect(base)) {
                    String original = custom ? "[VS]Ｔ\nｅST坏词😊" : "[VS] Ｑ\nｑ好友😊";
                    String expected = custom ? "[VS]******😊" : "[VS] ****😊";
                    byte[] create = createRoomCommand(withInvalidByte(original));
                    // Exercise fragmented CREATE packets as well as the usual complete packet.
                    host.getOutputStream().write(create, 0, 5);
                    host.getOutputStream().write(create, 5, create.length - 5);
                    int roomId = ByteBuffer.wrap(frame(host, 0x81)).getInt();
                    viewer.getOutputStream().write(2);
                    ByteBuffer list = ByteBuffer.wrap(frame(viewer, 0x82));
                    assertEquals(1, Byte.toUnsignedInt(list.get()));
                    assertEquals(roomId, list.getInt());
                    list.get(); // flags
                    assertEquals(3215, list.getInt());
                    byte[] roomName = new byte[Byte.toUnsignedInt(list.get())];
                    list.get(roomName);
                    assertEquals(expected, new String(roomName, StandardCharsets.UTF_8));
                    assertFalse(list.hasRemaining());

                    viewer.getOutputStream().write(ByteBuffer.allocate(11).put((byte) 3).putInt(roomId)
                            .putInt(3215).put((byte) 1).put((byte) 'G').array());
                    byte[] joined = frame(viewer, 0x83);
                    assertEquals(1, joined[0]);
                    assertEquals(expected, new String(joined, 10, Byte.toUnsignedInt(joined[9]), StandardCharsets.UTF_8));

                    String normal = "[COOP] 阳光好友😊";
                    otherHost.getOutputStream().write(createRoomCommand(normal.getBytes(StandardCharsets.UTF_8)));
                    frame(otherHost, 0x81);
                    otherHost.getOutputStream().write(2);
                    assertTrue(new String(frame(otherHost, 0x82), StandardCharsets.UTF_8).contains("[COOP] ****😊"));
                }
                String log = new String(Files.readAllBytes(directory.resolve("server.log")), StandardCharsets.UTF_8);
                assertTrue(log, log.contains("[ROOM_NAME_FILTER] loaded"));
                assertFalse(log, log.contains(custom ? "ＴｅST" : "Ｑｑ"));
                assertFalse(log, log.contains(custom ? "Ｔ\nｅ" : "Ｑ\nｑ"));
                assertTrue(log, log.contains(custom ? "[VS]******" : "[VS] **"));
            } finally {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            }
        }
    }

    @Test public void invisibleAndLookalikeNamesAreMaskedOnTheWireWithBothDictionaries() throws Exception {
        for (boolean custom : new boolean[]{false, true}) {
            int base = availableBase();
            Path directory = Files.createTempDirectory(Path.of("target"), "server-name-lookalikes-").toAbsolutePath();
            if (custom) {
                Files.createDirectories(directory.resolve("words"));
                Files.writeString(directory.resolve("words/custom.txt"), "b站找,dick,arse");
            }
            Process process = startServer(base, directory, custom ? new String[]{"--sensitive-words-dir=words"} : new String[0]);
            try {
                awaitReady(base, process);
                try (Socket host = connect(base); Socket guest = connect(base); Socket normalHost = connect(base)) {
                    host.getOutputStream().write(createRoomCommand("[VS]ь\u034F站找".getBytes(StandardCharsets.UTF_8)));
                    int roomId = ByteBuffer.wrap(frame(host, 0x81)).getInt();
                    guest.getOutputStream().write(2);
                    ByteBuffer rooms = ByteBuffer.wrap(frame(guest, 0x82));
                    assertEquals(1, rooms.get());
                    assertEquals(roomId, rooms.getInt());
                    rooms.get();
                    assertEquals(3215, rooms.getInt());
                    byte[] displayed = new byte[Byte.toUnsignedInt(rooms.get())];
                    rooms.get(displayed);
                    assertEquals("[VS]***", new String(displayed, StandardCharsets.UTF_8));
                    byte[] guestName = "Dі\uFE00ck".getBytes(StandardCharsets.UTF_8);
                    guest.getOutputStream().write(ByteBuffer.allocate(10 + guestName.length).put((byte) 3)
                            .putInt(roomId).putInt(3215).put((byte) guestName.length).put(guestName).array());
                    byte[] joined = frame(guest, 0x83);
                    assertEquals(1, joined[0]);
                    assertEquals("[VS]***", new String(joined, 10, Byte.toUnsignedInt(joined[9]), StandardCharsets.UTF_8));
                    ByteBuffer notice = ByteBuffer.wrap(frame(host, 0x84));
                    assertEquals(roomId, notice.getInt());
                    byte[] shownGuest = new byte[Byte.toUnsignedInt(notice.get())];
                    notice.get(shownGuest);
                    assertEquals("****", new String(shownGuest, StandardCharsets.UTF_8));
                    String normal = "[VS]рarseе";
                    normalHost.getOutputStream().write(createRoomCommand(normal.getBytes(StandardCharsets.UTF_8)));
                    frame(normalHost, 0x81);
                    normalHost.getOutputStream().write(2);
                    assertTrue(new String(frame(normalHost, 0x82), StandardCharsets.UTF_8).contains(normal));
                }
            } finally {
                process.destroyForcibly();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            }
        }
    }

    @Test public void longNamesAreTruncatedAndPlayersCanStillCreateJoinSpectateAndPlay() throws Exception {
        int base = availableBase();
        Path directory = Files.createTempDirectory(Path.of("target"), "server-name-limits-").toAbsolutePath();
        Files.createDirectories(directory.resolve("words"));
        Files.writeString(directory.resolve("words/custom.txt"), "坏词,对战资源站,COOP");
        Process process = startServer(base, directory, "--sensitive-words-dir=words");
        try {
            awaitReady(base, process);
            try (Socket host = connect(base); Socket guest = connect(base); Socket spectator = connect(base)) {
                String roomName = "[COOP]*dev1ce**";
                host.getOutputStream().write(createRoomCommand("[COOP]爱dev1ce老霸对战资源站43.226.58.2".getBytes(StandardCharsets.UTF_8)));
                int roomId = ByteBuffer.wrap(frame(host, 0x81)).getInt();
                assertEquals(1001, roomId);
                guest.getOutputStream().write(2);
                ByteBuffer rooms = ByteBuffer.wrap(frame(guest, 0x82));
                assertEquals(1, rooms.get());
                assertEquals(roomId, rooms.getInt());
                rooms.get(); // flags
                assertEquals(3215, rooms.getInt());
                byte[] listedName = new byte[Byte.toUnsignedInt(rooms.get())];
                rooms.get(listedName);
                assertEquals(roomName, new String(listedName, StandardCharsets.UTF_8));
                assertFalse(rooms.hasRemaining());
                host.getOutputStream().write(new byte[]{0x0E, 1}); // Allow spectators.
                frame(host, 0x8E);

                String guestName = "Abcdef1234*";
                guest.getOutputStream().write(joinRoomCommand(3, roomId, withInvalidByte("Abcdef1234坏\n词Extra")));
                byte[] joined = frame(guest, 0x83);
                assertEquals(1, joined[0]);
                assertEquals(roomName, new String(joined, 10, Byte.toUnsignedInt(joined[9]), StandardCharsets.UTF_8));
                byte[] notification = frame(host, 0x84);
                assertEquals(guestName, new String(notification, 5, Byte.toUnsignedInt(notification[4]), StandardCharsets.UTF_8));

                String spectatorName = "****AB12";
                spectator.getOutputStream().write(joinRoomCommand(0x0F, roomId, withInvalidByte("阳坏\u0000词友AB12多余")));
                assertEquals(1, frame(spectator, 0x83)[0]);
                byte[] list = frame(spectator, 0x8F);
                assertEquals(1, list[4]);
                assertEquals(spectatorName, new String(list, 6, Byte.toUnsignedInt(list[5]), StandardCharsets.UTF_8));

                // Parsing must consume the full submitted name so later game commands still work.
                host.getOutputStream().write(5);
                byte[] epoch = frame(host, 0x85);
                assertArrayEquals(epoch, frame(guest, 0x85));
                byte[] ready = ByteBuffer.allocate(5).put((byte) 0x0B).put(epoch).array();
                host.getOutputStream().write(ready);
                guest.getOutputStream().write(ready);
                assertArrayEquals(epoch, frame(host, 0x8B));
                assertArrayEquals(epoch, frame(guest, 0x8B));
                byte[] action = {27, 5, 1, 0, 0};
                guest.getOutputStream().write(action);
                assertArrayEquals(action, rawEvent(host));
                host.getOutputStream().write(action);
                assertArrayEquals(action, rawEvent(guest));
            }
        } catch (Throwable error) {
            throw new AssertionError("Server log:\n" + Files.readString(directory.resolve("server.log")), error);
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }
    }

    @Test public void createFloodIsLoggedButGuestsCanStillJoinAndPlay() throws Exception {
        int base = availableBase();
        Path directory = Files.createTempDirectory(Path.of("target"), "server-create-limit-").toAbsolutePath();
        Process process = startServer(base, directory);
        try {
            awaitReady(base, process);
            try (Socket host = connect(base); Socket second = connect(base);
                 Socket third = connect(base); Socket limited = connect(base)) {
                host.getOutputStream().write(createRoomCommand("first".getBytes(StandardCharsets.UTF_8)));
                int roomId = ByteBuffer.wrap(frame(host, 0x81)).getInt();
                second.getOutputStream().write(createRoomCommand("second".getBytes(StandardCharsets.UTF_8)));
                frame(second, 0x81);
                third.getOutputStream().write(createRoomCommand("third".getBytes(StandardCharsets.UTF_8)));
                frame(third, 0x81);
                limited.getOutputStream().write(createRoomCommand("fourth".getBytes(StandardCharsets.UTF_8)));
                frame(limited, 0xFF);
                limited.getOutputStream().write(joinRoomCommand(3, roomId, "guest".getBytes(StandardCharsets.UTF_8)));
                assertEquals(1, frame(limited, 0x83)[0]);
                frame(host, 0x84);
                host.getOutputStream().write(5);
                byte[] epoch = frame(host, 0x85);
                assertArrayEquals(epoch, frame(limited, 0x85));
                byte[] ready = ByteBuffer.allocate(5).put((byte) 0x0B).put(epoch).array();
                host.getOutputStream().write(ready);
                limited.getOutputStream().write(ready);
                frame(host, 0x8B);
                frame(limited, 0x8B);
                byte[] action = {27, 5, 1, 0, 0};
                limited.getOutputStream().write(action);
                assertArrayEquals(action, rawEvent(host));
            }
            String log = Files.readString(directory.resolve("server.log"));
            assertTrue(log, log.contains("ip=127.0.0.1 version=3215"));
            assertTrue(log, log.contains("[ABUSE_REJECT] time="));
            assertTrue(log, log.contains("ip=127.0.0.1 shard=0 reason=CREATES_10S"));
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }
    }

    private static byte[] withInvalidByte(String name) {
        byte[] text = name.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(text.length + 1).put((byte) 0xff).put(text).array();
    }

    @Test public void rotatingSourceIpsCannotKeepDuplicateEmptyRoomsInLobby() throws Exception {
        int base = availableBase();
        Path directory = Files.createTempDirectory(Path.of("target"), "server-name-burst-").toAbsolutePath();
        Process process = startServer(base, directory);
        List<Socket> hosts = new ArrayList<>();
        try {
            awaitReady(base, process);
            List<Integer> ids = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                Socket socket = new Socket();
                hosts.add(socket);
                socket.bind(new InetSocketAddress("127.0.0." + (i + 2), 0));
                socket.connect(new InetSocketAddress("127.0.0.1", base), 2000);
                socket.setSoTimeout(5000);
                if (i < 4) {
                    socket.getOutputStream().write(createRoomCommand("repeat-ad".getBytes(StandardCharsets.UTF_8)));
                    ids.add(ByteBuffer.wrap(frame(socket, 0x81)).getInt());
                }
            }
            try (Socket guest = connect(base)) {
                guest.getOutputStream().write(joinRoomCommand(3, ids.get(1), "guest".getBytes(StandardCharsets.UTF_8)));
                assertEquals(1, frame(guest, 0x83)[0]);
                frame(hosts.get(1), 0x84);
                Socket attacker = hosts.get(4);
                attacker.getOutputStream().write(createRoomCommand("repeat-ad".getBytes(StandardCharsets.UTF_8)));
                frame(attacker, 0xFF);
                assertEquals(0, frame(hosts.get(2), 0x86).length);
                assertEquals(0, frame(hosts.get(3), 0x86).length);
                attacker.getOutputStream().write(2);
                byte[] listed = frame(attacker, 0x82);
                // A full room with spectating disabled is intentionally hidden by the lobby.
                assertEquals(1, listed[0]);
                assertEquals(ids.get(0).intValue(), ByteBuffer.wrap(listed, 1, 4).getInt());
                hosts.get(2).getOutputStream().write(createRoomCommand("repeat-ad".getBytes(StandardCharsets.UTF_8)));
                frame(hosts.get(2), 0xFF);
                hosts.get(2).getOutputStream().write(createRoomCommand("normal".getBytes(StandardCharsets.UTF_8)));
                frame(hosts.get(2), 0x81);
                // The room that had a guest remains playable after cleanup.
                hosts.get(1).getOutputStream().write(5);
                byte[] epoch = frame(hosts.get(1), 0x85);
                assertArrayEquals(epoch, frame(guest, 0x85));
            }
            String log = Files.readString(directory.resolve("server.log"));
            assertTrue(log, log.contains("reason=NAME_BURST"));
            assertTrue(log, log.contains("name=[repeat-ad] nameCooldownMs="));
            assertTrue(log, log.contains("[ROOM_SPAM_CLEAN]"));
        } finally {
            for (Socket host : hosts) host.close();
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        }
    }

    private static byte[] joinRoomCommand(int command, int roomId, byte[] name) {
        return ByteBuffer.allocate(10 + name.length).put((byte) command).putInt(roomId)
                .putInt(3215).put((byte) name.length).put(name).array();
    }

    @Test public void missingConfiguredDictionaryPreventsServerStartup() throws Exception {
        Path directory = Files.createTempDirectory(Path.of("target"), "server-missing-words-").toAbsolutePath();
        Process process = startServer(availableBase(), directory, "--sensitive-words-dir=missing");
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertNotEquals(0, process.exitValue());
            assertFalse(Files.readString(directory.resolve("server.log")).contains("NIO Game Server Started"));
        } finally {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        }
    }

    private static byte[] createRoomCommand(byte[] name) {
        return ByteBuffer.allocate(6 + name.length).put((byte) 1).put((byte) name.length).put(name).putInt(3215).array();
    }

    private Process startServer(int base, Path directory, String... options) throws IOException {
        String java = new File(System.getProperty("java.home"), "bin/java").getPath();
        String classpath = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .map(p -> new File(p).getAbsolutePath()).reduce((a, b) -> a + File.pathSeparator + b).orElseThrow();
        List<String> command = new ArrayList<>(List.of(java, "-Xmx64m", "-XX:+ExitOnOutOfMemoryError",
                "-cp", classpath, ServerApp.class.getName(), "--base=" + base, "--shards=1", "--dashboard=true"));
        command.addAll(Arrays.asList(options));
        return new ProcessBuilder(command)
                .directory(directory.toFile()).redirectErrorStream(true).redirectOutput(directory.resolve("server.log").toFile()).start();
    }

    private void rejectControlFlood(int base) throws Exception {
        try (Socket host = connect(base); Socket guest = connect(base)) {
            host.getOutputStream().write(ByteBuffer.allocate(7).put((byte) 1).put((byte) 1)
                    .put((byte) 'F').putInt(3154).array());
            int room = ByteBuffer.wrap(frame(host, 0x81)).getInt();
            guest.getOutputStream().write(ByteBuffer.allocate(11).put((byte) 3).putInt(room)
                    .putInt(3154).put((byte) 1).put((byte) 'G').array());
            assertEquals(1, frame(guest, 0x83)[0]);
            host.getOutputStream().write(5);
            frame(host, 0x85);
            frame(guest, 0x85);
            // Reproduce the observed invalid P2P_OK stream while waiting for relay readiness.
            byte[] flood = new byte[4096];
            Arrays.fill(flood, (byte) 0x09);
            host.getOutputStream().write(flood);
            try {
                assertEquals(-1, host.getInputStream().read());
            } catch (SocketException expectedReset) {
                // Closing with unread input may reset instead of sending EOF.
            }
            query(base);
        }
    }

    private void verifyExtendedCardStatistics(int base) throws Exception {
        // Bundled game strings provide localized names without external files.
        String names = httpGet(base + 4000, "/api/seed-names");
        assertTrue(names.contains("\"card_category\":\"PLANT\",\"card_id\":57,\"en\":\"ENDURIAN\",\"zh\":\"榴莲\""));
        assertTrue(names.contains("\"card_category\":\"ZOMBIE\",\"card_id\":50,\"en\":\"CROSSING_GUARD_ZOMBIE\",\"zh\":\"交通协管僵尸\""));
        assertTrue(names.contains("\"card_category\":\"ZOMBIE\",\"card_id\":54,\"en\":\"PIGEON_FEEDER_ZOMBIE\",\"zh\":\"喂鸽僵尸\""));
        assertTrue(names.contains("\"card_category\":\"PLANT\",\"card_id\":59,\"en\":\"LIGHTNING_REED\",\"zh\":\"闪电芦苇\""));
        assertTrue(names.contains("\"card_category\":\"PLANT\",\"card_id\":60,\"en\":\"CHILI_BEAN\",\"zh\":\"巴豆\","
                + "\"image_url\":\"/assets/cards/SEED_PACKET_PLANT_60.PNG\""));
        assertTrue(names.contains("\"card_category\":\"PLANT\",\"card_id\":61,\"en\":\"SNAPDRAGON\",\"zh\":\"火龙草\""));
        assertTrue(names.contains("\"card_category\":\"SPECIAL\",\"card_id\":0,\"en\":\"ZOMBIE_GRAVESTONE\""));
        assertTrue(names.contains("\"card_category\":\"SPECIAL\",\"card_id\":1,\"en\":\"ZOMBIE_MOUND\""));
        assertTrue(names.contains("\"card_category\":\"PLANT\",\"card_id\":48,\"en\":\"ICEBERG_LETTUCE\",\"zh\":\"冰冻生菜\","
                + "\"image_url\":\"/assets/cards/SEED_PACKET_PLANT_48.PNG\""));
        assertFalse(names.contains("\"seed_type\""));

        // Use deliberately reversed side labels to verify classification by the game's card IDs.
        String events = "0,Z,K,209;1,Z,K,210;2,Z,K,1;3,Z,K,211;4,Z,K,0;"
                + "5,P,K,102;6,P,K,103;7,P,K,104;8,P,K,62;9,P,K,106";
        String meta = "bg=0&addon_ep=0&addon_bp=1&addon_ban=0&plant_use=209:3,210:2&zombie_use=102:3,103:2"
                + "&netplay_version=3229";
        assertEquals("OK", metrics(base, "SETTLE|extended-cards|2|PLANT_WIN|100|" + events + "|" + meta + "\n"));
        String filters = "&extra_packet=false&ban_mode=false&mode=DAY";
        String plants = httpGet(base + 4000, "/api/card-stats?side=PLANT" + filters);
        String zombies = httpGet(base + 4000, "/api/card-stats?side=ZOMBIE" + filters);
        assertTrue(plants.contains("\"seed_en\":\"RED_STINGER\""));
        assertTrue(plants.contains("\"seed_en\":\"LIGHTNING_REED\""));
        assertFalse(plants.contains("\"card_category\":\"ZOMBIE\""));
        assertTrue(zombies.contains("\"seed_en\":\"SCIENTIST_ZOMBIE\""));
        assertTrue(zombies.contains("\"seed_en\":\"GRAVEDIGGER_ZOMBIE\""));
        assertTrue(zombies.contains("\"seed_en\":\"PIGEON_FEEDER_ZOMBIE\""));
        assertFalse(zombies.contains("\"card_category\":\"PLANT\""));
        String decks = httpGet(base + 4000, "/api/top-decks?side=PLANT" + filters);
        assertTrue(decks.contains("\"core_en\":\"ENDURIANRED_STINGER\""));
    }

    private void verifyModeSettlements(int base, Path directory) throws Exception {
        String events = "0,P,K,0;1,P,K,2;2,P,K,3;3,P,K,4;4,P,K,5";
        for (String mode : new String[]{"NORMAL", "SHUFFLE", "CLASSIC"}) {
            String winner = "CLASSIC".equals(mode) ? "ZOMBIE_WIN" : "PLANT_WIN";
            String usage = switch (mode) {
                case "NORMAL" -> "0:20,2:10";
                case "CLASSIC" -> "3:40,4:30";
                default -> "5:60,2:50";
            };
            assertEquals("OK", metrics(base, "SETTLE|mode-" + mode + "|3|" + winner + "|100|" + events
                    + "|bg=1&battle=10&game_mode=" + mode + "&addon_ep=0&addon_ban=0&plant_use=" + usage
                    + "&plant_name=player-" + mode + "&netplay_version=3229\n"));
        }
        assertEquals("ERR", metrics(base, "SETTLE|invalid-mode|3|PLANT_WIN|100||game_mode=INVALID&netplay_version=3229\n"));
        try (java.sql.Connection conn = java.sql.DriverManager.getConnection(
                "jdbc:sqlite:" + directory.resolve("data/pvz_metrics.db"));
             java.sql.Statement st = conn.createStatement();
             java.sql.ResultSet rs = st.executeQuery(
                     "SELECT game_mode, extended_seeds, balance_patch FROM match_results WHERE settle_id LIKE 'mode-%'")) {
            int count = 0;
            while (rs.next()) {
                boolean classic = "CLASSIC".equals(rs.getString("game_mode"));
                assertEquals(Boolean.toString(!classic), rs.getString("extended_seeds"));
                assertEquals(Boolean.toString(!classic), rs.getString("balance_patch"));
                count++;
            }
            assertEquals(3, count);
        }
        // An old balance-off match remains NORMAL; it must not be inferred to be CLASSIC.
        assertEquals("OK", metrics(base, "SETTLE|legacy-switches|3|PLANT_WIN|100|" + events
                + "|bg=1&addon_es=0&addon_bp=0&addon_ep=0&addon_ban=0&plant_use=0:1,2:1&netplay_version=3229\n"));
        // These must stay outside the selected map / ban / extra-slot scope.
        for (String variant : new String[]{"bg=0&addon_ep=0&addon_ban=0",
                "bg=1&addon_ep=0&addon_ban=1", "bg=1&addon_ep=1&addon_ban=0"}) {
            assertEquals("OK", metrics(base, "SETTLE|other-" + variant + "|3|ZOMBIE_WIN|100|"
                    + events + ";5,P,K,6|game_mode=NORMAL&" + variant + "&plant_use=3:500,4:400&netplay_version=3229\n"));
        }
        String filters = "?side=PLANT&extra_packet=false&ban_mode=false&mode=NIGHT";
        String cards = httpGet(base + 4000, "/api/card-stats" + filters);
        assertTrue(cards, cards.contains("\"card_id\":5,\"picked\":2,\"banned\":0,\"won\":2"));
        assertTrue(cards, cards.contains("\"pick_rate\":1.000000"));
        String decks = httpGet(base + 4000, "/api/top-decks" + filters);
        assertTrue(decks, decks.contains("\"total_plays\":2"));
        assertTrue(decks, decks.contains("\"plays\":2,\"wins\":2"));
        assertTrue(decks, decks.contains("\"core_en\":\"" + SeedTypeNames.nameOf(0) + SeedTypeNames.nameOf(2) + "\""));
        assertTrue(httpGet(base + 4000, "/api/card-stats" + filters.replace("side=PLANT", "side=ZOMBIE")).contains("\"items\":[]"));
        // Removed switches and unsupported mode parameters cannot alter the fixed NORMAL scope.
        for (String endpoint : new String[]{"/api/card-stats", "/api/top-decks"}) {
            String expected = httpGet(base + 4000, endpoint + filters);
            for (String ignored : new String[]{"balance_patch=true", "balance_patch=false",
                    "game_mode=SHUFFLE", "game_mode=CLASSIC"}) {
                assertEquals(expected, httpGet(base + 4000, endpoint + filters + "&" + ignored));
            }
        }
        // A database with only shuffle data for this map must yield no dashboard statistics.
        assertEquals("OK", metrics(base, "SETTLE|shuffle-no-picks|3|PLANT_WIN|100||"
                + "game_mode=SHUFFLE&bg=4&plant_use=0:2&addon_ep=0&addon_ban=0&netplay_version=3229\n"));
        String empty = "?mode=ROOF&extra_packet=false&ban_mode=false";
        assertEquals("{\"items\":[]}", httpGet(base + 4000, "/api/card-stats" + empty));
        assertEquals("{\"items\":[],\"total_plays\":0}", httpGet(base + 4000, "/api/top-decks" + empty));
        String recent = httpGet(base + 4000, "/api/recent-matches");
        assertTrue(recent, recent.contains("player-NORMAL"));
        assertFalse(recent, recent.contains("player-SHUFFLE"));
        assertFalse(recent, recent.contains("player-CLASSIC"));

        String html = httpGet(base + 4000, "/");
        assertTrue(html.contains("对战资料站"));
        assertTrue(html.contains("data-server-path=\"/data/\""));
        assertTrue(html.contains("data-server-path=\"/almanac/\""));
        String dashboard = httpGet(base + 4000, "/data/");
        assertTrue(dashboard.contains("id=\"extraSel\""));
        assertTrue(dashboard.contains("id=\"banSel\""));
        assertTrue(dashboard.contains("id=\"modeSel\""));
        assertTrue(dashboard.contains("id=\"deckTitle\""));
        assertTrue(html.contains("class=\"destination atlas-destination\""));
        assertFalse(html.contains("gameModeSel"));
        assertFalse(html.contains("game_mode"));
        assertFalse(html.contains("bpSel"));
        assertFalse(html.contains("balance_patch"));
        assertTrue(httpGet(base + 4000, "/site/data.js").contains("function renderDecks"));
        assertTrue(httpGet(base + 4000, "/site/ui/data-scene.webp").length() > 0);
        assertTrue(httpGet(base + 4000, "/assets/site/ui/data-scene.webp").length() > 0);
        assertHttpStatus(base + 4000, "/assets/cards/SEED_PACKET_PLANT_0.PNG", 200);
        assertHttpStatus(base + 4000, "/assets/cards/SEED_PACKET_ZOMBIE_54.PNG", 200);
        assertHttpStatus(base + 4000, "/assets/cards/SEED_PACKET_PLANT_59.PNG", 200);
        assertHttpStatus(base + 4000, "/assets/cards/SEED_PACKET_PLANT_60.PNG", 200);
        assertHttpStatus(base + 4000, "/assets/cards/SEED_PACKET_MOUND_LEVEL_0.PNG", 200);
        assertHttpStatus(base + 4000, "/assets/cards/%2e%2e%2fsite%2fdata.js", 404);
        String almanac = httpGet(base + 4000, "/almanac/");
        assertTrue(almanac.contains("<title>植物图鉴 · PvZ TV</title>"));
        assertTrue(almanac.contains("V3227"));
        assertTrue(almanac.contains("hostname.endsWith(\"github.io\")"));
        Files.writeString(directory.resolve("dashboard.html"), dashboard);
    }

    private void verifyVersionStatistics(int base, Path directory) throws Exception {
        assertEquals("{\"items\":[3229]}", httpGet(base + 4000, "/api/versions"));
        String events = "0,P,K,0;1,P,K,2;2,P,K,3;3,P,K,4;4,P,K,5";
        String meta = "bg=2&game_mode=NORMAL&addon_ep=0&addon_ban=0&netplay_version=3229";
        assertEquals("OK", metrics(base, "SETTLE|v-legacy|5|ZOMBIE_WIN|100|" + events
                + "|" + meta + "&plant_name=ver-unknown\n"));
        for (int version : new int[]{9, 10, 3212}) {
            String winner = version == 10 ? "ZOMBIE_WIN" : "PLANT_WIN";
            String usage = version == 10 ? "3:200,4:100" : "0:20,2:10";
            assertEquals("OK", metrics(base, "SETTLE|v-" + version + "|5|" + winner + "|100|" + events
                    + "|" + meta + "&plant_name=ver-" + version + "&plant_use=" + usage + "\n"));
        }
        assertEquals("OK", metrics(base, "SETTLE|v-duplicate-version|5|ZOMBIE_WIN|100|" + events
                + "|" + meta + "&plant_name=ver-3212-second&plant_use=0:20,2:10\n"));
        // Higher versions reported only by excluded modes must not displace visible versions.
        for (String mode : new String[]{"CLASSIC", "SHUFFLE"}) {
            assertEquals("OK", metrics(base, "SETTLE|v-" + mode + "|5|ZOMBIE_WIN|100|" + events
                    + "|" + meta.replace("NORMAL", mode) + "&plant_name=ver-hidden&plant_use=3:900,4:800\n"));
        }
        // Model historical rows without weakening the live settlement allowlist.
        try (var database = java.sql.DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("data/pvz_metrics.db"));
             var update = database.prepareStatement("UPDATE match_results SET netplay_version=? WHERE settle_id=?")) {
            Map<String, Integer> historical = Map.of("v-legacy", 0, "v-9", 9, "v-10", 10,
                    "v-3212", 3212, "v-duplicate-version", 3212, "v-CLASSIC", 4000, "v-SHUFFLE", 4000);
            for (var row : historical.entrySet()) {
                update.setInt(1, row.getValue());
                update.setString(2, row.getKey());
                assertEquals(1, update.executeUpdate());
            }
        }
        assertEquals("{\"items\":[3229,3212]}", httpGet(base + 4000, "/api/versions"));
        String filters = "?side=PLANT&extra_packet=false&ban_mode=false&mode=POOL";
        String allCards = httpGet(base + 4000, "/api/card-stats" + filters);
        assertTrue(allCards, allCards.contains("\"card_id\":5,\"picked\":5,\"banned\":0,\"won\":2"));
        String allDecks = httpGet(base + 4000, "/api/top-decks" + filters);
        assertTrue(allDecks, allDecks.contains("\"total_plays\":5"));
        assertTrue(allDecks, allDecks.contains("\"plays\":5,\"wins\":2"));
        for (String endpoint : new String[]{"/api/top-decks", "/api/card-stats", "/api/recent-matches"}) {
            assertEquals(httpGet(base + 4000, endpoint + filters),
                    httpGet(base + 4000, endpoint + filters + "&netplay_version=all"));
            for (String invalid : new String[]{"0", "-1", "4294967296", "abc", ""}) {
                assertHttpStatus(base + 4000, endpoint + filters + "&netplay_version=" + invalid, 400);
            }
        }
        for (int version : new int[]{9, 10, 3212}) {
            String selected = filters + "&netplay_version=" + version;
            int plays = version == 3212 ? 2 : 1;
            int wins = version == 10 ? 0 : 1;
            String cards = httpGet(base + 4000, "/api/card-stats" + selected);
            assertTrue(cards, cards.contains("\"card_id\":5,\"picked\":" + plays + ",\"banned\":0,\"won\":" + wins));
            assertTrue(cards, cards.contains("\"pick_rate\":1.000000"));
            String decks = httpGet(base + 4000, "/api/top-decks" + selected);
            assertTrue(decks, decks.contains("\"total_plays\":" + plays));
            String core = version == 10 ? SeedTypeNames.nameOf(3) + SeedTypeNames.nameOf(4)
                    : SeedTypeNames.nameOf(0) + SeedTypeNames.nameOf(2);
            assertTrue(decks, decks.contains("\"core_en\":\"" + core + "\""));
            String recent = httpGet(base + 4000, "/api/recent-matches?netplay_version=" + version);
            assertTrue(recent, recent.contains("ver-" + version));
            assertFalse(recent, recent.contains("ver-unknown"));
            assertFalse(recent, recent.contains("ver-hidden"));
            for (int other : new int[]{9, 10, 3212}) {
                if (other != version) assertFalse(recent, recent.contains("ver-" + other));
            }
        }
        assertTrue(httpGet(base + 4000, "/api/recent-matches").contains("ver-unknown"));
        assertEquals("{\"items\":[]}", httpGet(base + 4000, "/api/card-stats" + filters + "&netplay_version=999"));
        assertEquals("{\"items\":[],\"total_plays\":0}", httpGet(base + 4000, "/api/top-decks" + filters + "&netplay_version=999"));
        assertEquals("{\"items\":[]}", httpGet(base + 4000, "/api/recent-matches?netplay_version=999"));
        for (String changed : new String[]{filters.replace("POOL", "ROOF"),
                filters.replace("ban_mode=false", "ban_mode=true"), filters.replace("extra_packet=false", "extra_packet=true")}) {
            assertEquals("{\"items\":[]}", httpGet(base + 4000, "/api/card-stats" + changed + "&netplay_version=3212"));
        }
        assertEquals("ERR", metrics(base, "SETTLE|v-invalid|5|PLANT_WIN|100||netplay_version=4294967296\n"));
        assertEquals("OK", metrics(base, "SETTLE|v-new|5|PLANT_WIN|100||game_mode=NORMAL&netplay_version=3229\n"));
        assertEquals("{\"items\":[3229,3212]}", httpGet(base + 4000, "/api/versions"));
        String dashboard = httpGet(base + 4000, "/data/");
        assertTrue(dashboard.contains("id=\"versionSel\""));
        assertTrue(dashboard.contains("value=\"all\""));
        assertTrue(dashboard.contains("/site/data.js"));
        String script = httpGet(base + 4000, "/site/data.js");
        assertTrue(script.contains("/api/versions"));
        assertTrue(script.contains("netplay_version"));
    }

    private void relayRoundTrip(int base) throws Exception {
        try (Socket host = connect(base); Socket guest = connect(base)) {
            host.getOutputStream().write(ByteBuffer.allocate(7).put((byte) 1).put((byte) 1)
                    .put((byte) 'H').putInt(3154).array());
            int room = ByteBuffer.wrap(frame(host, 0x81)).getInt();
            guest.getOutputStream().write(ByteBuffer.allocate(11).put((byte) 3).putInt(room)
                    .putInt(3154).put((byte) 1).put((byte) 'G').array());
            assertEquals(1, frame(guest, 0x83)[0]);
            host.getOutputStream().write(5);
            byte[] epoch = frame(host, 0x85);
            assertArrayEquals(epoch, frame(guest, 0x85));
            byte[] ready = ByteBuffer.allocate(5).put((byte) 0x0B).put(epoch).array();
            host.getOutputStream().write(ready);
            guest.getOutputStream().write(ready);
            assertArrayEquals(epoch, frame(host, 0x8B));
            assertArrayEquals(epoch, frame(guest, 0x8B));
            byte[] payload = new byte[8192];
            new Random(1234).nextBytes(payload);
            host.getOutputStream().write(payload);
            assertArrayEquals(payload, guest.getInputStream().readNBytes(payload.length));
            guest.getOutputStream().write(payload);
            assertArrayEquals(payload, host.getInputStream().readNBytes(payload.length));
        }
    }

    private byte[] rawEvent(Socket socket) throws IOException {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        int type = in.readUnsignedByte(), size = in.readUnsignedByte();
        if (size < 2) throw new IOException("Invalid event size");
        byte[] data = new byte[size]; data[0] = (byte) type; data[1] = (byte) size;
        in.readFully(data, 2, size - 2); return data;
    }

    private void reconnectRoundTrip(int base) throws Exception {
        byte[] identity = ByteBuffer.allocate(16).putLong(0xba1a2c90c0774a84L).putLong(0x88096e23c5834265L).array();
        try (Socket host = connect(base); Socket guest = connect(base); Socket rejoined = connect(base)) {
            host.getOutputStream().write(ByteBuffer.allocate(23).put((byte) 1).put((byte) 1)
                    .put((byte) 'H').putInt(RelayReconnect.PLAYER_ID_VERSION).put(new byte[16]).array());
            int room = ByteBuffer.wrap(frame(host, 0x81)).getInt();
            guest.getOutputStream().write(ByteBuffer.allocate(27).put((byte) 3).putInt(room)
                    .putInt(RelayReconnect.PLAYER_ID_VERSION).put((byte) 1).put((byte) 'G').put(identity).array());
            assertEquals(1, frame(guest, 0x83)[0]);
            host.getOutputStream().write(5);
            byte[] relayEpoch = frame(host, 0x85); frame(guest, 0x85);
            byte[] ready = ByteBuffer.allocate(5).put((byte) 0x0B).put(relayEpoch).array();
            host.getOutputStream().write(ready); guest.getOutputStream().write(ready);
            frame(host, 0x8B); frame(guest, 0x8B);
            guest.close();
            byte[] lost = rawEvent(host);
            assertEquals(RelayReconnect.CONTROL, lost[0] & 255);
            int epoch = RelayReconnect.intAt(lost, 4), transfer = RelayReconnect.intAt(lost, 8);
            host.getOutputStream().write(RelayReconnect.control(RelayReconnect.FROZEN, 0, epoch, transfer, 1));
            byte[] waiting = rawEvent(host);
            assertEquals(RelayReconnect.WAITING, waiting[3]);
            rejoined.getOutputStream().write(ByteBuffer.allocate(25).put((byte) 0x12).putInt(room)
                    .putInt(RelayReconnect.PLAYER_ID_VERSION).put(identity).array());
            byte[] paired = frame(rejoined, 0x91); assertEquals(0, paired[0]);
            transfer = RelayReconnect.intAt(paired, 9);
            assertEquals(RelayReconnect.ATTACHING, rawEvent(host)[3]);
            rejoined.getOutputStream().write(ByteBuffer.allocate(9).put((byte) 0x13).putInt(epoch).putInt(transfer).array());
            frame(rejoined, 0x92); assertEquals(RelayReconnect.SYNC, rawEvent(host)[2]);
            byte[] data = {1,2,3,4}; int hash = 0x811c9dc5; for (byte b : data) hash = (hash ^ (b & 255)) * 16777619;
            byte[] begin = ByteBuffer.allocate(26).put((byte) RelayReconnect.BEGIN).put((byte) 26).putInt(epoch).putInt(transfer)
                    .putShort((short) 1).putShort((short) 76).putInt(4).putInt(hash).putInt(99).array();
            byte[] chunk = ByteBuffer.allocate(20).put((byte) RelayReconnect.CHUNK).put((byte) 20).putInt(epoch).putInt(transfer)
                    .putInt(0).putShort((short) 4).put(data).array();
            byte[] end = ByteBuffer.allocate(10).put((byte) RelayReconnect.END).put((byte) 10).putInt(epoch).putInt(transfer).array();
            for (byte[] event : new byte[][]{begin, chunk, end}) {
                host.getOutputStream().write(event); assertArrayEquals(event, rawEvent(rejoined));
            }
            rejoined.getOutputStream().write(RelayReconnect.control(RelayReconnect.LOADED, 0, epoch, transfer, 1));
            assertEquals(RelayReconnect.LOADED, rawEvent(host)[2]);
            host.getOutputStream().write(RelayReconnect.control(RelayReconnect.COMMIT, 0, epoch, transfer, 0));
            assertEquals(RelayReconnect.RESUME, rawEvent(host)[2]); assertEquals(RelayReconnect.RESUME, rawEvent(rejoined)[2]);
            byte[] action = {27,5,1,0,0}; rejoined.getOutputStream().write(action); assertArrayEquals(action, rawEvent(host));
            host.getOutputStream().write(action); assertArrayEquals(action, rawEvent(rejoined));
        }
    }

    private byte[] frame(Socket socket, int expectedType) throws IOException {
        DataInputStream input = new DataInputStream(socket.getInputStream());
        for (int i = 0; i < 30; i++) {
            int type = input.readUnsignedByte();
            byte[] payload = new byte[input.readUnsignedShort()];
            input.readFully(payload);
            if (type == expectedType) return payload;
            if (type == 0xff) throw new IOException("Game returned error " + Arrays.toString(payload));
        }
        throw new IOException("Expected frame " + expectedType);
    }

    private Socket connect(int port) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 1000);
            socket.setSoTimeout(5000);
            return socket;
        } catch (IOException e) { socket.close(); throw e; }
    }

    private void query(int port) throws IOException {
        try (Socket socket = connect(port)) {
            socket.getOutputStream().write(2);
            frame(socket, 0x82);
        }
    }

    private String metrics(int base, String text) throws IOException {
        try (Socket socket = connect(base + 3000)) {
            socket.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8)).readLine();
        }
    }

    private String httpGet(int port, String path) throws IOException {
        return httpGet(port, path, null);
    }

    private String httpGet(int port, String path, String lastEventId) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        if (lastEventId != null) connection.setRequestProperty("Last-Event-ID", lastEventId);
        connection.setConnectTimeout(1000);
        connection.setReadTimeout(5000);
        try (InputStream input = connection.getInputStream()) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } finally { connection.disconnect(); }
    }

    private void assertHttpStatus(int port, String path, int status) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        connection.setConnectTimeout(1000);
        connection.setReadTimeout(5000);
        try {
            assertEquals(status, connection.getResponseCode());
        } finally { connection.disconnect(); }
    }

    private void awaitReady(int base, Process process) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (process.isAlive() && System.nanoTime() < deadline) {
            try { query(base); return; }
            catch (IOException e) { Thread.sleep(100); }
        }
        fail("Server did not become ready");
    }

    private int availableBase() throws IOException {
        for (int attempt = 0; attempt < 50; attempt++) {
            int base = 20000 + new Random().nextInt(20000);
            List<ServerSocket> sockets = new ArrayList<>();
            try {
                for (int offset : new int[]{0, 1000, 1004, 3000, 4000}) sockets.add(new ServerSocket(base + offset));
                return base;
            } catch (IOException unavailable) {
                // Try another complete port set.
            } finally {
                for (ServerSocket socket : sockets) socket.close();
            }
        }
        throw new IOException("No available port set for integration test");
    }
}
