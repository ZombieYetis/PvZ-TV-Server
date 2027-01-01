package org.marshive;

import java.io.EOFException;
import java.io.IOException;
import java.net.Socket;

import jdk.net.ExtendedSocketOptions;

import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.Objects;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

public class ClientHandler {
    private static final int NETPLAY_VERSION = 3154;
    private static final int MAX_FRAME_PAYLOAD_BYTES = 65535;
    private static final int SPECTATOR_LIST_BASE_PAYLOAD_BYTES = 5;
    private static final int MAX_SPECTATOR_NAMES_IN_ROOM = 6;
    private static final int MAX_SPECTATORS_PER_ROOM = 30;
    private static final int NETPLAY_EVENT_HEADER_BYTES = 2;
    private static final int MAX_NETPLAY_EVENT_BYTES = 255;

    private static final byte ERR_BAD_REQ = 1;
    private static final byte ERR_NOT_FOUND = 2;
    private static final byte ERR_FULL = 3;
    private static final byte ERR_NOT_HOST = 4;
    private static final byte ERR_NOT_READY = 5;
    private static final byte ERR_NOT_ALLOWED = 6;

    static final long IDLE_TIMEOUT_MS = 10 * 60 * 1000L;
    static final long P2P_FALLBACK_MS = 5000L;
    private static final int MAX_BAD_COMMANDS = 5;
    private static final int MAX_CONTROL_COMMANDS_PER_READ = 128;
    private static final int MAX_CONTROL_COMMANDS_PER_SECOND = 256;
    private static final int MAX_PENDING_WRITE_BYTES = 1024 * 1024;
    private static final int MAX_PENDING_WRITE_BUFFERS = 4096;
    private static final BufferBudget WRITE_BUDGET = new BufferBudget(
            ResourceLimits.MAX_QUEUED_BYTES, ResourceLimits.MAX_QUEUED_BUFFERS);
    private static final int MIN_PLAUSIBLE_NETPLAY_VERSION = 3000;
    private static final int MAX_PLAUSIBLE_NETPLAY_VERSION = 5000;

    private static final ConcurrentHashMap<Integer, ClientHandler> PROBE_WAITERS = new ConcurrentHashMap<>();

    final SocketChannel ch;
    final RoomManager rm;
    final int shardId;
    final int probePort;
    final int probePort2;
    final String remoteIp;

    SelectionKey key;
    private Room currentRoom;
    private boolean isHost = false;
    private boolean isSpectator = false;
    private volatile boolean closed = false;
    private final AtomicReference<ObservedProbe> pendingProbe1 = new AtomicReference<>();
    private final AtomicReference<ObservedProbe> pendingProbe2 = new AtomicReference<>();

    private int natPort = -1;
    private String observedNatIp1 = "";
    private int observedNatPort1 = -1;
    private String observedNatIp2 = "";
    private int observedNatPort2 = -1;
    private int probeToken = 0;
    private int protocolVersion = NETPLAY_VERSION;
    private volatile String playerName = "";
    private UUID playerId;
    private UUID lobbyPlayerId; // List ordering only; never binds a seat.

    private long lastActiveAtMillis = System.currentTimeMillis();
    private long p2pFallbackDeadlineAtMillis = 0L;

    private boolean relayDataMode = false;
    private ClientHandler relayPeer;
    private boolean spectatorStreamRequested = false;
    private boolean spectatorRelayOpen = false;
    private int badCommandCount = 0;
    private long controlWindowStartedNanos = System.nanoTime();
    private int controlCommandsInWindow;
    private int retainedWriteBytes = 0;
    private boolean writeOverflow;

    private final ByteBuffer readBuf = ByteBuffer.allocate(64 * 1024);
    private final Queue<ByteBuffer> writeQ = new ArrayDeque<>();
    private ByteBuffer[] writeBatch;
    private byte[] spectatorRelayAssembleBuf = new byte[4096];
    private int spectatorRelayAssembleLen = 0;

    ClientHandler(SocketChannel ch, RoomManager rm, int shardId, int probePort, int probePort2, String remoteIp) throws IOException {
        this.ch = ch;
        this.rm = rm;
        this.shardId = shardId;
        this.probePort = probePort;
        this.probePort2 = probePort2;
        this.remoteIp = (remoteIp == null || remoteIp.isBlank()) ? "unknown" : remoteIp;
        ch.configureBlocking(false);
        Socket s = ch.socket();
        s.setTcpNoDelay(true);
        configureKeepAlive(s);
        touchActivity();
    }

    private static void configureKeepAlive(Socket socket) {
        try {
            socket.setKeepAlive(true);

            if (socket.supportedOptions().contains(ExtendedSocketOptions.TCP_KEEPIDLE)) {
                socket.setOption(ExtendedSocketOptions.TCP_KEEPIDLE, 10);
            }

            if (socket.supportedOptions().contains(ExtendedSocketOptions.TCP_KEEPINTERVAL)) {
                socket.setOption(ExtendedSocketOptions.TCP_KEEPINTERVAL, 3);
            }

            if (socket.supportedOptions().contains(ExtendedSocketOptions.TCP_KEEPCOUNT)) {
                socket.setOption(ExtendedSocketOptions.TCP_KEEPCOUNT, 3);
            }
        } catch (Exception e) {
            System.out.println("[NET] keepalive tuning not applied: " + e.getMessage());
        }
    }

    static void acceptP2PProbe(int token, Socket probeSocket, int probeIndex) {
        ClientHandler handler = PROBE_WAITERS.get(token);
        if (handler == null || handler.closed) return;
        ObservedProbe probe = new ObservedProbe(token,
                probeSocket.getInetAddress().getHostAddress(), probeSocket.getPort());
        // Coalesce each endpoint into one slot. Only the selector thread mutates rooms/queues.
        (probeIndex == 2 ? handler.pendingProbe2 : handler.pendingProbe1).set(probe);
    }

    void onReadable() throws IOException {
        if (closed) return;
        if (relayDataMode) {
            relayReadable();
            return;
        }

        Room room = currentRoom;
        if (isSpectator && room != null && room.isGaming()) {
            if (isRawRelayStreamOpen(room)) {
                drainSpectatorRelayInput();
                return;
            }
            int n = ch.read(readBuf);
            if (n < 0) throw new EOFException("Spectator disconnected");
            if (n == 0) return;
            touchActivity();
            readBuf.flip();
            try {
                consumeControlCommands();
            } finally {
                readBuf.compact();
            }
            if (!readBuf.hasRemaining()) throw new IOException("Command buffer full");
            return;
        }

        int n = ch.read(readBuf);
        if (n < 0) throw new EOFException("Client disconnected");
        if (n == 0) return;

        touchActivity();
        readBuf.flip();
        try {
            consumeControlCommands();
        } finally {
            readBuf.compact();
        }
        if (!readBuf.hasRemaining()) throw new IOException("Command buffer full");
    }

    void onWritable() throws IOException {
        if (closed) return;
        while (!writeQ.isEmpty()) {
            if (writeQ.size() == 1) {
                ch.write(writeQ.peek());
            } else {
                // Snapshot chunks are small. Gather them without copying or changing frame boundaries.
                if (writeBatch == null) {
                    writeBatch = new ByteBuffer[64];
                }
                int count = 0;
                for (ByteBuffer b : writeQ) {
                    writeBatch[count++] = b;
                    if (count == writeBatch.length) {
                        break;
                    }
                }
                try {
                    ch.write(writeBatch, 0, count);
                } finally {
                    Arrays.fill(writeBatch, 0, count, null);
                }
            }
            if (writeQ.peek().hasRemaining()) {
                break;
            }
            do {
                ByteBuffer b = writeQ.remove();
                retainedWriteBytes -= b.capacity();
                WRITE_BUDGET.release(b.capacity());
            } while (!writeQ.isEmpty() && !writeQ.peek().hasRemaining());
        }
        refreshInterestOps();
    }

    void onTick(long nowMillis) throws IOException {
        if (closed) return;
        if (writeOverflow) throw new IOException("Slow client exceeded write budget");
        Room reconnectRoom = currentRoom;
        if (reconnectRoom != null && reconnectRoom.getProtocolVersion() >= RelayReconnect.VERSION
                && reconnectRoom.isGaming() && reconnectRoom.isRelayMode() && !isSpectator) {
            if ((reconnectRoom.match == null || reconnectRoom.isRelayDataOpen()) &&
                    nowMillis - lastActiveAtMillis >= RelayReconnect.HEARTBEAT_TIMEOUT_MS) {
                throw new IOException("Relay heartbeat timeout");
            }
            if (isHost && reconnectRoom.match == null) {
                RelayReconnect r = reconnectRoom.reconnect;
                if (r.state != RelayReconnect.NONE && r.state != RelayReconnect.WAITING
                        && r.state != RelayReconnect.CLOSING && (nowMillis >= r.deadline
                        || (r.state != RelayReconnect.FREEZING && nowMillis >= r.attemptDeadline))) {
                    if (r.state == RelayReconnect.FREEZING) throw new IOException("Host did not freeze");
                    failReconnect(reconnectRoom);
                }
            }
        }
        applyProbe(pendingProbe1.getAndSet(null), 1);
        applyProbe(pendingProbe2.getAndSet(null), 2);
        if (nowMillis - lastActiveAtMillis >= IDLE_TIMEOUT_MS) {
            Room room = currentRoom;
            if (room == null) {
                throw new IOException("Idle timeout (not in room)");
            } else if (!room.isGaming()) {
                kickFromRoomByIdle();
                touchActivity();
            } else {
                throw new IOException("Idle timeout (gaming)");
            }
        }
        if (p2pFallbackDeadlineAtMillis > 0 && nowMillis >= p2pFallbackDeadlineAtMillis) {
            Room room = currentRoom;
            p2pFallbackDeadlineAtMillis = 0;
            if (room != null) {
                onP2PNegotiationFailed(room);
            }
        }
    }

    void close() {
        close("connection closed");
    }

