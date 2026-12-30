package com.raidzon.account;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.raidzon.identity.service.AuthService;
import com.raidzon.identity.service.SmsSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import java.util.*;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** "Delete my account": personal data goes, scores stay, owned teams/tournaments are handed over or hidden. */
@SpringBootTest @AutoConfigureMockMvc @ActiveProfiles("postgres") @Import(AccountDeletionHttpTest.SmsConfig.class)
@EnabledIfEnvironmentVariable(named = "RAIDZON_TEST_DATABASE_URL", matches = ".+")
class AccountDeletionHttpTest {
    @Autowired MockMvc http; @Autowired ObjectMapper json; @Autowired JdbcTemplate jdbc; @Autowired TestSms sms;

    static class TestSms implements SmsSender {
        final Map<String, String> codes = new java.util.concurrent.ConcurrentHashMap<>();
        public boolean available() { return true; }
        public void sendCode(String phone, String code) { codes.put(phone, code); }
    }
    @TestConfiguration static class SmsConfig { @Bean @Primary TestSms testSms() { return new TestSms(); } }

    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) {
        String url = System.getenv("RAIDZON_TEST_DATABASE_URL"), user = System.getenv().getOrDefault("RAIDZON_TEST_DATABASE_USERNAME", "raidzon_test"),
                password = System.getenv().getOrDefault("RAIDZON_TEST_DATABASE_PASSWORD", "");
        var data = new PGSimpleDataSource(); data.setURL(url); data.setUser(user); data.setPassword(password);
        String schema = "test_delete_" + UUID.randomUUID().toString().replace("-", ""); new JdbcTemplate(data).execute("CREATE SCHEMA " + schema);
        properties.add("raidzon.database.url", () -> url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema);
        properties.add("raidzon.database.username", () -> user); properties.add("raidzon.database.password", () -> password);
        properties.add("raidzon.auth.pepper", () -> "test-only-pepper-that-is-at-least-32-characters");
    }

    String phone() { return "+91" + String.format(Locale.ROOT, "%010d", Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 10_000_000_000L)); }
    String secret() { return Base64.getUrlEncoder().withoutPadding().encodeToString(UUID.randomUUID().toString().substring(0, 32).getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
    JsonNode send(String path, Object body, String token, int status) throws Exception {
        var request = post("/api/v1" + path).contentType("application/json").content(json.writeValueAsBytes(body));
        if (token != null) request.header("Authorization", "Bearer " + token);
        String text = http.perform(request).andExpect(status().is(status)).andReturn().getResponse().getContentAsString();
        return text.isEmpty() ? null : json.readTree(text);
    }
    JsonNode read(String path, String token, int status) throws Exception {
        var request = get("/api/v1" + path);
        if (token != null) request.header("Authorization", "Bearer " + token);
        String text = http.perform(request).andExpect(status().is(status)).andReturn().getResponse().getContentAsString();
        return text.isEmpty() ? null : json.readTree(text);
    }
    String login(String phone) throws Exception {
        UUID device = UUID.randomUUID(); String key = secret();
        var challenge = send("/auth/challenges", Map.of("phone", phone, "deviceId", device, "deviceSecret", key), null, 200);
        return send("/auth/verify", Map.of("challengeId", challenge.get("challengeId").asText(), "code", sms.codes.get(phone), "deviceId", device, "deviceSecret", key), null, 200).get("token").asText();
    }
    UUID account(String token) { return jdbc.queryForObject("SELECT account_id FROM auth_tokens WHERE token_hash=?", UUID.class, AuthService.hash(token)); }
    /** A fresh phone verification on the same device: what the app gets from a new code (like takeover proofs). */
    String proof(String session) {
        String token = secret();
        jdbc.update("""
            INSERT INTO auth_tokens(token_hash,account_id,device_id,expires_at,verified_at)
            SELECT ?,account_id,device_id,expires_at,? FROM auth_tokens WHERE token_hash=?
            """, AuthService.hash(token), System.currentTimeMillis(), AuthService.hash(session));
        return token;
    }
    UUID team(String owner, String name) throws Exception {
        UUID id = UUID.randomUUID(); send("/teams", Map.of("id", id, "name", name), owner, 200); return id;
    }

    @Test void deletingRemovesPersonalDataKeepsScoresAndHandsOverOrHides() throws Exception {
        String myPhone = phone(), managerPhone = phone(), otherOwnerPhone = phone();
        String me = login(myPhone), manager = login(managerPhone), otherOwner = login(otherOwnerPhone);
        UUID myId = account(me);

        // A team with an accepted manager (handed over) and a team with nobody else (archived).
        UUID shared = team(me, "Valley Raiders"), solo = team(me, "Solo Squad");
        send("/teams/" + shared + "/staff", Map.of("name", "Manager", "phone", managerPhone, "role", "MANAGER"), me, 200);
        send("/teams/" + shared + "/invitations/accept", Map.of(), manager, 200);
        // I'm an accepted player in someone else's team, and invited (not yet answered) to another.
        UUID theirs = team(otherOwner, "Hill Tigers"), invitedTo = team(otherOwner, "Lake Lions");
        send("/teams/" + theirs + "/members", Map.of("id", UUID.randomUUID(), "name", "Me Typed", "phone", myPhone), otherOwner, 200);
        send("/teams/" + theirs + "/invitations/accept", Map.of(), me, 200);
        send("/teams/" + invitedTo + "/members", Map.of("id", UUID.randomUUID(), "name", "Me Again", "phone", myPhone), otherOwner, 200);
        // A tournament I organise, a push token, a notification, and a match I scored.
        UUID cup = UUID.randomUUID(); String cupName = "Springcup" + cup.toString().substring(0, 8);
        jdbc.update("INSERT INTO tournaments(id,owner_account_id,name,venue,starts_on,half_minutes,raid_seconds) VALUES (?,?,?,?,CURRENT_DATE,20,30)", cup, myId, cupName, "Ground");
        send("/account/problem-reports", Map.of("id", UUID.randomUUID(), "category", "OTHER", "message", "Please help"), me, 200);
        send("/account/push-tokens", Map.of("token", "ExponentPushToken[mine1]", "platform", "android"), me, 200);
        UUID match = UUID.randomUUID();
        var teams = IntStream.range(0, 2).mapToObj(side -> Map.of("name", "Team " + side, "players",
                IntStream.range(0, 7).mapToObj(i -> Map.of("id", UUID.randomUUID(), "name", "Player " + side + i, "phone", "")).toList())).toList();
        send("/matches", Map.of("matchId", match, "teams", teams, "firstTurn", 0, "halfMinutes", 20, "raidSeconds", 30, "startedAt", 1000), me, 201);
        send("/matches/" + match + "/events", Map.of("id", UUID.randomUUID(), "baseVersion", 0, "rulesetVersion", "raidzon-v3", "occurredAt", 2000, "intent", Map.of("type", "TECHNICAL", "side", 0)), me, 200);
        assertTrue(jdbc.queryForObject("SELECT count(*) FROM notifications WHERE account_id=?", Integer.class, myId) > 0); // the team invite
        String scoreBefore = jdbc.queryForObject("SELECT projection::text FROM matches WHERE id=?", String.class, match);
        assertEquals(1, read("/public/tournaments?search=" + cupName, null, 200).size());

        // Without a fresh verification nothing happens.
        send("/account/delete", Map.of(), me, 403);
        send("/account/delete", Map.of("verificationToken", me), me, 403); // the session itself is not a proof
        assertNotNull(jdbc.queryForObject("SELECT phone FROM user_accounts WHERE id=?", String.class, myId));

        var result = send("/account/delete", Map.of("verificationToken", proof(me)), me, 200);
        assertEquals(1, result.get("teamsTransferred").asInt());
        assertEquals(1, result.get("teamsArchived").asInt());
        assertEquals(1, result.get("tournamentsHidden").asInt());

        // Signed out everywhere; the phone number is gone from the account.
        read("/account/dashboard", me, 401);
        assertNull(jdbc.queryForObject("SELECT phone FROM user_accounts WHERE id=?", String.class, myId));
        assertNotNull(jdbc.queryForObject("SELECT deleted_at FROM user_accounts WHERE id=?", Object.class, myId));
        // Player profile anonymised and detached from the number.
        var profile = jdbc.queryForMap("SELECT display_name, phone, claimed_by FROM player_profiles WHERE phone LIKE 'deleted:%' AND display_name='Deleted player'");
        assertNull(profile.get("claimed_by"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM player_profiles WHERE phone=?", Integer.class, myPhone));
        // Personal rows gone.
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM problem_reports WHERE account_id=?", Integer.class, myId));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM push_tokens WHERE account_id=?", Integer.class, myId));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM notifications WHERE account_id=?", Integer.class, myId));
        // Teams: handed to the manager (no longer listed as staff), the solo team archived.
        assertEquals(account(manager), jdbc.queryForObject("SELECT owner_account_id FROM teams WHERE id=?", UUID.class, shared));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM team_staff WHERE team_id=?", Integer.class, shared));
        assertTrue(jdbc.queryForObject("SELECT archived FROM teams WHERE id=?", Boolean.class, solo));
        // Other people's teams: my place ended, the unanswered invite removed.
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM team_members m JOIN player_profiles p ON p.id=m.profile_id WHERE m.team_id=? AND m.left_at IS NULL AND p.deleted_at IS NOT NULL", Integer.class, theirs));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM team_members m JOIN player_profiles p ON p.id=m.profile_id WHERE m.team_id=? AND p.deleted_at IS NOT NULL", Integer.class, invitedTo));
        // My tournament is hidden from public lists; the match and its score are exactly as recorded.
        assertEquals(0, read("/public/tournaments?search=" + cupName, null, 200).size());
        assertEquals(scoreBefore, jdbc.queryForObject("SELECT projection::text FROM matches WHERE id=?", String.class, match));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM match_events WHERE match_id=?", Integer.class, match));

        // The same number can sign up again: a brand-new account with no old profile or stats.
        jdbc.update("DELETE FROM auth_rate_limits"); // skip the one-minute wait between code requests
        String again = login(myPhone);
        assertNotEquals(myId, account(again));
        assertTrue(read("/account/dashboard", again, 200).get("playerProfile").isNull());
    }

    @Test void deletionAttemptsAreRateLimited() throws Exception {
        String me = login(phone());
        for (int i = 0; i < 5; i++) send("/account/delete", Map.of("verificationToken", "not-a-real-proof-token-xxxxxxxxxxxxxxxxxxx"), me, 403);
        send("/account/delete", Map.of("verificationToken", proof(me)), me, 429); // even a valid proof waits once the limit is hit
        assertNotNull(jdbc.queryForObject("SELECT phone FROM user_accounts WHERE id=?", String.class, account(me)));
    }
}
