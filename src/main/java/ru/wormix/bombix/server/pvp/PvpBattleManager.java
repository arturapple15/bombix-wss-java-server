package ru.wormix.bombix.server.pvp;

import ru.wormix.bombix.server.SessionHandler;
import ru.wormix.bombix.server.protocol.Command;
import ru.wormix.bombix.server.protocol.PvpPayloads;
import ru.wormix.bombix.server.protocol.StubPayloads;
import ru.wormix.bombix.server.store.Clan;
import ru.wormix.bombix.server.store.ClanStore;
import ru.wormix.bombix.server.store.PlayerProfile;
import ru.wormix.bombix.server.store.ProfileStore;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * Server-side rated PvP duels ("Мультиплеер" tab, wagers 1/2/3 = 15/50/300 foozles): matchmaking queue by wager,
 * BattleCreated to both players (WAGER_PVP_DUEL, playerNum/teamNum 0 and 1), turn cycle driven by the server
 * (ReadyForBattle -> StarPvptBattle -> PvpStartTurn; PvpActionEx / PvpEndTurn relayed to the opponent; the next
 * PvpStartTurn is sent after every PvpEndTurn), and PvpEndBattle (1021) with award + rating/league update saved to
 * players/&lt;id&gt;.json. Elimination is detected from PvpEndTurn.participantsHealthInPercent (0% = dead participant),
 * PvpDropPlayer / disconnect gives the win to the opponent.
 */
public final class PvpBattleManager {
    private static final Logger LOG = Logger.getLogger(PvpBattleManager.class.getName());

    /** One duel battle between two PvP connections; profileIds/handlers are indexed by playerNum 0/1. */
    static final class Battle {
        final int battleId;
        final int wager;
        final int mapId;
        final int battleType;
        final int[] missionIds;
        final long[] profileIds;
        final PvpSessionHandler[] handlers = new PvpSessionHandler[2];
        final boolean[] ready = new boolean[2];
        int turnNum = 1;
        int nextPlayerNum = 0;
        boolean started;
        boolean finished;

        Battle(int battleId, int wager, int mapId, int battleType, int[] missionIds, long[] profileIds) {
            this.battleId = battleId;
            this.wager = wager;
            this.mapId = mapId;
            this.battleType = battleType;
            this.missionIds = missionIds;
            this.profileIds = profileIds;
        }

        int other(int playerNum) {
            return 1 - playerNum;
        }
    }

    private record Waiting(PvpSessionHandler handler, long profileId, int wager, int mapId, int[] missionIds) {
    }

    /** Online PVE_FRIEND (wager 12) battle between the caller (player 0, PvP connection) and the invited friend
     *  (player 1, joins with JoinToBattle(1002) on its own PvP connection after CallToBattle on its WSS session). */
    static final class PveBattle {
        final int battleId;
        final int wager;
        final int battleType;
        final int mapId;
        final int[] missionIds;
        final long[] profileIds;
        final List<byte[]> structs;
        final byte[] created;
        final PvpSessionHandler[] handlers = new PvpSessionHandler[2];
        final boolean[] ready = new boolean[2];
        int turnNum = 1;
        int nextPlayerNum = 0;
        boolean started;
        boolean finished;

        PveBattle(int battleId, int wager, int battleType, int mapId, int[] missionIds, long[] profileIds,
                  List<byte[]> structs, byte[] created) {
            this.battleId = battleId;
            this.wager = wager;
            this.battleType = battleType;
            this.mapId = mapId;
            this.missionIds = missionIds;
            this.profileIds = profileIds;
            this.structs = structs;
            this.created = created;
        }
    }

    private final ProfileStore profiles;
    private final ClanStore clans;
    private final AtomicInteger nextBattleId = new AtomicInteger(900_000);
    private final Map<Integer, Battle> battles = new HashMap<>();
    private final Map<Integer, Deque<Waiting>> queues = new HashMap<>();
    private final Map<Integer, PveBattle> pveBattles = new HashMap<>();

    public PvpBattleManager(ProfileStore profiles, ClanStore clans) {
        this.profiles = profiles;
        this.clans = clans;
    }

