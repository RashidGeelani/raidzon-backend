package com.raidzon.push;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;

/** The Expo push client with a fake transport (no network). */
class ExpoPushClientTest {
    final ObjectMapper json = new ObjectMapper();
    final List<JsonNode> bodies = new ArrayList<>();
    int status = 200;

    /** Stands in for Expo: one ticket per message; tokens containing "gone" are reported as uninstalled. */
    ExpoPushClient client() {
        return new ExpoPushClient(json, body -> {
            JsonNode messages = json.readTree(body);
            bodies.add(messages);
            var tickets = new ArrayList<Map<String, Object>>();
            messages.forEach(message -> tickets.add(message.get("to").asText().contains("gone")
                    ? Map.of("status", "error", "message", "not registered", "details", Map.of("error", "DeviceNotRegistered"))
                    : Map.of("status", "ok", "id", "ticket")));
            return new ExpoPushClient.Reply(status, json.writeValueAsString(Map.of("data", tickets)));
        });
    }
    static ExpoPushClient.Message message(String token) {
        return new ExpoPushClient.Message(token, "Lions vs Tigers has started", "Tap to watch live.", Map.of("path", "/match/m1"));
    }

    @Test void sendsExpoFormatAndReportsUninstalledPhones() throws Exception {
        var gone = client().send(List.of(message("ExponentPushToken[ok1]"), message("ExponentPushToken[gone1]")));
        assertEquals(List.of("ExponentPushToken[gone1]"), gone);
        JsonNode first = bodies.getFirst().get(0);
        assertEquals("ExponentPushToken[ok1]", first.get("to").asText());
        assertEquals("Lions vs Tigers has started", first.get("title").asText());
        assertEquals("Tap to watch live.", first.get("body").asText());
        assertEquals("/match/m1", first.get("data").get("path").asText());
        assertEquals("default", first.get("sound").asText());
    }

    @Test void batchesOf100() throws Exception {
        client().send(IntStream.range(0, 150).mapToObj(i -> message("ExponentPushToken[t" + i + "]")).toList());
        assertEquals(2, bodies.size());
        assertEquals(100, bodies.get(0).size());
        assertEquals(50, bodies.get(1).size());
    }

    @Test void aFailedRequestIsAnError() {
        status = 500;
        var push = client();
        assertThrows(IllegalStateException.class, () -> push.send(List.of(message("ExponentPushToken[x]"))));
    }

    @Test void theAccessTokenIsSentOnlyWhenSet() {
        var with = ExpoPushClient.request(ExpoPushClient.ENDPOINT, "secret-token", "[]");
        assertEquals("Bearer secret-token", with.headers().firstValue("Authorization").orElseThrow());
        assertEquals("https://exp.host/--/api/v2/push/send", with.uri().toString());
        assertTrue(ExpoPushClient.request(ExpoPushClient.ENDPOINT, "", "[]").headers().firstValue("Authorization").isEmpty());
    }

    @Test void tokenFormatMatchesTheDatabaseRule() {
        assertEquals("ExponentPushToken[abc_DEF-123]", PushController.valid("ExponentPushToken[abc_DEF-123]"));
        assertEquals("ExpoPushToken[abc]", PushController.valid("ExpoPushToken[abc]"));
        for (String bad : new String[] { null, "", "abc", "ExponentPushToken[]", "ExponentPushToken[a b]", "ExponentPushToken[x];DROP" })
            assertThrows(IllegalArgumentException.class, () -> PushController.valid(bad), String.valueOf(bad));
    }
}
