package com.raidzon.push;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.raidzon.identity.service.AuthService;
import com.raidzon.identity.service.SmsSender;
import com.raidzon.match.domain.MatchState;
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
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Push tokens (endpoints, ownership, limits) and who gets which push, against a local test database. */
@SpringBootTest @AutoConfigureMockMvc @ActiveProfiles("postgres") @Import(PushHttpTest.SmsConfig.class)
@EnabledIfEnvironmentVariable(named = "RAIDZON_TEST_DATABASE_URL", matches = ".+")
class PushHttpTest {
    @Autowired MockMvc http; @Autowired ObjectMapper json; @Autowired JdbcTemplate jdbc; @Autowired TestSms sms;
    @Autowired PushTokenRepository tokens;

    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) {
        String url = System.getenv("RAIDZON_TEST_DATABASE_URL"), user = System.getenv().getOrDefault("RAIDZON_TEST_DATABASE_USERNAME", "raidzon_test"),
                password = System.getenv().getOrDefault("RAIDZON_TEST_DATABASE_PASSWORD", "");
        var data = new PGSimpleDataSource(); data.setURL(url); data.setUser(user); data.setPassword(password);
        String schema = "test_push_" + UUID.randomUUID().toString().replace("-", ""); new JdbcTemplate(data).execute("CREATE SCHEMA " + schema);
        properties.add("raidzon.database.url", () -> url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema);
        properties.add("raidzon.database.username", () -> user); properties.add("raidzon.database.password", () -> password);
        properties.add("raidzon.auth.pepper", () -> "test-only-pepper-that-is-at-least-32-characters");
    }

    /** Catches the sign-in codes instead of texting them (same idea as AuthHttpTest's). */
    static class TestSms implements SmsSender {
        final Map<String, String> codes = new java.util.concurrent.ConcurrentHashMap<>();
        public boolean available() { return true; }
        public void sendCode(String phone, String code) { codes.put(phone, code); }
    }
    @TestConfiguration static class SmsConfig { @Bean @Primary TestSms testSms() { return new TestSms(); } }

    // --- helpers (same style as the other HTTP tests) ---
    String phone() { return "+91" + String.format(Locale.ROOT, "%010d", Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 10_000_000_000L)); }
    String secret() { return Base64.getUrlEncoder().withoutPadding().encodeToString(UUID.randomUUID().toString().substring(0, 32).getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
    JsonNode send(String path, Object body, String token, int status) throws Exception {
        var request = post("/api/v1" + path).contentType("application/json").content(json.writeValueAsBytes(body));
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
    String pushToken() { return "ExponentPushToken[" + UUID.randomUUID().toString().replace("-", "") + "]"; }
    List<String> savedFor(UUID account) { return jdbc.queryForList("SELECT token FROM push_tokens WHERE account_id=? ORDER BY token", String.class, account); }

    /** Runs tasks at once on the calling thread, so the test can check what was sent. */
    static class Direct extends AbstractExecutorService {
        public void execute(Runnable task) { task.run(); }
        public void shutdown() {} public List<Runnable> shutdownNow() { return List.of(); }
        public boolean isShutdown() { return false; } public boolean isTerminated() { return false; }
        public boolean awaitTermination(long t, TimeUnit u) { return true; }
    }
    /** Records messages instead of calling Expo; tokens listed in `gone` are reported as uninstalled. */
    static class Recording extends ExpoPushClient {
        final List<Message> sent = new ArrayList<>(); final Set<String> gone = new HashSet<>();
        Recording() { super(new ObjectMapper(), body -> { throw new UnsupportedOperationException(); }); }
        @Override public List<String> send(List<Message> messages) { sent.addAll(messages); return messages.stream().map(Message::to).filter(gone::contains).toList(); }
    }

    @Test void phonesSaveAndRemoveTheirOwnTokens() throws Exception {
        String me = login(phone()), other = login(phone()), token = pushToken();
        assertTrue(send("/account/push-tokens", Map.of("token", token, "platform", "ios"), me, 200).get("saved").asBoolean());
        assertEquals(List.of(token), savedFor(account(me)));
        // Bad input and no sign-in are refused.
        send("/account/push-tokens", Map.of("token", "not-a-token", "platform", "ios"), me, 422);
        send("/account/push-tokens", Map.of("token", pushToken(), "platform", "windows"), me, 422);
        send("/account/push-tokens", Map.of("token", pushToken(), "platform", "ios"), null, 401);
        // Someone else can't remove my token…
        String removed = http.perform(delete("/api/v1/account/push-tokens").param("token", token).header("Authorization", "Bearer " + other))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertFalse(json.readTree(removed).get("removed").asBoolean());
        assertEquals(List.of(token), savedFor(account(me)));
        // …but if they sign in on that same phone, the token moves to them.
        send("/account/push-tokens", Map.of("token", token, "platform", "android"), other, 200);
        assertEquals(List.of(), savedFor(account(me)));
        assertEquals(List.of(token), savedFor(account(other)));
        // And I can remove my own.
        http.perform(delete("/api/v1/account/push-tokens").param("token", token).header("Authorization", "Bearer " + other)).andExpect(status().isOk());
        assertEquals(List.of(), savedFor(account(other)));
    }

    @Test void anAccountKeepsAtMostTenPhones() throws Exception {
        String me = login(phone());
        for (int i = 0; i < PushTokenRepository.MAX_PER_ACCOUNT + 3; i++) send("/account/push-tokens", Map.of("token", pushToken(), "platform", "android"), me, 200);
        assertEquals(PushTokenRepository.MAX_PER_ACCOUNT, savedFor(account(me)).size());
    }

    String ruleset;
    /** A match scored by `scorer` with the given phones in team 0's squad. */
    UUID match(String scorer, List<String> phones, boolean practice) throws Exception {
        UUID id = UUID.randomUUID();
        var squad0 = IntStream.range(0, 7).mapToObj(i -> Map.of("id", UUID.randomUUID(), "name", "Lion " + i, "phone", i < phones.size() ? phones.get(i) : "")).toList();
        var squad1 = IntStream.range(0, 7).mapToObj(i -> Map.of("id", UUID.randomUUID(), "name", "Tiger " + i, "phone", "")).toList();
        var body = new HashMap<String, Object>(Map.of("matchId", id, "teams", List.of(Map.of("name", "Lions", "players", squad0), Map.of("name", "Tigers", "players", squad1)),
                "firstTurn", 0, "halfMinutes", 20, "raidSeconds", 30, "startedAt", 1000));
        if (practice) body.put("practice", true);
        ruleset = send("/matches", body, scorer, 201).get("rulesetVersion").asText();
        return id;
    }
    void event(String scorer, UUID match, int base, Map<String, Object> intent) throws Exception {
        send("/matches/" + match + "/events", Map.of("id", UUID.randomUUID(), "baseVersion", base, "rulesetVersion", ruleset, "occurredAt", 2000 + base * 1000L, "intent", intent), scorer, 200);
    }

    @Test void playersHearWhenTheirMatchStartsAndAtFullTimeOnceEach() throws Exception {
        String scorerPhone = phone(), playerPhone = phone();
        String scorer = login(scorerPhone), player = login(playerPhone);
        String scorerToken = pushToken(), playerToken = pushToken();
        tokens.save(account(scorer), UUID.fromString(jdbc.queryForObject("SELECT device_id::text FROM auth_tokens WHERE token_hash=?", String.class, AuthService.hash(scorer))), scorerToken, "ios");
        tokens.save(account(player), UUID.fromString(jdbc.queryForObject("SELECT device_id::text FROM auth_tokens WHERE token_hash=?", String.class, AuthService.hash(player))), playerToken, "android");
        var expo = new Recording();
        var push = new PushService(tokens, expo, new Direct());

        // The scorer is in the squad too, but already knows: only the other player is told.
        UUID match = match(scorer, List.of(scorerPhone, playerPhone), false);
        event(scorer, match, 0, Map.of("type", "TECHNICAL", "side", 0));
        push.matchProgress(match, 1, MatchState.Status.LIVE);
        push.matchProgress(match, 1, MatchState.Status.LIVE); // a repeat (e.g. the same tap retried) sends nothing more
        assertEquals(1, expo.sent.size());
        assertEquals(playerToken, expo.sent.getFirst().to());
        assertEquals("Lions vs Tigers has started", expo.sent.getFirst().title());
        assertEquals("/match/" + match, expo.sent.getFirst().data().get("path"));

        push.matchProgress(match, 2, MatchState.Status.LIVE); // an ordinary tap: nothing
        assertEquals(1, expo.sent.size());

        event(scorer, match, 1, Map.of("type", "END_HALF"));
        event(scorer, match, 2, Map.of("type", "SECOND_HALF"));
        event(scorer, match, 3, Map.of("type", "END_MATCH"));
        expo.gone.add(playerToken); // …and this phone has since uninstalled the app
        push.matchProgress(match, 4, MatchState.Status.COMPLETED);
        push.matchProgress(match, 4, MatchState.Status.COMPLETED);
        assertEquals(2, expo.sent.size());
        assertEquals("Full time: Lions 1 – 0 Tigers", expo.sent.get(1).title());
        assertEquals("Lions win", expo.sent.get(1).body());
        assertEquals(List.of(), savedFor(account(player))); // the uninstalled phone's token is forgotten
    }

    @Test void practiceMatchesAndPushTurnedOffSendNothing() throws Exception {
        String scorer = login(phone()), playerPhone = phone(), player = login(playerPhone);
        tokens.save(account(player), UUID.fromString(jdbc.queryForObject("SELECT device_id::text FROM auth_tokens WHERE token_hash=?", String.class, AuthService.hash(player))), pushToken(), "ios");
        var expo = new Recording();
        UUID practice = match(scorer, List.of(playerPhone), true);
        event(scorer, practice, 0, Map.of("type", "TECHNICAL", "side", 0));
        new PushService(tokens, expo, new Direct()).matchProgress(practice, 1, MatchState.Status.LIVE);
        assertEquals(List.of(), expo.sent);
        UUID real = match(scorer, List.of(playerPhone), false);
        event(scorer, real, 0, Map.of("type", "TECHNICAL", "side", 0));
        var off = new PushService(tokens, null, new Direct());
        assertFalse(off.enabled());
        off.matchProgress(real, 1, MatchState.Status.LIVE); // RAIDZON_PUSH_ENABLED not set
        assertEquals(List.of(), expo.sent);
    }

    @Test void teamInviteReachesTheInvitedPhone() throws Exception {
        String invitee = login(phone());
        String token = pushToken();
        tokens.save(account(invitee), UUID.fromString(jdbc.queryForObject("SELECT device_id::text FROM auth_tokens WHERE token_hash=?", String.class, AuthService.hash(invitee))), token, "ios");
        var expo = new Recording();
        UUID team = UUID.randomUUID();
        new PushService(tokens, expo, new Direct()).teamInvite(account(invitee), "Valley Raiders", team);
        assertEquals(1, expo.sent.size());
        assertEquals("You're invited to join Valley Raiders", expo.sent.getFirst().title());
        assertEquals("/teams", expo.sent.getFirst().data().get("path"));
        assertEquals(token, expo.sent.getFirst().to());
    }
}