    void close(String reason) {
        if (closed) return;
        Room room = currentRoom;
        String role = isHost ? "host" : isSpectator ? "spectator"
                : room != null && room.reconnect.candidate == this ? "reconnecting" : room != null ? "guest" : "lobby";
        System.out.println("[DISCONNECT][shard=" + shardId + "][room=" + (room == null ? 0 : room.getId())
                + "][role=" + role + "] reason=" + reason + " queuedBytes=" + retainedWriteBytes
                + " queuedBuffers=" + writeQ.size() + " idleMs=" + (System.currentTimeMillis() - lastActiveAtMillis)
                + " reconnectState=" + (room == null ? RelayReconnect.NONE : room.reconnect.state));
        closed = true;
        for (ByteBuffer b; (b = writeQ.poll()) != null;) WRITE_BUDGET.release(b.capacity());
        retainedWriteBytes = 0;
        pendingProbe1.set(null);
        pendingProbe2.set(null);
        if (key != null) {
            key.attach(null);
            key.cancel();
        }
        try {
            ch.close();
        } catch (IOException ignored) {
        }
        AbuseGuard.closeConnection(remoteIp);
        unregisterProbeToken();
        cleanupOnDisconnect();
    }

    boolean isClosed() {
        return closed;
    }

    private void drainSpectatorRelayInput() throws IOException {
        readBuf.clear();
        int n = ch.read(readBuf);
        readBuf.clear();
        if (n < 0) throw new EOFException("Spectator disconnected");
        if (n > 0) touchActivity();
    }

    String getRemoteIp() {
        return remoteIp;
    }

    private void relayReadable() throws IOException {
        Room activeRoom = currentRoom;
        boolean reconnectable = activeRoom != null && activeRoom.getProtocolVersion() >= RelayReconnect.VERSION;
        if (!reconnectable && (relayPeer == null || relayPeer.closed)) throw new IOException("Relay peer closed");
        readBuf.clear();
        readBuf.limit(4096);
        int n = ch.read(readBuf);
        if (n < 0) throw new EOFException("Relay closed");
        if (n == 0) return;
        touchActivity();
        readBuf.flip();
        byte[] raw = new byte[readBuf.remaining()];
        readBuf.get(raw);
        readBuf.clear();
        Room room = currentRoom;
        if (room != null) {
            AnalyticsCollector.onRelayPayload(room.getId(), raw);
        }
        if (room == null || room.getProtocolVersion() < 3214) {
            if (!forwardRelayPayload(raw)) return;
            appendSpectatorRelayBytes(raw);
            for (byte[] event : drainSpectatorRelayEvents()) mirrorRelayEventToSpectators(event);
            return;
        }
        // Keep both directions on complete event boundaries. Relay-generated snapshot
        // requests must never be inserted in the middle of a fragmented guest event.
        appendSpectatorRelayBytes(raw);
        ArrayList<byte[]> events = drainSpectatorRelayEvents();
        for (byte[] event : events) {
            int type = event[0] & 0xFF;
            if (room.match != null) {
                if (type == RelayReconnect.CONTROL && event.length == 16 && event[2] == RelayReconnect.PING) {
                    enqueueRaw(RelayReconnect.control(RelayReconnect.PONG, 0, 0, 0, 0));
                } else {
                    room.match.playerEvent(this, event);
                }
                continue;
            }
            if (room != null && room.getProtocolVersion() >= RelayReconnect.VERSION) {
                if (handleReconnectEvent(room, event)) continue;
                RelayReconnect r = room.reconnect;
                if (r.state != RelayReconnect.NONE) {
                    // Drain the host's pre-freeze tail to existing viewers. FROZEN is the barrier.
                    if (isHost && r.state == RelayReconnect.FREEZING) mirrorRelayEventToSpectators(event);
                    continue;
                }
                if (room.getHost() != this && room.getGuest() != this) continue;
            }
            if (type >= 240 && type <= 248) {
                // Only the relay may request snapshots; only the host may publish snapshots or replay history.
                if (type == 240 || !isHost) continue;
                mirrorRelayEventToSpectators(event);
            } else {
                if (!forwardRelayPayload(event)) return;
                mirrorRelayEventToSpectators(event);
            }
        }
    }

    private boolean forwardRelayPayload(byte[] raw) {
        ClientHandler target = relayPeer;
        if (target == null || target.closed) return !closed;
        try {
            target.enqueueRaw(raw);
        } catch (IOException error) {
            // This is the recipient's write queue. Throwing here would make
            // the selector close the healthy sender and destroy its room.
            target.close("relay recipient: " + error.getMessage());
            if (!closed && (currentRoom == null || currentRoom.getProtocolVersion() < RelayReconnect.VERSION)) {
                close("relay peer unavailable");
            }
        }
        // Closing a host may also close this guest. If only the guest closed,
        // keep mirroring the host's tail until its FROZEN barrier arrives.
        return !closed;
    }

    private void mirrorRelayEventToSpectators(byte[] event) {
        Room room = currentRoom;
        if (room == null || !room.isGaming() || !room.isRelayDataOpen() || isSpectator) return;
        for (ClientHandler s : room.snapshotSpectators()) {
            if (s == null || s.closed || !s.spectatorStreamRequested || !s.spectatorRelayOpen) continue;
            try {
                s.enqueueRaw(event);
            } catch (IOException error) {
                s.close("spectator relay: " + error.getMessage());
            }
        }
    }
    private void appendSpectatorRelayBytes(byte[] raw) {
        if (raw.length == 0) return;
        ensureSpectatorRelayCapacity(spectatorRelayAssembleLen + raw.length);
        System.arraycopy(raw, 0, spectatorRelayAssembleBuf, spectatorRelayAssembleLen, raw.length);
        spectatorRelayAssembleLen += raw.length;
    }

    private ArrayList<byte[]> drainSpectatorRelayEvents() {
        ArrayList<byte[]> out = new ArrayList<>();
        int offset = 0;
        while (spectatorRelayAssembleLen - offset >= NETPLAY_EVENT_HEADER_BYTES) {
            int eventSize = spectatorRelayAssembleBuf[offset + 1] & 0xFF;
            if (eventSize < NETPLAY_EVENT_HEADER_BYTES || eventSize > MAX_NETPLAY_EVENT_BYTES) {
                offset += 1;
                continue;
            }
            if (spectatorRelayAssembleLen - offset < eventSize) {
                break;
            }
            out.add(Arrays.copyOfRange(spectatorRelayAssembleBuf, offset, offset + eventSize));
            offset += eventSize;
        }

        if (offset > 0) {
            int remain = spectatorRelayAssembleLen - offset;
            if (remain > 0) {
                System.arraycopy(spectatorRelayAssembleBuf, offset, spectatorRelayAssembleBuf, 0, remain);
            }
            spectatorRelayAssembleLen = remain;
        }
        return out;
    }

    private void ensureSpectatorRelayCapacity(int required) {
        if (required <= spectatorRelayAssembleBuf.length) return;
        int newCap = spectatorRelayAssembleBuf.length;
        while (newCap < required) {
            newCap *= 2;
        }
        spectatorRelayAssembleBuf = Arrays.copyOf(spectatorRelayAssembleBuf, newCap);
    }

    private void resetSpectatorRelayAssembly() {
        spectatorRelayAssembleLen = 0;
    }

    private void consumeControlCommands() throws IOException {
        int processed = 0;
        while (readBuf.hasRemaining()) {
            if (processed >= MAX_CONTROL_COMMANDS_PER_READ) {
                throw new IOException("Control command burst exceeded");
            }
            if (!tryConsumeOneCommand()) break;
            processed++;
            if (isRawRelayStreamOpen(currentRoom)) {
                // GO is already queued. A periodic QUERY/duplicate reservation
                // coalesced with the handshake must not produce framed replies
                // after it. Clients wait for GO before sending raw game data.
                readBuf.position(readBuf.limit());
                break;
            }
        }
    }

    private boolean tryConsumeOneCommand() throws IOException {
        int startPos = readBuf.position();
        if (readBuf.remaining() < 1) return false;
        long now = System.nanoTime();
        if (now - controlWindowStartedNanos >= 1_000_000_000L) {
            controlWindowStartedNanos = now;
            controlCommandsInWindow = 0;
        }
        if (controlCommandsInWindow >= MAX_CONTROL_COMMANDS_PER_SECOND) {
            throw new IOException("Control command rate exceeded");
        }
        byte tb = readBuf.get();
        MsgType type = MsgType.fromByte(tb);
        if (type == null) {
            controlCommandsInWindow++;
            badCommandCount++;
            sendError(ERR_BAD_REQ);
            if (badCommandCount >= MAX_BAD_COMMANDS) {
                throw new IOException("Too many bad commands from " + remoteIp);
            }
            return true;
        }
        if (!parseAndHandle(type, startPos)) {
            readBuf.position(startPos);
            return false;
        }
        controlCommandsInWindow++;
        badCommandCount = 0;
        touchActivity();
        return true;
    }

