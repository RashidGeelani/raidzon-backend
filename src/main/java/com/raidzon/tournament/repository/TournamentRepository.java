package com.raidzon.tournament.repository;

import com.raidzon.tournament.dto.Tournament;
import com.raidzon.identity.service.AuthFailure;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Repository;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.List;
import java.util.UUID;
import java.sql.Timestamp;

@Repository @Profile("postgres")
public class TournamentRepository {
    private final JdbcTemplate jdbc;
    private final com.raidzon.promo.Sponsors sponsors;
    public TournamentRepository(JdbcTemplate jdbc, com.raidzon.promo.Sponsors sponsors) { this.jdbc=jdbc; this.sponsors=sponsors; }
    private static final org.springframework.jdbc.core.RowMapper<Tournament> ROW = (r,i) -> new Tournament(
        r.getObject("id",UUID.class),r.getString("name"),r.getString("venue"),r.getDate("starts_on").toLocalDate(),r.getInt("half_minutes"),r.getInt("raid_seconds"),r.getString("state"),r.getString("district"));
    public List<Tournament> list(UUID owner) {
        return jdbc.query("SELECT * FROM tournaments WHERE owner_account_id=? ORDER BY created_at DESC,id",ROW,owner);
    }
    /** Tournament t is in this place; both parameters twice, null for anywhere. Starts with a space. */
    private static final String IN_PLACE=" (?::text IS NULL OR t.state=?) AND (?::text IS NULL OR lower(t.district)=lower(?)) ";
    /** Districts with at least one public tournament; typed spellings that differ only in case are one place. */
    public List<Tournament.PlaceCount> places() {
        return jdbc.query("""
            SELECT t.state,mode() WITHIN GROUP (ORDER BY t.district) AS district,count(*) AS tournaments
            FROM tournaments t WHERE t.district IS NOT NULL AND NOT """ + CountingRules.testTournament("t") + " AND NOT " + CountingRules.hiddenTournament("t") + """
            GROUP BY t.state,lower(t.district) ORDER BY t.state,lower(t.district)
            """,(r,i)->new Tournament.PlaceCount(r.getString("state"),r.getString("district"),r.getLong("tournaments")));
    }
    public List<Tournament> browse(String search,String state,String district) {
        return jdbc.query("""
            SELECT * FROM tournaments t WHERE NOT """ + CountingRules.testTournament("t") + " AND NOT " + CountingRules.hiddenTournament("t") + " AND" + IN_PLACE + """
                AND (position(lower(?) in lower(concat_ws(' ',t.name,t.venue,t.district,t.state)))>0
                OR EXISTS(SELECT 1 FROM tournament_teams tt WHERE tt.tournament_id=t.id AND position(lower(?) in lower(tt.name))>0)
                OR EXISTS(SELECT 1 FROM tournament_roster_players r WHERE r.tournament_id=t.id AND position(lower(?) in lower(r.name))>0))
            ORDER BY t.starts_on DESC,t.id LIMIT 100
            """,ROW,state,state,district,district,search,search,search);
    }
    /**
     * Player rankings. For one tournament: every completed match of that tournament.
     * For all tournaments (tournamentId null), only trustworthy data counts:
     * tournaments with at least 4 teams and 3 completed matches (CountingRules, never TEST data), and no self-scored match (one
     * whose scorer also played in it counts for none of its players).
     * Practice and removed matches never count.
     */
    public List<Tournament.PlayerRanking> leaderboard(UUID tournamentId,String category){
        String order=switch(category){case "raid"->"raid_points";case "tackle"->"tackle_points";default->"total_points";};
        return jdbc.query("""
            WITH eligible AS (
                SELECT t.id FROM tournaments t
                WHERE t.id=? OR (?::uuid IS NULL AND """ + CountingRules.eligibleTournament("t") + ")" + """
            )
            SELECT p.id,COALESCE(p.display_name,p.initial_name) AS initial_name,count(DISTINCT m.id) AS played,
                COALESCE(sum((player.value->>'raidPoints')::bigint),0) AS raid_points,
                COALESCE(sum((player.value->>'tacklePoints')::bigint),0) AS tackle_points,
                COALESCE(sum((player.value->>'raidPoints')::bigint + (player.value->>'tacklePoints')::bigint),0) AS total_points,
                (array_agg(team.value->>'name' ORDER BY m.updated_at DESC))[1] AS team_name
            FROM match_player_links l JOIN player_profiles p ON p.id=l.profile_id JOIN matches m ON m.id=l.match_id
            JOIN tournament_fixtures f ON f.match_id=m.id JOIN eligible e ON e.id=f.tournament_id
            CROSS JOIN LATERAL jsonb_array_elements(m.projection->'teams') AS team(value)
            CROSS JOIN LATERAL jsonb_array_elements(team.value->'players') AS player(value)
            WHERE player.value->>'id'=l.local_player_id::text AND m.projection->>'status'='COMPLETED'
                AND NOT m.practice AND m.removed_at IS NULL
                AND (?::uuid IS NOT NULL OR NOT EXISTS(SELECT 1 FROM match_player_links sl
                    JOIN player_profiles sp ON sp.id=sl.profile_id JOIN user_accounts sa ON sa.phone=sp.phone
                    WHERE sl.match_id=m.id AND sa.id IN (m.owner_account_id,m.scoring_account_id)))
            GROUP BY p.id,p.display_name,p.initial_name ORDER BY
            """+order+" DESC,2,p.id LIMIT 100",
            (r,i)->new Tournament.PlayerRanking(r.getObject("id",UUID.class),r.getString("initial_name"),r.getLong("played"),r.getLong("raid_points"),r.getLong("tackle_points"),r.getString("team_name")),
            tournamentId,tournamentId,tournamentId);
    }
    /**
     * Unfinished matches anyone may watch (same rule as the live view: a tournament fixture or a published
     * scorecard), updated in the last 6 hours so abandoned matches drop off. Never practice or removed matches.
     * With a place, only matches of tournaments there (a friendly has no place).
     */
    public List<Tournament.LiveMatch> liveMatches(String state,String district) {
        return jdbc.query("""
            SELECT m.id,t.id AS tournament_id,t.name AS tournament_name,
                m.projection->'teams'->0->>'name' AS team_a,m.projection->'teams'->1->>'name' AS team_b,
                COALESCE((m.projection->'scores'->>0)::int,0) AS score_a,COALESCE((m.projection->'scores'->>1)::int,0) AS score_b,
                m.projection->>'status' AS status,m.updated_at
            FROM matches m LEFT JOIN tournament_fixtures f ON f.match_id=m.id LEFT JOIN tournaments t ON t.id=f.tournament_id
            WHERE m.removed_at IS NULL AND NOT m.practice AND m.projection->>'status'<>'COMPLETED'
                AND m.updated_at>now()-interval '6 hours'
                AND (f.id IS NOT NULL OR EXISTS(SELECT 1 FROM public_scorecards s WHERE s.match_id=m.id AND s.published))
                AND NOT """ + CountingRules.testMatch("m") + " AND (t.id IS NULL OR NOT " + CountingRules.testTournament("t") + ") AND" + IN_PLACE + """
            ORDER BY m.updated_at DESC LIMIT 50
            """,(r,i)->new Tournament.LiveMatch(r.getObject("id",UUID.class),r.getObject("tournament_id",UUID.class),r.getString("tournament_name"),
                r.getString("team_a"),r.getString("team_b"),r.getInt("score_a"),r.getInt("score_b"),r.getString("status"),r.getTimestamp("updated_at").toInstant()),state,state,district,district);
    }
    /** Players with a public page (see publicPlayer) whose name contains the search; best scorers first. Same matches as the profile stats. */
    public List<Tournament.PlayerRanking> searchPlayers(String search) {
        return jdbc.query("""
            SELECT p.id,COALESCE(p.display_name,p.initial_name) AS name,count(DISTINCT m.id) AS played,
                COALESCE(sum((player.value->>'raidPoints')::bigint),0) AS raid_points,
                COALESCE(sum((player.value->>'tacklePoints')::bigint),0) AS tackle_points,
                (array_agg(team.value->>'name' ORDER BY m.updated_at DESC))[1] AS team_name
            FROM match_player_links l JOIN player_profiles p ON p.id=l.profile_id JOIN matches m ON m.id=l.match_id
            JOIN tournament_fixtures f ON f.match_id=m.id -- the public page lists tournament matches only
            CROSS JOIN LATERAL jsonb_array_elements(m.projection->'teams') AS team(value)
            CROSS JOIN LATERAL jsonb_array_elements(team.value->'players') AS player(value)
            WHERE player.value->>'id'=l.local_player_id::text AND """ + com.raidzon.account.repository.AccountRepository.COUNTED + """
                AND position(lower(?) in lower(COALESCE(p.display_name,p.initial_name)))>0 AND NOT """ + CountingRules.deletedProfile("p") + """
            GROUP BY p.id,p.display_name,p.initial_name ORDER BY sum((player.value->>'raidPoints')::bigint+(player.value->>'tacklePoints')::bigint) DESC,2,p.id LIMIT 20
            """,(r,i)->new Tournament.PlayerRanking(r.getObject("id",UUID.class),r.getString("name"),r.getLong("played"),r.getLong("raid_points"),r.getLong("tackle_points"),r.getString("team_name")),search);
    }
    /** A player's public stats: the same matches as their profile (AccountRepository.COUNTED), grouped by tournament. */
    public Tournament.PublicPlayer publicPlayer(UUID playerId) {
        if(jdbc.queryForObject("SELECT count(*) FROM player_profiles p WHERE p.id=? AND NOT "+CountingRules.deletedProfile("p"),Integer.class,playerId)==0)
            throw new AuthFailure(404,"PLAYER_NOT_FOUND","Player not found.");
        var tournaments=jdbc.query("""
            SELECT t.id,t.name,t.starts_on,count(DISTINCT m.id) AS played,
                COALESCE(sum((player.value->>'raidPoints')::bigint),0) AS raid_points,
                COALESCE(sum((player.value->>'tacklePoints')::bigint),0) AS tackle_points,
                (array_agg(team.value->>'name' ORDER BY m.updated_at DESC))[1] AS team_name
            FROM match_player_links l JOIN matches m ON m.id=l.match_id
            JOIN tournament_fixtures f ON f.match_id=m.id JOIN tournaments t ON t.id=f.tournament_id
            CROSS JOIN LATERAL jsonb_array_elements(m.projection->'teams') AS team(value)
            CROSS JOIN LATERAL jsonb_array_elements(team.value->'players') AS player(value)
            WHERE l.profile_id=? AND player.value->>'id'=l.local_player_id::text AND """ + com.raidzon.account.repository.AccountRepository.COUNTED + """
            GROUP BY t.id,t.name,t.starts_on ORDER BY t.starts_on DESC,t.id
            """,(r,i)->new Tournament.PlayerTournament(r.getObject("id",UUID.class),r.getString("name"),r.getObject("starts_on",java.time.LocalDate.class),
                r.getString("team_name"),r.getLong("played"),r.getLong("raid_points"),r.getLong("tackle_points")),playerId);
        if(tournaments.isEmpty()) throw new AuthFailure(404,"PLAYER_NOT_FOUND","Player not found.");
        String name=jdbc.queryForObject("SELECT COALESCE(display_name,initial_name) FROM player_profiles WHERE id=?",String.class,playerId);
        var milestones=com.raidzon.account.repository.AccountRepository.performance(jdbc,playerId,true);
        return new Tournament.PublicPlayer(playerId,name,tournaments.stream().mapToLong(Tournament.PlayerTournament::matches).sum(),
            tournaments.stream().mapToLong(Tournament.PlayerTournament::raidPoints).sum(),tournaments.stream().mapToLong(Tournament.PlayerTournament::tacklePoints).sum(),tournaments,
            milestones.superRaids(),milestones.superTackles(),milestones.superTens(),milestones.highFives());
    }
    public Tournament.PublicDetail publicDetail(UUID id) {
        var owners=jdbc.queryForList("SELECT owner_account_id FROM tournaments WHERE id=?",UUID.class,id);
        if(owners.isEmpty()) throw new AuthFailure(404,"TOURNAMENT_NOT_FOUND","Tournament not found.");
        var detail=detail(id,owners.getFirst());
        // A player's own name (set after verifying their phone) replaces the organizer's roster entry.
        var ownNames=new java.util.HashMap<String,String>();
        jdbc.query("""
            SELECT r.phone,p.display_name FROM tournament_roster_players r JOIN player_profiles p ON p.phone=r.phone
            WHERE r.tournament_id=? AND p.display_name IS NOT NULL
            """,(org.springframework.jdbc.core.RowCallbackHandler) r->ownNames.put(r.getString("phone"),r.getString("display_name")),id);
        return new Tournament.PublicDetail(detail.tournament(),detail.teams().stream().map(team ->
            new Tournament.PublicTeam(team.id(),team.name(),team.roster().stream().map(player->ownNames.getOrDefault(player.phone(),player.name())).toList())).toList(),
            detail.fixtures(),detail.standings(),detail.registrationOpen(),detail.format(),detail.groups(),detail.championId(),sponsors.list(id),detail.finishedAt());
    }
    /** True when this tournament team was added by approving a team's join request. */
    public boolean joinedByRequest(UUID tournamentId, UUID tournamentTeamId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM tournament_join_requests WHERE tournament_id=? AND tournament_team_id=? AND status='APPROVED')",
            Boolean.class, tournamentId, tournamentTeamId));
    }
    public List<UUID> joined(UUID account) {
        return jdbc.queryForList("SELECT tournament_id FROM tournament_followers WHERE account_id=? ORDER BY joined_at DESC",UUID.class,account);
    }
    public void join(UUID id, UUID account) {
        if(jdbc.queryForObject("SELECT count(*) FROM tournaments WHERE id=?",Integer.class,id)==0)
            throw new AuthFailure(404,"TOURNAMENT_NOT_FOUND","Tournament not found.");
        jdbc.update("INSERT INTO tournament_followers(tournament_id,account_id) VALUES (?,?) ON CONFLICT DO NOTHING",id,account);
    }
    public void leave(UUID id, UUID account) {
        jdbc.update("DELETE FROM tournament_followers WHERE tournament_id=? AND account_id=?",id,account);
    }
    public Tournament owned(UUID id, UUID owner, boolean lock) {
        var rows=jdbc.query("SELECT * FROM tournaments WHERE id=? AND owner_account_id=?"+(lock?" FOR UPDATE":""),ROW,id,owner);
        if(rows.isEmpty()) throw new AuthFailure(404,"TOURNAMENT_NOT_FOUND","Tournament not found in your account.");
        return rows.getFirst();
    }
    /** owned(..., lock) for a change: refused once the organizer has finished the tournament. */
    public Tournament editable(UUID id, UUID owner) {
        var tournament=owned(id,owner,true);
        if(finishedAt(id)!=null)throw new AuthFailure(409,"TOURNAMENT_FINISHED","This tournament is finished, so it can't be changed.");
        return tournament;
    }
    public java.time.Instant finishedAt(UUID id){
        var at=jdbc.queryForObject("SELECT finished_at FROM tournaments WHERE id=?",Timestamp.class,id);
        return at==null?null:at.toInstant();
    }
    public void create(Tournament value, UUID owner) {
        jdbc.update("INSERT INTO tournaments(id,owner_account_id,name,venue,starts_on,half_minutes,raid_seconds,state,district) VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT(id) DO NOTHING",
            value.id(),owner,value.name(),value.venue(),value.startsOn(),value.halfMinutes(),value.raidSeconds(),value.state(),value.district());
        if(!owned(value.id(),owner,true).equals(value)) throw new AuthFailure(409,"ID_REUSED","Tournament ID was reused with different details.");
    }
    public Tournament.Detail detail(UUID id, UUID owner) {
        var tournament=owned(id,owner,false);
        // All rosters in one query rather than one per team: each query is a round trip to the database.
        var rosters=new java.util.HashMap<UUID,List<Tournament.RosterPlayer>>();
        jdbc.query("SELECT team_id,name,phone,jersey FROM tournament_roster_players WHERE tournament_id=? ORDER BY team_id,position",
            (org.springframework.jdbc.core.RowCallbackHandler) r->rosters.computeIfAbsent(r.getObject("team_id",UUID.class),key->new java.util.ArrayList<>())
                .add(new Tournament.RosterPlayer(r.getString("name"),r.getString("phone"),r.getObject("jersey",Integer.class))),id);
        var teams=jdbc.query("SELECT id,name,roster_revision,team_id FROM tournament_teams WHERE tournament_id=? ORDER BY name,id",(r,i)->{
            var teamId=r.getObject("id",UUID.class);
            return new Tournament.Team(teamId,r.getString("name"),r.getInt("roster_revision"),List.copyOf(rosters.getOrDefault(teamId,List.of())),r.getObject("team_id",UUID.class));
        },id);
        var fixtures=jdbc.query("""
            SELECT f.*,m.projection->>'status' AS status,(m.projection #>> '{scores,0}')::integer AS score_a,
              (m.projection #>> '{scores,1}')::integer AS score_b,m.projection->>'phase' AS phase,
              (m.projection #>> '{tieScores,0}')::integer AS tie_a,(m.projection #>> '{tieScores,1}')::integer AS tie_b,m.projection->>'winner' AS winner
            FROM tournament_fixtures f LEFT JOIN matches m ON m.id=f.match_id
            WHERE f.tournament_id=? ORDER BY CASE WHEN f.stage IN ('KNOCKOUT','THIRD_PLACE') THEN 1 ELSE 0 END,f.round NULLS FIRST,
              CASE WHEN f.stage='THIRD_PLACE' THEN 0 ELSE 1 END,f.scheduled_at NULLS LAST,f.slot,f.created_at,f.id
            """,(r,i)->new Tournament.Fixture(r.getObject("id",UUID.class),r.getObject("team_a_id",UUID.class),r.getObject("team_b_id",UUID.class),
                r.getTimestamp("scheduled_at")==null?null:r.getTimestamp("scheduled_at").toInstant(),r.getObject("match_id",UUID.class),
                r.getString("status"),r.getObject("score_a",Integer.class),r.getObject("score_b",Integer.class),r.getString("phase"),
                r.getObject("tie_a",Integer.class),r.getObject("tie_b",Integer.class),r.getString("winner"),r.getInt("schedule_revision"),
                r.getString("stage"),r.getObject("group_id",UUID.class),r.getObject("round",Integer.class),r.getObject("slot",Integer.class),
                r.getString("source_a"),r.getString("source_b"),null,null,null),id);
        var settings=jdbc.queryForMap("SELECT registration_open,format,group_count,advance_per_group,third_place,finished_at FROM tournaments WHERE id=?",id);
        boolean open=Boolean.TRUE.equals(settings.get("registration_open"));
        String type=(String)settings.get("format");
        int advance=((Number)settings.get("advance_per_group")).intValue();
        var groups=groups(id);
        var teamNames=new java.util.HashMap<UUID,String>();
        for(var team:teams)teamNames.put(team.id(),team.name());
        var groupNames=new java.util.HashMap<UUID,String>();
        for(var group:groups)groupNames.put(group.id(),group.name());
        var standings=new java.util.ArrayList<Tournament.Standing>();
        var groupTables=new java.util.HashMap<UUID,List<Tournament.Standing>>();
        var complete=new java.util.HashSet<UUID>();
        if("GROUPS_KNOCKOUT".equals(type)){
            for(var group:groups){
                var members=teams.stream().filter(t->group.teamIds().contains(t.id())).toList();
                var played=fixtures.stream().filter(f->"GROUP".equals(f.stage()) && group.id().equals(f.groupId())).toList();
                var table=com.raidzon.tournament.service.TournamentStandings.calculate(members,played,group.id(),advance);
                groupTables.put(group.id(),table);standings.addAll(table);
                if(!played.isEmpty() && played.stream().allMatch(Tournament.Fixture::completed))complete.add(group.id());
            }
        } else if("LEAGUE".equals(type)) standings.addAll(com.raidzon.tournament.service.TournamentStandings.calculate(teams,fixtures));
        var resolved=com.raidzon.tournament.service.TournamentFormats.resolve(fixtures,teamNames,groupNames,groupTables,complete);
        boolean locked=fixtures.stream().anyMatch(f->f.matchId()!=null);
        boolean generated=Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM tournament_fixtures WHERE tournament_id=? AND generated)",Boolean.class,id));
        var format=new Tournament.Format(type,((Number)settings.get("group_count")).intValue(),advance,Boolean.TRUE.equals(settings.get("third_place")),locked,generated);
        var finished=(Timestamp)settings.get("finished_at");
        return new Tournament.Detail(tournament,teams,resolved,standings,open,format,groups,com.raidzon.tournament.service.TournamentFormats.champion(resolved),
            finished==null?null:finished.toInstant());
    }
    /** Groups in order, each with its teams in draw order. League and knockout return one unnamed entry with the draw order. */
    public List<Tournament.Group> groups(UUID id){
        var rows=jdbc.queryForList("SELECT id,name FROM tournament_groups WHERE tournament_id=? ORDER BY position",id);
        if(rows.isEmpty())
            return List.of(new Tournament.Group(null,"",jdbc.queryForList("SELECT id FROM tournament_teams WHERE tournament_id=? ORDER BY seed NULLS LAST,name,id",UUID.class,id)));
        return rows.stream().map(row->new Tournament.Group((UUID)row.get("id"),(String)row.get("name"),
            jdbc.queryForList("SELECT id FROM tournament_teams WHERE group_id=? ORDER BY seed NULLS LAST,name,id",UUID.class,row.get("id")))).toList();
    }
    public boolean locked(UUID id){
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM tournament_fixtures WHERE tournament_id=? AND match_id IS NOT NULL)",Boolean.class,id));
    }
    public Tournament.FormatInput format(UUID id){
        return jdbc.queryForObject("SELECT format,group_count,advance_per_group,third_place FROM tournaments WHERE id=?",
            (r,i)->new Tournament.FormatInput(r.getString(1),r.getInt(2),r.getInt(3),r.getBoolean(4)),id);
    }
    /** Saves the format, clears unplayed fixtures and (for groups) creates groups A, B, … with teams spread evenly. */
    public void setFormat(UUID id,Tournament.FormatInput input){
        jdbc.update("UPDATE tournaments SET format=?,group_count=?,advance_per_group=?,third_place=? WHERE id=?",
            input.type(),input.groupCount(),input.advancePerGroup(),input.thirdPlace(),id);
        jdbc.update("DELETE FROM tournament_fixtures WHERE tournament_id=? AND match_id IS NULL",id);
        jdbc.update("UPDATE tournament_teams SET group_id=NULL WHERE tournament_id=?",id);
        jdbc.update("DELETE FROM tournament_groups WHERE tournament_id=?",id);
        if(!"GROUPS_KNOCKOUT".equals(input.type()))return;
        var groupIds=new java.util.ArrayList<UUID>();
        for(int i=0;i<input.groupCount();i++){
            var groupId=UUID.randomUUID();groupIds.add(groupId);
            jdbc.update("INSERT INTO tournament_groups(id,tournament_id,name,position) VALUES (?,?,?,?)",groupId,id,String.valueOf((char)('A'+i)),i);
        }
        // Snake order (A B C C B A …) keeps groups balanced when teams are listed by strength.
        var teams=jdbc.queryForList("SELECT id FROM tournament_teams WHERE tournament_id=? ORDER BY seed NULLS LAST,name,id",UUID.class,id);
        int n=groupIds.size();
        for(int i=0;i<teams.size();i++){
            int lap=i/n,pos=i%n;
            jdbc.update("UPDATE tournament_teams SET group_id=?,seed=? WHERE id=?",groupIds.get(lap%2==0?pos:n-1-pos),lap,teams.get(i));
        }
    }
    /** Applies the organizer's arrangement (drag and drop): group membership and draw order. Clears unplayed fixtures. */
    public void arrange(UUID id,Tournament.ArrangementInput input,boolean groupsFormat){
        var teamIds=new java.util.HashSet<>(jdbc.queryForList("SELECT id FROM tournament_teams WHERE tournament_id=?",UUID.class,id));
        var seen=new java.util.HashSet<UUID>();
        var known=new java.util.HashSet<>(jdbc.queryForList("SELECT id FROM tournament_groups WHERE tournament_id=?",UUID.class,id));
        if(input==null || input.groups()==null)throw new IllegalArgumentException("Send the groups and their teams.");
        for(var group:input.groups()){
            if(group==null || group.teamIds()==null)throw new IllegalArgumentException("Send the groups and their teams.");
            if(groupsFormat ? group.id()==null || !known.contains(group.id()) : group.id()!=null)conflict("Groups changed. Refresh and try again.");
            for(var team:group.teamIds())if(!teamIds.contains(team) || !seen.add(team))conflict("Each team must appear exactly once.");
        }
        if(!seen.equals(teamIds))conflict("Every team must be placed. Refresh and try again.");
        for(var group:input.groups())
            for(int i=0;i<group.teamIds().size();i++)
                jdbc.update("UPDATE tournament_teams SET group_id=?,seed=? WHERE id=?",group.id(),i,group.teamIds().get(i));
        jdbc.update("DELETE FROM tournament_fixtures WHERE tournament_id=? AND match_id IS NULL AND generated",id);
    }
    /** Replaces all unplayed fixtures with the generated plan. */
    public void replaceFixtures(UUID id,List<com.raidzon.tournament.service.TournamentFormats.Planned> plan){
        if(plan.size()>1000)conflict("Too many fixtures ("+plan.size()+"): a tournament supports up to 1000. Use groups, or fewer teams per league.");
        jdbc.update("DELETE FROM tournament_fixtures WHERE tournament_id=? AND match_id IS NULL",id);
        for(var f:plan)
            jdbc.update("""
                INSERT INTO tournament_fixtures(id,tournament_id,team_a_id,team_b_id,stage,group_id,round,slot,source_a,source_b,generated)
                VALUES (?,?,?,?,?,?,?,?,?,?,true)
                """,f.id(),id,f.teamA(),f.teamB(),f.stage(),f.groupId(),f.round(),f.slot(),f.sourceA(),f.sourceB());
    }
    /** Stores a knockout fixture's teams once they are decided, so the match can be linked and validated. */
    public void fillTeams(UUID tournament,UUID fixture,UUID teamA,UUID teamB){
        jdbc.update("UPDATE tournament_fixtures SET team_a_id=COALESCE(team_a_id,?),team_b_id=COALESCE(team_b_id,?) WHERE id=? AND tournament_id=? AND match_id IS NULL",
            teamA,teamB,fixture,tournament);
    }
    public void team(UUID id, Tournament.TeamInput team) {
        var existing=jdbc.queryForList("SELECT name FROM tournament_teams WHERE id=? AND tournament_id=?",String.class,team.id(),id);
        if(!existing.isEmpty()) { if(!existing.getFirst().equals(team.name())) conflict("Team ID was reused."); return; }
        if(jdbc.queryForObject("SELECT count(*) FROM tournament_teams WHERE id=?",Integer.class,team.id())>0)conflict("Team ID was reused.");
        if(jdbc.queryForObject("SELECT count(*) FROM tournament_teams WHERE tournament_id=?",Integer.class,id)>=64) conflict("A tournament supports up to 64 teams.");
        if(jdbc.queryForObject("SELECT count(*) FROM tournament_teams WHERE tournament_id=? AND lower(name)=lower(?)",Integer.class,id,team.name())>0) conflict("That team is already registered.");
        // Once a match is played the draw is fixed: a late team would sit in a group or bracket without fixtures.
        if(locked(id) && List.of("GROUPS_KNOCKOUT","KNOCKOUT").contains(format(id).type()))
            conflict("The draw is locked because a match has been played, so new teams can't join this tournament.");
        jdbc.update("INSERT INTO tournament_teams(id,tournament_id,name) VALUES (?,?,?)",team.id(),id,team.name());
        // New teams join the end of the draw and, in a groups tournament, the group with the fewest teams.
        jdbc.update("""
            UPDATE tournament_teams t SET seed=(SELECT COALESCE(max(seed),-1)+1 FROM tournament_teams WHERE tournament_id=? AND id<>?),
              group_id=(SELECT g.id FROM tournament_groups g WHERE g.tournament_id=?
                        ORDER BY (SELECT count(*) FROM tournament_teams m WHERE m.group_id=g.id),g.position LIMIT 1)
            WHERE t.id=?
            """,id,team.id(),id,team.id());
    }
    public void roster(UUID tournamentId,UUID teamId,Tournament.RosterInput input) {
        var teams=jdbc.query("SELECT roster_revision FROM tournament_teams WHERE id=? AND tournament_id=? FOR UPDATE",
            (r,i)->r.getInt("roster_revision"),teamId,tournamentId);
        if(teams.isEmpty())throw new AuthFailure(404,"TEAM_NOT_FOUND","Team not found.");
        int revision=teams.getFirst();
        var current=jdbc.query("SELECT name,phone,jersey FROM tournament_roster_players WHERE team_id=? ORDER BY position",
            (r,i)->new Tournament.RosterPlayer(r.getString("name"),r.getString("phone"),r.getObject("jersey",Integer.class)),teamId);
        if(revision==input.expectedRevision() && current.equals(input.players()))return;
        if(revision==input.expectedRevision()+1 && current.equals(input.players()))return;
        if(revision!=input.expectedRevision())conflict("Team roster changed. Refresh before editing it again.");
        for(var player:input.players()) {
            var owner=jdbc.query("SELECT team_id FROM tournament_roster_players WHERE tournament_id=? AND phone=? AND team_id<>?",
                (r,i)->r.getObject("team_id",UUID.class),tournamentId,player.phone(),teamId);
            if(!owner.isEmpty())conflict("This phone number is already on another team in the tournament.");
        }
        replaceRoster(tournamentId,teamId,input.players());
    }
    /** Writes a roster snapshot. Each player is linked to their global profile (created when new). */
    private void replaceRoster(UUID tournamentId,UUID teamId,List<Tournament.RosterPlayer> players){
        jdbc.update("DELETE FROM tournament_roster_players WHERE team_id=?",teamId);
        for(int index=0;index<players.size();index++){
            var player=players.get(index);
            jdbc.update("""
                INSERT INTO player_profiles(id,phone,initial_name,claimed_by)
                VALUES (?,?,?,(SELECT id FROM user_accounts WHERE phone=?)) ON CONFLICT(phone) DO NOTHING
                """,UUID.randomUUID(),player.phone(),player.name(),player.phone());
            jdbc.update("""
                INSERT INTO tournament_roster_players(tournament_id,team_id,position,name,phone,profile_id,jersey)
                SELECT ?,?,?,?,?,id,? FROM player_profiles WHERE phone=?
                """,tournamentId,teamId,index,player.name(),player.phone(),player.jersey(),player.phone());
        }
        jdbc.update("UPDATE tournament_teams SET roster_revision=roster_revision+1 WHERE id=?",teamId);
    }
    /** Players already registered to a different team in this tournament (one team per player per tournament). */
    public List<String> playersOnOtherTeams(UUID tournamentId,UUID teamId,List<Tournament.RosterPlayer> players){
        if(players.isEmpty())return List.of();
        var phones=players.stream().map(Tournament.RosterPlayer::phone).toArray(String[]::new);
        // Name the clash by the submitted player (name + jersey) so the organizer can find the row, then where they already play.
        var submitted=players.stream().collect(java.util.stream.Collectors.toMap(Tournament.RosterPlayer::phone,p->p,(a,b)->a));
        return jdbc.query("""
            SELECT r.phone,r.name,t.name AS team FROM tournament_roster_players r JOIN tournament_teams t ON t.id=r.team_id
            WHERE r.tournament_id=? AND r.team_id<>? AND r.phone = ANY(?) ORDER BY r.name
            """,(rs,i)->{
                var mine=submitted.get(rs.getString("phone"));
                return mine.name()+(mine.jersey()==null?"":" #"+mine.jersey())+" is on "+rs.getString("team")+" as "+rs.getString("name");
            },tournamentId,teamId,phones);
    }
    /** Creates (or, on retry, confirms) a tournament team registered from a saved team, then copies its squad. */
    public void registerSavedTeam(UUID tournamentId,UUID id,UUID savedTeamId,String name,List<Tournament.RosterPlayer> players){
        var existing=jdbc.queryForList("SELECT team_id FROM tournament_teams WHERE id=? AND tournament_id=?",id,tournamentId);
        if(!existing.isEmpty()){
            if(!savedTeamId.equals(existing.getFirst().get("team_id")))conflict("Team ID was reused.");
            return;
        }
        if(jdbc.queryForObject("SELECT count(*) FROM tournament_teams WHERE tournament_id=? AND team_id=?",Integer.class,tournamentId,savedTeamId)>0)
            conflict("This team is already registered in the tournament.");
        team(tournamentId,new Tournament.TeamInput(id,name));
        jdbc.update("UPDATE tournament_teams SET team_id=? WHERE id=?",savedTeamId,id);
        replaceRoster(tournamentId,id,players);
    }
    public UUID savedTeamOf(UUID tournamentId,UUID teamId){
        var rows=jdbc.queryForList("SELECT team_id FROM tournament_teams WHERE id=? AND tournament_id=? FOR UPDATE",teamId,tournamentId);
        if(rows.isEmpty())throw new AuthFailure(404,"TEAM_NOT_FOUND","Team not found.");
        var saved=(UUID)rows.getFirst().get("team_id");
        if(saved==null)conflict("This team was not registered from a saved team.");
        return saved;
    }
    public void syncSavedRoster(UUID tournamentId,UUID teamId,List<Tournament.RosterPlayer> players){
        var current=jdbc.query("SELECT name,phone,jersey FROM tournament_roster_players WHERE team_id=? ORDER BY position",
            (r,i)->new Tournament.RosterPlayer(r.getString("name"),r.getString("phone"),r.getObject("jersey",Integer.class)),teamId);
        if(!current.equals(players))replaceRoster(tournamentId,teamId,players);
    }
    public void fixture(UUID id, Tournament.FixtureInput fixture) {
        if(jdbc.queryForObject("SELECT count(*) FROM tournament_teams WHERE tournament_id=? AND id IN (?,?)",Integer.class,id,fixture.teamAId(),fixture.teamBId())!=2)
            conflict("Choose two different teams registered in this tournament.");
        var existing=jdbc.query("SELECT * FROM tournament_fixtures WHERE id=? AND tournament_id=?",(r,i)->new Tournament.FixtureInput(r.getObject("id",UUID.class),r.getObject("team_a_id",UUID.class),r.getObject("team_b_id",UUID.class),r.getTimestamp("scheduled_at")==null?null:r.getTimestamp("scheduled_at").toInstant()),fixture.id(),id);
        if(!existing.isEmpty()){if(!existing.getFirst().equals(fixture))conflict("Fixture ID was reused.");return;}
        if(jdbc.queryForObject("SELECT count(*) FROM tournament_fixtures WHERE id=?",Integer.class,fixture.id())>0)conflict("Fixture ID was reused.");
        if(jdbc.queryForObject("SELECT count(*) FROM tournament_fixtures WHERE tournament_id=?",Integer.class,id)>=1000)conflict("Fixture limit reached.");
        if(!"LEAGUE".equals(format(id).type()))conflict("This tournament's fixtures come from its format. Use Generate fixtures.");
        jdbc.update("INSERT INTO tournament_fixtures(id,tournament_id,team_a_id,team_b_id,scheduled_at) VALUES (?,?,?,?,?)",fixture.id(),id,fixture.teamAId(),fixture.teamBId(),fixture.scheduledAt()==null?null:Timestamp.from(fixture.scheduledAt()));
    }
    public void link(UUID id, UUID fixture, UUID match, UUID owner) {
        var rows=jdbc.queryForList("""
            SELECT f.match_id,a.name AS team_a,b.name AS team_b FROM tournament_fixtures f
            JOIN tournament_teams a ON a.id=f.team_a_id JOIN tournament_teams b ON b.id=f.team_b_id
            WHERE f.id=? AND f.tournament_id=? FOR UPDATE OF f
            """,fixture,id);
        if(rows.isEmpty()) throw new AuthFailure(404,"FIXTURE_NOT_FOUND","Fixture not found.");
        var row=rows.getFirst();
        if(row.get("match_id")!=null){if(!row.get("match_id").equals(match))conflict("This fixture already has a match.");return;}
        var matches=jdbc.queryForList("SELECT projection,practice,removed_at FROM matches WHERE id=? AND owner_account_id=? FOR UPDATE",match,owner);
        if(matches.isEmpty())throw new AuthFailure(404,"MATCH_NOT_FOUND","Sync a match owned by this account first.");
        if(matches.getFirst().get("removed_at")!=null)conflict("This match was removed by RaidzOn and can't be linked to a fixture.");
        if(Boolean.TRUE.equals(matches.getFirst().get("practice")))conflict("A practice match (quick match with filled-in names) can't be linked to a fixture. Start the match from the fixture instead.");
        // A knockout fixture needs a winner: a match accepted as a draw would stop the bracket.
        String stage=jdbc.queryForObject("SELECT stage FROM tournament_fixtures WHERE id=?",String.class,fixture);
        if(("KNOCKOUT".equals(stage)||"THIRD_PLACE".equals(stage))
            && "DRAW".equals(jdbc.queryForObject("SELECT projection->>'winner' FROM matches WHERE id=?",String.class,match)))
            conflict("A knockout match needs a winner. Undo the draw on the scoring phone and play the tie-break.");
        // Say exactly what differs, so the scorer can fix it instead of guessing.
        var found=jdbc.queryForMap("""
            SELECT m.projection #>> '{teams,0,name}' AS match_a, m.projection #>> '{teams,1,name}' AS match_b,
                (m.projection->>'halfMinutes')::integer AS match_half, (m.projection->>'raidSeconds')::integer AS match_raid,
                t.half_minutes, t.raid_seconds
            FROM matches m JOIN tournaments t ON t.id=? WHERE m.id=?
            """,id,match);
        String teamA=(String)row.get("team_a"), teamB=(String)row.get("team_b");
        String matchA=String.valueOf(found.get("match_a")).trim(), matchB=String.valueOf(found.get("match_b")).trim();
        if(matchA.equalsIgnoreCase(teamB.trim())&&matchB.equalsIgnoreCase(teamA.trim()))
            conflict("Teams are the wrong way round: the fixture is "+teamA+" vs "+teamB+".");
        if(!matchA.equalsIgnoreCase(teamA.trim())||!matchB.equalsIgnoreCase(teamB.trim()))
            conflict("Team names must match the fixture: "+teamA+" vs "+teamB+" (this match has "+matchA+" vs "+matchB+").");
        // Timers are the organizer's default; a scorer may shorten or lengthen halves for a fixture.
        // One team per player per tournament: every match player must be on their fixture team's roster.
        var fixtureTeams=jdbc.queryForMap("SELECT team_a_id,team_b_id FROM tournament_fixtures WHERE id=?",fixture);
        for(int side=0;side<2;side++){
            UUID team=(UUID)fixtureTeams.get(side==0?"team_a_id":"team_b_id");
            if(jdbc.queryForObject("SELECT count(*) FROM tournament_roster_players WHERE team_id=?",Integer.class,team)<Tournament.MIN_ROSTER)
                conflict("Save both teams' rosters before linking a match to this fixture.");
            var outsiders=jdbc.queryForList("""
                SELECT player->>'name' FROM matches m CROSS JOIN LATERAL jsonb_array_elements(m.projection->'teams'->?->'players') AS player
                WHERE m.id=? AND NOT EXISTS (SELECT 1 FROM tournament_roster_players r WHERE r.team_id=? AND r.phone=player->>'phone')
                ORDER BY 1
                """,String.class,side,match,team);
            if(!outsiders.isEmpty())conflict("Only registered players can play this fixture. Not on the "+(side==0?row.get("team_a"):row.get("team_b"))+" roster: "+String.join(", ",outsiders)+".");
        }
        if(jdbc.queryForObject("SELECT count(*) FROM tournament_fixtures WHERE match_id=?",Integer.class,match)>0)conflict("This match is already linked to a fixture.");
        // A team can't be on two courts at once: refuse while either team has an unfinished match in another fixture.
        // Locking both team rows makes two links for the same team (from two tabs or phones) wait for each other.
        UUID sideA=(UUID)fixtureTeams.get("team_a_id"), sideB=(UUID)fixtureTeams.get("team_b_id");
        jdbc.query("SELECT id FROM tournament_teams WHERE id IN (?,?) ORDER BY id FOR UPDATE",(r,i)->null,sideA,sideB);
        var busy=jdbc.queryForList("""
            SELECT t.name FROM tournament_teams t WHERE t.id IN (?,?) AND EXISTS (
              SELECT 1 FROM tournament_fixtures f JOIN matches m ON m.id=f.match_id
              WHERE f.tournament_id=? AND f.id<>? AND t.id IN (f.team_a_id,f.team_b_id)
                AND m.deleted_at IS NULL AND m.removed_at IS NULL AND m.projection->>'status'<>'COMPLETED')
            ORDER BY t.name
            """,String.class,sideA,sideB,id,fixture);
        if(!busy.isEmpty())conflict(String.join(" and ",busy)+(busy.size()==1?" is":" are")+" already playing a live match in this tournament. Finish that match first.");
        jdbc.update("UPDATE tournament_fixtures SET match_id=? WHERE id=?",match,fixture);
    }
    /** Saves edited details. Half length can't change once a match has been played in a fixture. */
    public void editDetails(UUID id, Tournament.DetailsInput input) {
        var current=jdbc.queryForObject("SELECT half_minutes FROM tournaments WHERE id=?",Integer.class,id);
        if(current!=input.halfMinutes() && locked(id))
            conflict("Half length can't change after a match has been played. Scorers can still change it for a single match.");
        jdbc.update("UPDATE tournaments SET name=?,venue=?,starts_on=?,half_minutes=?,state=?,district=? WHERE id=?",
            input.name(),input.venue(),input.startsOn(),input.halfMinutes(),input.state(),input.district(),id);
    }
    /**
     * Removes a team that hasn't played: its unplayed fixtures go with it. If fixtures came from the format
     * (generated) and no match has been played, every unplayed generated fixture is cleared too, because the
     * draw no longer fits; the organizer generates them again. A team that joined by request has its request
     * marked withdrawn, with a note saying the organizer removed it.
     */
    public Tournament.TeamRemoval removeTeam(UUID id, UUID team, java.util.function.Supplier<Tournament.Detail> detail) {
        var rows=jdbc.queryForList("SELECT id FROM tournament_teams WHERE id=? AND tournament_id=? FOR UPDATE",team,id);
        if(rows.isEmpty())throw new AuthFailure(404,"TEAM_NOT_FOUND","Team not found.");
        if(Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM tournament_fixtures WHERE tournament_id=? AND match_id IS NOT NULL AND ? IN (team_a_id,team_b_id))",Boolean.class,id,team)))
            conflict("This team has already played (or is playing) a match here, so it can't be removed.");
        boolean generated=Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM tournament_fixtures WHERE tournament_id=? AND generated)",Boolean.class,id));
        boolean locked=locked(id);
        // Once a match is played the draw is fixed (same rule as adding a team): taking a team out would leave a hole in it.
        if(generated && locked && List.of("GROUPS_KNOCKOUT","KNOCKOUT").contains(format(id).type()))
            conflict("The draw is locked because a match has been played, so teams can't be removed from this tournament.");
        boolean regenerate=generated && !locked;
        int removed=jdbc.update("DELETE FROM tournament_fixtures WHERE tournament_id=? AND match_id IS NULL AND (? IN (team_a_id,team_b_id)"
            +(regenerate?" OR generated":"")+")",id,team);
        jdbc.update("""
            UPDATE tournament_join_requests SET status='WITHDRAWN',tournament_team_id=NULL,decision_note='Removed from the tournament by the organizer.'
            WHERE tournament_id=? AND tournament_team_id=?
            """,id,team);
        jdbc.update("DELETE FROM tournament_roster_players WHERE team_id=?",team);
        jdbc.update("DELETE FROM tournament_teams WHERE id=?",team);
        return new Tournament.TeamRemoval(detail.get(),removed,regenerate);
    }
    /** Finishes the tournament: closes registration and freezes it. Refused while a fixture's match is still being played. */
    public void finish(UUID id) {
        if(finishedAt(id)!=null)return;
        var live=jdbc.queryForObject("""
            SELECT count(*) FROM tournament_fixtures f JOIN matches m ON m.id=f.match_id
            WHERE f.tournament_id=? AND m.deleted_at IS NULL AND m.removed_at IS NULL AND m.projection->>'status'<>'COMPLETED'
            """,Integer.class,id);
        if(live>0)conflict(live==1?"A match is still being played. Finish it first.":live+" matches are still being played. Finish them first.");
        jdbc.update("UPDATE tournaments SET finished_at=now(),registration_open=false WHERE id=?",id);
    }
    public void reschedule(UUID tournamentId, UUID fixtureId, Tournament.ScheduleInput input) {
        var rows=jdbc.query("SELECT scheduled_at,schedule_revision FROM tournament_fixtures WHERE id=? AND tournament_id=? FOR UPDATE",
            (r,i)->new Tournament.ScheduleInput(r.getTimestamp("scheduled_at")==null?null:r.getTimestamp("scheduled_at").toInstant(),r.getInt("schedule_revision")),fixtureId,tournamentId);
        if(rows.isEmpty())throw new AuthFailure(404,"FIXTURE_NOT_FOUND","Fixture not found.");
        var current=rows.getFirst();
        if(input.expectedRevision()==current.expectedRevision()) {
            if(java.util.Objects.equals(input.scheduledAt(),current.scheduledAt()))return;
            jdbc.update("UPDATE tournament_fixtures SET scheduled_at=?,schedule_revision=schedule_revision+1 WHERE id=?",
                input.scheduledAt()==null?null:Timestamp.from(input.scheduledAt()),fixtureId);
            return;
        }
        if(input.expectedRevision()+1==current.expectedRevision() && java.util.Objects.equals(input.scheduledAt(),current.scheduledAt()))return;
        conflict("Fixture schedule changed. Refresh before editing it again.");
    }
    private static void conflict(String message){throw new AuthFailure(409,"TOURNAMENT_CONFLICT",message);}
}