    /** CreateBattleRequest(1001) with a rated duel wager: pair with a waiting opponent or wait in the queue. */
    public synchronized void createRatedDuel(PvpSessionHandler handler, long profileId, String playerName, int wager,
                                             int mapId, int[] missionIds) {
        Deque<Waiting> queue = queues.computeIfAbsent(wager, k -> new ArrayDeque<>());
        Waiting opponent = null;
        while (!queue.isEmpty()) {
            Waiting candidate = queue.pollFirst();
            if (candidate.handler.isActive() && candidate.profileId != profileId) {
                opponent = candidate;
                break;
            }
        }
        if (opponent == null) {
            if (!profiles.exists(profileId)) {
                handler.sendToClient(Command.PVP_BATTLE_CREATION_FAILURE,
                        PvpPayloads.battleCreationFailure(0, profileId, PvpPayloads.CREATION_FAILURE_SERVER_ERROR), false);
                LOG.warning("PvP: rated duel queue rejected: profile " + profileId + " has no save file");
                return;
            }
            queue.addLast(new Waiting(handler, profileId, wager, mapId, missionIds.clone()));
            handler.attachWaiting(wager);
            LOG.info("PvP: <- CreateBattleRequest rated duel: profile=" + profileId + " (" + playerName + "), wager="
                    + wager + " (stake " + PvpPayloads.duelStake(wager) + " foozles, rating "
                    + PvpPayloads.duelRating(wager) + "), mapId=" + mapId + ", missionIds="
                    + Arrays.toString(missionIds) + " -> queued, waiting=" + queue.size());
            return;
        }
        int battleId = nextBattleId.incrementAndGet();
        long[] ids = {opponent.profileId, profileId};
        Battle battle = new Battle(battleId, wager, opponent.mapId, PvpPayloads.BATTLE_TYPE_WAGER_PVP_DUEL,
                opponent.missionIds, ids);
        battle.handlers[0] = opponent.handler;
        battle.handlers[1] = handler;
        battles.put(battleId, battle);
        opponent.handler.attachBattle(battle, 0);
        handler.attachBattle(battle, 1);
        int seed = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
        List<byte[]> structs = new ArrayList<>();
        for (int k = 0; k < 2; k++) {
            PlayerProfile profile = profiles.load(ids[k]);
            Clan clan = clans.findByProfile((int) ids[k]);
            structs.add(PvpPayloads.pvpProfileStructure(profile, clan, k, k)); // playerNum = teamNum = 0 / 1 (opponents)
        }
        byte[] created = PvpPayloads.battleCreated(battle.battleType, battleId, wager, battle.mapId,
                battle.missionIds, structs, seed);
        for (int k = 0; k < 2; k++) {
            battle.handlers[k].sendToClient(Command.PVP_BATTLE_CREATED, created, true);
        }
        LOG.info("PvP: rated duel matched battleId=" + battleId + ", wager=" + wager + ", mapId=" + battle.mapId
                + ", missionIds=" + Arrays.toString(battle.missionIds) + ", players=" + Arrays.toString(ids)
                + " (playerNum/teamNum 0 and 1), seed=" + seed + " -> BattleCreated (battleType=" + battle.battleType
                + ") to both");
    }

    /** CancelBattle(1004) or WidenSearch(1008): the client left the queue or is still waiting. */
    public synchronized void cancelWaiting(PvpSessionHandler handler, String reason) {
        boolean removed = false;
        for (Deque<Waiting> queue : queues.values()) {
            removed |= queue.removeIf(w -> w.handler == handler);
        }
        LOG.info("PvP: " + reason + " from profile=" + handler.profileIdOrDefault() + " -> " + (removed ? "removed from queue" : "not queued"));
    }

