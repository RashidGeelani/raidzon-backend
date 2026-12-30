package com.raidzon.account.dto;

import java.util.List;
import java.util.UUID;

/** Matches the signed-in player played in, newest first. nextBefore: pass as ?before= for older ones; null on the last page. */
public record PlayedMatches(List<Match> matches, UUID nextBefore) {
    /** Why a match adds nothing to the player's stats. Apps show their own wording and must accept codes they don't know. */
    public enum Reason { REMOVED, NOT_FINISHED, PRACTICE, SELF_SCORED, TEST_DATA, FRIENDLY, TOURNAMENT_TOO_SMALL }
    /**
     * playedAt: when the server first got the match (epoch ms). raidPoints/tacklePoints: this player's own.
     * counts: exactly the matches in the profile totals; reason is null when it counts.
     * viewable: the public page /watch/{id} opens; never link to it otherwise.
     */
    public record Match(UUID id, String teamA, String teamB, int scoreA, int scoreB, String status, long playedAt,
                        String tournamentName, long raidPoints, long tacklePoints, boolean counts, Reason reason, boolean viewable) {}
}
