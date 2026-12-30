package com.raidzon.identity.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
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

/** "Report a problem": what is stored, limits, private matches, the admin list and replies. */
@SpringBootTest @AutoConfigureMockMvc @ActiveProfiles("postgres") @Import(AuthHttpTest.SmsConfig.class)
@EnabledIfEnvironmentVariable(named = "RAIDZON_TEST_DATABASE_URL", matches = ".+")
class ProblemReportHttpTest {
    static final String ADMIN = "+919111122233";
    @Autowired MockMvc http; @Autowired ObjectMapper json; @Autowired JdbcTemplate jdbc; @Autowired AuthHttpTest.TestSms sms;
    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) {
        String url = System.getenv("RAIDZON_TEST_DATABASE_URL"), user = System.getenv().getOrDefault("RAIDZON_TEST_DATABASE_USERNAME", "raidzon_test"), password = System.getenv().getOrDefault("RAIDZON_TEST_DATABASE_PASSWORD", "");
        var data = new PGSimpleDataSource(); data.setURL(url); data.setUser(user); data.setPassword(password);
        String schema = "test_problem_" + UUID.randomUUID().toString().replace("-", ""); new JdbcTemplate(data).execute("CREATE SCHEMA " + schema);
        properties.add("raidzon.database.url", () -> url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema);
        properties.add("raidzon.database.username", () -> user); properties.add("raidzon.database.password", () -> password);
        properties.add("RAIDZON_ADMIN_PHONES", () -> ADMIN);
        properties.add("raidzon.auth.pepper", () -> "test-only-pepper-that-is-at-least-32-characters");
    }
    String phone() { return "+919" + String.format(Locale.ROOT, "%09d", Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 1_000_000_000L)); }
    String login(String phone) throws Exception {
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]); UUID device = UUID.randomUUID();
        var challenge = send("/auth/challenges", Map.of("phone", phone, "deviceId", device, "deviceSecret", secret), null, 200);
        return send("/auth/verify", Map.of("challengeId", challenge.get("challengeId").asText(), "code", sms.codes.get(phone), "deviceId", device, "deviceSecret", secret), null, 200).get("token").asText();
    }
    JsonNode send(String path, Object body, String token, int status) throws Exception {
        var request = post("/api/v1" + path).contentType("application/json").content(json.writeValueAsBytes(body));
        if (token != null) request.header("Authorization", "Bearer " + token);
        String text = http.perform(request).andExpect(status().is(status)).andReturn().getResponse().getContentAsString();
        return json.readTree(text.isEmpty() ? "null" : text);
    }
    JsonNode read(String path, String token, int status) throws Exception {
        var request = get("/api/v1" + path);
        if (token != null) request.header("Authorization", "Bearer " + token);
        return json.readTree(http.perform(request).andExpect(status().is(status)).andReturn().getResponse().getContentAsString());
    }
    UUID match(String scorer, String player) throws Exception {
        UUID id = UUID.randomUUID();
        var teams = IntStream.range(0, 2).mapToObj(side -> Map.of("name", side == 0 ? "Valley Raiders" : "Hill Tigers", "players",
            IntStream.range(0, 7).mapToObj(i -> Map.of("id", UUID.randomUUID(), "name", "Player " + side + i, "phone", side + i == 0 ? player : "")).toList())).toList();
        send("/matches", Map.of("matchId", id, "teams", teams, "firstTurn", 0, "halfMinutes", 20, "raidSeconds", 30, "startedAt", 1000), scorer, 201);
        return id;
    }
    Map<String, Object> report(String message, UUID match) {
        var body = new HashMap<String, Object>(Map.of("id", UUID.randomUUID(), "category", "NOT_WORKING", "message", message,
            "appVersion", "Version 0.1.1", "page", "/help?token=secret#x", "platform", "Chrome 131 on Android"));
        if (match != null) body.put("matchId", match);
        return body;
    }
    JsonNode find(JsonNode list, Object id) {
        for (var item : list) if (item.get("id").asText().equals(id.toString())) return item;
        return null;
    }

    @Test void adminReadsClosesAndRepliesOnce() throws Exception {
        String myPhone = phone(), scorer = login(phone());
        UUID match = match(scorer, myPhone);
        String me = login(myPhone), admin = login(ADMIN);
        jdbc.update("UPDATE matches SET removed_at=now(),removed_by=owner_account_id,removed_reason='Fake match' WHERE id=?", match);
        var body = report("  <b>We did play</b>\r\nthis match  ", match); body.put("category", "MATCH_REMOVED");
        assertTrue(send("/account/problem-reports", body, me, 200).get("received").asBoolean());
        send("/account/problem-reports", body, me, 200); // sent again after a lost answer: filed once
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM problem_reports WHERE id=?", Integer.class, body.get("id")));
        send("/account/problem-reports", body, scorer, 409);

        // Only admins see or close reports.
        read("/admin/problem-reports", null, 401); read("/admin/problem-reports", me, 403);
        send("/admin/problem-reports/" + body.get("id") + "/close", Map.of(), me, 403);

        var seen = find(read("/admin/problem-reports", admin, 200), body.get("id"));
        assertEquals("<b>We did play</b>\nthis match", seen.get("message").asText());
        assertEquals("MATCH_REMOVED", seen.get("category").asText()); assertEquals("OPEN", seen.get("status").asText());
        assertEquals(myPhone, seen.get("reporterPhone").asText()); assertEquals("Player 00", seen.get("reporterName").asText());
        assertEquals("/help", seen.get("page").asText(), "no query string"); assertEquals("Version 0.1.1", seen.get("appVersion").asText());
        assertEquals("Chrome 131 on Android", seen.get("platform").asText());
        assertEquals("Valley Raiders", seen.at("/match/teamA").asText()); assertEquals("Fake match", seen.at("/match/removedReason").asText());
        assertTrue(seen.at("/match/removed").asBoolean()); assertFalse(seen.at("/match/watchable").asBoolean());

        send("/admin/problem-reports/" + body.get("id") + "/close", Map.of("reply", "x".repeat(301)), admin, 422);
        var closed = send("/admin/problem-reports/" + body.get("id") + "/close", Map.of("reply", "Restored. Thanks!"), admin, 200);
        assertEquals("CLOSED", closed.get("status").asText()); assertEquals("Restored. Thanks!", closed.get("reply").asText());
        // Closing again keeps the first reply and sends nothing more.
        assertEquals("Restored. Thanks!", send("/admin/problem-reports/" + body.get("id") + "/close", Map.of("reply", "Again"), admin, 200).get("reply").asText());
        var inbox = read("/account/notifications", me, 200).get("items");
        assertEquals(1, inbox.size());
        assertEquals("PROBLEM_REPLY", inbox.get(0).get("kind").asText()); assertEquals("Restored. Thanks!", inbox.get(0).get("body").asText());
        assertNull(find(read("/admin/problem-reports", admin, 200), body.get("id")));
        assertNotNull(find(read("/admin/problem-reports?status=CLOSED", admin, 200), body.get("id")));
        read("/admin/problem-reports?status=ALL", admin, 422);
        send("/admin/problem-reports/" + UUID.randomUUID() + "/close", Map.of(), admin, 404);

        // Closing without a reply tells nobody. Newest reports come first.
        var older = report("older", null); var newer = report("newer", null);
        send("/account/problem-reports", older, me, 200); send("/account/problem-reports", newer, me, 200);
        jdbc.update("UPDATE problem_reports SET created_at=now()-interval '1 hour' WHERE id=?", older.get("id"));
        var open = new ArrayList<String>(); read("/admin/problem-reports", admin, 200).forEach(r -> open.add(r.get("id").asText()));
        assertTrue(open.indexOf(newer.get("id").toString()) < open.indexOf(older.get("id").toString()));
        assertTrue(find(read("/admin/problem-reports", admin, 200), older.get("id")).get("match").isNull());
        send("/admin/problem-reports/" + older.get("id") + "/close", Map.of(), admin, 200);
        assertEquals(1, read("/account/notifications", me, 200).get("items").size());
    }

    @Test void validatesAndLimitsAndNeverConfirmsPrivateMatches() throws Exception {
        send("/account/problem-reports", report("hi", null), null, 401);
        String myPhone = phone(), scorer = login(phone());
        UUID mine = match(scorer, myPhone), theirs = match(scorer, phone());
        String me = login(myPhone);
        for (var bad : List.of(Map.of("message", " "), Map.of("message", "x".repeat(1001)), Map.of("category", "HACK"), Map.of("platform", "x".repeat(101)))) {
            var body = report("hi", null); body.putAll(bad);
            send("/account/problem-reports", body, me, 422);
        }
        // Someone else's private match gets the same answer as one that doesn't exist.
        var hidden = send("/account/problem-reports", report("hi", theirs), me, 404);
        assertEquals(hidden, send("/account/problem-reports", report("hi", UUID.randomUUID()), me, 404));
        send("/account/problem-reports", report("played in it", mine), me, 200);
        send("/account/problem-reports", report("scored it", theirs), scorer, 200);
        jdbc.update("INSERT INTO public_scorecards(match_id,share_id) VALUES (?,?)", theirs, UUID.randomUUID());
        send("/account/problem-reports", report("anyone can watch it", theirs), me, 200);
        for (int i = 0; i < 8; i++) send("/account/problem-reports", report("no " + i, null), me, 200);
        assertEquals("REPORT_LIMIT", send("/account/problem-reports", report("one too many", null), me, 429).get("code").asText());
        send("/account/problem-reports", report("others can still write", null), scorer, 200);
        assertTrue(read("/auth/capabilities", null, 200).get("problemReports").asBoolean());
    }
}