    private boolean parseAndHandle(MsgType type, int cmdStartPos) throws IOException {
        switch (type) {
            case RECONNECT_JOIN: {
                if (readBuf.remaining() < 9) return false;
                int roomId = readBuf.getInt();
                int version = readBuf.getInt();
                if (version < RelayReconnect.PLAYER_ID_VERSION) {
                    readBuf.get(); // Consume the legacy one-byte credential before rejecting this version.
                    handleReconnectJoin(roomId, version, null);
                    return true;
                }
                if (readBuf.remaining() < 16) return false;
                handleReconnectJoin(roomId, version, readPlayerId(version));
                return true;
            }
            case RECONNECT_READY: {
                if (readBuf.remaining() < 8) return false;
                handleReconnectReady(readBuf.getInt(), readBuf.getInt());
                return true;
            }
            case CREATE: {
                if (readBuf.remaining() < 1) return false;
                int nameLen = u8(readBuf.get());
                if (readBuf.remaining() < nameLen + 4) return false;
                byte[] nb = new byte[nameLen];
                readBuf.get(nb);
                int clientVersion = readBuf.getInt();
                if (clientVersion >= RelayReconnect.PLAYER_ID_VERSION && readBuf.remaining() < 16) return false;
                UUID identity = readPlayerId(clientVersion);
                String roomName = PlayerNamePolicy.decode(nb);
                handleCreate(roomName, clientVersion, identity);
                return true;
            }
            case QUERY: {
                handleQuery();
                return true;
            }
            case QUERY_RECONNECT: {
                if (readBuf.remaining() < 16) return false;
                UUID identity = new UUID(readBuf.getLong(), readBuf.getLong());
                if (currentRoom == null) {
                    lobbyPlayerId = identity;
                    handleQuery();
                }
                return true;
            }
            case JOIN: {
                if (readBuf.remaining() < 9) return false;
                int roomId = readBuf.getInt();
                int clientVersion = readBuf.getInt();
                int nameLen = u8(readBuf.get());
                int identityBytes = clientVersion >= RelayReconnect.PLAYER_ID_VERSION ? 16 : 0;
                if (readBuf.remaining() < nameLen + identityBytes) return false;
                byte[] nb = new byte[nameLen];
                readBuf.get(nb);
                UUID identity = readPlayerId(clientVersion);
                String guestName = PlayerNamePolicy.decode(nb);
                handleJoin(roomId, clientVersion, guestName, identity);
                return true;
            }
            case START:
                handleStart();
                return true;
            case EXIT_ROOM:
                handleExitRoom();
                return true;
            case LEAVE_ROOM:
                handleLeaveRoom();
                return true;
            case NAT_PORT: {
                if (readBuf.remaining() < 2) return false;
                int p = ((u8(readBuf.get()) << 8) | u8(readBuf.get()));
                handleNatPort(p);
                return true;
            }
            case P2P_OK:
                handleP2POk();
                return true;
            case P2P_FAIL:
                handleP2PFail();
                return true;
            case RELAY_READY: {
                if (readBuf.remaining() < 4) return false;
                int relayEpoch = readBuf.getInt();
                handleRelayReady(relayEpoch);
                return true;
            }
            case KICK_GUEST:
                handleKickGuest();
                return true;
            case ASK_START:
                handleAskStart();
                return true;
            case SET_SPECTATE: {
                if (readBuf.remaining() < 1) return false;
                int allow = u8(readBuf.get());
                handleSetSpectate(allow != 0);
                return true;
            }
            case JOIN_SPECTATE: {
                if (readBuf.remaining() < 9) return false;
                int roomId = readBuf.getInt();
                int clientVersion = readBuf.getInt();
                int nameLen = u8(readBuf.get());
                int identityBytes = clientVersion >= RelayReconnect.PLAYER_ID_VERSION ? 16 : 0;
                if (readBuf.remaining() < nameLen + identityBytes) return false;
                byte[] nb = new byte[nameLen];
                readBuf.get(nb);
                UUID identity = readPlayerId(clientVersion);
                String watcherName = PlayerNamePolicy.decode(nb);
                handleJoinSpectate(roomId, clientVersion, watcherName, identity);
                return true;
            }
            case SWITCH_ROLE: {
                if (readBuf.remaining() < 1) return false;
                int toSpectator = u8(readBuf.get());
                handleSwitchRole(toSpectator != 0);
                return true;
            }
            case RESERVE_SPECTATE: {
                if (readBuf.remaining() < 1) return false;
                int reserve = u8(readBuf.get());
                handleReserveSpectate(reserve != 0);
                return true;
            }
            case LEAVE:
                throw new IOException("User left (disconnect)");
            default:
                readBuf.position(cmdStartPos);
                return false;
        }
    }

    private UUID readPlayerId(int version) {
        return version >= RelayReconnect.PLAYER_ID_VERSION ? new UUID(readBuf.getLong(), readBuf.getLong()) : null;
    }

    private boolean isCurrentRoomHost() {
        Room room = currentRoom;
        return room != null && room.getHost() == this;
    }

    private boolean isCurrentRoomGuest() {
        Room room = currentRoom;
        return room != null && room.getGuest() == this;
    }

    private boolean isCurrentRoomPlayer() {
        return isCurrentRoomHost() || isCurrentRoomGuest();
    }

    private void handleReconnectJoin(int roomId, int version, UUID identity) throws IOException {
        Room room = rm.getRoom(roomId);
        int error = 0;
        int seat = -1;
        if (currentRoom != null) {
            error = 2;
        } else if (room == null) {
            error = 1;
        } else if (version != room.getProtocolVersion() || version < RelayReconnect.PLAYER_ID_VERSION) {
            error = 5;
        } else if (!canReconnect(room, null)) {
            error = 2;
        } else if (identity == null) {
            error = 3;
        } else if (room.match != null) {
            seat = room.match.availableSeat(identity);
            if (seat < 0) {
                error = 3;
            }
        } else if (!identity.equals(room.reconnect.guestId)) {
            error = 3;
        }
        if (error != 0) {
            byte[] result = new byte[13];
            result[0] = (byte) error;
            sendFrame(RespType.RECONNECT_RESULT.code, result);
            return;
        }
        currentRoom = room;
        protocolVersion = version;
        playerId = identity;
        isHost = isSpectator = false;
        if (room.match != null) {
            room.match.reconnect(this, seat);
        } else {
            room.reconnect.newAttempt(this);
            reconnectState(room.getHost(), room);
            sendReconnectAccepted(room, room.reconnect.guestName);
        }
    }

    private static boolean canReconnect(Room room, UUID identity) {
        if (room.match != null) {
            return room.match.availableSeat(identity) >= 0;
        }
        RelayReconnect r = room.reconnect;
        return r.state == RelayReconnect.WAITING && r.guestId != null &&
                (identity == null || identity.equals(r.guestId));
    }

    void sendReconnectAccepted(Room room, String name) throws IOException {
        playerName = name;
        byte[] result = new byte[13];
        writeIntTo(result, 1, room.getId());
        writeIntTo(result, 5, room.reconnect.epoch);
        writeIntTo(result, 9, room.reconnect.transfer);
        sendFrame(RespType.RECONNECT_RESULT.code, result);
    }

    private void handleReconnectReady(int epoch, int transfer) throws IOException {
        Room room = currentRoom;
        if (room == null) { sendError(ERR_BAD_REQ); return; }
        RelayReconnect r = room.reconnect;
        if (r.candidate != this || r.state != RelayReconnect.ATTACHING || r.epoch != epoch || r.transfer != transfer) {
            sendError(ERR_BAD_REQ); return;
        }
        byte[] payload = new byte[8];
        writeIntTo(payload, 0, epoch); writeIntTo(payload, 4, transfer);
        if (room.match != null) {
            payload = ByteBuffer.allocate(9).put(payload).put((byte) room.match.syncingSeat()).array();
        }
        sendFrame(RespType.RECONNECT_GO.code, payload); // Last framed response on this connection.
        relayDataMode = true;
        relayPeer = null;
        resetSpectatorRelayAssembly();
        r.state = RelayReconnect.SYNCING;
        r.deadline = System.currentTimeMillis() + RelayReconnect.TIMEOUT_MS;
        byte[] sync = RelayReconnect.control(RelayReconnect.SYNC, r.state, epoch, transfer, 0);
        if (room.match == null) {
            room.getHost().enqueueRaw(sync);
        } else {
            room.match.input(2, sync);
        }
    }

    private static void reconnectState(ClientHandler target, Room room) {
        if (target == null || target.closed) return;
        RelayReconnect r = room.reconnect;
        try {
            target.enqueueRaw(RelayReconnect.control(RelayReconnect.STATE, r.state, r.epoch, r.transfer, 0));
        } catch (IOException e) { target.close(); }
    }

    static void reconnectViewers(Room room, byte[] event) {
        for (ClientHandler viewer : room.snapshotSpectators()) {
            if (viewer.closed || !viewer.spectatorRelayOpen) continue;
            try { viewer.enqueueRaw(event); } catch (IOException e) { viewer.close(); }
        }
    }

    private static void failReconnect(Room room) {
        RelayReconnect r = room.reconnect;
        if (r.state == RelayReconnect.CLOSING || r.state == RelayReconnect.NONE) return;
        ClientHandler pending = r.candidate;
        r.candidate = null; // Detach before close(), whose callback may re-enter here.
        r.state = RelayReconnect.WAITING;
        r.expected = r.received = 0;
        r.snapshotEnded = false;
        if (pending != null) { pending.currentRoom = null; pending.close(); }
        reconnectState(room.getHost(), room);
    }

    private boolean handleReconnectEvent(Room room, byte[] event) throws IOException {
        int type = event[0] & 255;
        if (type < RelayReconnect.CONTROL || type > RelayReconnect.END) return false;
        RelayReconnect r = room.reconnect;
        if (type == RelayReconnect.CONTROL) {
            if (event.length != 16) throw new IOException("Invalid reconnect control size");
            int op = event[2] & 255;
            if (op == RelayReconnect.PING) {
                enqueueRaw(RelayReconnect.control(RelayReconnect.PONG, 0, 0, 0, 0));
                return true;
            }
            if (RelayReconnect.intAt(event, 4) != r.epoch || RelayReconnect.intAt(event, 8) != r.transfer) return true;
            int value = RelayReconnect.intAt(event, 12);
            if (op == RelayReconnect.CANCEL && room.getHost() == this) {
                close("host cancelled reconnect");
            } else if (op == RelayReconnect.FROZEN && room.getHost() == this && r.state == RelayReconnect.FREEZING) {
                if (value != 1) { close("host scene cannot reconnect"); return true; }
                r.state = RelayReconnect.WAITING;
                reconnectState(this, room);
                reconnectViewers(room, RelayReconnect.control(RelayReconnect.STATE, r.state, r.epoch, r.transfer, 0));
            } else if (op == RelayReconnect.LOADED && r.candidate == this && r.state == RelayReconnect.SYNCING) {
                if (value != 1) { failReconnect(room); return true; }
                if (!r.snapshotEnded) return true;
                r.state = RelayReconnect.RESUMING;
                r.deadline = System.currentTimeMillis() + RelayReconnect.TIMEOUT_MS;
                room.getHost().enqueueRaw(event);
            } else if (op == RelayReconnect.LOADED && room.getHost() == this && r.state == RelayReconnect.SYNCING && value == 0) {
                failReconnect(room); // Host could not capture this scene.
            } else if (op == RelayReconnect.COMMIT && room.getHost() == this && r.state == RelayReconnect.RESUMING) {
                ClientHandler next = r.candidate;
                if (next == null || next.closed) { failReconnect(room); return true; }
                byte[] resume = RelayReconnect.control(RelayReconnect.RESUME, 0, r.epoch, r.transfer, 0);
                // Queue the barrier on every stream BEFORE accepting any new gameplay input.
                try { next.enqueueRaw(resume); } catch (IOException e) { failReconnect(room); return true; }
                enqueueRaw(resume);
                reconnectViewers(room, resume);
                room.setGuest(next);
                relayPeer = next;
                next.relayPeer = this;
                r.candidate = null;
                r.state = RelayReconnect.NONE;
            }
            return true;
        }
        if (room.getHost() != this || r.state != RelayReconnect.SYNCING || r.candidate == null) return true;
        return forwardSnapshot(room, event);
    }

