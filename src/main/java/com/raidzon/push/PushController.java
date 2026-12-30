package com.raidzon.push;

import com.raidzon.identity.dto.AuthIdentity;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The signed-in phone's push token. POST saves it (after sign-in, or when the token changes);
 * DELETE removes it (sign-out, or notifications turned off in the app). Only the owner can remove it.
 */
@RestController @Profile("postgres") @RequestMapping("/api/v1/account/push-tokens")
public class PushController {
    static final Pattern TOKEN = Pattern.compile("^Expo(nent)?PushToken\\[[A-Za-z0-9_-]{1,190}\\]$");
    private final PushTokenRepository tokens;
    public PushController(PushTokenRepository tokens) { this.tokens = tokens; }

    public record TokenInput(String token, String platform) {}

    @PostMapping public Map<String, Boolean> save(@RequestBody TokenInput input, @RequestAttribute("identity") AuthIdentity actor) {
        String token = valid(input == null ? null : input.token());
        String platform = input.platform();
        if (!"ios".equals(platform) && !"android".equals(platform)) throw new IllegalArgumentException("Platform must be ios or android.");
        tokens.save(actor.accountId(), actor.deviceId(), token, platform);
        return Map.of("saved", true);
    }
    @DeleteMapping public Map<String, Boolean> remove(@RequestParam String token, @RequestAttribute("identity") AuthIdentity actor) {
        return Map.of("removed", tokens.remove(actor.accountId(), valid(token)));
    }

    static String valid(String token) {
        if (token == null || !TOKEN.matcher(token).matches()) throw new IllegalArgumentException("Not a valid push token.");
        return token;
    }
}
