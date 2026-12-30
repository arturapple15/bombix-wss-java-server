package ru.wormix.bombix.server.pvp;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.concurrent.ScheduledFuture;
import io.netty.channel.SimpleChannelInboundHandler;
import ru.wormix.bombix.server.SessionHandler;
import ru.wormix.bombix.server.protocol.ByteReader;
import ru.wormix.bombix.server.protocol.Command;
import ru.wormix.bombix.server.protocol.FrameCodec;
import ru.wormix.bombix.server.protocol.IncomingCommand;
import ru.wormix.bombix.server.protocol.PvpPayloads;
import ru.wormix.bombix.server.protocol.StubPayloads;
import ru.wormix.bombix.server.store.Clan;
import ru.wormix.bombix.server.store.ClanStore;
import ru.wormix.bombix.server.store.CoopBosses;
import ru.wormix.bombix.server.store.PlayerProfile;
import ru.wormix.bombix.server.store.ProfileStore;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * One PvP (battle) TCP connection.
 * <ul>
 *   <li>Local PvE ("super-boss"/heroic) wagers 14 PVE_PARTNER / 12 PVE_FRIEND: CreateBattleRequest(1001) ->
 *       (CallToBattle 2002) -> signed BattleCreated(2006); ReadyForBattle(1023) -> StarPvptBattle(2001) and, after the
 *       client has loaded the battle scene, signed PvpStartTurn(1019) for turn 1. Turn commands of the local
 *       simulation are only logged.</li>
 *   <li>Rated duels (wagers 1/2/3 = 15/50/300 foozles, battleType 4 WAGER_PVP_DUEL): matchmaking through
 *       {@link PvpBattleManager}, relayed PvpActionEx/PvpEndTurn, server-driven PvpStartTurn/PvpEndBattle(1021).</li>
 * </ul>
 */
public final class PvpSessionHandler extends SimpleChannelInboundHandler<IncomingCommand> {
    private static final Logger LOG = Logger.getLogger(PvpSessionHandler.class.getName());
    /** PvP battle ids start above the main server's StartBattle ids so the two ranges never collide in logs. */
    private static final AtomicInteger NEXT_BATTLE_ID = new AtomicInteger(900_000);
    /** The client ignores PvpStartTurn until the battle scene (gameMaster) exists, so turn 1 is sent with a delay. */
    private static final long FIRST_TURN_DELAY_MS = Long.getLong("wormix.pvp.firstTurnDelayMs", 2000L);

    private final String secretKey;
    private final ProfileStore profiles;
    private final ClanStore clans;
    private final PvpBattleManager manager;
    private ChannelHandlerContext ctx;
    private int battleId;
    private int wager;
    private int mapId;
    private int[] missionIds = new int[0];
    private long[] playerIds = new long[0];
    /** Online PvE (wagers 14/12): number of player squads at the start of participantsHealthInPercent (1 or 2). */
    private int pvePlayerCount = 1;
    private int pveTurnNum = 1;
    private boolean pveFinished;
    private ScheduledFuture<?> pendingStartTurn;
    /** Non-null for a rated duel (managed by PvpBattleManager); null for local PvE battles and idle connections. */
    private PvpBattleManager.Battle duel;
    private int duelPlayerNum = -1;
    /** Non-null for an online PVE_FRIEND battle with a friend connected on WSS (two PvP sessions). */
    private PvpBattleManager.PveBattle pveBattle;
    private int pvePlayerNum = -1;
    private long lastProfileId;

    public PvpSessionHandler(String secretKey, ProfileStore profiles, ClanStore clans, PvpBattleManager manager) {
        this.secretKey = secretKey;
        this.profiles = profiles;
        this.clans = clans;
        this.manager = manager;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        this.ctx = ctx;
        LOG.info("PvP: connection opened from " + ctx.channel().remoteAddress());
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        if (pendingStartTurn != null) {
            pendingStartTurn.cancel(false);
            pendingStartTurn = null;
        }
        manager.onDisconnect(this);
        LOG.info("PvP: connection closed from " + ctx.channel().remoteAddress() + ", battleId=" + battleId);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, IncomingCommand cmd) {
        this.ctx = ctx;
        switch (cmd.id()) {
            case Command.PING -> {
                // keep-alive every 5 s, no response expected
            }
            case Command.PVP_CREATE_BATTLE_REQUEST -> handleCreateBattle(ctx, cmd);
            case Command.PVP_READY_FOR_BATTLE -> handleReadyForBattle(ctx, cmd);
            case Command.PVP_WIDEN_SEARCH -> LOG.info("PvP: <- WidenSearch (1008) profile=" + lastProfileId
                    + ", wager=" + wager + " (already queued, no-op)");
            case Command.PVP_JOIN_TO_BATTLE -> handleJoinToBattle(ctx, cmd);
            case Command.PVP_REJECT_BATTLE_OFFER -> handleRejectBattleOffer(ctx, cmd);
            case Command.PVP_CANCEL_BATTLE -> {
                if (duel == null) {
                    if (pveBattle != null && !pveBattle.started) {
                        manager.cancelPveInvite(this);
                    } else {
                        manager.cancelWaiting(this, "CancelBattle(1004)");
                    }
                } else {
                    LOG.info("PvP: <- CancelBattle(1004) during rated battleId=" + duel.battleId + " (ignored)");
                }
            }
            case Command.PVP_ACTION_EX -> handleDuelAction(cmd);
            case Command.PVP_END_TURN -> handleDuelEndTurn(cmd, true);
            case Command.PVP_END_TURN_RESPONSE -> handleDuelEndTurn(cmd, false);
            case Command.PVP_DROP_PLAYER -> handleDuelDrop(cmd);
            default -> LOG.info("PvP: unhandled command " + cmd.id() + " (" + Command.name(cmd.id()) + "), len="
                    + cmd.payload().length
                    + ", signature=" + (cmd.signed() ? (cmd.signatureValid() ? "OK" : "FAILED") : "unsigned"));
        }
    }

