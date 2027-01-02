package org.marshive;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.marshive.SeedTypeNames.Card;

final class MetricsStore {
    private static final String DB_DIR = "data";
    private static final String DB_PATH = DB_DIR + File.separator + "pvz_metrics.db";
    private static final String DB_URL = "jdbc:sqlite:" + DB_PATH;
    private static final String UTC_NOW_SQL = "strftime('%Y-%m-%dT%H:%M:%SZ','now')";

    private static Connection conn;
    private static volatile boolean initialized = false;
    // A new process or a completed schema repair must also invalidate open pages.
    private static final String DASHBOARD_EPOCH = UUID.randomUUID().toString();
    private static volatile String dashboardRevision = DASHBOARD_EPOCH + "-init";

    static boolean schemaReady() {
        return initialized;
    }

    static String dashboardRevision() {
        return dashboardRevision;
    }

    private MetricsStore() {
    }

    enum RecordResult {
        OK,
        DUPLICATE,
        FAILED
    }

    static void initializeAsync() {
        // Historical side repair / deck rebuild can be expensive on a large database.
        // Never block the dashboard HTTP port from coming online while it runs.
        Thread metricsInitThread = new Thread(() -> {
            System.out.println("[METRICS_DB] background initialization started");
            if (!initialize()) {
                System.out.println("[METRICS_DB] background initialization failed; historical side repair was not applied");
            } else {
                System.out.println("[METRICS_DB] background initialization finished");
            }
        }, "pvz-metrics-init");
        metricsInitThread.setDaemon(true);
        metricsInitThread.start();
    }

    static boolean initialize() {
        synchronized (MetricsStore.class) {
            return ensureInit();
        }
    }

    static RecordResult recordMatch(String settleId, int roomId, boolean plantWin, int mainCounter, List<AnalyticsCollector.MatchEvent> events, AnalyticsCollector.SettlementMeta meta) {
        synchronized (MetricsStore.class) {
            if (!ensureInit()) return RecordResult.FAILED;
            try {
                conn.setAutoCommit(false);
                long matchId = insertMatchResult(settleId, roomId, plantWin ? "PLANT" : "ZOMBIE", mainCounter, meta);
                insertMatchEvents(matchId, events);
                insertMatchDecks(matchId, events, meta);
                insertCardUsage(matchId, meta == null ? null : meta.usages);
                upsertCardStatsFromEvents(events, plantWin);
                conn.commit();
                if (meta == null || "NORMAL".equals(meta.gameMode)) {
                    dashboardRevision = DASHBOARD_EPOCH + "-" + matchId;
                }
                return RecordResult.OK;
            } catch (SQLException e) {
                try {
                    conn.rollback();
                } catch (SQLException ignored) {
                }
                if (isDuplicateSettleId(e)) {
                    return RecordResult.DUPLICATE;
                }
                System.out.println("[METRICS_DB] recordMatch failed: " + e.getMessage());
                return RecordResult.FAILED;
            } finally {
                try {
                    conn.setAutoCommit(true);
                } catch (SQLException ignored) {
                }
            }
        }
    }

