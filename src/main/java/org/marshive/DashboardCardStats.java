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

/** One filter's running totals. Access is serialized per filter, never across database queries for different filters. */
final class DashboardCardStats {
    private static final int PICK = 1;
    private static final int BAN = 2;

    static final class CardTotals {
        final Card card;
        int picked, banned, won;
        int lastPick, lastBan;

        CardTotals(Card card) {
            this.card = card;
        }

        // Match numbers start at one. A card may be both picked and banned in the same match.
        void count(int match, int event, boolean win) {
            if (event == PICK && lastPick != match) {
                lastPick = match;
                picked++;
                if (win) {
                    won++;
                }
            } else if (event == BAN && lastBan != match) {
                lastBan = match;
                banned++;
            }
        }

        double winRate() {
            return picked == 0 ? 0 : (double) won / picked;
        }
    }

    private final Map<Card, CardTotals> totals = new HashMap<>();
    private int matches;
    private long throughId;

    int matches() {
        return matches;
    }

    void reset() {
        totals.clear();
        matches = 0;
        throughId = 0;
    }

    void advance(Connection conn, String side, String extra, String ban, String mode, long version) throws SQLException {
        // Both reads must see the same snapshot. Even an empty filter can skip old matches next time.
        conn.setAutoCommit(false);
        long latest;
        try (var st = conn.createStatement(); var rs = st.executeQuery("SELECT MAX(id) FROM match_results")) {
            latest = rs.next() ? rs.getLong(1) : 0;
        }
        if (latest < throughId) {
            reset();
        }
        if (latest == throughId) {
            return;
        }

        // The covering event index streams one side per match, including ban-only matches.
        String sql = """
                SELECT r.id, r.winner=?1, e.card_category, e.card_id,
                       CASE e.event_type WHEN 'PICK' THEN 1 WHEN 'BAN' THEN 2 ELSE 0 END
                FROM match_results r CROSS JOIN match_card_events e ON e.match_id=r.id AND e.side=?1
                WHERE r.extra_packet=? AND r.game_mode='NORMAL' AND r.ban_mode=? AND r.bg=? AND r.id>? %s
                ORDER BY r.id
                """.formatted(version > 0 ? "AND r.netplay_version=?" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, side);
            ps.setString(2, extra);
            ps.setString(3, ban);
            ps.setString(4, mode);
            ps.setLong(5, throughId);
            if (version > 0) {
                ps.setLong(6, version);
            }
            try (ResultSet rs = ps.executeQuery()) {
                long previousId = throughId;
                boolean win = false;
                while (rs.next()) {
                    long id = rs.getLong(1);
                    if (id != previousId) {
                        matches++;
                        previousId = id;
                        win = rs.getBoolean(2);
                    }
                    Card card = new Card(Category.valueOf(rs.getString(3)), rs.getInt(4));
                    totals.computeIfAbsent(card, CardTotals::new).count(matches, rs.getInt(5), win);
                }
            }
        }
        throughId = latest;
    }

    List<CardTotals> ranked() {
        // All cards share the denominator; equal pick and ban counts also imply equal target rates.
        List<CardTotals> rows = new ArrayList<>(totals.values());
        rows.removeIf(row -> row.picked == 0 && row.banned == 0);
        rows.sort(Comparator.comparingDouble(CardTotals::winRate)
                .thenComparingInt(row -> row.picked).thenComparingInt(row -> row.banned).reversed()
                .thenComparing(row -> row.card.category().name()).thenComparingInt(row -> row.card.id()));
        return rows;
    }
}