    /**
     * CreateBattleRequest (1001): uint profileId, UTF profileSocialId, byte socialNetworkId, UTF authKey,
     * UTF playerName, short mainServerId, uint mapId, short wager, short[] missionIds, uint[] playerIds,
     * byte[] teamIds, UTF clientParams(JSON), byte friendSocialNetId (+ signature).
     */
    private void handleCreateBattle(ChannelHandlerContext ctx, IncomingCommand cmd) {
        byte[] payload = cmd.payload();
        ByteReader in = new ByteReader(payload);
        long profileId = in.u32();
        String socialId = in.utf();
        int socialNetworkId = in.u8();
        String authKey = in.utf();
        String playerName = in.utf();
        int mainServerId = in.u16();
        long mapIdLong = in.u32();
        int wagerId = (short) in.u16();
        int[] missions = shortArray(in);
        long[] players = uintArray(in);
        int[] teams = byteArray(in);
        String clientParams = in.utf();
        int friendSocialNetId = in.u8();
        LOG.info("PvP: <- CreateBattleRequest: profileId=" + profileId + ", socialId=" + socialId
                + ", socialNetworkId=" + socialNetworkId + ", authKeyLen=" + authKey.length()
                + ", playerName=" + playerName + ", mainServerId=" + mainServerId + ", mapId=" + mapIdLong
                + ", wager=" + wagerId + ", missionIds=" + Arrays.toString(missions)
                + ", playerIds=" + Arrays.toString(players) + ", teamIds=" + Arrays.toString(teams)
                + ", clientParams=" + clientParams + ", friendSocialNetId=" + friendSocialNetId
                + ", signature=" + (cmd.signatureValid() ? "OK" : "FAILED"));
        if (!cmd.signatureValid()) {
            LOG.warning("PvP: CreateBattleRequest signature FAILED for profileId=" + profileId + " -> closing");
            ctx.close();
            return;
        }
        int battleType = PvpPayloads.battleTypeForWager(wagerId);
        if (battleType == 0) {
            LOG.warning("PvP: unsupported wager=" + wagerId + " (PVE_PARTNER 14 / PVE_FRIEND 12 / duel 1..3) -> BattleCreationFailure");
            send(ctx, Command.PVP_BATTLE_CREATION_FAILURE,
                    PvpPayloads.battleCreationFailure(0, profileId, PvpPayloads.CREATION_FAILURE_SERVER_ERROR), false);
            return;
        }
        this.lastProfileId = profileId;
        this.wager = wagerId;
        if (battleType == PvpPayloads.BATTLE_TYPE_WAGER_PVP_DUEL) {
            manager.createRatedDuel(this, profileId, playerName, wagerId, (int) mapIdLong, missions);
            return;
        }
        long[] ids = players.length > 0 ? players : new long[]{profileId};
        List<byte[]> structs = new ArrayList<>();
        for (int i = 0; i < ids.length; i++) {
            PlayerProfile profile = profiles.load(ids[i]);
            if (profile == null) {
                LOG.warning("PvP: player profile " + ids[i] + " not found -> BattleCreationFailure");
                send(ctx, Command.PVP_BATTLE_CREATION_FAILURE,
                        PvpPayloads.battleCreationFailure(0, profileId, PvpPayloads.CREATION_FAILURE_SERVER_ERROR), false);
                return;
            }
            Clan clan = clans.findByProfile((int) ids[i]);
            int teamNum = i < teams.length ? teams[i] : 0;
            structs.add(PvpPayloads.pvpProfileStructure(profile, clan, i, teamNum));
        }
        int newBattleId = NEXT_BATTLE_ID.incrementAndGet();
        int seed = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
        if (battleType == PvpPayloads.BATTLE_TYPE_PVE_FRIEND && ids.length >= 2 && ids[1] != profileId
                && SessionHandler.isProfileOnline(ids[1])) {
            // LAN friend is online on WSS: CallToBattle goes to caller PvP + friend WSS; BattleCreated waits for
            // the friend's JoinToBattle(1002) on its own PvP connection (two-player turn cycle).
            if (manager.createPveFriendInvite(this, profileId, ids[1], battleType, newBattleId, wagerId,
                    (int) mapIdLong, missions, structs, seed)) {
                LOG.info("PvP: CreateBattleRequest PVE_FRIEND -> battleId=" + newBattleId + ", caller=" + profileId
                        + ", friend=" + ids[1] + " (online WSS), waiting JoinToBattle(1002)");
                return;
            }
            LOG.warning("PvP: PVE_FRIEND friend=" + ids[1] + " online but CallToBattle WSS push failed -> local-sim fallback");
        }
        this.pveBattle = null;
        this.pvePlayerNum = -1;
        this.battleId = newBattleId;
        this.mapId = (int) mapIdLong;
        this.missionIds = missions;
        this.playerIds = ids;
        this.pvePlayerCount = Math.max(1, ids.length);
        this.pveTurnNum = 1;
        this.pveFinished = false;
        if (battleType == PvpPayloads.BATTLE_TYPE_PVE_FRIEND) {
            // PVE_FRIEND ("Выбрать друга"): the client shows "Ожидание ответа от: <friend>" and waits for CallToBattle(2002);
            // its handler registers the BattleCreated listener, so CallToBattle is followed by BattleCreated right away.
            byte[] call = PvpPayloads.callToBattle((int) profileId, wagerId, newBattleId, (int) mapIdLong, missions,
                    structs, PvpPayloads.PVE_CLIENT_PARAMS);
            send(ctx, Command.PVP_CALL_TO_BATTLE, call, false);
        }
        byte[] body = PvpPayloads.battleCreated(battleType, newBattleId, wagerId, (int) mapIdLong, missions, structs, seed);
        send(ctx, Command.PVP_BATTLE_CREATED, body, true);
        LOG.info("PvP: CreateBattleRequest -> battleId=" + newBattleId + ", battleType=" + battleType
                + ", mapId=" + mapIdLong + ", missionIds=" + Arrays.toString(missions)
                + ", playerStructs=" + structs.size() + " (" + Arrays.toString(ids) + "), seed=" + seed
                + ", profile " + profileId + " saved=unchanged");
    }