    static boolean forwardSnapshot(Room room, byte[] event) throws IOException {
        RelayReconnect r = room.reconnect;
        int type = event[0] & 255;
        if (event.length < 10 || RelayReconnect.intAt(event, 2) != r.epoch || RelayReconnect.intAt(event, 6) != r.transfer) return true;
        boolean valid = false;
        if (type == RelayReconnect.BEGIN && event.length == 26 && r.expected == 0) {
            int size = RelayReconnect.intAt(event, 14);
            if (size > 0 && size <= RelayReconnect.MAX_SNAPSHOT) {
                r.expected = size;
                r.expectedHash = RelayReconnect.intAt(event, 18);
                valid = true;
            }
        } else if (type == RelayReconnect.CHUNK && event.length >= 16 && r.expected > 0 && !r.snapshotEnded) {
            int count = RelayReconnect.u16At(event, 14);
            if (count > 0 && count == event.length - 16 && RelayReconnect.intAt(event, 10) == r.received
                    && count <= r.expected - r.received) {
                for (int i = 16; i < event.length; ++i) r.hash = (r.hash ^ (event[i] & 255)) * 16777619;
                r.received += count;
                valid = true;
            }
        } else if (type == RelayReconnect.END && event.length == 10 && r.expected > 0 && !r.snapshotEnded
                && r.received == r.expected && r.hash == r.expectedHash) {
            r.snapshotEnded = true;
            valid = true;
        }
        if (!valid) {
            if (room.match != null) {
                throw new IOException("Invalid worker snapshot");
            }
            failReconnect(room);
            return true;
        }
        r.deadline = Math.min(System.currentTimeMillis() + RelayReconnect.TIMEOUT_MS, r.attemptDeadline);
        try { r.candidate.enqueueRaw(event); } catch (IOException e) {
            if (room.match != null) {
                r.candidate.close("Snapshot delivery failed");
            } else {
                failReconnect(room);
            }
        }
        return true;
    }

    private void handleCreate(String roomName, int clientVersion, UUID identity) throws IOException {
        if (currentRoom != null) {
            AbuseGuard.logRejection(remoteIp, shardId, "CREATE_ALREADY_IN_ROOM", System.currentTimeMillis());
            sendError(ERR_BAD_REQ);
            return;
        }
        if (clientVersion < MIN_PLAUSIBLE_NETPLAY_VERSION || clientVersion > MAX_PLAUSIBLE_NETPLAY_VERSION) {
            AbuseGuard.logRejection(remoteIp, shardId, "CREATE_INVALID_VERSION", System.currentTimeMillis());
            sendError(ERR_BAD_REQ);
            return;
        }
        if (clientVersion == HostedMatch.VERSION && (!roomName.startsWith("[VS]") || !HostedMatch.enabled())) {
            sendError(ERR_NOT_ALLOWED);
            return;
        }
        RoomManager.CreateResult result = rm.tryCreateRoom(roomName, this, clientVersion);
        if (result.rejection() != null) {
            AbuseGuard.logRejection(remoteIp, shardId, result.rejection(), System.currentTimeMillis(), result.name());
            sendError(result.rejection().equals("ROOMS_SHARD")
                    || result.rejection().equals("ACTIVE_ROOMS_IP")
                    || result.rejection().equals("WAITING_ROOMS_NAME") ? ERR_FULL : ERR_NOT_ALLOWED);
            return;
        }
        currentRoom = result.room();
        protocolVersion = clientVersion;
        playerName = currentRoom.getName();
        playerId = identity;
        isHost = true;

        byte[] payload = new byte[8];
        writeIntTo(payload, 0, currentRoom.getId());
        writeIntTo(payload, 4, currentRoom.getProtocolVersion());
        sendFrame(RespType.ROOM_CREATED.code, payload);
    }

    private void handleQuery() throws IOException {
        sendFrame(RespType.ROOM_LIST.code, buildRoomListPayload());
    }

    private void handleJoin(int roomId, int clientVersion, String guestName, UUID identity) throws IOException {
        if (currentRoom != null) {
            sendError(ERR_BAD_REQ);
            return;
        }
        guestName = rm.playerName(guestName);
        Room r = rm.getRoom(roomId);
        if (r == null) {
            sendJoinResult(false, 0, 0, "", (byte) 0, (byte) 0);
            return;
        }
        if (r.isGaming()) {
            sendError(ERR_NOT_READY);
            return;
        }
        if (r.isFull()) {
            sendError(ERR_FULL);
            return;
        }
        if (r.getProtocolVersion() != clientVersion) {
            sendJoinResult(false, roomId, r.getProtocolVersion(), "", (byte) 0, buildRoomJoinFlags(r));
            return;
        }

        boolean ok = rm.joinRoom(roomId, this);
        if (!ok) {
            sendJoinResult(false, 0, r.getProtocolVersion(), "", (byte) 0, buildRoomJoinFlags(r));
            return;
        }

        currentRoom = rm.getRoom(roomId);
        isHost = false;
        isSpectator = false;
        protocolVersion = clientVersion;
        playerName = guestName;
        playerId = identity;

        sendJoinResult(true, roomId, r.getProtocolVersion(), r.getName(), (byte) 0, buildRoomJoinFlags(r));

        notifyRoomGuestJoined(currentRoom, guestName);
        logGuestFlow("JOINED", currentRoom, this);
        broadcastSpectateState(currentRoom);
        sendRoomProbeState(currentRoom);
        broadcastSpectatorList(currentRoom);
    }

    private void handleStart() throws IOException {
        if (!isHost || currentRoom == null) {
            sendError(ERR_NOT_HOST);
            return;
        }
        if (!currentRoom.isFull()) {
            sendError(ERR_NOT_READY);
            return;
        }
        // Repeated START must not reset an active handshake or an established game.
        if (currentRoom.isGaming()) return;

        if (currentRoom.getProtocolVersion() == HostedMatch.VERSION &&
                !HostedMatch.start(currentRoom, key.selector(), currentRoom.getGuest().playerName)) {
            sendError(ERR_FULL);
            return;
        }

        synchronized (currentRoom) {
            currentRoom.setGaming(true);
            currentRoom.setP2pNegotiating(false);
            currentRoom.setP2pEstablished(false);
            currentRoom.setRelayMode(false);
            currentRoom.setRelayEpoch(0);
            currentRoom.setHostRelayReady(false);
            currentRoom.setGuestRelayReady(false);
            currentRoom.setRelayDataOpen(false);
            currentRoom.setP2pAttempt(0);
            currentRoom.setP2pReprobePending(false);
            currentRoom.resetP2pOk();
        }
        AnalyticsCollector.onMatchStart(currentRoom.getId());
        if (currentRoom.match != null) {
            return; // Begin the handshake only after the engine loads.
        }
        boolean p2pStarted;
        if (currentRoom.isForceRelay()) {
            p2pStarted = false;
        } else {
            p2pStarted = tryBeginP2PNegotiation(currentRoom);
        }
        if (!p2pStarted) beginRelayFallback(currentRoom);
    }

    private void handleSetSpectate(boolean allow) throws IOException {
        if (!isHost || currentRoom == null) {
            sendError(ERR_NOT_HOST);
            return;
        }
        if (currentRoom.isGaming()) {
            sendError(ERR_NOT_READY);
            return;
        }
        currentRoom.setSpectateAllowed(allow);
        currentRoom.setForceRelay(allow);
        if (!allow) {
            for (ClientHandler s : currentRoom.snapshotSpectators()) {
                if (s == null) continue;
                try {
                    s.sendFrame(RespType.ROOM_EXITED.code, null);
                } catch (IOException ignored) {
                }
                s.currentRoom = null;
                s.isHost = false;
                s.isSpectator = false;
                currentRoom.removeSpectator(s);
            }
        }
        broadcastSpectateState(currentRoom);
        broadcastSpectatorList(currentRoom);
    }

    private void handleJoinSpectate(int roomId, int clientVersion, String watcherName, UUID identity) throws IOException {
        if (currentRoom != null) {
            sendError(ERR_BAD_REQ);
            return;
        }
        watcherName = rm.playerName(watcherName);
        Room r = rm.getRoom(roomId);
        if (r == null) {
            sendJoinResult(false, 0, 0, "", (byte) 1, (byte) 0);
            return;
        }
        if (r.getProtocolVersion() != clientVersion) {
            sendJoinResult(false, roomId, r.getProtocolVersion(), "", (byte) 1, buildRoomJoinFlags(r));
            return;
        }
        if (!r.isSpectateAllowed()) {
            sendError(ERR_NOT_ALLOWED);
            return;
        }
        if (r.spectatorCount() >= MAX_SPECTATORS_PER_ROOM) {
            sendError(ERR_FULL);
            return;
        }
        currentRoom = r;
        isHost = false;
        isSpectator = true;
        spectatorStreamRequested = !r.isGaming();
        spectatorRelayOpen = false;
        protocolVersion = clientVersion;
        playerName = watcherName;
        playerId = identity;
        r.addSpectator(this);
        sendJoinResult(true, roomId, r.getProtocolVersion(), r.getName(), (byte) 1, buildRoomJoinFlags(r));
        ClientHandler guest = r.getGuest();
        if (guest != null && guest.playerName != null && !guest.playerName.isEmpty()) {
            byte[] guestNameBytes = guest.playerName.getBytes(StandardCharsets.UTF_8);
            int guestNameLen = Math.min(255, guestNameBytes.length);
            byte[] payload = new byte[4 + 1 + guestNameLen];
            writeIntTo(payload, 0, roomId);
            payload[4] = (byte) guestNameLen;
            if (guestNameLen > 0) System.arraycopy(guestNameBytes, 0, payload, 5, guestNameLen);
            sendFrame(RespType.GUEST_JOINED.code, payload);
        }
        broadcastSpectatorList(r);
        sendSpectatorListTo(r, this);
        if (spectatorStreamRequested) {
            sendRelayStateToSpectator(r, this);
        }
    }