    /** ReadyForBattle(1023): StarPvptBattle(playerNum) to this player; when both are ready, PvpStartTurn turn 1. */
    public synchronized void onReady(PvpSessionHandler handler) {
        Battle battle = handler.battle();
        if (battle == null || battle.finished) {
            return;
        }
        int p = handler.playerNum();
        battle.ready[p] = true;
        handler.sendToClient(Command.PVP_START_BATTLE,
                PvpPayloads.starPvpBattle(battle.battleId, PvpPayloads.SESSION_KEY, p), false);
        LOG.info("PvP: battleId=" + battle.battleId + " player=" + p + " (profile " + battle.profileIds[p]
                + ") ReadyForBattle -> StarPvptBattle playerNum=" + p + ", ready=" + Arrays.toString(battle.ready));
        if (battle.ready[0] && battle.ready[1] && !battle.started) {
            battle.started = true;
            for (int k = 0; k < 2; k++) {
                battle.handlers[k].scheduleFirstTurn(battle.battleId, battle.nextPlayerNum, battle.turnNum);
            }
            LOG.info("PvP: battleId=" + battle.battleId + " both ready -> PvpStartTurn turn=" + battle.turnNum
                    + ", nextPlayerNum=" + battle.nextPlayerNum + " to both");
        }
    }

    /**
     * PVE_FRIEND (wager 12) with the invited friend online on WSS: store a pending invite and deliver CallToBattle
     * (2002) to the caller's PvP connection and to the friend's WSS session. BattleCreated is deferred until the
     * friend accepts with JoinToBattle(1002) on its PvP connection; false means the WSS push failed (single-session
     * local-simulation fallback).
     */
    public synchronized boolean createPveFriendInvite(PvpSessionHandler caller, long callerProfileId, long friendProfileId,
                                                      int battleType, int battleId, int wager, int mapId, int[] missionIds,
                                                      List<byte[]> structs, int seed) {
        byte[] created = PvpPayloads.battleCreated(battleType, battleId, wager, mapId, missionIds, structs, seed);
        byte[] call = PvpPayloads.callToBattle((int) callerProfileId, wager, battleId, mapId, missionIds, structs, PvpPayloads.PVE_CLIENT_PARAMS);
        if (!SessionHandler.pushToProfile(friendProfileId, Command.PVP_CALL_TO_BATTLE, call)) {
            return false;
        }
        PveBattle pve = new PveBattle(battleId, wager, battleType, mapId, missionIds.clone(),
                new long[]{callerProfileId, friendProfileId}, structs, created);
        pve.handlers[0] = caller;
        pveBattles.put(battleId, pve);
        caller.attachPveBattle(pve, 0);
        caller.sendToClient(Command.PVP_CALL_TO_BATTLE, call, false);
        LOG.info("PvP: PVE_FRIEND invite battleId=" + battleId + ", wager=" + wager + ", mapId=" + mapId
                + ", missionIds=" + Arrays.toString(missionIds) + ", caller=" + callerProfileId + ", friend="
                + friendProfileId + " -> CallToBattle to caller PvP + friend WSS, waiting JoinToBattle(1002)");
        return true;
    }

    /** JoinToBattle(1002) from the invited friend's PvP connection: attach player 1 and send BattleCreated to both. */
    public synchronized void joinPveBattle(PvpSessionHandler friendHandler, long profileId, int battleId) {
        PveBattle pve = pveBattles.get(battleId);
        if (pve == null || pve.finished || pve.handlers[1] != null || profileId != pve.profileIds[1]) {
            LOG.warning("PvP: JoinToBattle rejected: battleId=" + battleId + ", profileId=" + profileId
                    + " (known=" + (pve != null) + ", friendSlotTaken=" + (pve != null && pve.handlers[1] != null) + ")");
            friendHandler.sendToClient(Command.PVP_BATTLE_CREATION_FAILURE,
                    PvpPayloads.battleCreationFailure(battleId, profileId, PvpPayloads.CREATION_FAILURE_SERVER_ERROR), false);
            return;
        }
        pve.handlers[1] = friendHandler;
        friendHandler.attachPveBattle(pve, 1);
        friendHandler.profileId(profileId);
        PvpSessionHandler caller = pve.handlers[0];
        if (caller != null) {
            caller.sendToClient(Command.PVP_BATTLE_CREATED, pve.created, true);
        }
        friendHandler.sendToClient(Command.PVP_BATTLE_CREATED, pve.created, true);
        LOG.info("PvP: PVE_FRIEND battleId=" + battleId + " friend=" + profileId
                + " JoinToBattle -> BattleCreated sent to caller=" + pve.profileIds[0] + " (player 0) and friend="
                + profileId + " (player 1)");
    }

