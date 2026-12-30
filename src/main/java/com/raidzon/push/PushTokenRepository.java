package com.raidzon.push;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Expo push tokens of signed-in phones, and which match pushes were already sent. */
@Repository @Profile("postgres")
public class PushTokenRepository {
    /** A phone can sign in to one account; an account rarely has more than a few phones. */
    static final int MAX_PER_ACCOUNT = 10;
    private final JdbcTemplate jdbc;
    public PushTokenRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /** Saves this phone's token for the account (moving it if another account had it), keeping the newest few. */
    public void save(UUID account, UUID device, String token, String platform) {
        jdbc.update("""
            INSERT INTO push_tokens(token, account_id, device_id, platform) VALUES (?, ?, ?, ?)
            ON CONFLICT (token) DO UPDATE SET account_id = excluded.account_id, device_id = excluded.device_id,
                platform = excluded.platform, updated_at = now()
            """, token, account, device, platform);
        jdbc.update("""
            DELETE FROM push_tokens WHERE account_id = ? AND token NOT IN (
                SELECT token FROM push_tokens WHERE account_id = ? ORDER BY updated_at DESC, token LIMIT ?)
            """, account, account, MAX_PER_ACCOUNT);
    }
    /** Only the owner can remove a token. */
    public boolean remove(UUID account, String token) {
        return jdbc.update("DELETE FROM push_tokens WHERE account_id = ? AND token = ?", account, token) > 0;
    }
    public List<String> tokensFor(Collection<UUID> accounts) {
        if (accounts.isEmpty()) return List.of();
        return jdbc.queryForList("SELECT token FROM push_tokens WHERE account_id = ANY(?)", String.class, (Object) accounts.toArray(UUID[]::new));
    }
    /** Expo says these phones uninstalled the app or turned notifications off for good. */
    public void forget(Collection<String> tokens) {
        if (!tokens.isEmpty()) jdbc.update("DELETE FROM push_tokens WHERE token = ANY(?)", (Object) tokens.toArray(String[]::new));
    }

    /** A real, live match (not practice, removed or deleted): its names, score, status and who is playing in it. */
    public record MatchInfo(String teamA, String teamB, int scoreA, int scoreB, String status, String winner, List<UUID> players) {}
    public MatchInfo match(UUID matchId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
            SELECT m.projection #>> '{teams,0,name}' AS team_a, m.projection #>> '{teams,1,name}' AS team_b,
                   (m.projection #>> '{scores,0}')::int AS score_a, (m.projection #>> '{scores,1}')::int AS score_b,
                   m.projection ->> 'status' AS status, m.projection ->> 'winner' AS winner, m.scoring_account_id
            FROM matches m
            WHERE m.id = ? AND NOT m.practice AND m.removed_at IS NULL AND m.deleted_at IS NULL
            """, matchId);
        if (rows.isEmpty()) return null;
        var row = rows.getFirst();
        // Everyone whose phone is in either squad, except the scorer (they already know).
        List<UUID> players = jdbc.queryForList("""
            SELECT DISTINCT u.id FROM matches m
            CROSS JOIN LATERAL jsonb_array_elements(m.projection -> 'teams') AS team(value)
            CROSS JOIN LATERAL jsonb_array_elements(team.value -> 'players') AS player(value)
            JOIN user_accounts u ON u.phone = player.value ->> 'phone'
            WHERE m.id = ? AND u.id <> m.scoring_account_id
            """, UUID.class, matchId);
        return new MatchInfo((String) row.get("team_a"), (String) row.get("team_b"), ((Number) row.get("score_a")).intValue(),
                ((Number) row.get("score_b")).intValue(), (String) row.get("status"), (String) row.get("winner"), players);
    }
    /** True the first time for this match and kind; false if it was already sent. */
    public boolean markSent(UUID matchId, String kind) {
        return jdbc.update("INSERT INTO match_push_sent(match_id, kind) VALUES (?, ?) ON CONFLICT DO NOTHING", matchId, kind) == 1;
    }
}
