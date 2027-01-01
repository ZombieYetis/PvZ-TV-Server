package org.marshive;

import java.io.*;
import java.net.*;
import java.nio.channels.Selector;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.marshive.RelayReconnect.*;

/** One game process per room. Only the selector thread touches rooms and players. */
final class HostedMatch {
    static final int VERSION = 3239;
    private static final String ENGINE = System.getenv("PVZ_MATCH_ENGINE");
    private static final String ASSETS = System.getenv("PVZ_MATCH_ASSETS");
    private static final Semaphore slots = new Semaphore(Math.max(0, Integer.getInteger("pvz.match.limit", 4)));
    private static final Semaphore startupSlots = new Semaphore(Math.max(1, Integer.getInteger("pvz.match.startup.limit", 2)));
    private static final Deque<HostedMatch> waiting = new ArrayDeque<>();
    private static final int QUEUE_TIMEOUT_MS = 20_000;
    private static final int STARTUP_TIMEOUT_MS = 45_000;
    private static final int HANDSHAKE_TIMEOUT_MS = 20_000;
    private static final Set<HostedMatch> active = new HashSet<>();
    private final String id = "hosted-" + UUID.randomUUID();
    private final Room room;
    private final Selector selector;
    private final String guestName;
    private final ClientHandler[] players;
    private final UUID[] disconnectedIds = new UUID[2];
    private int syncingSeat = -1;
    private ClientHandler queuedPlayer;
    private boolean forfeiting;
    private long reconnectUntil;
    private boolean playing;
    private boolean resultSent;
    private final BlockingQueue<byte[]> inputs = new ArrayBlockingQueue<>(1024);
    private final BlockingQueue<byte[]> outputs = new ArrayBlockingQueue<>(4096);
    private volatile boolean ready, closed;
    private volatile String failure;
    private volatile Process process;
    private volatile Socket connection;
    private volatile ServerSocket listener;
    private boolean announced;
    private final long queuedAt = System.currentTimeMillis();
    private long deadline = queuedAt + QUEUE_TIMEOUT_MS;

    static boolean enabled() {
        return ENGINE != null && !ENGINE.isBlank() && ASSETS != null && !ASSETS.isBlank();
    }

    static boolean start(Room room, Selector selector, String guestName) {
        if (!enabled() || !slots.tryAcquire()) {
            return false;
        }
        HostedMatch match = new HostedMatch(room, selector, guestName);
        room.match = match;
        active.add(match);
        waiting.addLast(match);
        return true;
    }

    private HostedMatch(Room room, Selector selector, String guestName) {
        this.room = room;
        this.selector = selector;
        this.guestName = guestName;
        players = new ClientHandler[]{room.getHost(), room.getGuest()};
    }

    private void background(Runnable task) {
        Thread t = new Thread(task, id);
        t.setDaemon(true);
        t.start();
    }

    private void fail(Exception e) {
        failure = e.toString();
        selector.wakeup();
    }

