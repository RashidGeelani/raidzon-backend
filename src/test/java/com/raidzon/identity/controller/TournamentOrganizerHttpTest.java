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

/** Organizer tools: edit details, remove a team that hasn't played, finish (then read-only). */
@SpringBootTest @AutoConfigureMockMvc @ActiveProfiles("postgres") @Import(AuthHttpTest.SmsConfig.class)
@EnabledIfEnvironmentVariable(named = "RAIDZON_TEST_DATABASE_URL", matches = ".+")
class TournamentOrganizerHttpTest {
    @Autowired MockMvc http; @Autowired ObjectMapper json; @Autowired JdbcTemplate jdbc; @Autowired AuthHttpTest.TestSms sms;
    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) {
        String url = System.getenv("RAIDZON_TEST_DATABASE_URL"), user = System.getenv().getOrDefault("RAIDZON_TEST_DATABASE_USERNAME", "raidzon_test"), password = System.getenv().getOrDefault("RAIDZON_TEST_DATABASE_PASSWORD", "");
        var data = new PGSimpleDataSource(); data.setURL(url); data.setUser(user); data.setPassword(password);
        String schema = "test_organizer_" + UUID.randomUUID().toString().replace("-", ""); new JdbcTemplate(data).execute("CREATE SCHEMA " + schema);
        properties.add("raidzon.database.url", () -> url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema);
        properties.add("raidzon.database.username", () -> user); properties.add("raidzon.database.password", () -> password);
        properties.add("raidzon.auth.pepper", () -> "test-only-pepper-that-is-at-least-32-characters");
    }
    String phone() { return "+91" + String.format(Locale.ROOT, "%010d", Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 10_000_000_000L)); }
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
    UUID tournament(String owner) throws Exception {
        UUID id = UUID.randomUUID();
        send("/tournaments", Map.of("id", id, "name", "Valley Cup", "venue", "Sopore", "startsOn", "2026-11-10", "halfMinutes", 20, "raidSeconds", 30), owner, 200);
        return id;
    }
    UUID team(UUID t, String name, String owner) throws Exception {
        UUID id = UUID.randomUUID();
        send("/tournaments/" + t + "/teams", Map.of("id", id, "name", name), owner, 200);
        return id;
    }
    UUID fixture(UUID t, UUID a, UUID b, String owner) throws Exception {
        UUID id = UUID.randomUUID();
        send("/tournaments/" + t + "/fixtures", Map.of("id", id, "teamAId", a, "teamBId", b), owner, 200);
        return id;
    }
    /** A synced match put straight onto a fixture (the full link checks are covered by OrganizerScorerJourneyTest). */
    UUID playIn(UUID fixture, String owner, boolean completed) throws Exception {
        UUID match = UUID.randomUUID();
        var teams = IntStream.range(0, 2).mapToObj(side -> Map.of("name", "Team " + side, "players",
            IntStream.range(0, 7).mapToObj(i -> Map.of("id", UUID.randomUUID(), "name", "Player " + side + i, "phone", "")).toList())).toList();
        send("/matches", Map.of("matchId", match, "teams", teams, "firstTurn", 0, "halfMinutes", 20, "raidSeconds", 30, "startedAt", 1000), owner, 201);
        jdbc.update("UPDATE tournament_fixtures SET match_id=? WHERE id=?", match, fixture);
        if (completed) jdbc.update("UPDATE matches SET projection=jsonb_set(projection,'{status}','\"COMPLETED\"') WHERE id=?", match);
        return match;
    }
    Map<String, Object> details(String name, int half) { return Map.of("name", name, "venue", "Polo Ground", "startsOn", "2026-12-01", "halfMinutes", half); }

    @Test void organizerEditsDetailsWithCreateRulesAndHalfLengthLocksAfterAMatch() throws Exception {
        String owner = login(phone()), stranger = login(phone());
        UUID t = tournament(owner);
        var edited = send("/tournaments/" + t + "/details", details("  Valley Cup 2026 ", 15), owner, 200).get("tournament");
        assertEquals("Valley Cup 2026", edited.get("name").asText());
        assertEquals("Polo Ground", edited.get("venue").asText());
        assertEquals("2026-12-01", edited.get("startsOn").asText());
        assertEquals(15, edited.get("halfMinutes").asInt());
        assertEquals(30, edited.get("raidSeconds").asInt());
        send("/tournaments/" + t + "/details", details("X", 15), stranger, 404);
        send("/tournaments/" + t + "/details", details("", 15), owner, 422);
        send("/tournaments/" + t + "/details", details("Valley Cup", 61), owner, 422);
        send("/tournaments/" + t + "/details", Map.of("name", "Valley Cup", "venue", "V", "halfMinutes", 20), owner, 422);

        UUID a = team(t, "Valley Raiders", owner), b = team(t, "Hill Tigers", owner);
        playIn(fixture(t, a, b, owner), owner, false);
        // Name, venue and date can still change; half length can't.
        send("/tournaments/" + t + "/details", details("Valley Cup Final Week", 15), owner, 200);
        var locked = send("/tournaments/" + t + "/details", details("Valley Cup Final Week", 20), owner, 409);
        assertTrue(locked.get("message").asText().startsWith("Half length can't change"));
    }

    @Test void removingATeamDeletesItsUnplayedFixturesButNotOnceItPlayed() throws Exception {
        String owner = login(phone());
        UUID t = tournament(owner);
        UUID a = team(t, "Valley Raiders", owner), b = team(t, "Hill Tigers", owner), c = team(t, "Lake Lions", owner);
        UUID played = fixture(t, a, b, owner);
        fixture(t, a, c, owner); fixture(t, b, c, owner);
        playIn(played, owner, true);

        var answer = send("/tournaments/" + t + "/teams/" + c + "/remove", Map.of(), owner, 200);
        assertEquals(2, answer.get("fixturesRemoved").asInt());
        assertFalse(answer.get("regenerate").asBoolean());
        assertEquals(2, answer.get("detail").get("teams").size());
        assertEquals(1, answer.get("detail").get("fixtures").size());
        // A team with a match here (finished or not) stays.
        send("/tournaments/" + t + "/teams/" + a + "/remove", Map.of(), owner, 409);
        send("/tournaments/" + t + "/teams/" + c + "/remove", Map.of(), owner, 404);
        send("/tournaments/" + t + "/teams/" + b + "/remove", Map.of(), login(phone()), 404);
    }

    @Test void removingATeamClearsAGeneratedDrawUntilTheFirstMatch() throws Exception {
        String owner = login(phone());
        UUID t = tournament(owner);
        var teams = new ArrayList<UUID>();
        for (String name : List.of("A Team", "B Team", "C Team", "D Team")) teams.add(team(t, name, owner));
        send("/tournaments/" + t + "/format", Map.of("type", "KNOCKOUT", "groupCount", 1, "advancePerGroup", 2, "thirdPlace", false), owner, 200);
        assertEquals(3, send("/tournaments/" + t + "/fixtures/generate", Map.of(), owner, 200).get("fixtures").size());

        var answer = send("/tournaments/" + t + "/teams/" + teams.get(3) + "/remove", Map.of(), owner, 200);
        assertTrue(answer.get("regenerate").asBoolean());
        assertEquals(3, answer.get("fixturesRemoved").asInt());
        assertEquals(0, answer.get("detail").get("fixtures").size());

        // Once a knockout match is played the draw is fixed.
        JsonNode ready = null;
        for (var f : send("/tournaments/" + t + "/fixtures/generate", Map.of(), owner, 200).get("fixtures"))
            if (ready == null && !f.get("teamAId").isNull() && !f.get("teamBId").isNull()) ready = f;
        playIn(UUID.fromString(ready.get("id").asText()), owner, false);
        var playing = Set.of(ready.get("teamAId").asText(), ready.get("teamBId").asText());
        var other = teams.subList(0, 3).stream().filter(id -> !playing.contains(id.toString())).findFirst().orElseThrow();
        assertTrue(send("/tournaments/" + t + "/teams/" + other + "/remove", Map.of(), owner, 409).get("message").asText().startsWith("The draw is locked"));
    }

    @Test void aTeamThatJoinedByRequestIsMarkedWithdrawnWhenRemoved() throws Exception {
        String owner = login(phone());
        UUID t = tournament(owner);
        UUID team = team(t, "Valley Raiders", owner), request = UUID.randomUUID();
        UUID account = jdbc.queryForObject("SELECT owner_account_id FROM tournaments WHERE id=?", UUID.class, t);
        UUID saved = UUID.randomUUID();
        jdbc.update("INSERT INTO teams(id,owner_account_id,name) VALUES (?,?,?)", saved, account, "Valley Raiders");
        jdbc.update("""
            INSERT INTO tournament_join_requests(id,tournament_id,team_id,requested_by,status,decided_by,decided_at,tournament_team_id)
            VALUES (?,?,?,?,'APPROVED',?,now(),?)""", request, t, saved, account, account, team);
        send("/tournaments/" + t + "/teams/" + team + "/remove", Map.of(), owner, 200);
        var row = jdbc.queryForMap("SELECT status,tournament_team_id,decision_note FROM tournament_join_requests WHERE id=?", request);
        assertEquals("WITHDRAWN", row.get("status"));
        assertNull(row.get("tournament_team_id"));
        assertEquals("Removed from the tournament by the organizer.", row.get("decision_note"));
    }

    @Test void finishingNeedsNoLiveMatchThenFreezesTheTournament() throws Exception {
        String owner = login(phone());
        UUID t = tournament(owner);
        UUID a = team(t, "Valley Raiders", owner), b = team(t, "Hill Tigers", owner);
        UUID f = fixture(t, a, b, owner);
        UUID match = playIn(f, owner, false);
        assertEquals("A match is still being played. Finish it first.", send("/tournaments/" + t + "/finish", Map.of(), owner, 409).get("message").asText());
        send("/tournaments/" + t + "/finish", Map.of(), login(phone()), 404);
        jdbc.update("UPDATE matches SET projection=jsonb_set(projection,'{status}','\"COMPLETED\"') WHERE id=?", match);

        var done = send("/tournaments/" + t + "/finish", Map.of(), owner, 200);
        assertFalse(done.get("finishedAt").isNull());
        assertFalse(done.get("registrationOpen").asBoolean());
        send("/tournaments/" + t + "/finish", Map.of(), owner, 200); // retry-safe
        assertFalse(read("/public/tournaments/" + t, null, 200).get("finishedAt").isNull());

        // Read-only from now on.
        for (var change : List.of(
                Map.entry("/tournaments/" + t + "/details", (Object) details("Changed", 20)),
                Map.entry("/tournaments/" + t + "/teams", Map.of("id", UUID.randomUUID(), "name", "Late Team")),
                Map.entry("/tournaments/" + t + "/teams/" + b + "/remove", Map.of()),
                Map.entry("/tournaments/" + t + "/fixtures", Map.of("id", UUID.randomUUID(), "teamAId", a, "teamBId", b)),
                Map.entry("/tournaments/" + t + "/format", Map.of("type", "KNOCKOUT", "groupCount", 1, "advancePerGroup", 2, "thirdPlace", false)),
                Map.entry("/tournaments/" + t + "/registration", Map.of("open", true))))
            assertEquals("TOURNAMENT_FINISHED", send(change.getKey(), change.getValue(), owner, 409).get("code").asText(), change.getKey());
        // Results stay.
        assertEquals(1, read("/tournaments/" + t, owner, 200).get("fixtures").size());
    }
}
