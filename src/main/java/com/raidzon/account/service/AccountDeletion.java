package com.raidzon.account.service;

import com.raidzon.identity.dto.AuthIdentity;
import com.raidzon.identity.service.AuthFailure;
import com.raidzon.identity.service.AuthService;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * "Delete my account" (App Store and Google Play require it in the app). Needs a fresh phone verification on
 * the same device (like moving a match to another phone). Personal data is removed or anonymised in one
 * transaction; match history (append-only) and scores stay, so tournament standings remain correct.
 */
@Service @Profile("postgres")
public class AccountDeletion {
    public static final String DELETED_NAME = "Deleted player";
    private final JdbcTemplate jdbc;
    public AccountDeletion(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /** What happened to the things other people rely on. */
    public record Result(boolean deleted, int teamsTransferred, int teamsArchived, int tournamentsHidden) {}

    @Transactional
    public Result delete(AuthIdentity identity, String sessionToken, String verificationToken) {
        UUID account = identity.accountId();
        var rows = jdbc.queryForList("SELECT phone FROM user_accounts WHERE id = ? AND deleted_at IS NULL FOR UPDATE", String.class, account);
        if (rows.isEmpty()) throw new AuthFailure(404, "ACCOUNT_NOT_FOUND", "This account was already deleted.");
        // Runs in this transaction: if anything below fails, the proof stays unused and nothing is deleted.
        if (!AuthService.consumeFreshProof(jdbc, identity, sessionToken, verificationToken, System.currentTimeMillis()))
            throw new AuthFailure(403, "VERIFICATION_REQUIRED", "Verify your phone number again to delete your account. The code is valid for five minutes.");
        String phone = rows.getFirst();
        List<UUID> profiles = jdbc.queryForList("SELECT id FROM player_profiles WHERE claimed_by = ? OR phone = ?", UUID.class, account, phone);
        UUID[] profileIds = profiles.toArray(UUID[]::new);

        // 1. Teams this account owns: hand each to its longest-standing accepted staff member who still has an
        //    account; with nobody to take over, archive it (read-only, gone from everyone's lists).
        int transferred = 0, archived = 0;
        for (UUID team : jdbc.queryForList("SELECT id FROM teams WHERE owner_account_id = ? AND NOT archived FOR UPDATE", UUID.class, account)) {
            List<Map<String, Object>> heir = jdbc.queryForList("""
                SELECT s.profile_id, p.claimed_by FROM team_staff s
                JOIN player_profiles p ON p.id = s.profile_id
                JOIN user_accounts u ON u.id = p.claimed_by AND u.deleted_at IS NULL
                WHERE s.team_id = ? AND s.accepted_at IS NOT NULL AND p.claimed_by <> ?
                ORDER BY s.added_at, s.role, s.profile_id LIMIT 1
                """, team, account);
            if (heir.isEmpty()) {
                jdbc.update("UPDATE teams SET archived = true, revision = revision + 1, updated_at = now() WHERE id = ?", team);
                archived++;
            } else {
                // The new owner isn't also listed as staff.
                jdbc.update("DELETE FROM team_staff WHERE team_id = ? AND profile_id = ?", team, heir.getFirst().get("profile_id"));
                jdbc.update("UPDATE teams SET owner_account_id = ?, revision = revision + 1, updated_at = now() WHERE id = ?", heir.getFirst().get("claimed_by"), team);
                transferred++;
            }
        }

        // 2. Tournaments: there is no co-organizer to hand them to, so hide them from public lists and close requests.
        int hidden = jdbc.update("UPDATE tournaments SET hidden_at = now(), registration_open = false WHERE owner_account_id = ? AND hidden_at IS NULL", account);

        // 3. Other people's teams: pending invites go; accepted squad places end (kept as "left"); staff roles go.
        if (profileIds.length > 0) {
            jdbc.update("DELETE FROM team_members WHERE profile_id = ANY(?) AND accepted_at IS NULL AND left_at IS NULL", (Object) profileIds);
            jdbc.update("UPDATE team_members SET left_at = now(), leadership = NULL WHERE profile_id = ANY(?) AND left_at IS NULL", (Object) profileIds);
            jdbc.update("DELETE FROM team_staff WHERE profile_id = ANY(?)", (Object) profileIds);
            // The player profile: anonymised and detached from the phone, so a new sign-up starts fresh.
            jdbc.update("DELETE FROM player_name_history WHERE profile_id = ANY(?)", (Object) profileIds);
            jdbc.update("""
                UPDATE player_profiles SET display_name = ?, initial_name = ?, display_name_changed_at = now(),
                    claimed_by = NULL, phone = 'deleted:' || id::text, deleted_at = now()
                WHERE id = ANY(?)
                """, DELETED_NAME, DELETED_NAME, profileIds);
        }

        // 4. Join requests still waiting: withdrawn, and the organizer's "new request" alert cleared.
        jdbc.update("""
            UPDATE notifications SET read_at = now() WHERE kind = 'JOIN_REQUEST_RECEIVED' AND read_at IS NULL
            AND join_request_id IN (SELECT id FROM tournament_join_requests WHERE requested_by = ? AND status = 'PENDING')
            """, account);
        jdbc.update("UPDATE tournament_join_requests SET status = 'WITHDRAWN', decided_at = now() WHERE requested_by = ? AND status = 'PENDING'", account);

        // 5. Everything that is only about this person.
        jdbc.update("DELETE FROM notifications WHERE account_id = ?", account);
        jdbc.update("DELETE FROM problem_reports WHERE account_id = ?", account);
        jdbc.update("DELETE FROM push_tokens WHERE account_id = ?", account);
        jdbc.update("DELETE FROM tournament_followers WHERE account_id = ?", account);
        jdbc.update("UPDATE app_installs SET user_id = NULL WHERE user_id = ?", account);
        if (phone != null) jdbc.update("DELETE FROM auth_challenges WHERE phone = ?", phone);
        jdbc.update("UPDATE auth_tokens SET revoked = true WHERE account_id = ?", account);
        jdbc.update("UPDATE user_accounts SET phone = NULL, deleted_at = now() WHERE id = ?", account);
        return new Result(true, transferred, archived, hidden);
    }
}
