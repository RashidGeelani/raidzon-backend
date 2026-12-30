package com.raidzon.tournament.dto;

import java.time.LocalDate;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** state and district are optional (null when not set); see com.raidzon.tournament.service.Places. */
public record Tournament(UUID id, String name, String venue, LocalDate startsOn, int halfMinutes, int raidSeconds, String state, String district) {
    public Tournament(UUID id, String name, String venue, LocalDate startsOn, int halfMinutes, int raidSeconds) {
        this(id, name, venue, startsOn, halfMinutes, raidSeconds, null, null);
    }
    public record TeamInput(UUID id, String name) {}
    /** jersey: shirt number 0-999 (unique within the team), optional; it pre-fills match setup. */
    public record RosterPlayer(String name, String phone, Integer jersey) {
        public RosterPlayer(String name, String phone) { this(name, phone, null); }
    }
    public record RosterInput(List<RosterPlayer> players, int expectedRevision) {}
    /** teamId links to a saved (reusable) team when the roster was registered from one; otherwise null. */
    public record Team(UUID id, String name, int rosterRevision, List<RosterPlayer> roster, UUID teamId) {
        public Team(UUID id, String name, int rosterRevision, List<RosterPlayer> roster) { this(id, name, rosterRevision, roster, null); }
    }
    /** Registers a saved team: id is the new tournament team's ID (client-generated, retry-safe). */
    public record SavedTeamInput(UUID id, UUID teamId) {}
    public static final int MIN_ROSTER = 7;
    public static final int MAX_ROSTER = 20;
    public record FixtureInput(UUID id, UUID teamAId, UUID teamBId, Instant scheduledAt) {}
    public record LinkInput(UUID matchId) {}
    public record ScheduleInput(Instant scheduledAt, int expectedRevision) {}
    /**
     * stage: LEAGUE, GROUP, KNOCKOUT or THIRD_PLACE. Knockout sides may be undecided (team id null):
     * sourceA/B say where the team comes from and labelA/B say it in words ("Winner Group A").
     * roundName is set for knockout rounds ("Quarter-final", "Semi-final", "Final").
     */
    public record Fixture(UUID id, UUID teamAId, UUID teamBId, Instant scheduledAt, UUID matchId,
                          String status, Integer scoreA, Integer scoreB, String phase,
                          Integer tieScoreA, Integer tieScoreB, String winner, int scheduleRevision,
                          String stage, UUID groupId, Integer round, Integer slot,
                          String sourceA, String sourceB, String labelA, String labelB, String roundName) {
        public Fixture(UUID id, UUID teamAId, UUID teamBId, Instant scheduledAt, UUID matchId,
                       String status, Integer scoreA, Integer scoreB, String phase,
                       Integer tieScoreA, Integer tieScoreB, String winner, int scheduleRevision) {
            this(id, teamAId, teamBId, scheduledAt, matchId, status, scoreA, scoreB, phase, tieScoreA, tieScoreB, winner, scheduleRevision,
                "LEAGUE", null, null, null, null, null, null, null, null);
        }
        public boolean knockout() { return "KNOCKOUT".equals(stage) || "THIRD_PLACE".equals(stage); }
        public boolean completed() { return "COMPLETED".equals(status) && winner != null; }
        public Fixture withTeams(UUID a, UUID b, String labelA, String labelB, String roundName) {
            return new Fixture(id, a, b, scheduledAt, matchId, status, scoreA, scoreB, phase, tieScoreA, tieScoreB, winner, scheduleRevision,
                stage, groupId, round, slot, sourceA, sourceB, labelA, labelB, roundName);
        }
    }
    public record Standing(UUID teamId, String teamName, int rank, int played, int won, int drawn, int lost,
                           int tablePoints, int pointsFor, int pointsAgainst, int scoreDifference, UUID groupId, boolean qualifies) {
        public Standing(UUID teamId, String teamName, int rank, int played, int won, int drawn, int lost,
                        int tablePoints, int pointsFor, int pointsAgainst, int scoreDifference) {
            this(teamId, teamName, rank, played, won, drawn, lost, tablePoints, pointsFor, pointsAgainst, scoreDifference, null, false);
        }
    }
    public static final List<String> FORMATS = List.of("LEAGUE", "KNOCKOUT", "GROUPS_KNOCKOUT");
    /** locked: a match has been played in a fixture, so format, groups and fixtures can no longer be regenerated. */
    public record Format(String type, int groupCount, int advancePerGroup, boolean thirdPlace, boolean locked, boolean generated) {}
    public record FormatInput(String type, int groupCount, int advancePerGroup, boolean thirdPlace) {}
    /** teamIds in draw order (seed). */
    public record Group(UUID id, String name, List<UUID> teamIds) {}
    /** groups: every team exactly once; for league and knockout send one entry with id null holding the draw order. */
    public record ArrangementInput(List<Group> groups) {}
    /** champion: the final's winner once decided. finishedAt: set when the organizer finished the tournament (nothing can change after). */
    public record Detail(Tournament tournament, List<Team> teams, List<Fixture> fixtures, List<Standing> standings, boolean registrationOpen,
                         Format format, List<Group> groups, UUID championId, Instant finishedAt) {}
    /** Edit a tournament's details: the same fields and rules as create (raid time stays the standard 30 seconds).
     *  state and district both left out: keep what is saved (older apps don't send them); blank clears them. */
    public record DetailsInput(String name, String venue, LocalDate startsOn, int halfMinutes, String state, String district) {}
    /** fixturesRemoved: unplayed fixtures deleted with the team; regenerate: the format's fixtures must be generated again. */
    public record TeamRemoval(Detail detail, int fixturesRemoved, boolean regenerate) {}
    public record PublicTeam(UUID id, String name, List<String> players) {}
    /** sponsors: Title sponsor first, with logo URLs (see com.raidzon.promo.Sponsors). */
    public record PublicDetail(Tournament tournament, List<PublicTeam> teams, List<Fixture> fixtures, List<Standing> standings, boolean registrationOpen,
                               Format format, List<Group> groups, UUID championId, List<com.raidzon.promo.Sponsors.Sponsor> sponsors, Instant finishedAt) {}
    public record PlayerRanking(UUID playerId,String name,long matches,long raidPoints,long tacklePoints,String teamName) {}
    /** A player's public page: the same completed tournament matches the tournament leaderboards already show. */
    /** superRaids … highFives: career milestones over the same matches (AccountRepository.performance, tournament matches only). */
    public record PublicPlayer(UUID playerId,String name,long matches,long raidPoints,long tacklePoints,List<PlayerTournament> tournaments,
                               long superRaids,long superTackles,long superTens,long highFives) {}
    /** A publicly watchable match that is not finished: tournamentId/tournamentName are null for a shared friendly. */
    public record LiveMatch(UUID matchId,UUID tournamentId,String tournamentName,String teamA,String teamB,int scoreA,int scoreB,String status,Instant updatedAt) {}
    public record PlaceCount(String state,String district,long tournaments) {}
    /** states and districts: the choices for organizers (a state without a list takes a typed district). places: districts with public tournaments. */
    public record PlaceOptions(List<String> states,java.util.Map<String,List<String>> districts,List<PlaceCount> places) {}
    /** Explore tab: live public matches plus players (with a public page) whose name matches the search. */
    public record Explore(List<LiveMatch> live,List<PlayerRanking> players) {}
    public record PlayerTournament(UUID tournamentId,String name,LocalDate startsOn,String teamName,long matches,long raidPoints,long tacklePoints) {}
}
