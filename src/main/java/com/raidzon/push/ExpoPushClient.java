package com.raidzon.push;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Sends push notifications through Expo's push service, which forwards them to Apple (APNs) and
 * Google (FCM). Expo accepts up to 100 messages per request. Returns the tokens Expo reports as
 * "DeviceNotRegistered" (app removed or notifications off), so the caller can forget them.
 */
public class ExpoPushClient {
    static final URI ENDPOINT = URI.create("https://exp.host/--/api/v2/push/send");
    private static final int BATCH = 100;
    private final Transport transport;
    private final ObjectMapper json;

    public record Message(String to, String title, String body, Map<String, String> data) {}
    /** One POST of a JSON body to Expo, returning the status and body. Tests pass a fake instead of the network. */
    interface Transport { Reply post(String jsonBody) throws Exception; }
    record Reply(int status, String body) {}

    /** accessToken: optional; only needed if "enhanced push security" is turned on in the Expo account. */
    public ExpoPushClient(ObjectMapper json, String accessToken) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
        String token = accessToken == null ? "" : accessToken.trim();
        this.json = json;
        this.transport = body -> {
            var response = client.send(request(ENDPOINT, token, body), HttpResponse.BodyHandlers.ofString());
            return new Reply(response.statusCode(), response.body());
        };
    }
    ExpoPushClient(ObjectMapper json, Transport transport) { this.json = json; this.transport = transport; }

    static HttpRequest request(URI endpoint, String accessToken, String body) {
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json").header("Accept", "application/json");
        if (!accessToken.isEmpty()) request.header("Authorization", "Bearer " + accessToken);
        return request.POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    public List<String> send(List<Message> messages) throws Exception {
        List<String> gone = new ArrayList<>();
        for (int start = 0; start < messages.size(); start += BATCH) {
            var batch = messages.subList(start, Math.min(messages.size(), start + BATCH));
            List<Map<String, Object>> body = batch.stream().map(m -> {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("to", m.to());
                item.put("title", m.title());
                item.put("body", m.body());
                item.put("data", m.data());
                item.put("sound", "default");
                return item;
            }).toList();
            var response = transport.post(json.writeValueAsString(body));
            if (response.status() != 200) throw new IllegalStateException("Expo push service answered " + response.status());
            // One ticket per message, in the same order.
            JsonNode tickets = json.readTree(response.body()).path("data");
            for (int i = 0; i < batch.size() && i < tickets.size(); i++) {
                JsonNode ticket = tickets.get(i);
                if ("error".equals(ticket.path("status").asText()) && "DeviceNotRegistered".equals(ticket.path("details").path("error").asText()))
                    gone.add(batch.get(i).to());
            }
        }
        return gone;
    }
}
