package com.raidzon.account.repository;

import com.raidzon.account.dto.AccountDashboard;
import com.raidzon.account.dto.PlayedMatches;
import com.raidzon.scorecard.repository.LiveMatchRepository;
import com.raidzon.tournament.repository.CountingRules;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.UUID;

@Repository @Profile("postgres")
public class AccountRepository {
    public record Performance(long raidPoints, long tacklePoints, long superRaids, long superTackles, long superTens, long highFives) {}
    /** Kabaddi milestones per match: a Super 10 is 10+ raid points, a High 5 is 5+ tackle points. */
    static final int SUPER_TEN = 10, HIGH_FIVE = 5;
    private static final java.time.Duration NAME_CHANGE_INTERVAL = java.time.Duration.ofDays(30);
    /** The account that created or scored match m is also one of its players. */
    static final String SELF_SCORED = " " + """
        EXISTS (
            SELECT 1 FROM match_player_links sl JOIN player_profiles sp ON sp.id=sl.profile_id
            JOIN user_accounts sa ON sa.phone=sp.phone
            WHERE sl.match_id=m.id AND sa.id IN (m.owner_account_id, m.scoring_account_id))
        """;
    /**
     * Which linked matches count in a player's stats (profile, public player page, player search): completed
     * (an unfinished match adds nothing), not practice, not removed, not self-scored, and a fixture of a tournament
     * with at least 4 teams and 3 completed matches (CountingRules); friendly matches never count. Exception: matches
     * already on the server before V23 (legacy_stats) keep counting as they did, friendlies included. A match is
     * self-scored when the account that created or scored it is also one of its players; then it counts for nobody in it.
     * Expects aliases l (match_player_links) and m (matches).
     * Starts with a space: text blocks drop the trailing space of the line it is appended to.
     */
    public static final String COUNTED = " " + """
        m.projection->>'status'='COMPLETED' AND NOT m.practice AND m.removed_at IS NULL AND NOT
        """ + SELF_SCORED + " AND ((m.legacy_stats AND NOT " + com.raidzon.tournament.repository.CountingRules.testMatch("m") + ") OR "
        + com.raidzon.tournament.repository.CountingRules.inEligibleTournament("m") + ") ";
    private final JdbcTemplate jdbc;
    public AccountRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    @org.springframework.transaction.annotation.Transactional
    public void edit(com.raidzon.identity.dto.AuthIdentity identity, String name, String verificationToken) {
        long now = System.currentTimeMillis();
        if (!com.raidzon.identity.service.AuthService.consumeFreshProof(jdbc, identity, null, verificationToken, now)) throw new com.raidzon.identity.service.AuthFailure(403,"VERIFICATION_REQUIRED","Verify the same phone again before saving. Verification lasts five minutes.");
        var profiles = jdbc.queryForList("""
            SELECT id, COALESCE(display_name, initial_name) AS current_name, display_name_changed_at FROM player_profiles
            WHERE claimed_by=? AND phone=(SELECT phone FROM user_accounts WHERE id=?) FOR UPDATE
            """, identity.accountId(), identity.accountId());
        if (profiles.isEmpty()) throw new com.raidzon.identity.service.AuthFailure(404,"PROFILE_NOT_FOUND","No linked player profile was found.");
        var profile = profiles.getFirst();
        if (name.equals(profile.get("current_name"))) return;
        // The player-owned name is shown everywhere, so changes are limited and kept in history.
        var changedAt = (java.sql.Timestamp) profile.get("display_name_changed_at");
        if (changedAt != null) {
            var nextAllowed = changedAt.toInstant().plus(NAME_CHANGE_INTERVAL);
            if (nextAllowed.isAfter(java.time.Instant.ofEpochMilli(now)))
                throw new com.raidzon.identity.service.AuthFailure(429,"NAME_CHANGE_LIMIT","You can change your name once every 30 days. Next change allowed on "
                    + java.time.format.DateTimeFormatter.ISO_LOCAL_DATE.format(nextAllowed.atZone(java.time.ZoneOffset.UTC)) + ".");
        }
        jdbc.update("INSERT INTO player_name_history(profile_id,old_name,new_name) VALUES (?,?,?)",
            profile.get("id"), profile.get("current_name"), name);
        jdbc.update("UPDATE player_profiles SET display_name=?, display_name_changed_at=now() WHERE id=?", name, profile.get("id"));
    }
    /** deviceId: the phone asking, so a live match scored on another phone can offer "Continue scoring here". */
    public AccountDashboard dashboard(UUID accountId, UUID deviceId) {
        String phone = jdbc.queryForObject("SELECT phone FROM user_accounts WHERE id=?", String.class, accountId);
        var profiles = jdbc.query("""
            SELECT p.id,COALESCE(p.display_name,p.initial_name) AS initial_name,count(DISTINCT m.id) AS match_count
            FROM player_profiles p LEFT JOIN match_player_links l ON l.profile_id=p.id
            LEFT JOIN matches m ON m.id=l.match_id AND """ + COUNTED + """
            WHERE p.claimed_by=? AND p.phone=? GROUP BY p.id,p.display_name,p.initial_name
            """, (rs, index) -> new AccountDashboard.PlayerProfile(rs.getObject("id", UUID.class),
                rs.getString("initial_name"), rs.getLong("match_count"), 0, 0, 0, 0, 0, 0), accountId, phone);
        AccountDashboard.PlayerProfile profile = null;
        if (!profiles.isEmpty()) {
            var selected = profiles.getFirst();
            var totals = performance(jdbc, selected.id(), false);
            profile = new AccountDashboard.PlayerProfile(selected.id(), selected.name(), selected.matchCount(),
                totals.raidPoints(), totals.tacklePoints(), totals.superRaids(), totals.superTackles(),
                totals.superTens(), totals.highFives());
        }
        Long tournamentCount = jdbc.queryForObject("SELECT count(*) FROM tournaments WHERE owner_account_id=?", Long.class, accountId);
        Long teamCount = jdbc.queryForObject("""
            SELECT count(*) FROM tournament_teams tt JOIN tournaments t ON t.id=tt.tournament_id
            WHERE t.owner_account_id=?
            """, Long.class, accountId);
        Long count = jdbc.queryForObject("SELECT count(*) FROM matches WHERE owner_account_id=? AND deleted_at IS NULL", Long.class, accountId);
        var matches = jdbc.query("""
            SELECT id, projection #>> '{teams,0,name}' AS team_a, projection #>> '{teams,1,name}' AS team_b,
                   projection->>'status' AS status, (projection #>> '{scores,0}')::integer AS score_a,
                   (projection #>> '{scores,1}')::integer AS score_b, updated_at, practice, removed_at IS NOT NULL AS removed,
                   (scoring_account_id=? AND scoring_session_id<>? AND removed_at IS NULL AND projection->>'status'<>'COMPLETED') AS scoring_elsewhere
            FROM matches WHERE owner_account_id=? AND deleted_at IS NULL ORDER BY updated_at DESC,id LIMIT 20
            """, (rs, index) -> new AccountDashboard.MatchSummary(rs.getObject("id", UUID.class),
                rs.getString("team_a"), rs.getString("team_b"), rs.getString("status"),
                rs.getInt("score_a"), rs.getInt("score_b"), rs.getTimestamp("updated_at").getTime(),
                rs.getBoolean("practice"), rs.getBoolean("removed"), rs.getBoolean("scoring_elsewhere")), accountId, deviceId, accountId);
        return new AccountDashboard(accountId,phone,profile,tournamentCount==null?0:tournamentCount,
            teamCount==null?0:teamCount,count==null?0:count,matches,false);
    }