    private void handleExitRoom() throws IOException {
        if (!isHost || currentRoom == null) {
            sendError(ERR_NOT_HOST);
            return;
        }
        if (currentRoom.isGaming()) {
            sendError(ERR_NOT_READY);
            return;
        }

        int roomId = currentRoom.getId();
        ClientHandler guest = currentRoom.getGuest();
        if (guest != null) {
            logGuestFlow("HOST_EXITED", currentRoom, guest);
            guest.sendFrame(RespType.ROOM_EXITED.code, null);
            guest.currentRoom = null;
            guest.isHost = false;
        }
        for (ClientHandler s : currentRoom.snapshotSpectators()) {
            if (s == null) continue;
            try {
                s.sendFrame(RespType.ROOM_EXITED.code, null);
            } catch (IOException ignored) {
            }
            s.currentRoom = null;
            s.isHost = false;
            s.isSpectator = false;
        }
        rm.removeRoom(roomId);
        AnalyticsCollector.onRoomClosed(roomId);
        currentRoom = null;
        isHost = false;
        sendFrame(RespType.ROOM_EXITED.code, null);
    }

    private void handleLeaveRoom() throws IOException {
        if (isHost || currentRoom == null) {
            sendError(ERR_BAD_REQ);
            return;
        }
        if (isSpectator) {
            currentRoom.removeSpectator(this);
            spectatorStreamRequested = false;
            spectatorRelayOpen = false;
            broadcastSpectatorList(currentRoom);
            currentRoom = null;
            isHost = false;
            isSpectator = false;
            sendFrame(RespType.ROOM_EXITED.code, null);
            return;
        }
        if (currentRoom.isGaming()) {
            sendError(ERR_NOT_READY);
            return;
        }
        int roomId = currentRoom.getId();
        Room r = rm.getRoom(roomId);
        if (r == null) {
            sendError(ERR_NOT_FOUND);
            return;
        }
        boolean ok = rm.leaveAsGuest(roomId, this);
        if (!ok) {
            sendError(ERR_BAD_REQ);
            return;
        }
        notifyHostGuestLeft(r);
        logGuestFlow("LEFT", r, this);
        sendRoomProbeState(r);
        currentRoom = null;
        isHost = false;
        sendFrame(RespType.ROOM_EXITED.code, null);
    }

    private void handleSwitchRole(boolean toSpectator) throws IOException {
        Room r = currentRoom;
        if (r == null || r.isGaming() || isHost) {
            sendError(ERR_BAD_REQ);
            return;
        }
        if (toSpectator) {
            if (!isCurrentRoomGuest()) {
                sendError(ERR_BAD_REQ);
                return;
            }
            if (!r.isSpectateAllowed()) {
                sendError(ERR_NOT_ALLOWED);
                return;
            }
            if (r.spectatorCount() >= MAX_SPECTATORS_PER_ROOM) {
                sendError(ERR_FULL);
                return;
            }
            r.setGuest(null);
            isSpectator = true;
            spectatorStreamRequested = !r.isGaming();
            spectatorRelayOpen = false;
            r.addSpectator(this);
            sendJoinResult(true, r.getId(), r.getProtocolVersion(), r.getName(), (byte) 1, buildRoomJoinFlags(r));
            notifyHostGuestLeft(r);
            sendRoomProbeState(r);
            broadcastSpectateState(r);
            broadcastSpectatorList(r);
            return;
        }

        if (!isSpectator) {
            sendError(ERR_BAD_REQ);
            return;
        }
        if (r.isFull()) {
            sendError(ERR_FULL);
            return;
        }
        r.removeSpectator(this);
        spectatorStreamRequested = false;
        spectatorRelayOpen = false;
        r.setGuest(this);
        isSpectator = false;
        sendJoinResult(true, r.getId(), r.getProtocolVersion(), r.getName(), (byte) 0, buildRoomJoinFlags(r));

        notifyRoomGuestJoined(r, playerName);
        sendRoomProbeState(r);
        broadcastSpectateState(r);
        broadcastSpectatorList(r);
    }

    private void handleKickGuest() throws IOException {
        if (!isHost || currentRoom == null) {
            sendError(ERR_NOT_HOST);
            return;
        }
        if (currentRoom.isGaming()) {
            sendError(ERR_NOT_READY);
            return;
        }
        ClientHandler guest = currentRoom.getGuest();
        if (guest == null) {
            sendError(ERR_NOT_FOUND);
            return;
        }
        guest.sendFrame(RespType.ROOM_EXITED.code, null);
        guest.currentRoom = null;
        guest.isHost = false;
        currentRoom.setGuest(null);
        logGuestFlow("KICKED", currentRoom, guest);
        notifyHostGuestLeft(currentRoom);
        sendRoomProbeState(currentRoom);
    }

    private void handleAskStart() throws IOException {
        if (currentRoom == null || isHost || isSpectator || !isCurrentRoomGuest()) {
            sendError(ERR_BAD_REQ);
            return;
        }
        if (currentRoom.isGaming()) {
            sendError(ERR_NOT_READY);
            return;
        }
        ClientHandler host = currentRoom.getHost();
        if (host == null) {
            sendError(ERR_NOT_FOUND);
            return;
        }
        host.sendFrame(RespType.CLIENT_WANT_START.code, null);
    }

    private void handleNatPort(int p) throws IOException {
        if (isSpectator) {
            sendError(ERR_NOT_ALLOWED);
            return;
        }
        if (p <= 0) {
            sendError(ERR_BAD_REQ);
            return;
        }
        natPort = p;
        observedNatIp1 = "";
        observedNatPort1 = -1;
        observedNatIp2 = "";
        observedNatPort2 = -1;
        unregisterProbeToken();
        probeToken = registerProbeToken(this);

        byte[] payload = new byte[10];
        writeU16To(payload, 0, p);
        writeU16To(payload, 2, probePort);
        writeU16To(payload, 4, probePort2);
        writeIntTo(payload, 6, probeToken);
        sendFrame(RespType.P2P_READY.code, payload);
        sendRoomProbeState(currentRoom);
    }

    private void handleP2POk() throws IOException {
        if (currentRoom == null || !currentRoom.isGaming()) {
            sendError(ERR_BAD_REQ);
            return;
        }
        if (!isCurrentRoomPlayer()) {
            sendError(ERR_NOT_ALLOWED);
            return;
        }

        Room room = currentRoom;
        // Late/duplicate acknowledgements are harmless. Never log or mutate relay state for them.
        if (!room.isP2pNegotiating() || room.isRelayMode() || room.isP2pEstablished()) return;
        if ((room.getHost() == this && room.isHostP2pOk())
                || (room.getGuest() == this && room.isGuestP2pOk())) return;
        boolean bothReady = room.markP2pOk(this);
        System.out.println("[P2P_OK][shard=" + shardId + "][room=" + room.getId() + "] from="
                + (isHost ? "HOST" : "GUEST")
                + " hostReady=" + room.isHostP2pOk()
                + " guestReady=" + room.isGuestP2pOk());

        // A direct socket being ready on one peer does not mean the other peer
        // has adopted/accepted its side yet. Keep the negotiation/fallback
        // timer alive until both peers acknowledge their direct socket.
        if (!bothReady) {
            return;
        }
        finishP2P(room);
    }

    private void handleP2PFail() throws IOException {
        if (currentRoom == null || !currentRoom.isGaming()) {
            sendError(ERR_BAD_REQ);
            return;
        }
        if (!isCurrentRoomPlayer()) {
            sendError(ERR_NOT_ALLOWED);
            return;
        }
        onP2PNegotiationFailed(currentRoom);
    }

    private void handleRelayReady(int relayEpoch) throws IOException {
        if (currentRoom == null || !currentRoom.isGaming() || !currentRoom.isRelayMode()) {
            sendError(ERR_BAD_REQ);
            return;
        }
        if (!isCurrentRoomPlayer()) {
            sendError(ERR_NOT_ALLOWED);
            return;
        }
        markRelayReady(currentRoom, relayEpoch);
    }

    private void handleReserveSpectate(boolean reserve) throws IOException {
        Room room = currentRoom;
        if (!isSpectator || room == null) {
            sendError(ERR_BAD_REQ);
            return;
        }
        if (!room.isGaming()) {
            sendError(ERR_NOT_READY);
            return;
        }
        if (!reserve) {
            sendError(ERR_BAD_REQ);
            return;
        }
        if (spectatorStreamRequested && spectatorRelayOpen) return;
        if (room.reconnect.state != RelayReconnect.NONE) {
            sendError(ERR_NOT_READY); // Retry after recovery; do not start a competing snapshot.
            return;
        }
        spectatorStreamRequested = true;
        spectatorRelayOpen = false;
        sendReserveSpectateAck(room, true);
        sendRelayStateToSpectator(room, this);
        if (spectatorRelayOpen && room.getProtocolVersion() >= (room.getName().startsWith("[COOP]") ? 3225 : 3214)) {
            byte[] request = {(byte) 240, 2};
            if (room.match != null) {
                room.match.input(2, request);
            } else {
                room.getHost().enqueueRaw(request);
            }
        }
    }

    private boolean tryBeginP2PNegotiation(Room room) {
        ClientHandler host = room.getHost();
        ClientHandler guest = room.getGuest();
        if (host == null || guest == null) return false;
        if (host.natPort <= 0 || guest.natPort <= 0) return false;
        if (!host.hasStableProbe() || !guest.hasStableProbe()) return false;

        byte[] toHost = buildP2pInfoPayload(room.getId(), guest);
        byte[] toGuest = buildP2pInfoPayload(room.getId(), host);
        synchronized (room) {
            room.resetP2pOk();
            room.setP2pNegotiating(true);
            room.setP2pEstablished(false);
            room.setRelayMode(false);
            room.setRelayEpoch(0);
            room.setHostRelayReady(false);
            room.setGuestRelayReady(false);
            room.setRelayDataOpen(false);
            room.setP2pReprobePending(false);
            room.setP2pAttempt(room.getP2pAttempt() + 1);
        }
        try {
            host.sendFrame(RespType.P2P_INFO.code, toHost);
            guest.sendFrame(RespType.P2P_INFO.code, toGuest);
        } catch (IOException e) {
            synchronized (room) {
                room.setP2pNegotiating(false);
            }
            return false;
        }
        long deadline = System.currentTimeMillis() + P2P_FALLBACK_MS;
        host.p2pFallbackDeadlineAtMillis = deadline;
        guest.p2pFallbackDeadlineAtMillis = deadline;
        return true;
    }

