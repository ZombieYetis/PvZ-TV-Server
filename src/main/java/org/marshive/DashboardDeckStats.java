package org.marshive;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.marshive.SeedTypeNames.Card;
import org.marshive.SeedTypeNames.Category;

/** One filter's top ten. No match history or unranked decks are retained between reads. */
final class DashboardDeckStats {
    private static final int MAX_CHANGED = 32;
    private static final Comparator<Deck> RANK = Comparator.comparingLong((Deck d) -> d.plays)
            .thenComparingLong(d -> d.wins).reversed().thenComparing(d -> d.ids);

    static final class Deck {
        final String ids;
        long plays;
        long wins;
        final Map<Card, Long> usage = new HashMap<>();

        Deck(String ids, long plays, long wins) {
            this.ids = ids;
            this.plays = plays;
            this.wins = wins;
        }

        void addUsage(ResultSet rs) throws SQLException {
            String category = rs.getString("card_category");
            if (category != null) {
                Card card = new Card(Category.valueOf(category), rs.getInt("card_id"));
                usage.merge(card, rs.getLong("total_use"), Long::sum);
            }
        }

        List<Card> mostUsed(List<Card> candidates) {
            // SQL orders tied category names lexically, not by Java enum ordinal.
            return usage.keySet().stream().filter(candidates::contains)
                    .sorted(Comparator.<Card>comparingLong(usage::get).reversed()
                            .thenComparing(c -> c.category().name()).thenComparingInt(Card::id))
                    .limit(2).toList();
        }
    }

    private final String side, extra, ban, mode;
    private final long version;
    private long throughId;
    private long totalPlays;
    private final List<Deck> leaders = new ArrayList<>(10);

    DashboardDeckStats(String side, String extra, String ban, String mode, long version) {
        this.side = side;
        this.extra = extra;
        this.ban = ban;
        this.mode = mode;
        this.version = version;
    }

    List<Deck> ranked() {
        return leaders;
    }

    long totalPlays() {
        return totalPlays;
    }

    private String versionCondition() {
        return version > 0 ? " AND r.netplay_version=?5" : "";
    }

    private void bind(PreparedStatement ps) throws SQLException {
        ps.setString(1, side);
        ps.setString(2, extra);
        ps.setString(3, ban);
        ps.setString(4, mode);
        if (version > 0) {
            ps.setLong(5, version);
        }
    }

    void advance(Connection conn) throws SQLException {
        // Rank, usage and high-water mark must come from the same committed snapshot.
        conn.setAutoCommit(false);
        long latest;
        try (var st = conn.createStatement(); var rs = st.executeQuery("SELECT MAX(id) FROM match_results")) {
            latest = rs.next() ? rs.getLong(1) : 0;
        }
        if (latest == throughId) {
            return;
        }
        if (throughId == 0 || latest < throughId || !append(conn)) {
            rebuild(conn);
        }
        throughId = latest;
    }

    void reset() {
        leaders.clear();
        totalPlays = 0;
        throughId = 0;
    }

