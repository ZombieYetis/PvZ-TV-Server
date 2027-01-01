package org.marshive;

import java.util.Set;
import org.marshive.SeedTypeNames.Card;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.nio.charset.StandardCharsets;

final class AnalyticsCollector {
    private static Set<Long> settlementVersions = Set.of(3227L, 3235L, 3238L);
    private static final int MAX_FINAL_PICKS_PER_SIDE = 8;
    private static final int MAX_EVENTS = 512;
    private static final int MAX_STATS_CARDS = 4096;
    private static final ConcurrentHashMap<Card, CardStats> STATS = new ConcurrentHashMap<>();

    private AnalyticsCollector() {
    }

    static void configureSettlementVersions(String value) {
        Set<Long> versions = new LinkedHashSet<>();
        for (String item : value.split(",", -1)) {
            versions.add(parseNetplayVersion(item.trim()));
        }
        settlementVersions = Set.copyOf(versions);
        System.out.println("[SETTLE] accepting netplay versions " + versions);
    }

    static void onMatchStart(int roomId) {
        // deprecated: settlement is ingested from dedicated metrics port
    }

    static void onRoomClosed(int roomId) {
        // deprecated: settlement is ingested from dedicated metrics port
    }

    static void onRelayPayload(int roomId, byte[] raw) {
        // deprecated: settlement is ingested from dedicated metrics port
    }

    static String ingestSettlement(String line) {
        return ingest(line, false);
    }

    static String ingestHosted(String line) {
        return ingest(line, true);
    }

    private static String ingest(String line, boolean hosted) {
        if (line == null || line.length() > ResourceLimits.MAX_SETTLEMENT_BYTES) return "ERR";
        try {
            // New: SETTLE|settleId|roomId|winner|mainCounter|events|meta
            // Old compat: SETTLE|roomId|winner|mainCounter|events
            String[] parts = line.split("\\|", 7);
            if (parts.length < 5 || !"SETTLE".equals(parts[0])) return "ERR";
            final String settleId;
            final int roomId;
            final String winner;
            final int mainCounter;
            final String eventsRaw;
            final String metaRaw;
            if (parts.length >= 6) {
                settleId = parts[1].trim();
                roomId = Integer.parseInt(parts[2]);
                winner = parts[3].trim().toUpperCase(Locale.ROOT);
                mainCounter = Integer.parseInt(parts[4]);
                eventsRaw = parts[5].trim();
                metaRaw = parts.length >= 7 ? parts[6].trim() : "";
            } else {
                settleId = "legacy-" + System.currentTimeMillis() + "-" + Math.abs(line.hashCode());
                roomId = Integer.parseInt(parts[1]);
                winner = parts[2].trim().toUpperCase(Locale.ROOT);
                mainCounter = Integer.parseInt(parts[3]);
                eventsRaw = parts[4].trim();
                metaRaw = "";
            }
            boolean plantWin = "PLANT_WIN".equals(winner);
            boolean zombieWin = "ZOMBIE_WIN".equals(winner);
            if (!plantWin && !zombieWin) return "ERR";
            SettlementMeta meta = parseMeta(metaRaw);
            if (hosted != settleId.startsWith("hosted-") || hosted != (meta.netplayVersion == HostedMatch.VERSION)) {
                return "ERR";
            }
            if (!hosted && !settlementVersions.contains(meta.netplayVersion)) {
                return "ERR";
            }

            List<MatchEvent> events = new ArrayList<>();
            if (!eventsRaw.isEmpty()) {
                String[] items = eventsRaw.split(";", MAX_EVENTS + 1);
                // Keep compatibility with a trailing separator at the exact event limit.
                if (items.length > MAX_EVENTS && !items[MAX_EVENTS].isEmpty()) return "ERR";
                for (String item : items) {
                    String t = item == null ? "" : item.trim();
                    if (t.isEmpty()) continue;
                    String[] f = t.split(",", 4);
                    if (f.length < 4) continue;
                    int seq = Integer.parseInt(f[0].trim());
                    String eventType = normalizeEventType(f[2].trim());
                    Card card = SeedTypeNames.settlementCard(Integer.parseInt(f[3].trim()), meta.nativeCardIds, meta.netplayVersion);
                    if (card == null || eventType == null) continue;
                    events.add(new MatchEvent(seq, card.side(), eventType, card));
                }
            }

            MetricsStore.RecordResult dbResult = MetricsStore.recordMatch(settleId, roomId, plantWin, mainCounter, events, meta);
            if (dbResult == MetricsStore.RecordResult.DUPLICATE) return "OK_DUP";
            if (dbResult == MetricsStore.RecordResult.FAILED) return "ERR";
            applyStatsFromSettlement(events, plantWin);
            return "OK";
        } catch (Exception e) {
            System.out.println("[SETTLE] parse failed: " + e.getMessage());
            return "ERR";
        }
    }