    /** RejectBattleOffer(1003) from the invited friend: caller receives BattleCreationFailure(REJECTED = 2). */
    public synchronized void rejectPveOffer(long friendProfileId, int battleId, boolean manual) {
        PveBattle pve = pveBattles.remove(battleId);
        if (pve == null) {
            LOG.info("PvP: RejectBattleOffer battleId=" + battleId + ", profileId=" + friendProfileId
                    + ", manual=" + manual + " -> no pending PVE invite");
            return;
        }
        PvpSessionHandler caller = pve.handlers[0];
        boolean toCaller = false;
        if (caller != null && pve.profileIds[1] == friendProfileId) {
            caller.detachPveBattle();
            caller.sendToClient(Command.PVP_BATTLE_CREATION_FAILURE,
                    PvpPayloads.battleCreationFailure(battleId, friendProfileId, 2), false);
            toCaller = true;
        }
        LOG.info("PvP: PVE_FRIEND battleId=" + battleId + " rejected by friend=" + friendProfileId + " (manual="
                + manual + ") -> BattleCreationFailure(REJECTED) to caller=" + toCaller);
    }

    /** CancelBattle(1004) while a PVE_FRIEND invite is still pending (no BattleCreated sent yet). */
    public synchronized void cancelPveInvite(PvpSessionHandler handler) {
        PveBattle pve = handler.pveBattle();
        if (pve != null && !pve.started) {
            pveBattles.remove(pve.battleId);
            handler.detachPveBattle();
            LOG.info("PvP: PVE_FRIEND invite battleId=" + pve.battleId + " cancelled by caller profile="
                    + pve.profileIds[0] + " before JoinToBattle");
        }
    }

    /** ReadyForBattle(1023) for an online PVE_FRIEND battle: StarPvptBattle(playerNum); both ready -> turn 1 to both. */
    public synchronized void onPveReady(PvpSessionHandler handler) {
        PveBattle pve = handler.pveBattle();
        if (pve == null || pve.finished) {
            return;
        }
        int p = handler.pvePlayerNum();
        if (p < 0 || p > 1) {
            return;
        }
        pve.ready[p] = true;
        handler.sendToClient(Command.PVP_START_BATTLE,
                PvpPayloads.starPvpBattle(pve.battleId, PvpPayloads.SESSION_KEY, p), false);
        LOG.info("PvP: PVE_FRIEND battleId=" + pve.battleId + " player=" + p + " (profile " + pve.profileIds[p]
                + ") ReadyForBattle -> StarPvptBattle playerNum=" + p + ", ready=" + Arrays.toString(pve.ready));
        if (pve.ready[0] && pve.ready[1] && !pve.started) {
            pve.started = true;
            for (int k = 0; k < 2; k++) {
                PvpSessionHandler h = pve.handlers[k];
                if (h != null) {
                    h.schedulePveFirstTurn(pve.battleId, pve.nextPlayerNum, pve.turnNum);
                }
            }
            LOG.info("PvP: PVE_FRIEND battleId=" + pve.battleId + " both ready -> PvpStartTurn turn=1, nextPlayerNum="
                    + pve.nextPlayerNum + " to caller + friend");
        }
    }

    /** PvpActionEx(1007) in online PVE_FRIEND: relayed unchanged (signed) to the other player. */
    public synchronized void relayPveAction(PvpSessionHandler sender, int commandId, byte[] payload) {
        PveBattle pve = sender.pveBattle();
        if (pve == null || pve.finished || !pve.started) {
            return;
        }
        int p = sender.pvePlayerNum();
        PvpSessionHandler other = pve.handlers[1 - p];
        if (other != null) {
            other.sendToClient(commandId, payload, true);
        }
        LOG.info("PvP: PVE_FRIEND battleId=" + pve.battleId + " turn=" + pve.turnNum + " <- " + Command.name(commandId)
                + " (" + commandId + ") from player=" + p + ", payload=" + payload.length + " bytes -> relayed to player="
                + (1 - p));
    }

