package ru.wormix.bombix.server.protocol;

import ru.wormix.bombix.server.store.Clan;
import ru.wormix.bombix.server.store.PlayerProfile;

import java.util.List;

/**
 * PvP (battle) server payloads. The Steam client talks to a plain-TCP PvP server (127.0.0.1:60802, no TLS/WebSocket)
 * with the same 7-byte frames and MD5(body + secretKey) signature. Super-boss ("heroic") fights are started here,
 * NOT by StartBattle(6): ArenaResult.heroicStructures gives {bossId1, bossId2, mapId}; "В бой!" -> GetFriendsForBoss(93)
 * -> CreateBattleRequest(1001) {mapId, wager 14 PVE_PARTNER / 12 PVE_FRIEND, missionIds=[bossId1, bossId2], playerIds}
 * -> BattleCreated(2006) -> ReadyForBattle(1023) -> StarPvptBattle(2001) -> PvpStartTurn(1019, turn 1). The client then
 * simulates the two bosses locally (heroic scripts §_-92I§) on the loaded map.
 */
public final class PvpPayloads {
    /** §_-ga§ wagers used by super-boss fights: PVE_PARTNER = "Случайный напарник", PVE_FRIEND = "Выбрать друга". */
    public static final int WAGER_PVE_FRIEND = 12;
    public static final int WAGER_PVE_PARTNER = 14;
    /** Rated duel wagers of the "Мультиплеер" tab (§_-ga§ WAGER_1/2/3: id 1 = 15 foozles, 2 = 50, 3 = 300). */
    public static final int WAGER_DUEL_15 = 1;
    public static final int WAGER_DUEL_50 = 2;
    public static final int WAGER_DUEL_300 = 3;
    /** PvpBattleType values (BattleCreated.battleType). */
    public static final int BATTLE_TYPE_PVE_FRIEND = 1;
    public static final int BATTLE_TYPE_PVE_PARTNER = 2;
    public static final int BATTLE_TYPE_WAGER_PVP_DUEL = 4;
    /** PvpBattleResult types (PvpEndBattle.battleResult): 0 WINNER, 1 NOT_WINNER, 2 DRAW_GAME. */
    public static final int RESULT_WINNER = 0;
    public static final int RESULT_NOT_WINNER = 1;
    public static final int RESULT_DRAW_GAME = 2;
    /** CallToBattleResultType.SERVER_ERROR (BattleCreationFailure.reason). */
    public static final int CREATION_FAILURE_SERVER_ERROR = 0;
    public static final String SESSION_KEY = "local-pvp";
    /** CallToBattle.clientParams JSON: the client reads clientParams.isRandomMap (must be an object, not null). */
    public static final String PVE_CLIENT_PARAMS = "{\"isRandomWeapons\":false,\"isRandomMap\":false}";

    private PvpPayloads() {
    }

    /** PvpBattleType for a wager id, or 0 if the wager is not supported by the local PvP server. */
    public static int battleTypeForWager(int wager) {
        if (wager == WAGER_PVE_FRIEND) {
            return BATTLE_TYPE_PVE_FRIEND;
        }
        if (wager == WAGER_PVE_PARTNER) {
            return BATTLE_TYPE_PVE_PARTNER;
        }
        if (isRatedDuelWager(wager)) {
            return BATTLE_TYPE_WAGER_PVP_DUEL;
        }
        return 0;
    }

    public static boolean isRatedDuelWager(int wager) {
        return wager == WAGER_DUEL_15 || wager == WAGER_DUEL_50 || wager == WAGER_DUEL_300;
    }

    /** Foozles paid to the duel winner (client PvpTab cards: «Выигрыш» 12 / 40 / 240 for stakes 15 / 50 / 300). */
    public static int duelStake(int wager) {
        return wager == WAGER_DUEL_15 ? 12 : wager == WAGER_DUEL_50 ? 40 : wager == WAGER_DUEL_300 ? 240 : 0;
    }

    /** Rating points won/lost in a rated duel (client §_-ga§ rating field: 3 / 7 / 21). */
    public static int duelRating(int wager) {
        return wager == WAGER_DUEL_15 ? 3 : wager == WAGER_DUEL_50 ? 7 : wager == WAGER_DUEL_300 ? 21 : 0;
    }