    static SettlementMeta parseMeta(String raw) {
        SettlementMeta m = new SettlementMeta();
        if (raw == null || raw.isEmpty()) return m;
        String gameMode = null;
        String netplayVersion = null;
        String cardIdFormat = null;
        String plantUsage = null;
        String zombieUsage = null;
        String[] items = raw.split("&");
        for (String kv : items) {
            if (kv == null || kv.isEmpty()) continue;
            int p = kv.indexOf('=');
            if (p <= 0) continue;
            String k = kv.substring(0, p).trim();
            String v = kv.substring(p + 1).trim();
            if ("netplay_version".equals(k)) {
                if (netplayVersion != null) throw new IllegalArgumentException("Duplicate netplay_version");
                netplayVersion = v;
                continue;
            }
            if ("card_id_format".equals(k)) {
                if (cardIdFormat != null) throw new IllegalArgumentException("Duplicate card_id_format");
                cardIdFormat = v;
                continue;
            }
            try {
                switch (k) {
                    case "bg":
                        m.background = Integer.parseInt(v);
                        break;
                    case "battle":
                        m.battleType = Integer.parseInt(v);
                        break;
                    case "shuffle":
                        m.shuffleMode = "1".equals(v) || "true".equalsIgnoreCase(v);
                        break;
                    case "game_mode":
                        gameMode = v.toUpperCase(Locale.ROOT);
                        break;
                    case "addon_ep":
                        m.addonExtraPackets = "1".equals(v);
                        break;
                    case "addon_es":
                        m.addonExtraSeeds = "1".equals(v);
                        break;
                    case "addon_ban":
                        m.addonBanMode = "1".equals(v);
                        break;
                    case "addon_bp":
                        m.addonBalancePatch = "1".equals(v);
                        break;
                    case "mower_loss":
                        m.mowerLoss = Integer.parseInt(v);
                        break;
                    case "target_loss":
                        m.targetLoss = Integer.parseInt(v);
                        break;
                    case "grave_loss":
                        m.graveLoss = Integer.parseInt(v);
                        break;
                    case "sunflower_loss":
                        m.sunflowerLoss = Integer.parseInt(v);
                        break;
                    case "plant_use":
                        plantUsage = v;
                        break;
                    case "zombie_use":
                        zombieUsage = v;
                        break;
                    case "plant_name":
                        m.plantName = urlDecode(v);
                        break;
                    case "zombie_name":
                        m.zombieName = urlDecode(v);
                        break;
                    default:
                        break;
                }
            } catch (Exception ignored) {
            }
        }
        if (netplayVersion != null) m.netplayVersion = parseNetplayVersion(netplayVersion);
        if (cardIdFormat != null && !"legacy".equals(cardIdFormat) && !"native".equals(cardIdFormat)) {
            throw new IllegalArgumentException("Invalid card_id_format: " + cardIdFormat);
        }
        m.nativeCardIds = "native".equals(cardIdFormat)
                || (cardIdFormat == null && m.netplayVersion >= 3230 && m.netplayVersion <= 3235);
        parseUsage(plantUsage, "PLANT", m);
        parseUsage(zombieUsage, "ZOMBIE", m);
        if ("LEGACY".equals(gameMode)) gameMode = "CLASSIC";
        if (gameMode != null) {
            if (!Set.of("NORMAL", "SHUFFLE", "CLASSIC").contains(gameMode)) {
                throw new IllegalArgumentException("Invalid game_mode: " + gameMode);
            }
            m.gameMode = gameMode;
            m.shuffleMode = "SHUFFLE".equals(gameMode);
            // New clients send the ruleset instead of independent feature switches.
            // Override legacy fields even if they appeared later in the payload.
            m.addonExtraSeeds = !"CLASSIC".equals(gameMode);
            m.addonBalancePatch = m.addonExtraSeeds;
        } else {
            // Preserve the flags reported by older clients and their existing records.
            m.gameMode = m.shuffleMode ? "SHUFFLE" : "NORMAL";
        }
        return m;
    }