    private static long insertMatchResult(String settleId, int roomId, String winner, int mainCounter, AnalyticsCollector.SettlementMeta meta) throws SQLException {
        int frames = Math.max(mainCounter, 0);
        String sql = "INSERT INTO match_results(settle_id, room_id, winner, duration_text, bg, battle_type, game_mode, extra_packet, extended_seeds, ban_mode, balance_patch, mower_loss, target_loss, sunflower_loss, grave_loss, plant_name, zombie_name, netplay_version, finished_at) " +
                "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, " + UTC_NOW_SQL + ")";
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, settleId);
            ps.setInt(2, roomId);
            ps.setString(3, winner);
            ps.setString(4, formatDurationMMSS(frames));
            ps.setString(5, mapBg(meta == null ? -1 : meta.background));
            ps.setString(6, mapBattleType(meta == null ? -1 : meta.battleType));
            ps.setString(7, meta == null ? "NORMAL" : meta.gameMode);
            ps.setString(8, boolText(meta != null && meta.addonExtraPackets));
            ps.setString(9, boolText(meta != null && meta.addonExtraSeeds));
            ps.setString(10, boolText(meta != null && meta.addonBanMode));
            ps.setString(11, boolText(meta != null && meta.addonBalancePatch));
            ps.setInt(12, meta == null ? 0 : meta.mowerLoss);
            ps.setInt(13, meta == null ? 0 : meta.targetLoss);
            ps.setInt(14, meta == null ? 0 : meta.sunflowerLoss);
            ps.setInt(15, meta == null ? 0 : meta.graveLoss);
            ps.setString(16, clipName(meta == null ? "" : meta.plantName));
            ps.setString(17, clipName(meta == null ? "" : meta.zombieName));
            ps.setLong(18, meta == null ? 0 : meta.netplayVersion);
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                if (rs.next()) return rs.getLong(1);
            }
        }
        throw new SQLException("No generated key for match_results");
    }

    private static void insertCardUsage(long matchId, List<AnalyticsCollector.CardUsage> usages) throws SQLException {
        if (usages == null || usages.isEmpty()) return;
        String sql = "INSERT INTO match_card_usage(match_id, side, card_category, card_id, seed_name, use_count, created_at) VALUES(?, ?, ?, ?, ?, ?, " + UTC_NOW_SQL + ")";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (AnalyticsCollector.CardUsage u : usages) {
                ps.setLong(1, matchId);
                ps.setString(2, u.side());
                ps.setString(3, u.card().category().name());
                ps.setInt(4, u.card().id());
                ps.setString(5, u.card().name());
                ps.setInt(6, u.useCount());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static void insertMatchDecks(long matchId, List<AnalyticsCollector.MatchEvent> events, AnalyticsCollector.SettlementMeta meta) throws SQLException {
        DeckBuild deckBuild = buildDecksFromEvents(events, meta);
        String sql = "INSERT INTO match_decks(match_id, side, deck_ids, created_at) VALUES(?, ?, ?, " + UTC_NOW_SQL + ")";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            if (deckBuild.plantDeck.size() == deckBuild.slotCount) {
                ps.setLong(1, matchId);
                ps.setString(2, "PLANT");
                ps.setString(3, normalizeDeckIds(deckBuild.plantDeck));
                ps.addBatch();
            }
            if (deckBuild.zombieDeck.size() == deckBuild.slotCount) {
                ps.setLong(1, matchId);
                ps.setString(2, "ZOMBIE");
                ps.setString(3, normalizeDeckIds(deckBuild.zombieDeck));
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static void insertMatchEvents(long matchId, List<AnalyticsCollector.MatchEvent> events) throws SQLException {
        if (events == null || events.isEmpty()) return;
        String sql = "INSERT INTO match_card_events(match_id, seq, side, event_type, card_category, card_id, seed_name, created_at) " +
                "VALUES(?, ?, ?, ?, ?, ?, ?, " + UTC_NOW_SQL + ")";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (AnalyticsCollector.MatchEvent e : events) {
                ps.setLong(1, matchId);
                ps.setInt(2, e.seq());
                ps.setString(3, e.side());
                ps.setString(4, e.eventType());
                ps.setString(5, e.card().category().name());
                ps.setInt(6, e.card().id());
                ps.setString(7, e.card().name());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static void upsertCardStatsFromEvents(List<AnalyticsCollector.MatchEvent> events, boolean plantWin) throws SQLException {
        if (events == null || events.isEmpty()) return;
        Set<Card> plantPicked = new java.util.LinkedHashSet<>();
        Set<Card> zombiePicked = new java.util.LinkedHashSet<>();
        for (AnalyticsCollector.MatchEvent e : events) {
            if ("BAN".equals(e.eventType())) {
                upsertBanOnly(e.card());
            } else if ("PICK".equals(e.eventType())) {
                if ("ZOMBIE".equals(e.side()) && zombiePicked.size() < 8) zombiePicked.add(e.card());
                if ("PLANT".equals(e.side()) && plantPicked.size() < 8) plantPicked.add(e.card());
            }
        }
        upsertPickedSide(plantPicked, plantWin);
        upsertPickedSide(zombiePicked, !plantWin);
    }

    private static void upsertBanOnly(Card card) throws SQLException {
        String sql = "INSERT INTO card_stats(card_category, card_id, picked, banned, won, updated_at) " +
                "VALUES(?,?,0,1,0," + UTC_NOW_SQL + ") " +
                "ON CONFLICT(card_category, card_id) DO UPDATE SET " +
                "banned = banned + 1, updated_at = " + UTC_NOW_SQL;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, card.category().name());
            ps.setInt(2, card.id());
            ps.executeUpdate();
        }
    }

    private static void upsertPickedSide(Set<Card> seeds, boolean won) throws SQLException {
        String sql = "INSERT INTO card_stats(card_category, card_id, picked, banned, won, updated_at) " +
                "VALUES(?,?,1,0,?," + UTC_NOW_SQL + ") " +
                "ON CONFLICT(card_category, card_id) DO UPDATE SET " +
                "picked = picked + 1, won = won + ?, updated_at = " + UTC_NOW_SQL;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int winDelta = won ? 1 : 0;
            for (Card seed : seeds) {
                ps.setString(1, seed.category().name());
                ps.setInt(2, seed.id());
                ps.setInt(3, winDelta);
                ps.setInt(4, winDelta);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static boolean ensureInit() {
        if (initialized && conn != null) return true;
        try {
            File dir = new File(DB_DIR);
            if (!dir.exists() && !dir.mkdirs()) {
                System.out.println("[METRICS_DB] cannot create directory: " + dir.getAbsolutePath());
                return false;
            }
            conn = DriverManager.getConnection(DB_URL);
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA synchronous=NORMAL");
                st.execute("PRAGMA busy_timeout=5000");
            }
            conn.setAutoCommit(false);
            try {
                createSchema(conn);
                conn.commit();
            } catch (SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
            initialized = true;
            dashboardRevision = DASHBOARD_EPOCH + "-0";
            return true;
        } catch (SQLException | RuntimeException e) {
            if (conn != null) try { conn.close(); } catch (SQLException ignored) {}
            conn = null;
            System.out.println("[METRICS_DB] init failed: " + e.getMessage());
            return false;
        }
    }

    private static void createSchema(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS match_results (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "settle_id TEXT NOT NULL UNIQUE," +
                    "room_id INTEGER NOT NULL," +
                    "winner TEXT NOT NULL," +
                    "duration_text TEXT NOT NULL DEFAULT '00:00'," +
                    "bg TEXT NOT NULL DEFAULT 'UNKNOWN'," +
                    "battle_type TEXT NOT NULL DEFAULT 'UNKNOWN'," +
                    "game_mode TEXT NOT NULL DEFAULT 'NORMAL'," +
                    "netplay_version INTEGER NOT NULL DEFAULT 0," +
                    "extra_packet TEXT NOT NULL DEFAULT 'false'," +
                    "extended_seeds TEXT NOT NULL DEFAULT 'false'," +
                    "ban_mode TEXT NOT NULL DEFAULT 'false'," +
                    "balance_patch TEXT NOT NULL DEFAULT 'false'," +
                    "mower_loss INTEGER NOT NULL DEFAULT 0," +
                    "target_loss INTEGER NOT NULL DEFAULT 0," +
                    "sunflower_loss INTEGER NOT NULL DEFAULT 0," +
                    "grave_loss INTEGER NOT NULL DEFAULT 0," +
                    "plant_name TEXT NOT NULL DEFAULT ''," +
                    "zombie_name TEXT NOT NULL DEFAULT ''," +
                    "finished_at TEXT NOT NULL" +
                    ")");
            ensureNetplayVersionColumn(c);
            createCardStats(st);
            st.execute("CREATE TABLE IF NOT EXISTS match_card_events (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "match_id INTEGER NOT NULL," +
                    "seq INTEGER NOT NULL," +
                    "side TEXT NOT NULL," +
                    "event_type TEXT NOT NULL," +
                    "card_category TEXT NOT NULL," +
                    "card_id INTEGER NOT NULL," +
                    "seed_name TEXT NOT NULL DEFAULT 'UnknownSeed'," +
                    "created_at TEXT NOT NULL," +
                    "FOREIGN KEY(match_id) REFERENCES match_results(id)" +
                    ")");
            st.execute("CREATE TABLE IF NOT EXISTS match_card_usage (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "match_id INTEGER NOT NULL," +
                    "side TEXT NOT NULL," +
                    "card_category TEXT NOT NULL," +
                    "card_id INTEGER NOT NULL," +
                    "seed_name TEXT NOT NULL DEFAULT 'UnknownSeed'," +
                    "use_count INTEGER NOT NULL," +
                    "created_at TEXT NOT NULL," +
                    "FOREIGN KEY(match_id) REFERENCES match_results(id)" +
                    ")");
            st.execute("CREATE TABLE IF NOT EXISTS match_decks (" +
                    "match_id INTEGER NOT NULL," +
                    "side TEXT NOT NULL," +
                    "deck_ids TEXT NOT NULL DEFAULT ''," +
                    "created_at TEXT NOT NULL," +
                    "PRIMARY KEY(match_id, side)," +
                    "FOREIGN KEY(match_id) REFERENCES match_results(id)" +
                    ")");
            int schemaVersion = schemaVersion(st);
            if (schemaVersion < 1) {
                remapStoredCardIds(st, "card_category='PLANT' AND card_id BETWEEN 200 AND 213", "card_id-152");
            }
            // Check the real table layout even if a version marker already exists.
            boolean migratedLegacyTables = migrateCardIdentity(c);
            if (schemaVersion < 2 || migratedLegacyTables) {
                remapStoredCardIds(st, "card_category='SPECIAL' AND card_id IN (61,91)",
                        "CASE card_id WHEN 61 THEN 0 ELSE 1 END");
                migrateDeckIds(c, schemaVersion < 1, migratedLegacyTables);
                if (schemaVersion < 2) st.execute("PRAGMA user_version=2");
            }
            st.execute(
                    "CREATE INDEX IF NOT EXISTS idx_events_match_side_type_card " +
                            "ON match_card_events(match_id, side, event_type, card_category, card_id)"
            );

            st.execute(
                    "CREATE INDEX IF NOT EXISTS idx_usage_match_side_card " +
                            "ON match_card_usage(match_id, side, card_category, card_id)"
            );

            st.execute(
                    "CREATE INDEX IF NOT EXISTS idx_decks_side_deck_match " +
                            "ON match_decks(side, deck_ids, match_id)"
            );

            st.execute(
                    "CREATE INDEX IF NOT EXISTS idx_results_dashboard_mode " +
                            "ON match_results(game_mode, extra_packet, ban_mode, bg, id)"
            );
            st.execute(
                    "CREATE INDEX IF NOT EXISTS idx_results_recent_normal " +
                            "ON match_results(id) WHERE game_mode='NORMAL'"
            );
            st.execute(
                    "CREATE INDEX IF NOT EXISTS idx_results_netplay_version " +
                            "ON match_results(game_mode, netplay_version, id)"
            );
            // Replace the old switch-based index only after the mode-based index exists.
            st.execute("DROP INDEX IF EXISTS idx_results_dashboard");
        }
    }

    private static void ensureNetplayVersionColumn(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("PRAGMA table_info(match_results)")) {
            while (rs.next()) {
                if ("netplay_version".equals(rs.getString("name"))) return;
            }
        }
        try (Statement st = c.createStatement()) {
            st.execute("ALTER TABLE match_results ADD COLUMN netplay_version INTEGER NOT NULL DEFAULT 0");
        }
    }

    private static void createCardStats(Statement st) throws SQLException {
        st.execute("CREATE TABLE IF NOT EXISTS card_stats (" +
                "card_category TEXT NOT NULL, card_id INTEGER NOT NULL," +
                "picked INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0," +
                "won INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL," +
                "PRIMARY KEY(card_category, card_id))");
    }

    private static boolean hasLegacyCardIds(Statement st, String table) throws SQLException {
        try (ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) if ("seed_type".equals(rs.getString("name"))) return true;
            return false;
        }
    }

    private static int schemaVersion(Statement st) throws SQLException {
        try (ResultSet rs = st.executeQuery("PRAGMA user_version")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static void remapStoredCardIds(Statement st, String filter, String newId) throws SQLException {
        // Bare seed_type schemas are converted directly by migrateCardIdentity.
        for (String table : List.of("match_card_events", "match_card_usage")) {
            if (!hasLegacyCardIds(st, table)) {
                st.executeUpdate("UPDATE " + table + " SET card_id=" + newId + " WHERE " + filter);
            }
        }
        if (!hasLegacyCardIds(st, "card_stats")) {
            st.execute("CREATE TEMP TABLE migrated_card_stats AS SELECT card_category, "
                    + newId + " AS card_id, picked, banned, won, updated_at FROM card_stats WHERE " + filter);
            st.executeUpdate("DELETE FROM card_stats WHERE " + filter);
            st.executeUpdate("INSERT INTO card_stats SELECT * FROM migrated_card_stats WHERE 1 "
                    + "ON CONFLICT(card_category,card_id) DO UPDATE SET picked=picked+excluded.picked, "
                    + "banned=banned+excluded.banned, won=won+excluded.won, updated_at=MAX(updated_at,excluded.updated_at)");
            st.execute("DROP TABLE migrated_card_stats");
        }
    }

    private static boolean migrateCardIdentity(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            List<String> detailTables = List.of("match_card_events", "match_card_usage");
            boolean oldStats = hasLegacyCardIds(st, "card_stats");
            boolean oldEvents = hasLegacyCardIds(st, "match_card_events");
            boolean oldUsage = hasLegacyCardIds(st, "match_card_usage");
            if (!oldStats && !oldEvents && !oldUsage) return false;

            st.execute("CREATE TEMP TABLE card_migration(old_id INTEGER PRIMARY KEY, category TEXT NOT NULL, card_id INTEGER NOT NULL, zombie_usage_category TEXT NOT NULL, zombie_usage_id INTEGER NOT NULL)");
            for (String table : List.of("card_stats", "match_card_events", "match_card_usage")) {
                if (!hasLegacyCardIds(st, table)) continue;
                try (Statement read = c.createStatement(); ResultSet rows = read.executeQuery("SELECT DISTINCT seed_type FROM " + table);
                     PreparedStatement put = c.prepareStatement("INSERT OR IGNORE INTO card_migration VALUES (?, ?, ?, ?, ?)")) {
                    while (rows.next()) {
                        int oldId = rows.getInt(1);
                        Card card = SeedTypeNames.legacyCard(oldId);
                        if (card == null) continue;
                        put.setInt(1, oldId);
                        put.setString(2, card.category().name());
                        put.setInt(3, card.id());
                        // Older touch clients sent bare ZombieType values in zombie_use.
                        Card zombieUsage = SeedTypeNames.settlementZombieUsage(oldId, false, 3227);
                        if (zombieUsage == null) zombieUsage = card;
                        put.setString(4, zombieUsage.category().name());
                        put.setInt(5, zombieUsage.id());
                        put.addBatch();
                    }
                    put.executeBatch();
                }
            }
            for (String table : detailTables) {
                if (!hasLegacyCardIds(st, table)) continue;
                st.executeUpdate("DELETE FROM " + table + " WHERE seed_type NOT IN (SELECT old_id FROM card_migration)");
                st.execute("ALTER TABLE " + table + " RENAME COLUMN seed_type TO card_id");
                st.execute("ALTER TABLE " + table + " ADD COLUMN card_category TEXT NOT NULL DEFAULT 'SPECIAL'");
                String identity = "match_card_usage".equals(table)
                        ? "card_id=CASE WHEN d.side='ZOMBIE' THEN m.zombie_usage_id ELSE m.card_id END, " +
                          "card_category=CASE WHEN d.side='ZOMBIE' THEN m.zombie_usage_category ELSE m.category END"
                        : "card_id=m.card_id, card_category=m.category";
                st.execute("UPDATE " + table + " AS d SET " + identity + " FROM card_migration m WHERE d.card_id=m.old_id");
            }
            st.execute("DROP INDEX IF EXISTS idx_events_match_side_type_seed");
            st.execute("DROP INDEX IF EXISTS idx_usage_match_side_seed");
            if (oldStats) {
                st.execute("ALTER TABLE card_stats RENAME TO legacy_card_stats");
                createCardStats(st);
                st.execute("INSERT INTO card_stats SELECT m.category, m.card_id, SUM(s.picked), SUM(s.banned), " +
                        "SUM(s.won), MAX(s.updated_at) FROM legacy_card_stats s JOIN card_migration m ON m.old_id=s.seed_type " +
                        "GROUP BY m.category, m.card_id");
                st.execute("DROP TABLE legacy_card_stats");
            }
            st.execute("DROP TABLE card_migration");
            return true;
        }
    }

    private static void migrateDeckIds(Connection c, boolean migrateLegacyPlants, boolean migratedLegacyTables) throws SQLException {
        // Migrate both bare TV numbers and the previous category:ID keys.
        String filter = migrateLegacyPlants || migratedLegacyTables ? "" : " WHERE instr('|'||deck_ids||'|','|SPECIAL:61|')>0"
                + " OR instr('|'||deck_ids||'|','|SPECIAL:91|')>0";
        try (Statement read = c.createStatement();
             ResultSet rows = read.executeQuery("SELECT match_id, side, deck_ids FROM match_decks" + filter + " ORDER BY match_id, side");
             PreparedStatement update = c.prepareStatement("UPDATE match_decks SET deck_ids=? WHERE match_id=? AND side=?")) {
            int count = 0;
            while (rows.next()) {
                String oldDeck = rows.getString(3);
                if (oldDeck.isEmpty()) continue;
                Set<Card> cards = new java.util.TreeSet<>();
                // Older servers stored bare card IDs separated by commas.
                for (String token : oldDeck.split("[,|]")) {
                    String key = token.strip();
                    if (key.isEmpty()) continue;
                    Card card;
                    if (key.indexOf(':') < 0) {
                        card = SeedTypeNames.legacyCard(Integer.parseInt(key));
                    } else {
                        card = SeedTypeNames.parseCardKey(key);
                        boolean oldPlant = migrateLegacyPlants && card.category() == SeedTypeNames.Category.PLANT
                                && SeedTypeNames.isLegacyExtendedPlant(card.id());
                        boolean oldSpecialCard = card.category() == SeedTypeNames.Category.SPECIAL
                                && (card.id() == SeedTypeNames.LEGACY_GRAVESTONE_SEED || card.id() == SeedTypeNames.LEGACY_MOUND_SEED);
                        if (oldPlant || oldSpecialCard) card = SeedTypeNames.legacyCard(card.id());
                    }
                    if (card != null) cards.add(card);
                }
                String newDeck = normalizeDeckIds(cards);
                if (newDeck.equals(oldDeck)) continue;
                update.setString(1, newDeck);
                update.setLong(2, rows.getLong(1));
                update.setString(3, rows.getString(2));
                update.addBatch();
                if (++count % 1000 == 0) update.executeBatch();
            }
            update.executeBatch();
        }
    }

    private static DeckBuild buildDecksFromEvents(List<AnalyticsCollector.MatchEvent> events, AnalyticsCollector.SettlementMeta meta) {
        int slotCount = (meta != null && meta.addonExtraPackets) ? 6 : 5;
        return buildDecksFromEvents(events, slotCount);
    }

    private static DeckBuild buildDecksFromEvents(List<AnalyticsCollector.MatchEvent> events, int slotCount) {
        java.util.List<AnalyticsCollector.MatchEvent> ordered = new java.util.ArrayList<>();
        if (events != null) {
            ordered.addAll(events);
        }
        ordered.sort(java.util.Comparator.comparingInt(AnalyticsCollector.MatchEvent::seq));
        java.util.LinkedHashSet<Card> plantDeck = new java.util.LinkedHashSet<>();
        java.util.LinkedHashSet<Card> zombieDeck = new java.util.LinkedHashSet<>();
        for (AnalyticsCollector.MatchEvent event : ordered) {
            if (!"PICK".equals(event.eventType())) continue;
            if ("PLANT".equals(event.side()) && plantDeck.size() < slotCount) {
                plantDeck.add(event.card());
            } else if ("ZOMBIE".equals(event.side()) && zombieDeck.size() < slotCount) {
                zombieDeck.add(event.card());
            }
        }
        return new DeckBuild(plantDeck, zombieDeck, slotCount);
    }

    private static String normalizeDeckIds(Set<Card> seeds) {
        java.util.List<Card> sorted = new java.util.ArrayList<>(seeds);
        java.util.Collections.sort(sorted);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) sb.append('|');
            sb.append(sorted.get(i).key());
        }
        return sb.toString();
    }

    private record DeckBuild(Set<Card> plantDeck, Set<Card> zombieDeck, int slotCount) {
    }

    private static String boolText(boolean v) {
        return Boolean.toString(v);
    }

    private static String mapBattleType(int battleType) {
        switch (battleType) {
            case 9:
                return "QUICK";
            case 10:
                return "CUSTOM";
            case 11:
                return "RANDOM";
            default:
                return "UNKNOWN";
        }
    }

    private static String mapBg(int bg) {
        switch (bg) {
            case 0:
                return "DAY";
            case 1:
                return "NIGHT";
            case 2:
                return "POOL";
            case 3:
                return "FOG";
            case 4:
                return "ROOF";
            default:
                return "UNKNOWN";
        }
    }

    private static boolean isDuplicateSettleId(SQLException e) {
        String msg = e.getMessage();
        if (msg == null) return false;
        String m = msg.toLowerCase();
        return m.contains("unique") && m.contains("match_results.settle_id");
    }

    private static String formatDurationMMSS(int frames) {
        int totalSeconds = Math.max(frames, 0) / 100;
        int minutes = totalSeconds / 60;
        int seconds = totalSeconds % 60;
        return String.format("%02d:%02d", minutes, seconds);
    }

    private static String clipName(String raw) {
        if (raw == null) return "";
        String v = raw.trim();
        if (v.length() <= 64) return v;
        return v.substring(0, 64);
    }
}