    private void onP2PNegotiationFailed(Room room) {
        ClientHandler host = room.getHost();
        ClientHandler guest = room.getGuest();
        if (host == null || guest == null) {
            beginRelayFallback(room);
            return;
        }

        boolean retryByReprobe = false;
        synchronized (room) {
            if (room.isP2pEstablished() || room.isRelayMode()) return;
            if (room.getP2pAttempt() < 2 && !room.isP2pReprobePending()) {
                room.setP2pNegotiating(false);
                room.setP2pReprobePending(true);
                retryByReprobe = true;
            }
        }

        if (!retryByReprobe) {
            beginRelayFallback(room);
            return;
        }

        host.p2pFallbackDeadlineAtMillis = System.currentTimeMillis() + P2P_FALLBACK_MS;
        guest.p2pFallbackDeadlineAtMillis = host.p2pFallbackDeadlineAtMillis;
        host.reissueProbeTicket();
        guest.reissueProbeTicket();
    }

    private void finishP2P(Room room) {
        ClientHandler host = room.getHost();
        ClientHandler guest = room.getGuest();
        if (host == null || guest == null) {
            beginRelayFallback(room);
            return;
        }
        if (!room.isHostP2pOk() || !room.isGuestP2pOk()) {
            System.out.println("[P2P] ignore premature finish room=" + room.getId()
                    + " hostReady=" + room.isHostP2pOk()
                    + " guestReady=" + room.isGuestP2pOk());
            return;
        }

        synchronized (room) {
            if (room.isRelayMode() || room.isP2pEstablished()) return;
            room.setP2pNegotiating(false);
            room.setP2pEstablished(true);
            room.setRelayMode(false);
            room.setRelayEpoch(0);
            room.setHostRelayReady(false);
            room.setGuestRelayReady(false);
            room.setRelayDataOpen(false);
        }
        host.p2pFallbackDeadlineAtMillis = 0;
        guest.p2pFallbackDeadlineAtMillis = 0;
        try {
            host.sendFrame(RespType.P2P_DONE.code, null);
            guest.sendFrame(RespType.P2P_DONE.code, null);
        } catch (IOException ignored) {
            beginRelayFallback(room);
        }
        System.out.println("[GAME_MODE][shard=" + shardId + "][room=" + room.getId() + "] P2P (p2p established)");
    }

    void beginRelayFallback(Room room) {
        ClientHandler host = room.getHost();
        ClientHandler guest = room.getGuest();
        if (host == null || guest == null) return;
        int relayEpoch;
        synchronized (room) {
            if (room.isRelayMode() || room.isP2pEstablished()) return;
            room.setP2pNegotiating(false);
            room.setP2pReprobePending(false);
            room.setRelayMode(true);
            room.setP2pEstablished(false);
            room.setHostRelayReady(false);
            room.setGuestRelayReady(false);
            room.setRelayDataOpen(false);
            relayEpoch = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
            room.setRelayEpoch(relayEpoch);
        }
        host.p2pFallbackDeadlineAtMillis = 0;
        guest.p2pFallbackDeadlineAtMillis = 0;
        host.resetSpectatorRelayAssembly();
        guest.resetSpectatorRelayAssembly();

        byte[] relayPayload = new byte[4];
        writeIntTo(relayPayload, 0, relayEpoch);
        try {
            host.sendFrame(RespType.RELAY_BEGIN.code, relayPayload);
            guest.sendFrame(RespType.RELAY_BEGIN.code, relayPayload);
            for (ClientHandler s : room.snapshotSpectators()) {
                if (s == null || s.closed || !s.spectatorStreamRequested) continue;
                s.sendFrame(RespType.RELAY_BEGIN.code, relayPayload);
            }
        } catch (IOException ignored) {
        }
        System.out.println("[GAME_MODE][shard=" + shardId + "][room=" + room.getId() + "] RELAY (relay fallback)");
    }

    private void markRelayReady(Room room, int relayEpoch) throws IOException {
        boolean shouldOpenRelay = false;
        int openEpoch = relayEpoch;
        ClientHandler host = null;
        ClientHandler guest = null;

        synchronized (room) {
            if (!room.isRelayMode()) return;
            if (relayEpoch != room.getRelayEpoch()) return;
            if (isHost) room.setHostRelayReady(true);
            else room.setGuestRelayReady(true);
            if (room.isHostRelayReady() && room.isGuestRelayReady() && !room.isRelayDataOpen()) {
                room.setRelayDataOpen(true);
                shouldOpenRelay = true;
                openEpoch = room.getRelayEpoch();
                host = room.getHost();
                guest = room.getGuest();
            }
        }
        if (!shouldOpenRelay || host == null || guest == null) return;

        byte[] payload = new byte[4];
        writeIntTo(payload, 0, openEpoch);
        if (room.match != null) {
            room.match.opened();
            host.sendFrame(RespType.RELAY_GO.code, ByteBuffer.allocate(5).put(payload).put((byte) 0).array());
            guest.sendFrame(RespType.RELAY_GO.code, ByteBuffer.allocate(5).put(payload).put((byte) 1).array());
        } else {
            host.sendFrame(RespType.RELAY_GO.code, payload);
            guest.sendFrame(RespType.RELAY_GO.code, payload);
        }
        for (ClientHandler s : room.snapshotSpectators()) {
            if (s == null || s.closed || !s.spectatorStreamRequested) continue;
            try {
                s.sendFrame(RespType.RELAY_GO.code, payload);
                s.spectatorRelayOpen = true;
            } catch (IOException ignored) {
            }
        }
        host.enableRelayWith(room.match == null ? guest : null);
        guest.enableRelayWith(room.match == null ? host : null);
        System.out.println("[GAME_MODE][shard=" + shardId + "][room=" + room.getId() + "] RELAY_GO epoch=" + openEpoch);
    }

    private void enableRelayWith(ClientHandler peer) {
        this.relayPeer = peer;
        this.relayDataMode = true;
        resetSpectatorRelayAssembly();
    }

    private boolean isRawRelayStreamOpen(Room room) {
        if (relayDataMode) return true;
        return isSpectator && spectatorRelayOpen;
    }

    private static boolean canSendRoomControl(ClientHandler target, Room room) {
        return target != null && !target.closed && !target.isRawRelayStreamOpen(room);
    }

    private static void sendRoomControl(ClientHandler target, Room room, RespType type, byte[] payload) {
        if (!canSendRoomControl(target, room)) return;
        try {
            target.sendFrame(type.code, payload);
        } catch (IOException ignored) {
        }
    }

    private void sendJoinResult(boolean ok, int roomId, int roomVersion, String hostName, byte role, byte roomFlags) throws IOException {
        byte[] hostNameBytes = hostName == null ? new byte[0] : hostName.getBytes(StandardCharsets.UTF_8);
        int hostNameLen = Math.min(255, hostNameBytes.length);
        byte[] payload = new byte[1 + 4 + 4 + 1 + hostNameLen + 1 + 1];
        payload[0] = (byte) (ok ? 1 : 0);
        writeIntTo(payload, 1, roomId);
        writeIntTo(payload, 5, roomVersion);
        payload[9] = (byte) hostNameLen;
        if (hostNameLen > 0) System.arraycopy(hostNameBytes, 0, payload, 10, hostNameLen);
        payload[10 + hostNameLen] = role;
        payload[11 + hostNameLen] = roomFlags;
        sendFrame(RespType.JOIN_RESULT.code, payload);
    }

    private void sendSpectateState(Room room) throws IOException {
        if (room == null) return;
        byte[] payload = new byte[6];
        writeIntTo(payload, 0, room.getId());
        payload[4] = (byte) (room.isSpectateAllowed() ? 1 : 0);
        payload[5] = (byte) (room.isForceRelay() ? 1 : 0);
        sendFrame(RespType.SPECTATE_STATE.code, payload);
    }

    private void broadcastSpectateState(Room room) {
        if (room == null) return;
        byte[] payload = new byte[6];
        writeIntTo(payload, 0, room.getId());
        payload[4] = (byte) (room.isSpectateAllowed() ? 1 : 0);
        payload[5] = (byte) (room.isForceRelay() ? 1 : 0);

        ClientHandler host = room.getHost();
        ClientHandler guest = room.getGuest();
        sendRoomControl(host, room, RespType.SPECTATE_STATE, payload);
        sendRoomControl(guest, room, RespType.SPECTATE_STATE, payload);
    }

    private void broadcastSpectatorList(Room room) {
        if (room == null) return;
        byte[] payload = buildSpectatorListPayload(room);
        if (payload == null) return;
        ClientHandler host = room.getHost();
        ClientHandler guest = room.getGuest();
        sendRoomControl(host, room, RespType.SPECTATOR_LIST, payload);
        sendRoomControl(guest, room, RespType.SPECTATOR_LIST, payload);
        for (ClientHandler s : activeSpectators(room)) {
            sendRoomControl(s, room, RespType.SPECTATOR_LIST, payload);
        }
    }

    private void sendSpectatorListTo(Room room, ClientHandler target) {
        if (room == null || target == null || target.closed) return;
        byte[] payload = buildSpectatorListPayload(room);
        if (payload == null) return;
        sendRoomControl(target, room, RespType.SPECTATOR_LIST, payload);
    }

