package com.raidzon.push;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.raidzon.match.domain.MatchState;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Phone push notifications: a team invite, a match you play in starting, and its full-time result.
 * Off unless raidzon.push.enabled=true. Sending happens on a background thread after the database
 * change is committed, so a slow or failing push never slows down or breaks scoring.
 */
@Service @Profile("postgres")
public class PushService {
    private static final Logger log = LoggerFactory.getLogger(PushService.class);
    private final PushTokenRepository tokens;
    private final ExpoPushClient client; // null = push turned off
    private final ExecutorService executor;

    @Autowired
    public PushService(PushTokenRepository tokens, ObjectMapper json,
                       @Value("${raidzon.push.enabled:false}") boolean enabled,
                       @Value("${raidzon.push.expo-access-token:}") String accessToken) {
        // ponytail: one background thread; a queue per recipient if push volume ever grows large.
        this(tokens, enabled ? new ExpoPushClient(json, accessToken) : null,
                Executors.newSingleThreadExecutor(runnable -> { var thread = new Thread(runnable, "push"); thread.setDaemon(true); return thread; }));
    }
    PushService(PushTokenRepository tokens, ExpoPushClient client, ExecutorService executor) {
        this.tokens = tokens; this.client = client; this.executor = executor;
    }
    @PreDestroy void stop() { executor.shutdown(); }

    public boolean enabled() { return client != null; }

    /** Someone added this account's phone to a team (squad or staff). */
    public void teamInvite(UUID invitee, String teamName, UUID teamId) {
        if (!enabled()) return;
        afterCommit(() -> deliver(List.of(invitee), "You're invited to join " + teamName, "Open Teams to accept or decline.",
                Map.of("path", "/teams", "teamId", teamId.toString())));
    }

    /** Called after a new scoring event is stored: the first event starts the match; COMPLETED is full time. */
    public void matchProgress(UUID matchId, int version, MatchState.Status status) {
        if (!enabled() || (version != 1 && status != MatchState.Status.COMPLETED)) return;
        afterCommit(() -> {
            var match = tokens.match(matchId);
            if (match == null || match.players().isEmpty()) return;
            var data = Map.of("path", "/match/" + matchId, "matchId", matchId.toString());
            String fixture = match.teamA() + " vs " + match.teamB();
            if (version == 1 && tokens.markSent(matchId, "STARTED"))
                deliver(match.players(), fixture + " has started", "Tap to watch live.", data);
            if ("COMPLETED".equals(match.status()) && tokens.markSent(matchId, "FULL_TIME"))
                deliver(match.players(), fullTimeTitle(match), fullTimeBody(match), data);
        });
    }

    static String fullTimeTitle(PushTokenRepository.MatchInfo m) {
        return "Full time: " + m.teamA() + " " + m.scoreA() + " – " + m.scoreB() + " " + m.teamB();
    }
    static String fullTimeBody(PushTokenRepository.MatchInfo m) {
        if ("TEAM_A".equals(m.winner())) return m.teamA() + " win";
        if ("TEAM_B".equals(m.winner())) return m.teamB() + " win";
        return "Match drawn";
    }

    private void deliver(Collection<UUID> accounts, String title, String body, Map<String, String> data) {
        try {
            var messages = tokens.tokensFor(accounts).stream().map(to -> new ExpoPushClient.Message(to, title, body, data)).toList();
            if (messages.isEmpty()) return;
            tokens.forget(client.send(messages));
        } catch (Exception error) {
            // Push is a nice-to-have: log and carry on. Never include tokens or phone numbers in logs.
            log.warn("Push notification not sent: {}", error.getClass().getSimpleName());
        }
    }

    private void afterCommit(Runnable task) {
        Runnable safe = () -> {
            try { task.run(); } catch (Exception error) { log.warn("Push notification failed: {}", error.getClass().getSimpleName()); }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive())
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { executor.execute(safe); }
            });
        else executor.execute(safe);
    }
}
