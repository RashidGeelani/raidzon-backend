package com.raidzon.moderation;

import com.raidzon.identity.service.AuthFailure;
import com.raidzon.notification.dto.Notification;
import com.raidzon.notification.repository.NotificationRepository;
import com.raidzon.scorecard.repository.LiveMatchRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.UUID;

@Repository @Profile("postgres")
public class ProblemReportRepository {
    static final int REPORTS_PER_DAY = 10;
    private final JdbcTemplate jdbc;
    private final NotificationRepository notifications;
    public ProblemReportRepository(JdbcTemplate jdbc, NotificationRepository notifications) { this.jdbc = jdbc; this.notifications = notifications; }

    @Transactional
    public void add(ProblemReport.Input input, UUID account) {
        // Serialize one person's requests so the daily limit can't be raced.
        jdbc.queryForList("SELECT id FROM user_accounts WHERE id=? FOR UPDATE", account);
        var sender = jdbc.queryForList("SELECT account_id FROM problem_reports WHERE id=?", UUID.class, input.id());
        if (!sender.isEmpty()) {
            if (sender.getFirst().equals(account)) return; // already received
            throw new AuthFailure(409, "ID_REUSED", "Report ID was already used.");
        }
        Integer today = jdbc.queryForObject(
            "SELECT count(*) FROM problem_reports WHERE account_id=? AND created_at>now()-interval '1 day'", Integer.class, account);
        if (today != null && today >= REPORTS_PER_DAY)
            throw new AuthFailure(429, "REPORT_LIMIT", "You've sent a lot of reports today. Try again tomorrow.");
        // The same answer for a private match and one that doesn't exist, so this can't be used to look for private matches.
        if (input.matchId() != null && !mayAttach(input.matchId(), account))
            throw new AuthFailure(404, "MATCH_NOT_AVAILABLE", "That match can't be attached. Remove it and send your report again.");
        jdbc.update("INSERT INTO problem_reports(id,account_id,category,message,match_id,app_version,page,platform) VALUES (?,?,?,?,?,?,?,?)",
            input.id(), account, input.category(), input.message(), input.matchId(), input.appVersion(), input.page(), input.platform());
    }
    /** Owned, scored or played in by this account, or anyone can watch it. */
    private boolean mayAttach(UUID match, UUID account) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM matches m WHERE m.id=? AND (? IN (m.owner_account_id,m.scoring_account_id)
                OR EXISTS(SELECT 1 FROM match_player_links l JOIN player_profiles p ON p.id=l.profile_id
                    JOIN user_accounts a ON a.id=p.claimed_by AND a.phone=p.phone WHERE l.match_id=m.id AND a.id=?)
                OR """ + " " + LiveMatchRepository.watchable("m") + "))", Boolean.class, match, account, account));
    }

    /** Newest first, up to 100 with this status; or the one report asked for. */
    public List<ProblemReport> list(String status, UUID only) {
        return jdbc.query("""
            SELECT r.*, COALESCE(p.display_name,p.initial_name) AS reporter_name, a.phone AS reporter_phone,
                m.projection #>> '{teams,0,name}' AS team_a, m.projection #>> '{teams,1,name}' AS team_b,
                (m.projection #>> '{scores,0}')::integer AS score_a, (m.projection #>> '{scores,1}')::integer AS score_b,
                m.removed_at IS NOT NULL AS removed, m.removed_reason, COALESCE(
            """ + LiveMatchRepository.watchable("m") + """
                ,false) AS watchable
            FROM problem_reports r JOIN user_accounts a ON a.id=r.account_id
            LEFT JOIN player_profiles p ON p.claimed_by=a.id AND p.phone=a.phone LEFT JOIN matches m ON m.id=r.match_id
            WHERE r.status=? OR r.id=? ORDER BY r.created_at DESC,r.id LIMIT 100
            """, (r, i) -> {
                UUID match = r.getObject("match_id", UUID.class);
                var closed = r.getTimestamp("closed_at");
                return new ProblemReport(r.getObject("id", UUID.class), r.getString("category"), r.getString("message"), r.getString("status"),
                    r.getString("reply"), r.getTimestamp("created_at").getTime(), closed == null ? null : closed.getTime(),
                    r.getString("reporter_name"), r.getString("reporter_phone"), r.getString("app_version"), r.getString("page"), r.getString("platform"),
                    match == null ? null : new ProblemReport.Match(match, r.getString("team_a"), r.getString("team_b"), r.getInt("score_a"),
                        r.getInt("score_b"), r.getBoolean("removed"), r.getString("removed_reason"), r.getBoolean("watchable")));
            }, status, only);
    }

    /** Closes an open report; a reply reaches the person as a notification. Closing it again changes and sends nothing. */
    @Transactional
    public ProblemReport close(UUID id, UUID admin, String reply) {
        var closed = jdbc.queryForList("""
            UPDATE problem_reports SET status='CLOSED',closed_at=now(),closed_by=?,reply=? WHERE id=? AND status='OPEN' RETURNING account_id
            """, UUID.class, admin, reply, id);
        if (!closed.isEmpty() && reply != null)
            notifications.notify(closed.getFirst(), Notification.Kind.PROBLEM_REPLY, "RaidzOn replied to your report", reply, null, null, null);
        var found = list(null, id);
        if (found.isEmpty()) throw new AuthFailure(404, "REPORT_NOT_FOUND", "Report not found.");
        return found.getFirst();
    }
}