    private byte[] buildSpectatorListPayload(Room room) {
        if (room == null) return null;
        int roomId = room.getId();
        ArrayList<ClientHandler> specs = activeSpectators(room);
        int totalCount = Math.min(255, specs.size());
        int namesToSend = Math.min(MAX_SPECTATOR_NAMES_IN_ROOM, specs.size());
        ArrayList<byte[]> names = new ArrayList<>(namesToSend);
        int payloadLen = SPECTATOR_LIST_BASE_PAYLOAD_BYTES;
        for (int i = 0; i < namesToSend; i++) {
            String n = specs.get(i).playerName == null ? "" : specs.get(i).playerName;
            byte[] nb = n.getBytes(StandardCharsets.UTF_8);
            int nl = Math.min(255, nb.length);
            byte[] clipped = new byte[nl];
            if (nl > 0) System.arraycopy(nb, 0, clipped, 0, nl);
            names.add(clipped);
            payloadLen += 1 + nl;
        }

        byte[] payload = new byte[payloadLen];
        writeIntTo(payload, 0, roomId);
        payload[4] = (byte) totalCount;
        int off = 5;
        for (byte[] nb : names) {
            payload[off++] = (byte) nb.length;
            if (nb.length > 0) {
                System.arraycopy(nb, 0, payload, off, nb.length);
                off += nb.length;
            }
        }
        return payload;
    }

    private ArrayList<ClientHandler> activeSpectators(Room room) {
        ArrayList<ClientHandler> specs = new ArrayList<>();
        for (ClientHandler s : room.snapshotSpectators()) {
            if (s == null || s.closed) continue;
            specs.add(s);
        }
        return specs;
    }

    private void sendError(byte errCode) throws IOException {
        sendFrame(RespType.ERROR.code, new byte[]{errCode});
    }

    private void sendFrame(byte respType, byte[] payload) throws IOException {
        if (closed) throw new IOException("channel closed");
        int len = payload == null ? 0 : payload.length;
        if (len > MAX_FRAME_PAYLOAD_BYTES) throw new IOException("payload too large: " + len);
        ByteBuffer b = ByteBuffer.allocate(1 + 2 + len);
        b.put(respType);
        b.put((byte) ((len >>> 8) & 0xFF));
        b.put((byte) (len & 0xFF));
        if (len > 0) b.put(payload);
        b.flip();
        ensureWriteCapacity(b.remaining());
        writeQ.add(b);
        refreshInterestOps();
    }

    void enqueueRaw(byte[] raw) throws IOException {
        if (closed) throw new IOException("channel closed");
        if (raw.length == 0) return;
        ByteBuffer b = ByteBuffer.wrap(raw);
        ensureWriteCapacity(b.remaining());
        writeQ.add(b);
        refreshInterestOps();
    }

    private void ensureWriteCapacity(int addBytes) throws IOException {
        if (writeOverflow || retainedWriteBytes + addBytes > MAX_PENDING_WRITE_BYTES
                || writeQ.size() >= MAX_PENDING_WRITE_BUFFERS || !WRITE_BUDGET.reserve(addBytes)) {
            writeOverflow = true;
            throw new IOException("Write queue budget exceeded");
        }
        retainedWriteBytes += addBytes;
    }

    static long queuedWriteBytes() { return WRITE_BUDGET.bytes(); }
    static int queuedWriteBuffers() { return WRITE_BUDGET.buffers(); }

    private void refreshInterestOps() {
        if (key == null || !key.isValid()) return;
        int ops = SelectionKey.OP_READ;
        if (!writeQ.isEmpty()) ops |= SelectionKey.OP_WRITE;
        key.interestOps(ops);
    }

    boolean isProbeReady() {
        return natPort > 0 && hasStableProbe();
    }

    private static int registerProbeToken(ClientHandler handler) {
        int token;
        do {
            token = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
        } while (PROBE_WAITERS.putIfAbsent(token, handler) != null);
        return token;
    }

    private void unregisterProbeToken() {
        int token = probeToken;
        if (token != 0) {
            PROBE_WAITERS.remove(token, this);
            probeToken = 0;
        }
    }

    private void applyProbe(ObservedProbe probe, int probeIndex) {
        if (probe == null || probe.token != probeToken) return;
        String ip = probe.ip;
        int port = probe.port;
        if (probeIndex == 2) {
            observedNatIp2 = ip;
            observedNatPort2 = port;
        } else {
            observedNatIp1 = ip;
            observedNatPort1 = port;
        }
        sendRoomProbeState(currentRoom);
        maybeContinueReprobeP2P();
    }

    private record ObservedProbe(int token, String ip, int port) {}

    private void maybeContinueReprobeP2P() {
        Room room = currentRoom;
        if (room == null) return;
        ClientHandler host = room.getHost();
        ClientHandler guest = room.getGuest();
        if (host == null || guest == null) return;
        boolean shouldRetry = false;
        synchronized (room) {
            if (!room.isGaming() || room.isRelayMode() || room.isP2pEstablished()) return;
            if (!room.isP2pReprobePending()) return;
            if (host.hasStableProbe() && guest.hasStableProbe()) {
                room.setP2pReprobePending(false);
                shouldRetry = true;
            }
        }
        if (shouldRetry) {
            tryBeginP2PNegotiation(room);
        }
    }

    private synchronized boolean hasStableProbe() {
        return observedNatPort1 > 0 && observedNatPort2 > 0
                && !observedNatIp1.isEmpty() && !observedNatIp2.isEmpty()
                && observedNatPort1 == observedNatPort2
                && Objects.equals(observedNatIp1, observedNatIp2);
    }

    private synchronized String getStableNatIp() {
        return hasStableProbe() ? observedNatIp1 : "";
    }

    private synchronized int getStableNatPort() {
        return hasStableProbe() ? observedNatPort1 : -1;
    }

    private byte[] buildP2pInfoPayload(int roomId, ClientHandler peer) {
        String ip = peer.getStableNatIp();
        if (ip == null || ip.isEmpty()) ip = "0.0.0.0";
        byte[] ipBytes = ip.getBytes(StandardCharsets.UTF_8);
        int ipLen = Math.min(255, ipBytes.length);
        byte[] p = new byte[4 + 1 + ipLen + 2 + 1];
        int off = 0;
        writeIntTo(p, off, roomId);
        off += 4;
        p[off++] = (byte) ipLen;
        System.arraycopy(ipBytes, 0, p, off, ipLen);
        off += ipLen;
        writeU16To(p, off, peer.getStableNatPort());
        off += 2;
        int timeoutSec = Math.max(1, (int) (P2P_FALLBACK_MS / 1000));
        p[off] = (byte) timeoutSec;
        return p;
    }

    private void sendRoomProbeState(Room room) {
        if (room == null) return;
        ClientHandler host;
        ClientHandler guest;
        int roomId;
        boolean hostReady;
        boolean guestReady;
        synchronized (room) {
            host = room.getHost();
            guest = room.getGuest();
            roomId = room.getId();
            hostReady = host != null && host.isProbeReady();
            guestReady = guest != null && guest.isProbeReady();
        }

        byte[] payload = new byte[6];
        writeIntTo(payload, 0, roomId);
        payload[4] = (byte) (hostReady ? 1 : 0);
        payload[5] = (byte) (guestReady ? 1 : 0);

        sendRoomControl(host, room, RespType.ROOM_PROBE_STATE, payload);
        if (guest != host) {
            sendRoomControl(guest, room, RespType.ROOM_PROBE_STATE, payload);
        }
    }

    private byte[] buildRoomListPayload() {
        ArrayList<Room> list = new ArrayList<>();
        int pinned = 0;
        boolean requestIdentity = false;
        for (Room r : rm.allRooms()) {
            if (currentRoom == null && r.getProtocolVersion() >= RelayReconnect.PLAYER_ID_VERSION
                    && canReconnect(r, lobbyPlayerId)) {
                if (lobbyPlayerId == null) {
                    requestIdentity = true;
                } else if (pinned < 255) {
                    // Reserve a slot even if this room was created after the first 255.
                    if (list.size() == 255) list.remove(254);
                    list.add(pinned++, r);
                    continue;
                }
            }
            if (list.size() >= 255) continue;
            boolean hasGuestSlot = !r.isGaming() && !r.isFull();
            boolean hasSpectateSlot = r.isSpectateAllowed() && r.spectatorCount() < MAX_SPECTATORS_PER_ROOM;
            if (!hasGuestSlot && !hasSpectateSlot && r.reconnect.state == RelayReconnect.NONE) continue;
            list.add(r);
        }
        // Optional ROOM_LIST trailer: QUERY_RECONNECT alone requests identification;
        // otherwise only the matching room IDs follow it, never a player's UUID.
        int total = 1 + (requestIdentity || pinned > 0 ? 1 + 4 * pinned : 0);
        for (Room r : list) {
            byte[] nb = r.getName().getBytes(StandardCharsets.UTF_8);
            total += 4 + 1 + 4 + 1 + Math.min(255, nb.length);
        }
        byte[] p = new byte[total];
        p[0] = (byte) list.size();
        int off = 1;
        for (Room r : list) {
            writeIntTo(p, off, r.getId());
            off += 4;
            int flags = 0;
            if (r.isFull()) flags |= 1;
            if (r.isGaming()) flags |= 2;
            ClientHandler host = r.getHost();
            ClientHandler guest = r.getGuest();
            if (host != null && host.isProbeReady()) flags |= 4;
            if (guest != null && guest.isProbeReady()) flags |= 8;
            if (r.isSpectateAllowed()) flags |= 16;
            if (r.isForceRelay()) flags |= 32;
            if (r.reconnect.state != RelayReconnect.NONE) flags |= 64;
            if (r.reconnect.state != RelayReconnect.NONE && r.reconnect.state != RelayReconnect.WAITING
                    && !canReconnect(r, lobbyPlayerId)) {
                flags |= 128;
            }
            p[off++] = (byte) flags;
            writeIntTo(p, off, r.getProtocolVersion());
            off += 4;
            byte[] nb = r.getName().getBytes(StandardCharsets.UTF_8);
            int nlen = Math.min(255, nb.length);
            p[off++] = (byte) nlen;
            System.arraycopy(nb, 0, p, off, nlen);
            off += nlen;
        }
        if (requestIdentity || pinned > 0) {
            p[off++] = MsgType.QUERY_RECONNECT.code;
            for (int i = 0; i < pinned; ++i) {
                writeIntTo(p, off, list.get(i).getId());
                off += 4;
            }
        }
        return p;
    }