    /** Online PVE_FRIEND PvpEndTurn(1014)/PvpEndTurnResponse(1017): relayed to the other player, detects win/loss
     *  from participantsHealthInPercent ([player 0 squad, player 1 squad, enemies...]), and sends PvpStartTurn(turn+1,
     *  nextPlayerNum) to both players. The last turn result (PvpEndBattle + awards) is handled by the sender. */
    public synchronized void onPveEndTurn(PvpSessionHandler sender, byte[] payload, boolean withPlayerNum) {
        PveBattle pve = sender.pveBattle();
        if (pve == null || pve.finished) {
            return;
        }
        int p = sender.pvePlayerNum();
        PvpSessionHandler other = pve.handlers[1 - p];
        if (withPlayerNum && other != null) {
            other.sendToClient(Command.PVP_END_TURN, payload, true);
        }
        PvpPayloads.EndTurnSummary summary;
        try {
            summary = PvpPayloads.parseEndTurn(payload, withPlayerNum);
        } catch (RuntimeException e) {
            LOG.warning("PvP: PVE_FRIEND battleId=" + pve.battleId + " cannot parse EndTurn: " + e);
            return;
        }
        int[] health = summary.health();
        int players = Math.min(2, health.length);
        int alivePlayers = 0;
        int aliveEnemies = 0;
        for (int i = 0; i < health.length; i++) {
            if (health[i] > 0) {
                if (i < players) {
                    alivePlayers++;
                } else {
                    aliveEnemies++;
                }
            }
        }
        boolean hasEnemies = players < health.length;
        boolean active = pve.nextPlayerNum == p;
        LOG.info("PvP: PVE_FRIEND battleId=" + pve.battleId + " turn=" + pve.turnNum + " <- " + Command.name(
                withPlayerNum ? Command.PVP_END_TURN : Command.PVP_END_TURN_RESPONSE) + " from player=" + p
                + " (active=" + pve.nextPlayerNum + "), commandNum=" + summary.commandNum() + ", forced="
                + summary.forced() + ", health=" + Arrays.toString(health) + ", playerSquads=" + players
                + (alivePlayers == 0 ? " -> loss" : (hasEnemies && aliveEnemies == 0 ? " -> win" : " -> next turn")));
        if (withPlayerNum && !active) {
            LOG.info("PvP: PVE_FRIEND battleId=" + pve.battleId + " EndTurn from player=" + p
                    + " ignored: active player is " + pve.nextPlayerNum);
            return;
        }
        if (alivePlayers == 0) {
            sender.finishPveBattle(pve, false, summary.turnNum(), "all player squads are at 0%");
            return;
        }
        if (hasEnemies && aliveEnemies == 0) {
            sender.finishPveBattle(pve, true, summary.turnNum(), "all enemy squads are at 0%");
            return;
        }
        if (!withPlayerNum) {
            return;
        }
        pve.turnNum = Math.max(pve.turnNum, summary.turnNum()) + 1;
        pve.nextPlayerNum = 1 - p;
        for (int k = 0; k < 2; k++) {
            PvpSessionHandler h = pve.handlers[k];
            if (h != null) {
                h.sendToClient(Command.PVP_START_TURN,
                        PvpPayloads.pvpStartTurn(pve.battleId, pve.nextPlayerNum, pve.turnNum, 0, new int[0]), true);
            }
        }
        LOG.info("PvP: PVE_FRIEND battleId=" + pve.battleId + " -> PvpStartTurn turn=" + pve.turnNum
                + ", nextPlayerNum=" + pve.nextPlayerNum + " to both (caller + friend)");
    }

    /** Removes an active/finished online PVE battle from the map (called by finishPveBattle). */
    public synchronized void removePveBattle(int battleId) {
        pveBattles.remove(battleId);
    }

