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

/** "Matches I played in": every reason, agreement with the profile totals, privacy and paging. */
@SpringBootTest @AutoConfigureMockMvc @ActiveProfiles("postgres") @Import(AuthHttpTest.SmsConfig.class)
@EnabledIfEnvironmentVariable(named = "RAIDZON_TEST_DATABASE_URL", matches = ".+")
class PlayedMatchesHttpTest {
    @Autowired MockMvc http; @Autowired ObjectMapper json; @Autowired JdbcTemplate jdbc; @Autowired AuthHttpTest.TestSms sms;
    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) {
        String url = System.getenv("RAIDZON_TEST_DATABASE_URL"), user = System.getenv().getOrDefault("RAIDZON_TEST_DATABASE_USERNAME", "raidzon_test"), password = System.getenv().getOrDefault("RAIDZON_TEST_DATABASE_PASSWORD", "");
        var data = new PGSimpleDataSource(); data.setURL(url); data.setUser(user); data.setPassword(password);
        String schema = "test_played_" + UUID.randomUUID().toString().replace("-", ""); new JdbcTemplate(data).execute("CREATE SCHEMA " + schema);
        properties.add("raidzon.database.url", () -> url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema);
        properties.add("raidzon.database.username", () -> user); properties.add("raidzon.database.password", () -> password);
        properties.add("raidzon.auth.pepper", () -> "test-only-pepper-that-is-at-least-32-characters");
    }
    int clock;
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
    JsonNode read(String path, String token) throws Exception {
        return json.readTree(http.perform(get("/api/v1" + path).header("Authorization", "Bearer " + token))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }
    /** A synced match with this phone as the first player, who gets raid and tackle points. Each is a minute newer than the last. */
    UUID match(String scorer, String player, boolean completed, int raid, int tackle) throws Exception {
        UUID id = UUID.randomUUID();
        var teams = IntStream.range(0, 2).mapToObj(side -> Map.of("name", side == 0 ? "Valley Raiders" : "Hill Tigers", "players",
            IntStream.range(0, 7).mapToObj(i -> Map.of("id", UUID.randomUUID(), "name", "Player " + side + i, "phone", side + i == 0 ? player : "")).toList())).toList();
        send("/matches", Map.of("matchId", id, "teams", teams, "firstTurn", 0, "halfMinutes", 20, "raidSeconds", 30, "startedAt", 1000), scorer, 201);
        jdbc.update("""
            UPDATE matches SET created_at=now()+make_interval(mins=>?),projection=projection||jsonb_build_object('status',?::text,'scores','[31,28]'::jsonb) WHERE id=?
            """, ++clock, completed ? "COMPLETED" : "LIVE", id);
        jdbc.update("UPDATE matches SET projection=jsonb_set(jsonb_set(projection,'{teams,0,players,0,raidPoints}',to_jsonb(?::int)),'{teams,0,players,0,tacklePoints}',to_jsonb(?::int)) WHERE id=?", raid, tackle, id);
        return id;
    }
    /** A tournament with this many teams; the matches become its fixtures. */
    void tournament(String owner, String name, int teams, UUID... matches) throws Exception {
        UUID id = UUID.randomUUID(); var ids = new ArrayList<UUID>();
        send("/tournaments", Map.of("id", id, "name", name, "venue", "Sopore", "startsOn", "2026-11-10", "halfMinutes", 20, "raidSeconds", 30), owner, 200);
        for (int i = 0; i < teams; i++) { ids.add(UUID.randomUUID()); send("/tournaments/" + id + "/teams", Map.of("id", ids.get(i), "name", "Side " + i), owner, 200); }
        for (UUID match : matches)
            jdbc.update("INSERT INTO tournament_fixtures(id,tournament_id,team_a_id,team_b_id,match_id) VALUES (?,?,?,?,?)", UUID.randomUUID(), id, ids.get(0), ids.get(1), match);
    }
    void check(Map<UUID, JsonNode> rows, UUID match, String reason, boolean viewable) {
        var row = rows.get(match);
        assertNotNull(row, "missing, expected " + reason);
        assertEquals(reason, row.get("reason").isNull() ? null : row.get("reason").asText());
        assertEquals(reason == null, row.get("counts").asBoolean(), String.valueOf(reason));
        assertEquals(viewable, row.get("viewable").asBoolean(), "viewable " + reason);
    }

    @Test void everyMatchSaysWhetherItCountsAndAgreesWithTheProfile() throws Exception {
        String myPhone = phone(), scorer = login(phone());
        UUID legacy = match(scorer, myPhone, true, 1, 2);
        jdbc.update("UPDATE matches SET legacy_stats=true WHERE id=?", legacy);
        String me = login(myPhone);
        UUID friendly = match(scorer, myPhone, true, 100, 0), shared = match(scorer, myPhone, true, 100, 0);
        jdbc.update("INSERT INTO public_scorecards(match_id,share_id) VALUES (?,?)", shared, UUID.randomUUID());
        UUID live = match(scorer, myPhone, false, 100, 0), practice = match(scorer, myPhone, true, 100, 0);
        jdbc.update("UPDATE matches SET practice=true WHERE id=?", practice);
        UUID self = match(me, myPhone, true, 100, 0);
        UUID test = match(scorer, myPhone, true, 100, 0), testCup = match(scorer, myPhone, true, 100, 0);
        jdbc.update("UPDATE matches SET projection=jsonb_set(projection,'{teams,1,name}','\"TEST Tigers\"') WHERE id=?", test);
        tournament(scorer, "TEST Cup", 2, testCup);
        UUID small = match(scorer, myPhone, true, 100, 0), smallLive = match(scorer, myPhone, false, 100, 0);
        tournament(scorer, "Small Cup", 4, small, smallLive, match(scorer, phone(), true, 0, 0));
        UUID counted = match(scorer, myPhone, true, 12, 5), countedToo = match(scorer, myPhone, true, 3, 1);
        // The third completed match, without me, is what makes this tournament count.
        tournament(scorer, "Valley Cup", 4, counted, countedToo, match(scorer, phone(), true, 0, 0));
        UUID removed = match(scorer, myPhone, true, 100, 0), deleted = match(scorer, myPhone, true, 100, 0);
        jdbc.update("INSERT INTO public_scorecards(match_id,share_id) VALUES (?,?)", removed, UUID.randomUUID());
        jdbc.update("UPDATE matches SET removed_at=now(),removed_by=owner_account_id WHERE id IN (?,?)", removed, deleted);
        jdbc.update("UPDATE matches SET deleted_at=now() WHERE id=?", deleted);
        UUID someoneElses = match(scorer, phone(), true, 9, 9);

        var answer = read("/account/played-matches", me);
        assertTrue(answer.get("nextBefore").isNull());
        var rows = new LinkedHashMap<UUID, JsonNode>();
        answer.get("matches").forEach(row -> rows.put(UUID.fromString(row.get("id").asText()), row));
        assertEquals(List.of(removed, countedToo, counted, smallLive, small, testCup, test, self, practice, live, shared, friendly, legacy), List.copyOf(rows.keySet()));
        assertFalse(rows.containsKey(someoneElses));
        check(rows, removed, "REMOVED", false);
        check(rows, countedToo, null, true); check(rows, counted, null, true);
        check(rows, smallLive, "NOT_FINISHED", true); check(rows, small, "TOURNAMENT_TOO_SMALL", true);
        check(rows, testCup, "TEST_DATA", true); check(rows, test, "TEST_DATA", false);
        check(rows, self, "SELF_SCORED", false); check(rows, practice, "PRACTICE", false);
        check(rows, live, "NOT_FINISHED", false);
        check(rows, shared, "FRIENDLY", true); check(rows, friendly, "FRIENDLY", false);
        check(rows, legacy, null, false);

        var row = rows.get(counted);
        assertEquals("Valley Raiders", row.get("teamA").asText()); assertEquals("Hill Tigers", row.get("teamB").asText());
        assertEquals(31, row.get("scoreA").asInt()); assertEquals(28, row.get("scoreB").asInt());
        assertEquals("COMPLETED", row.get("status").asText()); assertEquals("Valley Cup", row.get("tournamentName").asText());
        assertEquals(12, row.get("raidPoints").asInt()); assertEquals(5, row.get("tacklePoints").asInt());
        assertTrue(rows.get(friendly).get("tournamentName").isNull());
        // Never a phone number, and viewable means exactly what the public page does.
        assertFalse(answer.toString().contains("+91"));
        for (var entry : rows.entrySet())
            http.perform(get("/api/v1/public/matches/" + entry.getKey())).andExpect(status().is(entry.getValue().get("viewable").asBoolean() ? 200 : 404));

        // The matches marked "counts" add up to the profile totals.
        var profile = read("/account/dashboard", me).get("playerProfile");
        var counting = rows.values().stream().filter(r -> r.get("counts").asBoolean()).toList();
        assertEquals(3, counting.size());
        assertEquals(profile.get("matchCount").asLong(), counting.size());
        assertEquals(profile.get("raidPoints").asLong(), counting.stream().mapToLong(r -> r.get("raidPoints").asLong()).sum());
        assertEquals(profile.get("tacklePoints").asLong(), counting.stream().mapToLong(r -> r.get("tacklePoints").asLong()).sum());
    }

    @Test void onlyTheSignedInPlayersOwnMatches() throws Exception {
        http.perform(get("/api/v1/account/played-matches")).andExpect(status().isUnauthorized());
        String myPhone = phone(), scorer = login(phone());
        UUID mine = match(scorer, myPhone, true, 4, 0);
        String me = login(myPhone), stranger = login(phone());
        assertEquals(1, read("/account/played-matches", me).get("matches").size());
        // Not the scorer's (they only recorded it), nor a stranger's, nor through someone else's match as the page marker.
        assertEquals(0, read("/account/played-matches", scorer).get("matches").size());
        assertEquals(0, read("/account/played-matches", stranger).get("matches").size());
        assertEquals(0, read("/account/played-matches?before=" + mine, stranger).get("matches").size());
        // A claimed profile whose phone is no longer the account's verified phone shows nothing, like the dashboard.
        jdbc.update("UPDATE player_profiles SET phone=? WHERE phone=?", phone(), myPhone);
        assertEquals(0, read("/account/played-matches", me).get("matches").size());
        assertTrue(read("/account/dashboard", me).get("playerProfile").isNull());
    }

    @Test void loadsOlderMatchesInPagesWithoutGapsOrRepeats() throws Exception {
        String myPhone = phone(), scorer = login(phone());
        UUID first = match(scorer, myPhone, true, 1, 0);
        String me = login(myPhone);
        // 40 more copies in pairs with the same time, so page 1 ends inside a pair and the ID breaks the tie.
        for (int i = 0; i < 40; i++) {
            UUID copy = UUID.randomUUID();
            jdbc.update("""
                INSERT INTO matches(id,owner_account_id,scoring_session_id,scoring_account_id,ruleset_version,creation_fingerprint,initial_state,projection,created_at)
                SELECT ?,owner_account_id,scoring_session_id,scoring_account_id,ruleset_version,creation_fingerprint,initial_state,projection,created_at+make_interval(mins=>?) FROM matches WHERE id=?
                """, copy, (i + 1) / 2 + 1, first);
            jdbc.update("INSERT INTO match_player_links(match_id,local_player_id,profile_id) SELECT ?,local_player_id,profile_id FROM match_player_links WHERE match_id=?", copy, first);
        }
        var seen = new ArrayList<String>(); var sizes = new ArrayList<Integer>(); String before = "";
        do {
            var page = read("/account/played-matches" + before, me);
            page.get("matches").forEach(row -> seen.add(row.get("id").asText()));
            sizes.add(page.get("matches").size());
            before = page.get("nextBefore").isNull() ? null : "?before=" + page.get("nextBefore").asText();
        } while (before != null);
        assertEquals(List.of(20, 20, 1), sizes);
        assertEquals(41, new HashSet<>(seen).size());
        assertEquals(first.toString(), seen.getLast());
    }
}