    /**
     * PvpEndBattle (1021, signed, server -> client): uint battleId, short turnNum, short commandNum,
     * short battleResult (PvpBattleResult), int ratingPoints, int rankPoints, GenericAwardStructure[] award
     * (short n + {short 1, short awardKind, int count, int itemId}), byte confirmed (!= 0).
     * Layout: PvpEndBattleBinarySerializer.
     */
    public static byte[] pvpEndBattle(int battleId, int turnNum, int commandNum, int battleResult, int ratingPoints,
                                      int rankPoints, List<StubPayloads.Award> awards, boolean confirmed) {
        ByteWriter out = new ByteWriter()
                .u32(battleId)
                .u16(turnNum)
                .u16(commandNum)
                .u16(battleResult)
                .i32(ratingPoints)
                .i32(rankPoints)
                .u16(awards.size());
        for (StubPayloads.Award a : awards) {
            out.u16(1).u16(a.kind()).i32(a.count()).i32(a.itemId());
        }
        return out.u8(confirmed ? 1 : 0).toByteArray();
    }

    /** Parsed tail of PvpEndTurn (1014, with playerNum) / PvpEndTurnResponse (1017, without playerNum). */
    public record EndTurnSummary(int turnNum, int commandNum, long battleId, int playerNum, int forced,
                                 int battleState, int[] health) {
    }

    /**
     * Reads the fields of PvpEndTurn(1014)/PvpEndTurnResponse(1017): short turnNum, short commandNum, uint battleId,
     * [byte playerNum], byte[] eliminated, byte[] collectedReagents, WeaponStructure[] items, int battleState,
     * byte forced, short banType, UTF banNote, byte[] droppedUnits, short[] participantsHealthInPercent.
     */
    public static EndTurnSummary parseEndTurn(byte[] payload, boolean withPlayerNum) {
        ByteReader in = new ByteReader(payload);
        int turnNum = (short) in.u16();
        int commandNum = (short) in.u16();
        long battleId = in.u32();
        int playerNum = withPlayerNum ? in.u8() : -1;
        skipByteArray(in); // eliminated unit numbers
        skipByteArray(in); // collectedReagents
        int items = in.u16();
        for (int i = 0; i < items; i++) {
            in.u16();      // structure length marker (1)
            in.i32();      // weapon id
            in.i32();      // count
        }
        int battleState = in.i32();
        int forced = in.u8();
        in.u16();          // banType
        in.utf();          // banNote
        skipByteArray(in); // droppedUnits
        int n = in.u16();
        int[] health = new int[n];
        for (int i = 0; i < n; i++) {
            health[i] = (short) in.u16();
        }
        return new EndTurnSummary(turnNum, commandNum, battleId, playerNum, forced, battleState, health);
    }

    private static void skipByteArray(ByteReader in) {
        int n = in.u16();
        in.skip(n);
    }

    /**
     * BattleCreated (2006): short battleType, uint battleId, short wager, uint mapId, short[] missionIds,
     * PvpProfileStructure[] playerStructs (structure vector), int seed, byte[] reagentsForBattle, short questId,
     * PreCalculatedPoints[] preCalculatedPoints. Signed on send (the client checks isSecure).
     * preCalculatedPoints has 3 structures indexed by duel outcome: [0] WINNER (+rating), [1] NOT_WINNER
     * (-rating), [2] DRAW_GAME (0); an empty array crashes the client result screen (TypeError #1009 in
     * rules.§_-Y1i§.§_-Q2W§ on .ratingPoints). Each structure: short 1 + int ratingPoints + int rankPoints.
     */
    public static byte[] battleCreated(int battleType, int battleId, int wager, int mapId, int[] missionIds,
                                       List<byte[]> playerStructs, int seed) {
        int rating = isRatedDuelWager(wager) ? duelRating(wager) : 0;
        ByteWriter out = new ByteWriter()
                .u16(battleType)
                .u32(battleId)
                .u16(wager)
                .u32(mapId)
                .u16(missionIds.length);
        for (int missionId : missionIds) {
            out.u16(missionId);
        }
        out.u16(playerStructs.size());
        for (byte[] structure : playerStructs) {
            out.u16(structure.length).bytes(structure);
        }
        return out.i32(seed)         // seed
                .u16(0)              // reagentsForBattle (byte vector)
                .u16(0)              // questId
                .u16(3)              // preCalculatedPoints count
                .u16(1).i32(rating).i32(0)   // [0] WINNER
                .u16(1).i32(-rating).i32(0)  // [1] NOT_WINNER
                .u16(1).i32(0).i32(0)        // [2] DRAW_GAME
                .toByteArray();
    }