    static long parseNetplayVersion(String raw) {
        if (raw == null || !raw.matches("[0-9]{1,10}")) {
            throw new IllegalArgumentException("Invalid netplay_version");
        }
        long version = Long.parseLong(raw);
        // NETPLAY_VERSION is uint32_t in the game. Zero is reserved for old, unversioned data.
        if (version < 1 || version > 0xffff_ffffL) {
            throw new IllegalArgumentException("Invalid netplay_version");
        }
        return version;
    }

    private static void parseUsage(String raw, String side, SettlementMeta meta) {
        if (raw == null || raw.isEmpty()) return;
        boolean zombie = "ZOMBIE".equals(side);
        for (String pair : raw.split(",")) {
            int p = pair.indexOf(':');
            if (p <= 0) continue;
            try {
                int id = Integer.parseInt(pair.substring(0, p).trim());
                int count = Integer.parseInt(pair.substring(p + 1).trim());
                Card card = zombie ? SeedTypeNames.settlementZombieUsage(id, meta.nativeCardIds, meta.netplayVersion)
                        : SeedTypeNames.settlementCard(id, meta.nativeCardIds, meta.netplayVersion);
                if (count > 0 && card != null && side.equals(card.side())) {
                    meta.usages.add(new CardUsage(side, card, count));
                }
            } catch (NumberFormatException ignored) {
                // A malformed usage entry does not discard the rest of the list.
            }
        }
    }