    /** PvpActionEx(1007) from a player: relayed unchanged (same playerNum/commandNum) to the opponent. */
    public synchronized void relayAction(Battle battle, int senderPlayerNum, int commandId, byte[] payload) {
        if (battle == null || battle.finished) {
            return;
        }
        PvpSessionHandler other = battle.handlers[battle.other(senderPlayerNum)];
        if (other != null) {
            other.sendToClient(commandId, payload, true);
        }
        LOG.info("PvP: battleId=" + battle.battleId + " turn=" + battle.turnNum + " <- " + Command.name(commandId)
                + " (" + commandId + ") from player=" + senderPlayerNum + ", payload=" + payload.length
                + " bytes -> relayed to player=" + battle.other(senderPlayerNum));
    }

    /**
     * PvpEndTurn(1014) / PvpEndTurnResponse(1017): relayed to the opponent; the health percentages decide whether the
     * duel is over (one participant at 0% -> PvpEndBattle to both), otherwise the next PvpStartTurn (turn+1,
     * nextPlayerNum alternates) goes to both players.
     */
    public synchronized void onEndTurn(PvpSessionHandler handler, byte[] payload, boolean withPlayerNum) {
        Battle battle = handler.battle();
        if (battle == null || battle.finished) {
            return;
        }
        int p = handler.playerNum();
        int otherNum = battle.other(p);
        if (withPlayerNum) {
            PvpSessionHandler other = battle.handlers[otherNum];
            if (other != null) {
                other.sendToClient(Command.PVP_END_TURN, payload, true);
            }
        }
        PvpPayloads.EndTurnSummary summary;
        try {
            summary = PvpPayloads.parseEndTurn(payload, withPlayerNum);
        } catch (RuntimeException e) {
            LOG.warning("PvP: battleId=" + battle.battleId + " cannot parse EndTurn from player=" + p + ": " + e);
            return;
        }
        int[] health = summary.health();
        int winner = winnerFromHealth(health);
        LOG.info("PvP: battleId=" + battle.battleId + " turn=" + battle.turnNum + " <- " + Command.name(
                withPlayerNum ? Command.PVP_END_TURN : Command.PVP_END_TURN_RESPONSE) + " from player=" + p
                + ", commandNum=" + summary.commandNum() + ", forced=" + summary.forced() + ", health="
                + Arrays.toString(health) + ", battleState=" + summary.battleState()
                + (winner != -1 ? " -> winner=" + winner : " -> next turn"));
        if (winner != -1) {
            finish(battle, winner);
            return;
        }
        if (withPlayerNum && summary.turnNum() == battle.turnNum) {
            battle.turnNum++;
            battle.nextPlayerNum = otherNum;
            for (int k = 0; k < 2; k++) {
                PvpSessionHandler h = battle.handlers[k];
                if (h != null) {
                    h.sendToClient(Command.PVP_START_TURN,
                            PvpPayloads.pvpStartTurn(battle.battleId, battle.nextPlayerNum, battle.turnNum, 0, new int[0]),
                            true);
                }
            }
            LOG.info("PvP: battleId=" + battle.battleId + " -> PvpStartTurn turn=" + battle.turnNum
                    + ", nextPlayerNum=" + battle.nextPlayerNum + " to both");
        }
    }

    /** Winner playerNum (0/1) when a participant health percentage dropped to 0, -2 for a double KO (draw), else -1. */
    static int winnerFromHealth(int[] health) {
        if (health == null || health.length < 2) {
            return -1;
        }
        boolean zero0 = health[0] <= 0;
        boolean zero1 = health[1] <= 0;
        if (zero0 && zero1) {
            return -2;
        }
        if (zero0) {
            return 1;
        }
        if (zero1) {
            return 0;
        }
        return -1;
    }

    /** PvpDropPlayer(1006): surrender/desync/cheater -> the opponent wins by walkover. */
    public synchronized void onDrop(PvpSessionHandler handler, int type) {
        Battle battle = handler.battle();
        if (battle == null || battle.finished) {
            return;
        }
        int p = handler.playerNum();
        LOG.info("PvP: battleId=" + battle.battleId + " player=" + p + " dropped (type=" + type
                + ") -> opponent player=" + battle.other(p) + " wins");
        finish(battle, battle.other(p));
    }

