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
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** State and district: setting them, older apps that do not send them, and the Explore filter. */
@SpringBootTest @AutoConfigureMockMvc @ActiveProfiles("postgres") @Import(AuthHttpTest.SmsConfig.class)
@EnabledIfEnvironmentVariable(named = "RAIDZON_TEST_DATABASE_URL", matches = ".+")
class TournamentPlaceHttpTest {
    @Autowired MockMvc http; @Autowired ObjectMapper json; @Autowired JdbcTemplate jdbc; @Autowired AuthHttpTest.TestSms sms;
    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) {
        String url = System.getenv("RAIDZON_TEST_DATABASE_URL"), user = System.getenv().getOrDefault("RAIDZON_TEST_DATABASE_USERNAME", "raidzon_test"), password = System.getenv().getOrDefault("RAIDZON_TEST_DATABASE_PASSWORD", "");
        var data = new PGSimpleDataSource(); data.setURL(url); data.setUser(user); data.setPassword(password);
        String schema = "test_place_" + UUID.randomUUID().toString().replace("-", ""); new JdbcTemplate(data).execute("CREATE SCHEMA " + schema);
        properties.add("raidzon.database.url", () -> url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema);
        properties.add("raidzon.database.username", () -> user); properties.add("raidzon.database.password", () -> password);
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
    Map<String, Object> cup(String name, String state, String district) {
        var body = new HashMap<String, Object>(Map.of("id", UUID.randomUUID(), "name", name, "venue", "Main Ground", "startsOn", "2026-11-10", "halfMinutes", 20, "raidSeconds", 30));
        if (state != null) body.put("state", state);
        if (district != null) body.put("district", district);
        return body;
    }
    List<String> names(String query) throws Exception {
        var names = new ArrayList<String>(); read("/public/tournaments" + query, null, 200).forEach(t -> names.add(t.get("name").asText()));
        Collections.sort(names); return names;
    }
    static final String JK = "Jammu and Kashmir";

    @Test void organizersSetAPlaceAndOlderAppsKeepIt() throws Exception {
        String owner = login(phone());
        var plain = cup("Old App Cup", null, null);
        var created = send("/tournaments", plain, owner, 200).get("tournament");
        assertTrue(created.get("state").isNull()); assertTrue(created.get("district").isNull());
        String edit = "/tournaments/" + plain.get("id") + "/details";
        var details = new HashMap<String, Object>(Map.of("name", "Old App Cup", "venue", "Main Ground", "startsOn", "2026-11-10", "halfMinutes", 20));
        details.putAll(Map.of("state", JK, "district", " baramulla "));
        assertEquals("Baramulla", send(edit, details, owner, 200).at("/tournament/district").asText());
        details.remove("state"); details.remove("district"); // an older app saves without the fields
        assertEquals("Baramulla", send(edit, details, owner, 200).at("/tournament/district").asText());
        assertEquals("Baramulla", read("/public/tournaments/" + plain.get("id"), null, 200).at("/tournament/district").asText());
        details.putAll(Map.of("state", "", "district", ""));
        assertTrue(send(edit, details, owner, 200).at("/tournament/state").isNull());
        // Creating again with the same ID and details is still a safe retry.
        var typed = cup("Pune Cup", "Maharashtra", "  Navi   Mumbai ");
        assertEquals("Navi Mumbai", send("/tournaments", typed, owner, 200).at("/tournament/district").asText());
        send("/tournaments", typed, owner, 200);

        send("/tournaments", cup("A", "Atlantis", null), owner, 422);
        send("/tournaments", cup("A", null, "Srinagar"), owner, 422);
        send("/tournaments", cup("A", JK, "Pune"), owner, 422);
        send("/tournaments", cup("A", "Punjab", "x".repeat(61)), owner, 422);
        assertEquals("Punjab", send("/tournaments", cup("State only", "Punjab", null), owner, 200).at("/tournament/state").asText());
    }

    @Test void exploreFiltersByDistrictWithSearchAndLive() throws Exception {
        String owner = login(phone());
        for (var body : List.of(cup("Srinagar One", JK, "Srinagar"), cup("Srinagar Two", JK, "Srinagar"), cup("Nashik One", "Maharashtra", "Nashik"),
                cup("Nashik Two", "Maharashtra", "NASHIK"), cup("Nashik Three", "Maharashtra", "Nashik"), cup("TEST Hidden", JK, "Doda"), cup("No Place", null, null)))
            send("/tournaments", body, owner, 200);
        jdbc.update("UPDATE tournaments SET hidden_at=now() WHERE name='Srinagar Two'");
        var options = read("/public/tournament-places", null, 200);
        assertEquals(36, options.get("states").size()); assertEquals(20, options.get("districts").get(JK).size());
        var places = new ArrayList<String>(); options.get("places").forEach(p -> places.add(p.get("district").asText() + p.get("tournaments").asInt()));
        // One entry per district whatever the capitals; never TEST or hidden tournaments.
        assertTrue(places.containsAll(List.of("Srinagar1", "Nashik3")), places.toString());
        assertTrue(places.stream().noneMatch(p -> p.startsWith("Doda") || p.startsWith("NASHIK")), places.toString());

        assertEquals(List.of("Nashik One", "Nashik Three", "Nashik Two"), names("?state=Maharashtra&district=nashik"));
        assertEquals(List.of("Nashik Two"), names("?state=Maharashtra&district=Nashik&search=two"));
        assertEquals(List.of("Srinagar One"), names("?state=" + JK + "&district=Srinagar"));
        assertEquals(List.of(), names("?state=Punjab&district=Nashik"));
        assertTrue(names("?state=&district=").contains("No Place"));
        assertTrue(names("?search=nashik").contains("Nashik One"));
        read("/public/tournaments?district=" + "x".repeat(101), null, 400);

        // Live now follows the district too; a shared friendly has no place.
        String scorer = login(phone());
        var live = new ArrayList<UUID>();
        for (int n = 0; n < 2; n++) {
            UUID id = UUID.randomUUID(); live.add(id);
            var teams = new ArrayList<Map<String, Object>>();
            for (int side = 0; side < 2; side++) {
                var players = new ArrayList<Map<String, Object>>();
                for (int i = 0; i < 7; i++) players.add(Map.of("id", UUID.randomUUID(), "name", "P" + side + i, "phone", ""));
                teams.add(Map.of("name", "Side " + side, "players", players));
            }
            send("/matches", Map.of("matchId", id, "teams", teams, "firstTurn", 0, "halfMinutes", 20, "raidSeconds", 30, "startedAt", 1000), scorer, 201);
        }
        jdbc.update("INSERT INTO public_scorecards(match_id,share_id) VALUES (?,?)", live.get(1), UUID.randomUUID());
        UUID cup = jdbc.queryForObject("SELECT id FROM tournaments WHERE name='Nashik One'", UUID.class), a = UUID.randomUUID(), b = UUID.randomUUID();
        send("/tournaments/" + cup + "/teams", Map.of("id", a, "name", "A"), owner, 200); send("/tournaments/" + cup + "/teams", Map.of("id", b, "name", "B"), owner, 200);
        jdbc.update("INSERT INTO tournament_fixtures(id,tournament_id,team_a_id,team_b_id,match_id) VALUES (?,?,?,?,?)", UUID.randomUUID(), cup, a, b, live.get(0));
        assertEquals(2, read("/public/explore", null, 200).get("live").size());
        var there = read("/public/explore?state=Maharashtra&district=Nashik", null, 200).get("live");
        assertEquals(1, there.size()); assertEquals(live.get(0).toString(), there.get(0).get("matchId").asText());
        assertEquals(0, read("/public/explore?state=Punjab&district=Moga", null, 200).get("live").size());
    }
}