    /**
     * CallToBattle (2002, unsigned), sent for PVE_FRIEND (wager 12) before BattleCreated: uint profileId (caller),
     * short battleWager, uint battleId, uint mapId, short[] missionIds, PvpProfileStructure[] participantStructs,
     * UTF clientParams JSON. The client (waiting on "Ожидание ответа от: &lt;friend&gt;") adds the BattleCreated
     * listener on CallToBattle, so both frames are sent back-to-back.
     */
    public static byte[] callToBattle(int profileId, int wager, int battleId, int mapId, int[] missionIds,
                                      List<byte[]> participantStructs, String clientParams) {
        ByteWriter out = new ByteWriter()
                .u32(profileId)
                .u16(wager)
                .u32(battleId)
                .u32(mapId)
                .u16(missionIds.length);
        for (int missionId : missionIds) {
            out.u16(missionId);
        }
        out.u16(participantStructs.size());
        for (byte[] structure : participantStructs) {
            out.u16(structure.length).bytes(structure);
        }
        return out.utf(clientParams).toByteArray();
    }

    /** BattleCreationFailure (2003): uint battleId, uint refuserId, byte socialNetId, short reason. */
    public static byte[] battleCreationFailure(int battleId, long refUserId, int reason) {
        return new ByteWriter().u32(battleId).u32(refUserId).u8(0).u16(reason).toByteArray();
    }

    /** StarPvptBattle (2001): uint battleId, UTF sessionKey, byte playerNum (no signature check on the client). */
    public static byte[] starPvpBattle(int battleId, String sessionKey, int playerNum) {
        return new ByteWriter().u32(battleId).utf(sessionKey).u8(playerNum).toByteArray();
    }

    /**
     * PvpStartTurn (1019): int battleId, byte nextPlayerNum, short turnNum, short commandNum, short[] droppedNums.
     * Signed on send. The client applies it only when PvpStartTurn.turnNum == currentTurn + 1 and the battle scene
     * (gameMaster) is already created, hence the small delay before turn 1 in PvpSessionHandler.
     */
    public static byte[] pvpStartTurn(int battleId, int nextPlayerNum, int turnNum, int commandNum, int[] droppedNums) {
        ByteWriter out = new ByteWriter()
                .i32(battleId)
                .u8(nextPlayerNum)
                .u16(turnNum)
                .u16(commandNum)
                .u16(droppedNums.length);
        for (int dropped : droppedNums) {
            out.u8(dropped);
        }
        return out.toByteArray();
    }

    /**
     * PvpProfileStructure: the UserProfileStructure fields (id..bestRank, already built by StubPayloads) followed by
     * socialName UTF, socialNetworkId byte, playerNum byte, teamNum byte, dailyRating int, backpackConf short[],
     * activeTeamMembers WormStructure[] (empty: the starter worm from wormsGroup is used), seasonsBestRank byte[].
     */
    public static byte[] pvpProfileStructure(PlayerProfile profile, Clan clan, int playerNum, int teamNum) {
        String name = profile.worm.name == null || profile.worm.name.isBlank() ? "Player" : profile.worm.name;
        return new ByteWriter()
                .bytes(StubPayloads.userProfileStructure(profile, clan))
                .utf(name)
                .u8(StubPayloads.STEAM_SOCIAL_SERVER_CODE)
                .u8(playerNum)
                .u8(teamNum)
                .i32(0)              // dailyRating
                .u16(0)              // backpackConf (short array)
                .u16(0)              // activeTeamMembers (structure array)
                .u16(0)              // seasonsBestRank (byte array)
                .toByteArray();
    }
}