    private void run() {
        Path directory = null;
        boolean starting = true;
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            listener = server;
            if (closed) {
                return;
            }
            directory = Files.createTempDirectory("pvz-match-");
            String token = UUID.randomUUID().toString();
            ProcessBuilder builder = new ProcessBuilder(Path.of(ENGINE).toAbsolutePath().toString(), "--server",
                    "--assets", Path.of(ASSETS).toAbsolutePath().toString());
            Map<String, String> env = builder.environment();
            env.put("PVZ_MATCH_PORT", Integer.toString(server.getLocalPort()));
            env.put("PVZ_MATCH_TOKEN", token);
            env.put("PVZ_MATCH_ID", id);
            env.put("PVZ_MATCH_ROOM", Integer.toString(room.getId()));
            env.put("PVZ_SEAT_0", room.getName().substring(4));
            env.put("PVZ_SEAT_1", guestName);
            if (closed) {
                return;
            }
            process = builder.directory(directory.toFile()).redirectErrorStream(true)
                    .redirectOutput(directory.resolve("engine.log").toFile()).start();
            if (closed) {
                return;
            }
            server.setSoTimeout(STARTUP_TIMEOUT_MS);
            try (Socket socket = server.accept()) {
                connection = socket;
                server.close();
                if (closed) {
                    return;
                }
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(5000);
                DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                if (!Arrays.equals(in.readNBytes(36), token.getBytes(StandardCharsets.US_ASCII))) {
                    throw new IOException("Unexpected worker");
                }
                socket.setSoTimeout(90000);
                if (closed) {
                    return;
                }
                ready = true;
                starting = false;
                startupSlots.release();
                selector.wakeup();
                background(() -> writeInputs(socket));
                while (!closed) {
                    int route = in.readUnsignedByte();
                    if (route == 3) {
                        int size = in.readInt();
                        if (size < 1 || size > ResourceLimits.MAX_SETTLEMENT_BYTES) {
                            throw new IOException("Record size");
                        }
                        byte[] record = new byte[size];
                        in.readFully(record);
                        settle(new String(record, StandardCharsets.UTF_8).stripTrailing());
                        continue;
                    }
                    if (route > 2) {
                        throw new IOException("Unknown worker route");
                    }
                    int type = in.readUnsignedByte(), size = in.readUnsignedByte();
                    if (size < 2) {
                        throw new IOException("Invalid worker event");
                    }
                    byte[] packet = new byte[size + 1];
                    packet[0] = (byte) route;
                    packet[1] = (byte) type;
                    packet[2] = (byte) size;
                    in.readFully(packet, 3, size - 2);
                    if (!outputs.offer(packet)) {
                        throw new IOException("Worker output overflow");
                    }
                    selector.wakeup();
                }
            }
        } catch (Exception e) {
            if (!closed) {
                fail(e);
            }
        } finally {
            closed = true;
            inputs.offer(new byte[0]);
            try {
                if (process != null && !process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly().waitFor();
                }
            } catch (InterruptedException e) {
                if (process != null) {
                    process.destroyForcibly();
                }
                Thread.currentThread().interrupt();
            }
            slots.release();
            // Failed or cancelled launches still occupy a startup slot until the process exits.
            if (starting) {
                startupSlots.release();
                selector.wakeup();
            }
            if (directory != null) {
                if (failure != null) {
                    System.err.println(id + " diagnostics: " + directory);
                } else {
                    removeWorkingDirectory(directory);
                }
            }
        }
    }

    private static void removeWorkingDirectory(Path directory) {
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException e) {
            System.err.println("Worker cleanup: " + e);
        }
    }

    private volatile boolean settled;
    private void settle(String line) throws IOException {
        if (settled) {
            return;
        }
        if (!line.startsWith("SETTLE|" + id + "|" + room.getId() + "|")) {
            throw new IOException("Wrong match");
        }
        String status = AnalyticsCollector.ingestHosted(line);
        if (!status.equals("OK") && !status.equals("OK_DUP")) {
            throw new IOException("Settlement: " + status);
        }
        settled = true;
        System.out.println(id + " settled");
    }

    private void writeInputs(Socket socket) {
        try {
            OutputStream out = socket.getOutputStream();
            while (!closed) {
                byte[] next = inputs.take();
                if (next.length == 0) {
                    return;
                }
                out.write(next);
            }
        } catch (IOException | InterruptedException e) {
            if (!closed) {
                fail(e);
            }
        }
    }

    void input(int seat, byte[] event) throws IOException {
        byte[] message = new byte[event.length + 1];
        message[0] = (byte) seat;
        System.arraycopy(event, 0, message, 1, event.length);
        if (!inputs.offer(message)) {
            throw new IOException("Worker input overflow");
        }
    }

    int syncingSeat() { return syncingSeat; }

    // A null identity is a lobby query for any available reconnect seat.
    int availableSeat(UUID identity) {
        RelayReconnect r = room.reconnect;
        if (r.state == NONE || r.state == FREEZING || queuedPlayer != null || settled || forfeiting) {
            return -1;
        }
        for (int seat = 0; seat < players.length; seat++) {
            if (seat != syncingSeat && disconnectedIds[seat] != null &&
                    (identity == null || identity.equals(disconnectedIds[seat]))) {
                return seat;
            }
        }
        return -1;
    }

    // Lawn sends one snapshot at a time. Hold a simultaneous join in framed mode
    // until the first transfer commits or disconnects, without restarting the clock.
    void reconnect(ClientHandler player, int seat) throws IOException {
        if (syncingSeat >= 0) {
            queuedPlayer = player;
            return;
        }
        syncingSeat = seat;
        room.reconnect.newAttempt(player);
        notifyReconnectState();
        try {
            player.sendReconnectAccepted(room, seat == 0 ? room.getName() : guestName);
        } catch (IOException e) {
            player.close("Reconnect handshake delivery failed");
        }
    }

    private void waitForRemainingPlayer() throws IOException {
        int nextSeat = 1 - syncingSeat;
        syncingSeat = -1;
        room.reconnect.candidate = null;
        room.reconnect.state = WAITING;
        notifyReconnectState();
        if (queuedPlayer != null) {
            ClientHandler next = queuedPlayer;
            queuedPlayer = null;
            reconnect(next, nextSeat);
        }
    }

    void disconnected(ClientHandler player, UUID identity) {
        RelayReconnect r = room.reconnect;
        try {
            if (queuedPlayer == player) {
                queuedPlayer = null;
                return;
            }
            if (r.candidate == player) {
                waitForRemainingPlayer();
                return;
            }
            if (!room.isRelayDataOpen() || identity == null) {
                finish("Match abandoned");
                return;
            }
            int seat = player == players[0] ? 0 : 1;
            if (players[seat] != player) {
                return;
            }
            players[seat] = null;
            if (settled && players[1 - seat] == null) {
                finish("Match complete");
                return;
            }
            if (settled || forfeiting) {
                return;
            }
            if (identity.equals(disconnectedIds[1 - seat])) {
                finish("Ambiguous reconnect identities");
                return;
            }
            disconnectedIds[seat] = identity;
            if (r.state != NONE) {
                return; // Both seats share one freeze, epoch and original 60 s deadline.
            }
            r.begin();
            reconnectUntil = r.deadline;
            input(2, control(STATE, FREEZING, r.epoch, r.transfer, 0));
        } catch (IOException e) { finish(e.toString()); }
    }

    // Both WAITING and ATTACHING must update the transfer checked by RESUME.
    private void notifyReconnectState() throws IOException {
        RelayReconnect r = room.reconnect;
        byte[] state = control(STATE, r.state, r.epoch, r.transfer, 0);
        input(2, state);
        for (ClientHandler player : players) {
            if (player != null) {
                try {
                    player.enqueueRaw(state);
                } catch (IOException e) {
                    player.close("Reconnect state delivery failed");
                }
            }
        }
        ClientHandler.reconnectViewers(room, state);
    }

    void playerEvent(ClientHandler source, byte[] event) throws IOException {
        RelayReconnect r = room.reconnect;
        if (r.state == NONE) {
            if ((event[0] & 255) < 240 && !settled && !forfeiting && (source == players[0] || source == players[1])) {
                input(source == players[0] ? 0 : 1, event);
            }
        } else if (source == r.candidate && r.state == SYNCING && r.snapshotEnded && event.length == 16 &&
                (event[0] & 255) == CONTROL && event[2] == LOADED && intAt(event, 4) == r.epoch && intAt(event, 8) == r.transfer) {
            if (intAt(event, 12) != 1) {
                throw new IOException("Client could not restore snapshot");
            }
            r.state = RESUMING;
            input(2, event);
        }
    }

    private void resume(boolean timeout) throws IOException {
        RelayReconnect r = room.reconnect;
        byte[] resume = control(RESUME, NONE, r.epoch, r.transfer, 0);
        if (timeout) {
            if (players[0] == null && players[1] == null) {
                finish("Both players disconnected");
                return;
            }
            forfeiting = true;
            if (r.candidate != null) {
                r.candidate.detachHosted("Reconnect expired");
            }
            deadline = System.currentTimeMillis() + 30_000;
        } else {
            players[syncingSeat] = r.candidate;
            disconnectedIds[syncingSeat] = null;
            if (players[1 - syncingSeat] == null) {
                waitForRemainingPlayer();
                return;
            }
        }
        syncingSeat = -1;
        r.candidate = null;
        r.state = NONE;
        input(2, resume);
        for (ClientHandler player : players) {
            if (player != null) {
                player.enqueueRaw(resume);
            }
        }
        ClientHandler.reconnectViewers(room, resume);
        // On timeout the original engine determines the winning side just as for a concession.
        if (timeout) {
            input(players[0] == null ? 0 : 1, new byte[]{54, 2});
        }
    }

    private void workerControl(byte[] event) throws IOException {
        RelayReconnect r = room.reconnect;
        if ((event[0] & 255) != CONTROL) {
            if (r.state == SYNCING && r.candidate != null) {
                ClientHandler.forwardSnapshot(room, event);
            }
            return;
        }
        if (event.length != 16 || intAt(event, 4) != r.epoch || intAt(event, 8) != r.transfer) {
            return;
        }
        if (event[2] == FROZEN && r.state == FREEZING) {
            if (intAt(event, 12) == 1) {
                r.state = WAITING;
                notifyReconnectState();
            } else {
                finish("Scene cannot be resumed");
            }
        } else if (event[2] == COMMIT && r.state == RESUMING) {
            resume(false);
        } else if (event[2] == LOADED && r.state == SYNCING) {
            finish("Snapshot unavailable");
        }
    }

    static void tick(long now) {
        for (HostedMatch match : List.copyOf(active)) {
            try { match.update(now); }
            catch (IOException e) { match.finish(e.toString()); }
        }
        // Only the selector owns the FIFO. Queued matches have no worker, listener or thread.
        while (!waiting.isEmpty() && startupSlots.tryAcquire()) {
            HostedMatch match = waiting.removeFirst();
            match.deadline = now + STARTUP_TIMEOUT_MS;
            try {
                match.background(match::run);
            } catch (RuntimeException e) {
                startupSlots.release();
                slots.release();
                match.finish(e.toString());
            }
        }
    }

    private void update(long now) throws IOException {
        if (resultSent && now > deadline) {
            finish("Match complete");
            return;
        }
        if (now > deadline && waiting.contains(this)) {
            finish("Match startup queue timed out");
            return;
        }
        if (failure != null || closed || now > deadline || (process != null && !process.isAlive())) {
            finish(failure != null ? failure : "Worker stopped or timed out");
            return;
        }
        if (!ready) {
            return;
        }
        if (!announced) {
            announced = true;
            room.getHost().beginRelayFallback(room);
            // Protocol 3239 clients time out after 70 s, including time in the queue.
            deadline = Math.min(now + HANDSHAKE_TIMEOUT_MS, queuedAt + STARTUP_TIMEOUT_MS + HANDSHAKE_TIMEOUT_MS);
        }
        if (!room.isRelayDataOpen()) {
            return;
        }
        if (room.reconnect.state != NONE && now >= reconnectUntil) {
            if (!playing || room.reconnect.state == FREEZING) {
                finish("Reconnect expired before play");
                return;
            }
            resume(true);
            if (closed) {
                return;
            }
        }
        for (int i = 0; i < 1024; ++i) {
            byte[] packet = outputs.poll();
            if (packet == null) {
                break;
            }
            if (resultSent) {
                continue;
            }
            byte[] event = Arrays.copyOfRange(packet, 1, packet.length);
            int type = event[0] & 255;
            if (type >= CONTROL && type <= END) {
                workerControl(event);
                if (closed) {
                    return;
                }
                continue;
            }
            if (type == 160) {
                playing = true; // START_LEVEL, protocol 3239
            }
            if (type == 55) { // Final winner, sent only after the private settlement record.
                if (!settled || packet[0] != 2 || event.length != 3) {
                    throw new IOException("Unexpected match result");
                }
                resultSent = true;
                deadline = now + 10_000;
            }
            if (type < 240) {
                for (int seat = 0; seat < 2; seat++) {
                    ClientHandler player = players[seat];
                    if (player == null || (packet[0] != 2 && packet[0] != seat)) {
                        continue;
                    }
                    try { player.enqueueRaw(event); }
                    catch (IOException e) { player.close(e.toString()); }
                }
            }
            if (packet[0] == 2) {
                ClientHandler.reconnectViewers(room, event);
            }
        }
        if (!outputs.isEmpty()) {
            selector.wakeup();
        }
    }

    void opened() { deadline = System.currentTimeMillis() + 2 * 60 * 60 * 1000L; }

    void finish(String reason) {
        if (!active.remove(this)) {
            return;
        }
        if (waiting.remove(this)) {
            slots.release(); // No worker will run the cleanup block.
        }
        closed = true;
        room.match = null;
        try {
            if (listener != null) {
                listener.close();
            }
        } catch (IOException ignored) {}
        try {
            if (connection != null) {
                connection.close();
            }
        } catch (IOException ignored) {}
        room.getHost().closeHostedRoom(room);
        if (queuedPlayer != null) {
            queuedPlayer.detachHosted(reason);
        }
        if (room.reconnect.candidate != null) {
            room.reconnect.candidate.detachHosted(reason);
        }
        for (ClientHandler player : players) {
            if (player != null) {
                player.detachHosted(reason);
            }
        }
        for (ClientHandler viewer : room.snapshotSpectators()) {
            viewer.detachHosted(reason);
        }
    }
}