    /** JoinToBattle (1002, signed): PvpLogin fields (profileId, socialId, socialNetworkId, authKey, playerName,
     *  mainServerId) + uint battleId. The invited friend joins its PVP connection to the pending PVE_FRIEND invite. */
    private void handleJoinToBattle(ChannelHandlerContext ctx, IncomingCommand cmd) {
        ByteReader in = new ByteReader(cmd.payload());
        long profileId = in.u32();
        String socialId = in.utf();
        int socialNetworkId = in.u8();
        String authKey = in.utf();
        String playerName = in.utf();
        int mainServerId = in.u16();
        long battleId = in.u32();
        LOG.info("PvP: <- JoinToBattle (1002): profileId=" + profileId + ", socialId=" + socialId
                + ", socialNetworkId=" + socialNetworkId + ", authKeyLen=" + authKey.length() + ", playerName="
                + playerName + ", mainServerId=" + mainServerId + ", battleId=" + battleId + ", signature="
                + (cmd.signatureValid() ? "OK" : "FAILED"));
        if (!cmd.signatureValid()) {
            LOG.warning("PvP: JoinToBattle signature FAILED for profileId=" + profileId + " -> closing");
            ctx.close();
            return;
        }
        if (battleId > Integer.MAX_VALUE) {
            send(ctx, Command.PVP_BATTLE_CREATION_FAILURE,
                    PvpPayloads.battleCreationFailure(0, profileId, PvpPayloads.CREATION_FAILURE_SERVER_ERROR), false);
            return;
        }
        manager.joinPveBattle(this, profileId, (int) battleId);
    }

    /** RejectBattleOffer (1003, signed): PvpLogin fields + uint battleId + bool manual; notifies the caller. */
    private void handleRejectBattleOffer(ChannelHandlerContext ctx, IncomingCommand cmd) {
        ByteReader in = new ByteReader(cmd.payload());
        long profileId = in.u32();
        String socialId = in.utf();
        int socialNetworkId = in.u8();
        String authKey = in.utf();
        String playerName = in.utf();
        int mainServerId = in.u16();
        long battleId = in.u32();
        boolean manual = in.u8() != 0;
        LOG.info("PvP: <- RejectBattleOffer (1003): profileId=" + profileId + ", socialId=" + socialId
                + ", socialNetworkId=" + socialNetworkId + ", authKeyLen=" + authKey.length() + ", playerName="
                + playerName + ", mainServerId=" + mainServerId + ", battleId=" + battleId + ", manual=" + manual
                + ", signature=" + (cmd.signatureValid() ? "OK" : "FAILED"));
        if (!cmd.signatureValid()) {
            LOG.warning("PvP: RejectBattleOffer signature FAILED for profileId=" + profileId + " -> closing");
            ctx.close();
            return;
        }
        if (battleId <= Integer.MAX_VALUE) {
            manager.rejectPveOffer(profileId, (int) battleId, manual);
        }
    }