    static final int PLAYED_PAGE = 20;
    /**
     * Matches this account's own player profile (claimed, same verified phone) played in, newest first. before: the last
     * match already shown. counts comes from COUNTED, so it always agrees with the profile totals. Organizer-deleted
     * matches are left out; admin-removed ones are listed but not viewable.
     */
    public PlayedMatches playedMatches(UUID accountId, UUID before) {
        var found = jdbc.query("""
            WITH mine AS (
                SELECT l.match_id,l.local_player_id FROM match_player_links l JOIN player_profiles p ON p.id=l.profile_id
                JOIN user_accounts a ON a.id=p.claimed_by AND a.phone=p.phone WHERE a.id=?
            ), page AS (
                SELECT * FROM matches WHERE deleted_at IS NULL AND id IN (SELECT match_id FROM mine)
                    AND (?::uuid IS NULL OR (created_at,id)<(SELECT c.created_at,c.id FROM matches c
                        WHERE c.id=? AND c.id IN (SELECT match_id FROM mine)))
                ORDER BY created_at DESC,id DESC LIMIT ?
            )
            SELECT m.id,m.projection #>> '{teams,0,name}' AS team_a,m.projection #>> '{teams,1,name}' AS team_b,
                (m.projection #>> '{scores,0}')::integer AS score_a,(m.projection #>> '{scores,1}')::integer AS score_b,
                m.projection->>'status' AS status,m.created_at,m.practice,m.removed_at IS NOT NULL AS removed,
                t.id IS NOT NULL AS in_tournament,t.name AS tournament_name,own.raid_points,own.tackle_points,
                COALESCE(""" + COUNTED + ",false) AS counts," + SELF_SCORED + " AS self_scored,"
                + CountingRules.testMatch("m") + " AS test_match,COALESCE(" + CountingRules.testTournament("t") + ",false) AS test_tournament,"
                + LiveMatchRepository.watchable("m") + """
                 AS viewable
            FROM page m LEFT JOIN tournament_fixtures f ON f.match_id=m.id LEFT JOIN tournaments t ON t.id=f.tournament_id
            CROSS JOIN LATERAL (
                SELECT COALESCE(sum((player.value->>'raidPoints')::bigint),0) AS raid_points,
                       COALESCE(sum((player.value->>'tacklePoints')::bigint),0) AS tackle_points
                FROM mine CROSS JOIN LATERAL jsonb_array_elements(m.projection->'teams') AS team(value)
                CROSS JOIN LATERAL jsonb_array_elements(team.value->'players') AS player(value)
                WHERE mine.match_id=m.id AND player.value->>'id'=mine.local_player_id::text
            ) own
            ORDER BY m.created_at DESC,m.id DESC
            """, (rs, index) -> new PlayedMatches.Match(rs.getObject("id", UUID.class), rs.getString("team_a"), rs.getString("team_b"),
                rs.getInt("score_a"), rs.getInt("score_b"), rs.getString("status"), rs.getTimestamp("created_at").getTime(),
                rs.getString("tournament_name"), rs.getLong("raid_points"), rs.getLong("tackle_points"),
                rs.getBoolean("counts"), reason(rs), rs.getBoolean("viewable")), accountId, before, before, PLAYED_PAGE + 1);
        boolean more = found.size() > PLAYED_PAGE;
        var page = more ? java.util.List.copyOf(found.subList(0, PLAYED_PAGE)) : found;
        return new PlayedMatches(page, more ? page.getLast().id() : null);
    }
    /** The first thing that stops a match counting; null when COUNTED says it counts. */
    private static PlayedMatches.Reason reason(java.sql.ResultSet rs) throws java.sql.SQLException {
        if (rs.getBoolean("counts")) return null;
        if (rs.getBoolean("removed")) return PlayedMatches.Reason.REMOVED;
        if (!"COMPLETED".equals(rs.getString("status"))) return PlayedMatches.Reason.NOT_FINISHED;
        if (rs.getBoolean("practice")) return PlayedMatches.Reason.PRACTICE;
        if (rs.getBoolean("self_scored")) return PlayedMatches.Reason.SELF_SCORED;
        if (rs.getBoolean("test_tournament")) return PlayedMatches.Reason.TEST_DATA;
        if (rs.getBoolean("in_tournament")) return PlayedMatches.Reason.TOURNAMENT_TOO_SMALL;
        return rs.getBoolean("test_match") ? PlayedMatches.Reason.TEST_DATA : PlayedMatches.Reason.FRIENDLY;
    }

