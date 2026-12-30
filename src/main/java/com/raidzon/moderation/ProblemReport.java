package com.raidzon.moderation;

import java.util.List;
import java.util.UUID;

/** "Report a problem" as the admin sees it. match: the attached match, or null. */
public record ProblemReport(UUID id, String category, String message, String status, String reply, long createdAt, Long closedAt,
                            String reporterName, String reporterPhone, String appVersion, String page, String platform, Match match) {
    public static final List<String> CATEGORIES = List.of("NOT_WORKING", "WRONG_STATS", "ACCOUNT", "MATCH_REMOVED", "OTHER");
    public static final int MAX_MESSAGE = 1000, MAX_REPLY = 300;

    /** watchable: /watch/{id} opens. removedReason: why an admin removed it. */
    public record Match(UUID id, String teamA, String teamB, int scoreA, int scoreB, boolean removed, String removedReason, boolean watchable) {}
    /** id: made by the app, so sending again after a lost answer doesn't file it twice. */
    public record Input(UUID id, String category, String message, UUID matchId, String appVersion, String page, String platform) {}
    public record CloseInput(String reply) {}
}