    private static String urlDecode(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        byte[] buf = new byte[raw.length()];
        int w = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '%' && i + 2 < raw.length()) {
                int hi = Character.digit(raw.charAt(i + 1), 16);
                int lo = Character.digit(raw.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    buf[w++] = (byte) ((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            buf[w++] = (byte) c;
        }
        return new String(buf, 0, w, StandardCharsets.UTF_8);
    }

    private static String normalizeEventType(String raw) {
        String v = raw.toUpperCase(Locale.ROOT);
        if ("B".equals(v) || "BAN".equals(v)) return "BAN";
        if ("K".equals(v) || "PICK".equals(v)) return "PICK";
        return null;
    }

    private static void applyStatsFromSettlement(List<MatchEvent> events, boolean plantWin) {
        Set<Card> plantPicks = new LinkedHashSet<>();
        Set<Card> zombiePicks = new LinkedHashSet<>();
        for (MatchEvent e : events) {
            if ("BAN".equals(e.eventType)) {
                CardStats s = stats(e.card);
                if (s != null) s.disabled.incrementAndGet();
            } else if ("PICK".equals(e.eventType)) {
                if ("PLANT".equals(e.side) && plantPicks.size() < MAX_FINAL_PICKS_PER_SIDE) plantPicks.add(e.card);
                if ("ZOMBIE".equals(e.side) && zombiePicks.size() < MAX_FINAL_PICKS_PER_SIDE)
                    zombiePicks.add(e.card);
            }
        }
        for (Card seed : plantPicks) {
            CardStats s = stats(seed);
            if (s == null) continue;
            s.picked.incrementAndGet();
            if (plantWin) s.won.incrementAndGet();
        }
        for (Card seed : zombiePicks) {
            CardStats s = stats(seed);
            if (s == null) continue;
            s.picked.incrementAndGet();
            if (!plantWin) s.won.incrementAndGet();
        }
    }

    private static synchronized CardStats stats(Card seedType) {
        CardStats existing = STATS.get(seedType);
        if (existing != null) return existing;
        if (STATS.size() >= MAX_STATS_CARDS) return null;
        CardStats created = new CardStats();
        STATS.put(seedType, created);
        return created;
    }

    static String snapshotSummary() {
        List<CardRow> rows = new ArrayList<>();
        long totalPick = 0;
        long totalBan = 0;
        long totalWin = 0;

        for (Map.Entry<Card, CardStats> e : STATS.entrySet()) {
            Card seed = e.getKey();
            CardStats s = e.getValue();
            long picked = s.picked.get();
            long banned = s.disabled.get();
            long won = s.won.get();
            if (picked == 0 && banned == 0 && won == 0) continue;
            rows.add(new CardRow(seed, picked, banned, won));
            totalPick += picked;
            totalBan += banned;
            totalWin += won;
        }

        rows.sort(Comparator
                .comparingLong(CardRow::picked).reversed()
                .thenComparing(CardRow::seed));

        StringBuilder sb = new StringBuilder();
        sb.append("[CARD_METRICS] cards=").append(rows.size())
                .append(" total_pick=").append(totalPick)
                .append(" total_ban=").append(totalBan)
                .append(" total_win=").append(totalWin);

        for (CardRow r : rows) {
            double pickRate = totalPick <= 0 ? 0.0 : (double) r.picked() / (double) totalPick;
            double banRate = totalBan <= 0 ? 0.0 : (double) r.banned() / (double) totalBan;
            double targetRate = r.picked() <= 0 ? 0.0 : (double) r.banned() / (double) r.picked();
            double winRate = r.picked() <= 0 ? 0.0 : (double) r.won() / (double) r.picked();
            sb.append('\n')
                    .append("[CARD] seed=").append(r.seed().key())
                    .append("(").append(r.seed().name()).append(")")
                    .append(" pick=").append(r.picked())
                    .append(" ban=").append(r.banned())
                    .append(" win=").append(r.won())
                    .append(" pick_rate=").append(formatRate(pickRate))
                    .append(" ban_rate=").append(formatRate(banRate))
                    .append(" target_rate=").append(formatRate(targetRate))
                    .append(" win_rate=").append(formatRate(winRate));
        }
        return sb.toString();
    }

    static String snapshotSummaryAligned(String resultTag) {
        List<CardRow> rows = new ArrayList<>();
        long totalPick = 0;
        long totalBan = 0;
        long totalWin = 0;

        for (Map.Entry<Card, CardStats> e : STATS.entrySet()) {
            Card seed = e.getKey();
            CardStats s = e.getValue();
            long picked = s.picked.get();
            long banned = s.disabled.get();
            long won = s.won.get();
            if (picked == 0 && banned == 0 && won == 0) continue;
            rows.add(new CardRow(seed, picked, banned, won));
            totalPick += picked;
            totalBan += banned;
            totalWin += won;
        }

        rows.sort(Comparator
                .comparingLong(CardRow::picked).reversed()
                .thenComparing(CardRow::seed));

        StringBuilder sb = new StringBuilder();
        sb.append("[CARD_METRICS][").append(resultTag).append("] cards=").append(rows.size())
                .append(" total_pick=").append(totalPick)
                .append(" total_ban=").append(totalBan)
                .append(" total_win=").append(totalWin)
                .append('\n');
        sb.append(String.format(Locale.US, "%-5s %-18s %7s %7s %7s %10s %10s %12s %10s%n",
                "Seed", "Name", "Pick", "Ban", "Win", "PickRate", "BanRate", "TargetRate", "WinRate"));
        sb.append("-----------------------------------------------------------------------------------------------");

        for (CardRow r : rows) {
            double pickRate = totalPick <= 0 ? 0.0 : (double) r.picked() / (double) totalPick;
            double banRate = totalBan <= 0 ? 0.0 : (double) r.banned() / (double) totalBan;
            double targetRate = r.picked() <= 0 ? 0.0 : (double) r.banned() / (double) r.picked();
            double winRate = r.picked() <= 0 ? 0.0 : (double) r.won() / (double) r.picked();
            sb.append('\n').append(String.format(Locale.US, "%-12s %-18s %7d %7d %7d %9.2f%% %9.2f%% %11.2f%% %9.2f%%",
                    r.seed().key(),
                    clipName(r.seed().name(), 18),
                    r.picked(),
                    r.banned(),
                    r.won(),
                    pickRate * 100.0,
                    banRate * 100.0,
                    targetRate * 100.0,
                    winRate * 100.0));
        }
        return sb.toString();
    }

    private static String clipName(String name, int maxLen) {
        if (name == null) return "";
        if (name.length() <= maxLen) return name;
        if (maxLen <= 1) return name.substring(0, maxLen);
        return name.substring(0, maxLen - 1) + "~";
    }

    private static String formatRate(double v) {
        return String.format(Locale.US, "%.2f%%", v * 100.0);
    }

    record MatchEvent(int seq, String side, String eventType, Card card) {
    }

    record CardUsage(String side, Card card, int useCount) {
    }

    static final class SettlementMeta {
        int background = -1;
        int battleType = -1;
        boolean shuffleMode;
        String gameMode = "NORMAL";
        long netplayVersion;
        boolean nativeCardIds;
        boolean addonExtraPackets;
        boolean addonExtraSeeds;
        boolean addonBanMode;
        boolean addonBalancePatch;
        int mowerLoss;
        int targetLoss;
        int graveLoss;
        int sunflowerLoss;
        String plantName = "";
        String zombieName = "";
        final List<CardUsage> usages = new ArrayList<>();
    }

    private static final class CardStats {
        private final AtomicLong picked = new AtomicLong();
        private final AtomicLong disabled = new AtomicLong();
        private final AtomicLong won = new AtomicLong();
    }

    private record CardRow(Card seed, long picked, long banned, long won) {
    }
}