    /** ReadyForBattle (1023): uint battleId -> StarPvptBattle (2001) and then PvpStartTurn (1019) for turn 1. */
    private void handleReadyForBattle(ChannelHandlerContext ctx, IncomingCommand cmd) {
        long requestedBattleId = new ByteReader(cmd.payload()).u32();
        LOG.info("PvP: <- ReadyForBattle: battleId=" + requestedBattleId + ", signature="
                + (cmd.signatureValid() ? "OK" : "FAILED"));
        if (!cmd.signatureValid()) {
            send(ctx, Command.PVP_BATTLE_CREATION_FAILURE,
                    PvpPayloads.battleCreationFailure((int) requestedBattleId, 0, PvpPayloads.CREATION_FAILURE_SERVER_ERROR), false);
            return;
        }
        if (duel != null) {
            if (requestedBattleId != duel.battleId) {
                LOG.warning("PvP: ReadyForBattle rejected (known duel battleId=" + duel.battleId + ") -> BattleCreationFailure");
                send(ctx, Command.PVP_BATTLE_CREATION_FAILURE,
                        PvpPayloads.battleCreationFailure((int) requestedBattleId, 0, PvpPayloads.CREATION_FAILURE_SERVER_ERROR), false);
                return;
            }
            manager.onReady(this);
            return;
        }
        if (pveBattle != null) {
            if (requestedBattleId != pveBattle.battleId) {
                LOG.warning("PvP: ReadyForBattle rejected (known PVE battleId=" + pveBattle.battleId + ") -> BattleCreationFailure");
                send(ctx, Command.PVP_BATTLE_CREATION_FAILURE,
                        PvpPayloads.battleCreationFailure((int) requestedBattleId, pvePlayerNum, PvpPayloads.CREATION_FAILURE_SERVER_ERROR), false);
                return;
            }
            manager.onPveReady(this);
            return;
        }
        if (requestedBattleId != battleId) {
            LOG.warning("PvP: ReadyForBattle rejected (signature=" + (cmd.signatureValid() ? "OK" : "FAILED")
                    + ", known battleId=" + battleId + ") -> BattleCreationFailure");
            send(ctx, Command.PVP_BATTLE_CREATION_FAILURE,
                    PvpPayloads.battleCreationFailure((int) requestedBattleId, 0, PvpPayloads.CREATION_FAILURE_SERVER_ERROR), false);
            return;
        }
        send(ctx, Command.PVP_START_BATTLE, PvpPayloads.starPvpBattle(battleId, PvpPayloads.SESSION_KEY, 0), false);
        pendingStartTurn = ctx.executor().schedule(() -> {
            byte[] turn = PvpPayloads.pvpStartTurn(battleId, 0, 1, 0, new int[0]);
            send(ctx, Command.PVP_START_TURN, turn, true);
            LOG.info("PvP: battleId=" + battleId + ", wager=" + wager + ", mapId=" + mapId + ", missionIds="
                    + Arrays.toString(missionIds) + ", playerIds=" + Arrays.toString(playerIds)
                    + " -> PvpStartTurn turn=1, nextPlayerNum=0, commandNum=0");
        }, FIRST_TURN_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    private void handleDuelAction(IncomingCommand cmd) {
        if (duel == null) {
            if (pveBattle != null && pveBattle.started && !pveBattle.finished) {
                LOG.info("PvP: PVE_FRIEND battleId=" + pveBattle.battleId + " player=" + pvePlayerNum + " <- "
                        + Command.name(cmd.id()) + " (" + cmd.id() + "), payload=" + cmd.payload().length
                        + " bytes, signature=" + (cmd.signatureValid() ? "OK" : "FAILED"));
                if (!cmd.signatureValid()) {
                    channelRead0Close();
                    return;
                }
                manager.relayPveAction(this, cmd.id(), cmd.payload());
                return;
            }
            LOG.info("PvP: battleId=" + battleId + " <- " + Command.name(cmd.id()) + " (" + cmd.id() + "), payloadLen="
                    + cmd.payload().length + " (local PvE simulation: no server-side turn logic)");
            return;
        }
        LOG.info("PvP: battleId=" + duel.battleId + " player=" + duelPlayerNum + " <- PvpActionEx (1007), payload="
                + cmd.payload().length + " bytes, signature=" + (cmd.signatureValid() ? "OK" : "FAILED"));
        if (!cmd.signatureValid()) {
            channelRead0Close();
            return;
        }
        manager.relayAction(duel, duelPlayerNum, cmd.id(), cmd.payload());
    }

    private void handleDuelEndTurn(IncomingCommand cmd, boolean withPlayerNum) {
        if (duel == null) {
            if (pveBattle != null) {
                LOG.info("PvP: PVE_FRIEND battleId=" + pveBattle.battleId + " player=" + pvePlayerNum + " <- "
                        + Command.name(cmd.id()) + " (" + cmd.id() + "), payload=" + cmd.payload().length
                        + " bytes, signature=" + (cmd.signatureValid() ? "OK" : "FAILED"));
                if (!cmd.signatureValid()) {
                    channelRead0Close();
                    return;
                }
                manager.onPveEndTurn(this, cmd.payload(), withPlayerNum);
                return;
            }
            handlePveEndTurn(cmd, withPlayerNum);
            return;
        }
        LOG.info("PvP: battleId=" + duel.battleId + " player=" + duelPlayerNum + " <- " + Command.name(cmd.id()) + " ("
                + cmd.id() + "), payload=" + cmd.payload().length + " bytes, signature="
                + (cmd.signatureValid() ? "OK" : "FAILED"));
        if (!cmd.signatureValid()) {
            channelRead0Close();
            return;
        }
        manager.onEndTurn(this, cmd.payload(), withPlayerNum);
    }

    /** Super-boss (heroic) victory rewards per difficulty card 0..3 (client {@code §_-31p§}: EASY/MEDIUM/HARD/INSANE). */
    private static final int[] HEROIC_MONEY = {100, 130, 160, 200};
    private static final int[] HEROIC_EXP = {50, 65, 80, 100};
    private static final int[] HEROIC_BADGE = {2, 3, 4, 5};         // reagent BADGE (id 50)
    private static final int[] HEROIC_SHOTS = {2, 2, 3, 4};         // BANDAGE (72) and ANTITOXIN (80) uses
    private static final int[] HEROIC_HAT = {1111, 1112, 1113, 1139}; // BLUE_YETI / WHITE_YETI / BLACK_YETI / ROBOCHIKEN
    private static final int WEAPON_BANDAGE = 72;
    private static final int WEAPON_ANTITOXIN = 80;
    private static final int REAGENT_BADGE = 50;
    private static final int PVE_BOSS_MONEY = 90;
    private static final int PVE_BOSS_EXP = 50;
    private static final int PVE_BOSS_BADGE = 1;

    /**
     * Online PvE turn cycle (super-boss / boss with friend or random partner, wagers 14/12): the client runs the
     * battle in lockstep and sends PvpEndTurn(1014) at the end of every turn with participantsHealthInPercent
     * [player squads.., enemy squads..]. While both sides are alive the server answers PvpStartTurn(turn+1); when the
     * enemy squads are all at 0% (win) or all player squads are at 0% (loss) it ends the battle with PvpEndBattle(1021)
     * and credits the victory award to the profile (super-boss rewards by today's difficulty card, boss rewards 90/50/1).
     */
    private void handlePveEndTurn(IncomingCommand cmd, boolean withPlayerNum) {
        LOG.info("PvP: battleId=" + battleId + ", wager=" + wager + " <- " + Command.name(cmd.id()) + " (" + cmd.id()
                + "), payload=" + cmd.payload().length + " bytes, signature=" + (cmd.signatureValid() ? "OK" : "FAILED"));
        if (!cmd.signatureValid()) {
            channelRead0Close();
            return;
        }
        if (pveFinished) {
            LOG.info("PvP: battleId=" + battleId + " PvE battle already finished, EndTurn ignored");
            return;
        }
        PvpPayloads.EndTurnSummary summary;
        try {
            summary = PvpPayloads.parseEndTurn(cmd.payload(), withPlayerNum);
        } catch (RuntimeException e) {
            LOG.warning("PvP: battleId=" + battleId + " cannot parse PvE EndTurn: " + e);
            return;
        }
        int[] health = summary.health();
        LOG.info("PvP: battleId=" + battleId + " <- PvE " + Command.name(cmd.id()) + ": turnNum=" + summary.turnNum()
                + ", commandNum=" + summary.commandNum() + ", playerNum=" + summary.playerNum() + ", forced="
                + summary.forced() + ", battleState=" + summary.battleState() + ", health=" + Arrays.toString(health)
                + ", playerSquads=" + pvePlayerCount);
        if (!withPlayerNum) {
            return; // PvpEndTurnResponse (AI/partner turn) does not advance the server turn counter
        }
        int players = Math.min(pvePlayerCount, health.length);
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
        if (alivePlayers == 0) {
            finishPve(false, summary.turnNum(), "all player squads are at 0%");
            return;
        }
        if (hasEnemies && aliveEnemies == 0) {
            finishPve(true, summary.turnNum(), "all enemy squads are at 0%");
            return;
        }
        pveTurnNum = Math.max(pveTurnNum, summary.turnNum()) + 1;
        send(ctx, Command.PVP_START_TURN, PvpPayloads.pvpStartTurn(battleId, 0, pveTurnNum, 0, new int[0]), true);
        LOG.info("PvP: battleId=" + battleId + " -> PvpStartTurn turn=" + pveTurnNum + ", nextPlayerNum=0 to profile="
                + lastProfileId + " (alivePlayers=" + alivePlayers + ", aliveEnemies=" + aliveEnemies + ")");
    }

    /** PvE rewards per profile (coop bosses 101..106 depend on the profile's coop progress: next = premium set). */
    private record PveReward(int money, int realMoney, int exp, int badge, int shots, int hat, int heroicSlot,
                             int bossMissionId, int coopMissionId, int[] coopWeaponIds, int[] coopWeaponCounts,
                             int[] coopStuffIds, List<StubPayloads.Award> awards) {
    }

    private PveReward computePveReward(boolean win, long profileId) {
        long day = System.currentTimeMillis() / 1000L / 86400L;
        int heroicSlot = win && missionIds.length >= 2 ? StubPayloads.heroicIndex(mapId, missionIds, day) : -1;
        int bossMissionId = 0;
        int coopMissionId = 0;
        int coopProgress = 0;
        CoopBosses.Reward coopReward = null;
        if (win && heroicSlot < 0 && missionIds.length >= 1) {
            int missionId = missionIds[0];
            if (CoopBosses.isCoopBoss(missionId)) {
                coopMissionId = missionId;
                PlayerProfile profile = profileId != 0 ? profiles.load(profileId) : null;
                coopProgress = profile != null ? profile.curBossMissionId() : 0;
                coopReward = CoopBosses.rewardFor(missionId, coopProgress);
            } else {
                bossMissionId = missionId;
            }
        }
        List<StubPayloads.Award> awards = new ArrayList<>();
        int money = 0;
        int realMoney = 0;
        int exp = 0;
        int badge = 0;
        int shots = 0;
        int hat = 0;
        int[] coopWeaponIds = new int[0];
        int[] coopWeaponCounts = new int[0];
        int[] coopStuffIds = new int[0];
        if (win) {
            if (heroicSlot >= 0) {
                money = HEROIC_MONEY[heroicSlot];
                exp = HEROIC_EXP[heroicSlot];
                badge = HEROIC_BADGE[heroicSlot];
                shots = HEROIC_SHOTS[heroicSlot];
                hat = HEROIC_HAT[heroicSlot];
                awards.add(new StubPayloads.Award(StubPayloads.AWARD_MONEY, money, 0));
                awards.add(new StubPayloads.Award(StubPayloads.AWARD_EXPERIENCE, exp, 0));
                awards.add(new StubPayloads.Award(7, badge, REAGENT_BADGE)); // AWARD_REAGENTS
                awards.add(new StubPayloads.Award(5, shots, WEAPON_BANDAGE)); // AWARD_WEAPON_SHOT
                awards.add(new StubPayloads.Award(5, shots, WEAPON_ANTITOXIN));
                awards.add(new StubPayloads.Award(8, 1, hat)); // AWARD_STUFF
            } else if (coopReward != null) {
                money = coopReward.money();
                realMoney = coopReward.realMoney();
                exp = coopReward.exp();
                coopWeaponIds = coopReward.weaponIds();
                coopWeaponCounts = coopReward.weaponCounts();
                coopStuffIds = coopReward.stuffIds();
                if (money > 0) {
                    awards.add(new StubPayloads.Award(StubPayloads.AWARD_MONEY, money, 0));
                }
                if (realMoney > 0) {
                    awards.add(new StubPayloads.Award(StubPayloads.AWARD_REAL_MONEY, realMoney, 0));
                }
                awards.add(new StubPayloads.Award(StubPayloads.AWARD_EXPERIENCE, exp, 0));
                for (int i = 0; i < coopWeaponIds.length; i++) {
                    awards.add(new StubPayloads.Award(5, coopWeaponCounts[i], coopWeaponIds[i]));
                }
                for (int stuffId : coopStuffIds) {
                    awards.add(new StubPayloads.Award(8, 1, stuffId));
                }
                LOG.info("PvP: PVE coop boss " + coopMissionId + " (" + coopReward.name() + ", "
                        + (CoopBosses.isNext(coopMissionId, coopProgress) ? "next/premium" : "base")
                        + ", progress=" + coopProgress + ") reward: money=" + money + ", realMoney=" + realMoney
                        + ", exp=" + exp + ", weapons=" + Arrays.toString(coopWeaponIds) + "x"
                        + Arrays.toString(coopWeaponCounts) + ", stuff=" + Arrays.toString(coopStuffIds));
            } else {
                money = PVE_BOSS_MONEY;
                exp = PVE_BOSS_EXP;
                badge = PVE_BOSS_BADGE;
                awards.add(new StubPayloads.Award(StubPayloads.AWARD_MONEY, money, 0));
                awards.add(new StubPayloads.Award(StubPayloads.AWARD_EXPERIENCE, exp, 0));
                awards.add(new StubPayloads.Award(7, badge, REAGENT_BADGE));
            }
        }
        return new PveReward(money, realMoney, exp, badge, shots, hat, heroicSlot, bossMissionId, coopMissionId,
                coopWeaponIds, coopWeaponCounts, coopStuffIds, awards);
    }

    /** Applies a PvE result to one profile (loss only bumps battlesPlayed); returns whether the save succeeded. */
    private boolean applyPveReward(long profileId, boolean win, PveReward reward, int[] missions, int[] before) {
        if (profileId == 0) {
            return false;
        }
        final int fMoney = reward.money();
        final int fRealMoney = reward.realMoney();
        final int fExp = reward.exp();
        final int fBadge = reward.badge();
        final int fShots = reward.shots();
        final int fHat = reward.hat();
        final int fHeroicSlot = reward.heroicSlot();
        final int fBossMissionId = reward.bossMissionId();
        final int fCoopMissionId = reward.coopMissionId();
        final int[] fCoopWeaponIds = reward.coopWeaponIds();
        final int[] fCoopWeaponCounts = reward.coopWeaponCounts();
        final int[] fCoopStuffIds = reward.coopStuffIds();
        return profiles.update(profileId, profile -> {
            before[0] = profile.money;
            before[1] = profile.worm.level;
            profile.battlesPlayed++;
            if (win) {
                profile.battlesWon++;
                profile.award(fMoney, fExp);
                if (fRealMoney > 0) {
                    profile.realMoney += fRealMoney;
                }
                profile.missionsEarned += fMoney;
                if (fShots > 0) {
                    profile.weapons.merge(WEAPON_BANDAGE, fShots, Integer::sum);
                    profile.weapons.merge(WEAPON_ANTITOXIN, fShots, Integer::sum);
                }
                if (fBadge > 0) {
                    profile.reagents.merge(REAGENT_BADGE, fBadge, Integer::sum);
                }
                if (fHat > 0 && !profile.stuff.contains(fHat)) {
                    profile.stuff.add(fHat);
                }
                for (int i = 0; i < fCoopWeaponIds.length; i++) {
                    profile.weapons.merge(fCoopWeaponIds[i], fCoopWeaponCounts[i], Integer::sum);
                }
                for (int stuffId : fCoopStuffIds) {
                    if (!profile.stuff.contains(stuffId)) {
                        profile.stuff.add(stuffId);
                    }
                }
                if (fHeroicSlot >= 0) {
                    for (int id : missions) {
                        if (id >= 1 && id <= 27 && !profile.completedMissions.contains(id)) {
                            profile.completedMissions.add(id);
                        }
                    }
                } else if (fCoopMissionId != 0) {
                    if (!profile.completedMissions.contains(fCoopMissionId)) {
                        profile.completedMissions.add(fCoopMissionId);
                    }
                } else if (fBossMissionId >= 1 && fBossMissionId <= 27
                        && !profile.completedMissions.contains(fBossMissionId)) {
                    profile.completedMissions.add(fBossMissionId);
                }
            }
        });
    }

    private static String rewardLog(PveReward reward) {
        return "heroicSlot=" + reward.heroicSlot() + ", coopMissionId=" + reward.coopMissionId() + ", awards="
                + reward.awards().size() + " (money=" + reward.money() + ", realMoney=" + reward.realMoney()
                + ", exp=" + reward.exp() + ", badge=" + reward.badge() + ", shots=" + reward.shots() + ", hat="
                + reward.hat() + ", coopWeapons=" + Arrays.toString(reward.coopWeaponIds()) + "x"
                + Arrays.toString(reward.coopWeaponCounts()) + ", coopStuff=" + Arrays.toString(reward.coopStuffIds())
                + ")";
    }

    /**
     * Ends a single-connection online PvE battle: sends PvpEndBattle (1021) to the client and, on a win, grants the
     * award to the profile in players/&lt;id&gt;.json (coop boss 101..106, super-boss or regular boss rewards).
     */
    private void finishPve(boolean win, int turnNum, String reason) {
        if (pveFinished) {
            return;
        }
        pveFinished = true;
        long profileId = lastProfileId != 0 ? lastProfileId : (playerIds.length > 0 ? playerIds[0] : 0);
        PveReward reward = computePveReward(win, profileId);
        int[] before = {0, 0};
        boolean saved = applyPveReward(profileId, win, reward, missionIds, before);
        LOG.info("PvP: battleId=" + battleId + ", wager=" + wager + ", mapId=" + mapId + ", missionIds="
                + Arrays.toString(missionIds) + " PvE finish: win=" + win + " (" + reason + "), "
                + rewardLog(reward) + ", profile=" + profileId + ", money " + before[0] + "->"
                + (saved ? (before[0] + reward.money()) : before[0]) + ", saved=" + saved + " -> PvpEndBattle "
                + (win ? "WINNER" : "NOT_WINNER") + " to profile=" + profileId);
        send(ctx, Command.PVP_END_BATTLE, PvpPayloads.pvpEndBattle(battleId, turnNum, 0,
                win ? PvpPayloads.RESULT_WINNER : PvpPayloads.RESULT_NOT_WINNER, 0, 0, reward.awards(), true), true);
    }

    /** Ends an online PVE_FRIEND battle (two PvP sessions): awards both profiles and sends PvpEndBattle to both. */
    void finishPveBattle(PvpBattleManager.PveBattle pve, boolean win, int turnNum, String reason) {
        if (pve.finished) {
            return;
        }
        pve.finished = true;
        manager.removePveBattle(pve.battleId);
        for (int k = 0; k < 2; k++) {
            long profileId = pve.profileIds[k];
            PveReward reward = computePveReward(win, profileId);
            int[] before = {0, 0};
            boolean saved = applyPveReward(profileId, win, reward, pve.missionIds, before);
            LOG.info("PvP: PVE_FRIEND battleId=" + pve.battleId + ", wager=" + pve.wager + ", mapId=" + pve.mapId
                    + ", missionIds=" + Arrays.toString(pve.missionIds) + " finish player=" + k + ": win=" + win
                    + " (" + reason + "), " + rewardLog(reward) + ", profile=" + profileId + ", money " + before[0]
                    + "->" + (saved ? (before[0] + reward.money()) : before[0]) + ", saved=" + saved);
            PvpSessionHandler h = pve.handlers[k];
            if (h != null) {
                h.sendToClient(Command.PVP_END_BATTLE, PvpPayloads.pvpEndBattle(pve.battleId, turnNum, 0,
                        win ? PvpPayloads.RESULT_WINNER : PvpPayloads.RESULT_NOT_WINNER, 0, 0, reward.awards(), true),
                        true);
                h.detachPveBattle();
            }
        }
        LOG.info("PvP: PVE_FRIEND battleId=" + pve.battleId + " -> PvpEndBattle " + (win ? "WINNER" : "NOT_WINNER")
                + " sent to both players");
    }

    private void handleDuelDrop(IncomingCommand cmd) {
        int type = -1;
        try {
            ByteReader in = new ByteReader(cmd.payload());
            int pnum = in.u8();  // playerNum
            long bid = in.u32(); // battleId
            type = (short) in.u16();
            LOG.info("PvP: <- PvpDropPlayer (1006): playerNum=" + pnum + ", battleId=" + bid + ", type=" + type);
        } catch (RuntimeException e) {
            LOG.warning("PvP: cannot parse PvpDropPlayer: " + e);
        }
        if (duel == null) {
            if (pveBattle != null && !pveBattle.finished) {
                LOG.info("PvP: PVE_FRIEND battleId=" + pveBattle.battleId + " <- PvpDropPlayer (1006) type=" + type
                        + " player=" + pvePlayerNum + " -> surrender, NOT_WINNER for both");
                finishPveBattle(pveBattle, false, pveBattle.turnNum, "PvpDropPlayer type=" + type);
            } else if (battleId > 0 && !pveFinished) {
                LOG.info("PvP: battleId=" + battleId + " <- PvpDropPlayer (1006) type=" + type
                        + " in PvE battle -> surrender, NOT_WINNER");
                finishPve(false, pveTurnNum, "PvpDropPlayer type=" + type);
            } else {
                LOG.info("PvP: battleId=" + battleId + " <- PvpDropPlayer (1006) without active battle (ignored)");
            }
            return;
        }
        manager.onDrop(this, type);
    }

    private void channelRead0Close() {
        if (ctx != null) {
            ctx.close();
        }
    }

    // --- PvpBattleManager callbacks -------------------------------------------------------------------------------

    boolean isActive() {
        return ctx != null && ctx.channel().isActive();
    }

    long profileIdOrDefault() {
        return lastProfileId;
    }

    PvpBattleManager.Battle battle() {
        return duel;
    }

    int playerNum() {
        return duelPlayerNum;
    }

    void attachWaiting(int wager) {
        this.wager = wager;
        this.duel = null;
        this.duelPlayerNum = -1;
        this.pveBattle = null;
        this.pvePlayerNum = -1;
    }

    void attachBattle(PvpBattleManager.Battle battle, int playerNum) {
        this.duel = battle;
        this.duelPlayerNum = playerNum;
        this.pveBattle = null;
        this.pvePlayerNum = -1;
        this.battleId = battle.battleId;
        this.wager = battle.wager;
        this.mapId = battle.mapId;
    }

    PvpBattleManager.PveBattle pveBattle() {
        return pveBattle;
    }

    int pvePlayerNum() {
        return pvePlayerNum;
    }

    void profileId(long profileId) {
        this.lastProfileId = profileId;
    }

    void attachPveBattle(PvpBattleManager.PveBattle battle, int playerNum) {
        this.pveBattle = battle;
        this.pvePlayerNum = playerNum;
        this.duel = null;
        this.duelPlayerNum = -1;
        this.battleId = battle.battleId;
        this.wager = battle.wager;
        this.mapId = battle.mapId;
        this.missionIds = battle.missionIds;
        this.playerIds = battle.profileIds;
        this.lastProfileId = battle.profileIds[playerNum];
        this.pvePlayerCount = battle.profileIds.length;
        this.pveTurnNum = battle.turnNum;
        this.pveFinished = false;
    }

    void detachPveBattle() {
        this.pveBattle = null;
        this.pvePlayerNum = -1;
    }

    /** Delayed first PvpStartTurn for an online PVE_FRIEND battle after both players reported ReadyForBattle. */
    void schedulePveFirstTurn(int battleId, int nextPlayerNum, int turnNum) {
        if (ctx == null) {
            return;
        }
        pendingStartTurn = ctx.executor().schedule(() -> {
            send(ctx, Command.PVP_START_TURN, PvpPayloads.pvpStartTurn(battleId, nextPlayerNum, turnNum, 0, new int[0]), true);
            LOG.info("PvP: PVE_FRIEND battleId=" + battleId + " player=" + pvePlayerNum + " -> PvpStartTurn turn=" + turnNum
                    + ", nextPlayerNum=" + nextPlayerNum + ", commandNum=0");
        }, FIRST_TURN_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    /** Signed command frame to this connection (used by the battle manager for both duel participants). */
    void sendToClient(int commandId, byte[] body, boolean signed) {
        if (ctx != null) {
            send(ctx, commandId, body, signed);
        }
    }

    /** Delayed first PvpStartTurn after both duel players reported ReadyForBattle. */
    void scheduleFirstTurn(int battleId, int nextPlayerNum, int turnNum) {
        if (ctx == null) {
            return;
        }
        pendingStartTurn = ctx.executor().schedule(() -> {
            send(ctx, Command.PVP_START_TURN, PvpPayloads.pvpStartTurn(battleId, nextPlayerNum, turnNum, 0, new int[0]), true);
            LOG.info("PvP: battleId=" + battleId + " player=" + duelPlayerNum + " -> PvpStartTurn turn=" + turnNum
                    + ", nextPlayerNum=" + nextPlayerNum + ", commandNum=0");
        }, FIRST_TURN_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    /** Sends a command frame; signed bodies get MD5(body + secretKey) appended (the client verifies per command). */
    private void send(ChannelHandlerContext ctx, int commandId, byte[] body, boolean signed) {
        byte[] frameBody = signed ? FrameCodec.withSignature(body, secretKey) : body;
        ByteBuf frame = FrameCodec.encode(commandId, frameBody);
        int frameLength = frame.readableBytes();
        ctx.writeAndFlush(frame);
        LOG.info("PvP: -> " + Command.name(commandId) + " (" + commandId + "), frameLength=" + frameLength
                + ", commandId=" + commandId + ", signature=" + (signed ? "appended" : "unsigned")
                + (signed ? "" : ", bodyLength=" + body.length));
    }

    private static int[] shortArray(ByteReader in) {
        int n = in.u16();
        int[] out = new int[n];
        for (int i = 0; i < n; i++) {
            out[i] = (short) in.u16();
        }
        return out;
    }

    private static long[] uintArray(ByteReader in) {
        int n = in.u16();
        long[] out = new long[n];
        for (int i = 0; i < n; i++) {
            out[i] = in.u32();
        }
        return out;
    }

    private static int[] byteArray(ByteReader in) {
        int n = in.u16();
        int[] out = new int[n];
        for (int i = 0; i < n; i++) {
            out[i] = in.u8() & 0xFF;
        }
        return out;
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        LOG.warning("PvP: exception from " + ctx.channel().remoteAddress() + ": " + cause);
        ctx.close();
    }
}