    /** Connection closed: leave the queue; an unfinished duel is awarded to the opponent. */
    public synchronized void onDisconnect(PvpSessionHandler handler) {
        cancelWaiting(handler, "disconnect");
        Battle battle = handler.battle();
        if (battle != null && !battle.finished) {
            int p = handler.playerNum();
            battle.handlers[p] = null;
            LOG.info("PvP: battleId=" + battle.battleId + " player=" + p + " disconnected -> opponent wins");
            finish(battle, battle.other(p));
        }
        PveBattle pve = handler.pveBattle();
        if (pve != null && !pve.finished) {
            int p = handler.pvePlayerNum();
            pve.handlers[p] = null;
            if (!pve.started && p == 0) {
                pveBattles.remove(pve.battleId);
                LOG.info("PvP: PVE_FRIEND invite battleId=" + pve.battleId + " dropped: caller disconnected before JoinToBattle");
            } else {
                LOG.info("PvP: PVE_FRIEND battleId=" + pve.battleId + " player=" + p
                        + " disconnected -> battle ends as NOT_WINNER for both");
                PvpSessionHandler other = pve.handlers[1 - p];
                if (other != null) {
                    other.finishPveBattle(pve, false, pve.turnNum, "player " + p + " disconnected");
                } else {
                    pve.finished = true;
                    pveBattles.remove(pve.battleId);
                }
            }
        }
    }

    /** Ends the duel: updates rating (league is derived from rating on save), credits the foozle prize, saves both. */
    private void finish(Battle battle, int winner) {
        if (battle.finished) {
            return;
        }
        battle.finished = true;
        battles.remove(battle.battleId);
        boolean draw = winner == -2;
        int rating = PvpPayloads.duelRating(battle.wager);
        int stake = PvpPayloads.duelStake(battle.wager);
        for (int p = 0; p < 2; p++) {
            boolean win = winner == p;
            int ratingPoints = draw ? 0 : (win ? rating : -rating);
            List<StubPayloads.Award> awards = new ArrayList<>();
            if (win) {
                awards.add(new StubPayloads.Award(StubPayloads.AWARD_MONEY, stake, 0));
            }
            int battleResult = draw ? PvpPayloads.RESULT_DRAW_GAME
                    : (win ? PvpPayloads.RESULT_WINNER : PvpPayloads.RESULT_NOT_WINNER);
            long profileId = battle.profileIds[p];
            boolean saved = profiles.update(profileId, profile -> {
                profile.rating = Math.max(0, profile.rating + ratingPoints);
                profile.battlesPlayed++;
                if (draw) {
                    profile.battlesDraw++;
                }
                if (win) {
                    profile.battlesWon++;
                    profile.wagersEarned += stake;
                    profile.money += stake;
                }
            });
            PlayerProfile updated = profiles.load(profileId);
            int place = profiles.placeOf(profileId, updated.rating);
            LOG.info("PvP: battleId=" + battle.battleId + " finish player=" + p + " profile=" + profileId
                    + ", battleResult=" + battleResult + ", ratingPoints=" + ratingPoints + ", award="
                    + (win ? stake + " foozles" : "none") + ", rating=" + updated.rating + ", league=" + updated.league
                    + ", place=" + place + ", money=" + updated.money + ", battlesPlayed=" + updated.battlesPlayed
                    + ", saved=" + saved);
            PvpSessionHandler h = battle.handlers[p];
            if (h != null) {
                h.sendToClient(Command.PVP_END_BATTLE, PvpPayloads.pvpEndBattle(battle.battleId, battle.turnNum, 0,
                        battleResult, ratingPoints, 0, awards, true), true);
            }
        }
        LOG.info("PvP: battleId=" + battle.battleId + " -> PvpEndBattle (1021) sent to both players (winner="
                + winner + ")");
    }
}