    private void rebuild(Connection conn) throws SQLException {
        reset();
        final String sql = """
                WITH scoped AS MATERIALIZED (
                    SELECT r.id AS match_id, d.deck_ids, r.winner = d.side AS won
                    FROM match_results r CROSS JOIN match_decks d ON d.match_id = r.id
                    WHERE d.side=?1 AND r.extra_packet=? AND r.game_mode='NORMAL'
                      AND r.ban_mode=? AND r.bg=? AND d.deck_ids<>'' %s
                ), ranked AS MATERIALIZED (
                    SELECT deck_ids, COUNT(*) AS plays, SUM(won) AS wins,
                           AVG(won) AS win_rate, SUM(COUNT(*)) OVER () AS total_plays
                    FROM scoped GROUP BY deck_ids
                    ORDER BY plays DESC, win_rate DESC, wins DESC, deck_ids LIMIT 10
                ), usage AS (
                    SELECT s.deck_ids, u.card_category, u.card_id, SUM(u.use_count) AS total_use
                    FROM scoped s CROSS JOIN match_card_usage u ON u.match_id=s.match_id
                    WHERE s.deck_ids IN (SELECT deck_ids FROM ranked) AND u.side=?1 AND u.use_count>0
                    GROUP BY s.deck_ids, u.card_category, u.card_id
                )
                SELECT t.*, u.card_category, u.card_id, u.total_use
                FROM ranked t LEFT JOIN usage u ON u.deck_ids=t.deck_ids
                ORDER BY t.plays DESC, t.win_rate DESC, t.wins DESC, t.deck_ids,
                         u.total_use DESC, u.card_category, u.card_id
                """.formatted(versionCondition());
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bind(ps);
            try (ResultSet rs = ps.executeQuery()) {
                Deck current = null;
                while (rs.next()) {
                    String ids = rs.getString("deck_ids");
                    if (current == null || !current.ids.equals(ids)) {
                        current = new Deck(ids, rs.getLong("plays"), rs.getLong("wins"));
                        leaders.add(current);
                        totalPlays = rs.getLong("total_plays");
                    }
                    current.addUsage(rs);
                }
            }
        }
    }

    private boolean append(Connection conn) throws SQLException {
        String sql = """
                SELECT d.deck_ids, COUNT(*), SUM(r.winner=?1)
                FROM match_results r CROSS JOIN match_decks d ON d.match_id=r.id AND d.side=?1
                WHERE r.extra_packet=?2 AND r.game_mode='NORMAL' AND r.ban_mode=?3 AND r.bg=?4
                  AND d.deck_ids<>'' AND r.id>?6 %s
                GROUP BY d.deck_ids LIMIT ?7
                """.formatted(versionCondition());
        Map<String, Deck> changed = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bind(ps);
            ps.setLong(6, throughId);
            ps.setInt(7, MAX_CHANGED + 1);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String ids = rs.getString(1);
                    changed.put(ids, new Deck(ids, rs.getLong(2), rs.getLong(3)));
                }
            }
        }
        if (changed.size() > MAX_CHANGED) {
            return false;
        }
        if (changed.isEmpty()) {
            return true;
        }
        // A deck's rank can only improve when its play count grows. Unchanged outsiders
        // cannot overtake any old leader, even when a leader loses its latest match.
        Map<String, Deck> previous = new HashMap<>();
        for (Deck deck : leaders) {
            previous.put(deck.ids, deck);
        }
        String history = """
                SELECT COUNT(*), SUM(r.winner=?1)
                FROM match_decks d CROSS JOIN match_results r ON r.id=d.match_id
                WHERE d.side=?1 AND d.deck_ids=?6 AND d.match_id<=?7 AND r.game_mode='NORMAL'
                  AND r.extra_packet=?2 AND r.ban_mode=?3 AND r.bg=?4 %s
                """.formatted(versionCondition());
        try (PreparedStatement ps = conn.prepareStatement(history)) {
            bind(ps);
            ps.setLong(7, throughId);
            for (Deck delta : changed.values()) {
                totalPlays += delta.plays;
                Deck leader = previous.get(delta.ids);
                if (leader != null) {
                    leader.plays += delta.plays;
                    leader.wins += delta.wins;
                } else {
                    ps.setString(6, delta.ids);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            delta.plays += rs.getLong(1);
                            delta.wins += rs.getLong(2);
                        }
                    }
                    leaders.add(delta);
                }
            }
        }
        // With equal play counts, comparing wins is equivalent to comparing win rates.
        leaders.sort(RANK);
        if (leaders.size() > 10) {
            leaders.subList(10, leaders.size()).clear();
        }
        String usage = """
                SELECT u.card_category, u.card_id, SUM(u.use_count) AS total_use
                FROM match_decks d CROSS JOIN match_results r ON r.id=d.match_id
                CROSS JOIN match_card_usage u ON u.match_id=d.match_id AND u.side=?1
                WHERE d.side=?1 AND d.deck_ids=?6 AND d.match_id>?7 AND r.game_mode='NORMAL'
                  AND r.extra_packet=?2 AND r.ban_mode=?3 AND r.bg=?4 AND u.use_count>0 %s
                GROUP BY u.card_category, u.card_id
                """.formatted(versionCondition());
        try (PreparedStatement ps = conn.prepareStatement(usage)) {
            bind(ps);
            for (Deck leader : leaders) {
                if (!changed.containsKey(leader.ids)) {
                    continue;
                }
                ps.setString(6, leader.ids);
                ps.setLong(7, previous.containsKey(leader.ids) ? throughId : 0);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        leader.addUsage(rs);
                    }
                }
            }
        }
        return true;
    }
}