    private void notifyGuestRoomExited(Room room) {
        ClientHandler guest = room.getGuest();
        if (guest == null) return;
        if (room.isGaming() && room.isRelayMode()) return;
        try {
            guest.sendFrame(RespType.ROOM_EXITED.code, null);
        } catch (IOException ignored) {
        }
        guest.currentRoom = null;
        guest.isHost = false;
    }

    private void notifyHostGuestLeft(Room room) {
        if (room == null) return;
        byte[] p = new byte[4];
        writeIntTo(p, 0, room.getId());
        ClientHandler host = room.getHost();
        sendRoomControl(host, room, RespType.GUEST_LEFT, p);
        for (ClientHandler s : room.snapshotSpectators()) {
            sendRoomControl(s, room, RespType.GUEST_LEFT, p);
        }
    }

    private void notifyRoomGuestJoined(Room room, String guestName) {
        if (room == null) return;
        byte[] guestNameBytes = guestName == null ? new byte[0] : guestName.getBytes(StandardCharsets.UTF_8);
        int guestNameLen = Math.min(255, guestNameBytes.length);
        byte[] p = new byte[4 + 1 + guestNameLen];
        writeIntTo(p, 0, room.getId());
        p[4] = (byte) guestNameLen;
        if (guestNameLen > 0) {
            System.arraycopy(guestNameBytes, 0, p, 5, guestNameLen);
        }
        ClientHandler host = room.getHost();
        sendRoomControl(host, room, RespType.GUEST_JOINED, p);
        for (ClientHandler s : room.snapshotSpectators()) {
            sendRoomControl(s, room, RespType.GUEST_JOINED, p);
        }
    }

    void closeHostedRoom(Room room) {
        rm.removeRoom(room.getId());
        AnalyticsCollector.onRoomClosed(room.getId());
    }

    void detachHosted(String reason) {
        currentRoom = null;
        close(reason);
    }

    private void cleanupOnDisconnect() {
        Room room = currentRoom;
        currentRoom = null;
        relayDataMode = false;
        relayPeer = null;
        spectatorRelayOpen = false;
        resetSpectatorRelayAssembly();
        if (room == null) {
            isHost = false;
            isSpectator = false;
            return;
        }
        if (isSpectator) {
            room.removeSpectator(this);
            spectatorStreamRequested = false;
            spectatorRelayOpen = false;
            broadcastSpectatorList(room);
            isSpectator = false;
            isHost = false;
            return;
        }
        if (room.match != null) {
            room.match.disconnected(this, playerId);
            return;
        }
        if (isHost) {
            room.reconnect.state = RelayReconnect.CLOSING;
            ClientHandler pending = room.reconnect.candidate;
            room.reconnect.candidate = null;
            if (pending != null) { pending.currentRoom = null; pending.close(); }
            ClientHandler playingGuest = room.getGuest();
            if (room.isGaming() && room.isRelayMode() && room.getProtocolVersion() >= RelayReconnect.VERSION && playingGuest != null) {
                playingGuest.currentRoom = null;
                playingGuest.close();
            }
            notifyGuestRoomExited(room);
            for (ClientHandler s : room.snapshotSpectators()) {
                if (s == null) continue;
                if (room.isGaming()) {
                    // In-game spectator channels are carrying raw battle stream.
                    // Do not inject control frames; force EOF by closing socket.
                    s.close();
                } else {
                    try {
                        s.sendFrame(RespType.ROOM_EXITED.code, null);
                    } catch (IOException ignored) {
                    }
                    s.currentRoom = null;
                    s.isHost = false;
                    s.isSpectator = false;
                }
            }
            rm.removeRoom(room.getId());
            AnalyticsCollector.onRoomClosed(room.getId());
        } else if (room.reconnect.candidate == this) {
            failReconnect(room);
        } else if (room.isGaming() && room.isRelayMode() && room.getProtocolVersion() >= RelayReconnect.VERSION
                && room.getGuest() == this && room.reconnect.state == RelayReconnect.NONE) {
            if (playerId == null) {
                // Legacy clients still use relay heartbeats, but cannot authenticate a reconnect.
                room.getHost().close("guest disconnected without a player identity");
            } else {
                room.reconnect.guestName = playerName;
                room.reconnect.guestId = playerId;
                room.setGuest(null);
                room.getHost().relayPeer = null;
                room.reconnect.begin();
                reconnectState(room.getHost(), room);
            }
        } else if (!room.isGaming() && room.getGuest() == this) {
            room.setGuest(null);
            logGuestFlow("LEFT_DISCONNECT", room, this);
            notifyHostGuestLeft(room);
            sendRoomProbeState(room);
        }
        isHost = false;
        isSpectator = false;
        spectatorStreamRequested = false;
        spectatorRelayOpen = false;
    }

    private void kickFromRoomByIdle() {
        Room room = currentRoom;
        if (room == null) return;
        if (room.isGaming()) return;

        if (isHost) {
            notifyGuestRoomExited(room);
            for (ClientHandler s : room.snapshotSpectators()) {
                if (s == null) continue;
                try {
                    s.sendFrame(RespType.ROOM_EXITED.code, null);
                } catch (IOException ignored) {
                }
                s.currentRoom = null;
                s.isHost = false;
                s.isSpectator = false;
            }
            rm.removeRoom(room.getId());
            AnalyticsCollector.onRoomClosed(room.getId());
        } else if (!room.isGaming() && room.getGuest() == this) {
            room.setGuest(null);
            logGuestFlow("LEFT_IDLE", room, this);
            notifyHostGuestLeft(room);
            sendRoomProbeState(room);
        } else if (room.isGaming()) {
            // In-game idle is handled by transport activity; keep current behavior here.
            return;
        }

        try {
            sendFrame(RespType.ROOM_EXITED.code, null);
        } catch (IOException ignored) {
        }

        currentRoom = null;
        isHost = false;
        isSpectator = false;
        spectatorStreamRequested = false;
        spectatorRelayOpen = false;
        p2pFallbackDeadlineAtMillis = 0L;
        relayDataMode = false;
        relayPeer = null;
        resetSpectatorRelayAssembly();
    }

    void onRoomRemovedByServer() {
        Room room = currentRoom;
        if (room == null) return;
        try {
            sendFrame(RespType.ROOM_EXITED.code, null);
        } catch (IOException ignored) {
        }
        currentRoom = null;
        isHost = false;
        isSpectator = false;
        spectatorStreamRequested = false;
        spectatorRelayOpen = false;
        p2pFallbackDeadlineAtMillis = 0L;
        relayDataMode = false;
        relayPeer = null;
        resetSpectatorRelayAssembly();
    }

    private void touchActivity() {
        lastActiveAtMillis = System.currentTimeMillis();
    }

    private synchronized void reissueProbeTicket() {
        if (closed || natPort <= 0) return;
        observedNatIp1 = "";
        observedNatPort1 = -1;
        observedNatIp2 = "";
        observedNatPort2 = -1;
        unregisterProbeToken();
        probeToken = registerProbeToken(this);

        byte[] payload = new byte[10];
        writeU16To(payload, 0, natPort);
        writeU16To(payload, 2, probePort);
        writeU16To(payload, 4, probePort2);
        writeIntTo(payload, 6, probeToken);
        try {
            sendFrame(RespType.P2P_READY.code, payload);
        } catch (IOException ignored) {
        }
    }

    private void logGuestFlow(String action, Room room, ClientHandler guest) {
        if (room == null || guest == null) return;
        ClientHandler host = room.getHost();
        String hostName = (host == null || host.playerName == null || host.playerName.isEmpty()) ? "unknown" : host.playerName;
        String guestName = (guest.playerName == null || guest.playerName.isEmpty()) ? "unknown" : guest.playerName;
        boolean hostP2P = host != null && host.isProbeReady();
        boolean guestP2P = guest.isProbeReady();
        System.out.println(
                "[ROOM_GUEST_" + action + "][shard=" + shardId + "][room=" + room.getId() + "] host='" + hostName +
                        "' guest='" + guestName + "' hostP2P=" + hostP2P + " guestP2P=" + guestP2P
        );
    }

    private static int u8(byte b) {
        return b & 0xFF;
    }

    private static byte buildRoomJoinFlags(Room room) {
        int flags = 0;
        if (room != null && room.isGaming()) {
            flags |= 1;
        }
        return (byte) flags;
    }

    private void sendRelayStateToSpectator(Room room, ClientHandler spectator) throws IOException {
        if (room == null || spectator == null || spectator.closed || !spectator.isSpectator || !spectator.spectatorStreamRequested) {
            return;
        }
        if (!room.isRelayMode()) {
            return;
        }
        int relayEpoch = room.getRelayEpoch();
        if (relayEpoch == 0) {
            return;
        }

        byte[] payload = new byte[4];
        writeIntTo(payload, 0, relayEpoch);
        spectator.sendFrame(RespType.RELAY_BEGIN.code, payload);
        if (room.isRelayDataOpen()) {
            spectator.sendFrame(RespType.RELAY_GO.code, payload);
            spectator.spectatorRelayOpen = true;
        }
    }

    private void sendReserveSpectateAck(Room room, boolean reserve) throws IOException {
        if (room == null) return;
        byte[] payload = new byte[11];
        writeIntTo(payload, 0, room.getId());
        payload[4] = (byte) (reserve ? 1 : 0);
        payload[5] = (byte) (room.isRelayMode() ? 1 : 0);
        payload[6] = (byte) (room.isRelayDataOpen() ? 1 : 0);
        writeIntTo(payload, 7, room.getRelayEpoch());
        sendFrame(RespType.RESERVE_SPECTATE_ACK.code, payload);
    }

    private static void writeIntTo(byte[] b, int off, int v) {
        b[off] = (byte) ((v >>> 24) & 0xFF);
        b[off + 1] = (byte) ((v >>> 16) & 0xFF);
        b[off + 2] = (byte) ((v >>> 8) & 0xFF);
        b[off + 3] = (byte) (v & 0xFF);
    }

    private static void writeU16To(byte[] b, int off, int v) {
        b[off] = (byte) ((v >>> 8) & 0xFF);
        b[off + 1] = (byte) (v & 0xFF);
    }
}
