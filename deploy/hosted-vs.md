# Server-hosted Internet VS (room protocol 3239)

Use matching builds of the relay and the game. The relay starts one native
Lawn process per match on the same machine. The room creator (seat 0) chooses
the map and battle settings. Both players connect as clients, and either seat
can choose either side. LAN, co-op and ordinary 3238 rooms keep their existing
host model.

## Windows example

Build the game (Windows x64 Release, target Lawn) and keep its runtime DLLs
beside Lawn.exe. From the relay repository, with JDK 17+ and Maven available:

~~~powershell
$game = 'E:/DevProjects/PlantsVsZombies-TV'
$env:PVZ_MATCH_ENGINE = "$game/build/windows-x64-release/bin/Release/Lawn.exe"
$env:PVZ_MATCH_ASSETS = "$game/assets"
mvn package
java '-Dpvz.match.limit=4' '-Dpvz.match.startup.limit=2' -jar target/PvZ-TV-server.jar --base=8888 --shards=1
~~~

Use absolute paths. Both environment variables must be present in the Java
service environment; without them 3239 room creation is disabled. The limit is
per JVM, not per shard. Start small and measure memory and CPU per worker.
The service account needs execute access to the engine, read access to matching
assets, and a writable private temp directory. Do not expose the worker port:
Java opens a per-match loopback listener, passes a one-use token, and closes
the listener after accept. Normal exits remove the temporary working directory;
worker failures log its path for diagnosis. Use the relay's usual persistent
working directory for the metrics database.

## Clients

Internet VS creation defaults to server hosting. No client configuration is
required. Remove any previous explicit SEXY_HOSTED_VS=0 override. The game
checks assets/files/setup.env before assets/setup.env.
On both updated clients, select Internet VS and the same relay
address (127.0.0.1:8888 on the server machine, or the server's reachable IPv4
address from other devices). Joining an existing hosted room automatically
uses its protocol. Do not use direct LAN connect. To create player-hosted
rooms on a legacy relay, set SEXY_HOSTED_VS=0 in setup.env and restart.

## Match lifecycle

- `pvz.match.limit` (default 4) counts all admitted matches, including queued
  and starting matches. When full, START returns ERR_FULL; lobbies are unaffected.
- `pvz.match.startup.limit` (default 2, minimum 1) limits simultaneous engine
  launches across all shards. Starts wait in FIFO order without spawning a
  worker. A slot is reused after the engine connects and authenticates, or
  after a failed launch is cleaned up. Playing matches do not hold startup slots.
- Queueing is limited to 20 seconds. Native startup then gets 45 seconds and
  relay readiness up to 20 seconds, with a 65-second overall budget to stay
  below the 3239 client timeout. Disconnecting while queued cancels the start.
  Hosted rooms never negotiate direct P2P play.
- The client does not choose its seat in gameplay packets. Java tags each input
  with its connection's seat. Only the engine sends public gameplay events,
  private input replies and the final record. Plant deaths use the existing
  authoritative death event; there is no continuous plant HP stream.
- Either or both players can rejoin a resumable board using their original
  identities. Both seats share 60 seconds from the first detected disconnect;
  retries do not extend it. Each available seat is pinned in its player's lobby.
  Simultaneous joins restore one snapshot at a time. The board remains frozen
  until both seats are restored. During active play, if only one seat is back
  at expiry the other concedes. With neither seat restored, the room closes
  without a result. Nonresumable scenes cannot be recovered.
- Each room runs one match (two-hour upper bound). The worker sends its result
  over its local channel before the winner notification. The public metrics
  endpoint rejects 3239 and reserved hosted- IDs regardless of the legacy
  metrics allowlist. Start another room for a rematch.

## Verification

With both variables set, run the following from the relay repository:

~~~powershell
mvn '-Dtest=ServerIntegrationTest#hosted*' test
~~~

These tests launch the relay and the real game worker with two protocol clients.
They exercise quick play, seat-private input, individual and overlapping rejoins,
lobby pinning, interrupted joins, repeated concession, real 60-second timeouts,
database results and process exit. Without the environment variables Maven
skips the hosted tests. They do not
exercise graphical clients, prolonged gameplay, or load under concurrent rooms.