    /**
     * A player's career totals over counted matches (COUNTED): raid and tackle points, super raids (3+ raid points in
     * one raid, undone raids left out), super tackles (a tackle by the player that earned the super tackle point),
     * Super 10s and High 5s (matches with 10+ raid / 5+ tackle points). tournamentOnly keeps to tournament fixtures,
     * as the public player page does; the profile also counts legacy friendlies.
     */
    public static Performance performance(JdbcTemplate jdbc, UUID profileId, boolean tournamentOnly) {
        String scope = tournamentOnly ? " AND EXISTS(SELECT 1 FROM tournament_fixtures pf WHERE pf.match_id=m.id) " : " ";
        var points = jdbc.queryForMap("""
            SELECT COALESCE(sum((player.value->>'raidPoints')::bigint),0) AS raid_points,
                   COALESCE(sum((player.value->>'tacklePoints')::bigint),0) AS tackle_points,
                   count(*) FILTER (WHERE m.projection->>'status'='COMPLETED'
                       AND (player.value->>'raidPoints')::integer>=?) AS super_tens,
                   count(*) FILTER (WHERE m.projection->>'status'='COMPLETED'
                       AND (player.value->>'tacklePoints')::integer>=?) AS high_fives
            FROM match_player_links l JOIN matches m ON m.id=l.match_id
            CROSS JOIN LATERAL jsonb_array_elements(m.projection->'teams') AS team(value)
            CROSS JOIN LATERAL jsonb_array_elements(team.value->'players') AS player(value)
            WHERE l.profile_id=? AND player.value->>'id'=l.local_player_id::text
              AND """ + COUNTED + scope + """
            """, SUPER_TEN, HIGH_FIVE, profileId);
        var superCounts = jdbc.queryForMap("""
            WITH effective_raids AS (
                SELECT e.match_id,e.event_id,e.components,l.local_player_id
                FROM match_player_links l JOIN match_events e ON e.match_id=l.match_id
                JOIN matches m ON m.id=l.match_id AND """ + COUNTED + scope + """
                WHERE l.profile_id=? AND e.request #>> '{intent,type}'='RAID'
                  AND NOT EXISTS (
                      SELECT 1 FROM match_events undo
                      WHERE undo.match_id=e.match_id AND undo.request #>> '{intent,type}'='UNDO'
                        AND undo.request #>> '{intent,targetEventId}'=e.event_id::text
                  )
            ), raid_totals AS (
                SELECT COALESCE(sum((component.value->>'points')::integer) FILTER (
                           WHERE component.value->>'kind' IN ('TOUCH','BONUS')
                             AND component.value->>'playerId'=r.local_player_id::text),0) AS raid_points,
                       bool_or(component.value->>'kind'='TACKLE'
                           AND component.value->>'playerId'=r.local_player_id::text) AS credited_tackle,
                       bool_or(component.value->>'kind'='SUPER_TACKLE_EXTRA') AS super_tackle
                FROM effective_raids r CROSS JOIN LATERAL jsonb_array_elements(r.components) AS component(value)
                GROUP BY r.match_id,r.event_id,r.local_player_id
            )
            SELECT count(*) FILTER (WHERE raid_points>=3) AS super_raids,
                   count(*) FILTER (WHERE credited_tackle AND super_tackle) AS super_tackles
            FROM raid_totals
            """, profileId);
        return new Performance(((Number) points.get("raid_points")).longValue(),
            ((Number) points.get("tackle_points")).longValue(),
            ((Number) superCounts.get("super_raids")).longValue(),
            ((Number) superCounts.get("super_tackles")).longValue(),
            ((Number) points.get("super_tens")).longValue(),
            ((Number) points.get("high_fives")).longValue());
    }
}
