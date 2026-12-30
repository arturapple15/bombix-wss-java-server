package ru.wormix.bombix.server.protocol;

import ru.wormix.bombix.server.store.Clan;
import ru.wormix.bombix.server.store.PlayerProfile;

import java.util.List;
import java.util.Map;

/**
 * Hand-built stub bodies for server responses (stage 1). Field order follows the client
 * deserializers: ConnectResultBinarySerializer, EnterAccountBinarySerializer,
 * JoinToChatResultBinarySerializer, LoginErrorBinarySerializer, PongBinarySerializer.
 */
public final class StubPayloads {
    /** SocialType.STEAM server code, used in UserProfileStructure.socialIds ("12#id"). */
    public static final int STEAM_SOCIAL_SERVER_CODE = 12;
    /** Starter balance of a fresh profile (kept here for tests; the value lives in PlayerProfile). */
    public static final int STARTER_MONEY = PlayerProfile.STARTER_MONEY;
    public static final int STARTER_REAL_MONEY = PlayerProfile.STARTER_REAL_MONEY;

    private static final java.util.concurrent.atomic.AtomicInteger CHAT_MESSAGE_IDS = new java.util.concurrent.atomic.AtomicInteger(1);

    private StubPayloads() {
    }

    /**
     * ConnectResult (1027): UserProfileStructure[] friends (structure vector: short count + short len + fields each),
     * onlineFriends (the first onlineFriends entries are online, client §_-62T§), friends (total), connectAwardGranted;
     * signed on send. The LAN friend list = other local saves players/*.json, online ones first.
     */
    public static byte[] connectResult(List<byte[]> friendStructures, int onlineFriends, int friends) {
        ByteWriter out = new ByteWriter().u16(friendStructures.size());
        for (byte[] structure : friendStructures) {
            out.u16(structure.length).bytes(structure);
        }
        return out.u16(onlineFriends).u16(friends).bool(false).toByteArray();
    }

    /** EnterAccount (command 10001) without a clan (clanMember is a null structure). */
    public static byte[] enterAccount(PlayerProfile profile, String sessionKey) {
        return enterAccount(profile, sessionKey, null);
    }

    /**
     * EnterAccount (command 10001): profile loaded from players/&lt;id&gt;.json, empty collections, generated
     * sessionKey; when the profile is in a clan, UserProfileStructure.clanMember is filled from it.
     */
    public static byte[] enterAccount(PlayerProfile profile, String sessionKey, Clan clan) {
        return enterAccount(profile, sessionKey, clan, 0, 0);
    }

    /** EnterAccount with LAN friend counters (onlineFriends first entries of the ConnectResult friend list are online). */
    public static byte[] enterAccount(PlayerProfile profile, String sessionKey, Clan clan, int onlineFriends,
                                      int friends) {
        byte[] profileBytes = userProfile(profile, clan);
        int[] reagents = reagentVector(profile);
        return new ByteWriter()
                .u16(profileBytes.length).bytes(profileBytes)          // userProfileStructure
                .u16(1).u16(profileBytes.length).bytes(profileBytes)   // userProfileStructures[] (structure array)
                .u16(0)                                      // loginAwards[] (structure array)
                .u16(onlineFriends)                          // onlineFriends
                .u16(friends)                                // friends
                .utf(sessionKey)                             // sessionKey
                .u8(0)                                       // availableSearchKeys
                .u16(reagents.length).bytes(intVector(reagents)) // reagents (int vector, index = reagent id)
                .u16(0)                                      // curSoloMissionId
                .u16(0)                                      // curCooperativeMissionId
                .bytes(inviteVector(profile))                // invites (ClanInviteStructure structure vector)
                .u8(0)                                       // renameAct
                .u32(System.currentTimeMillis() / 1000L)     // serverTime
                .u16(0).u16(0).u16(0)                        // backpackConfig1..3 (short arrays)
                .u8(0)                                       // activeBackpackConfig
                .u16(0)                                     // hotkeys (short array)
                .u8(0)                                       // loginSequence
                .u16(0)                                      // races
                .u32(0)                                      // selectRaceTime
                .u16(0)                                      // depositStructures[] (structure array)
                .u16(0)                                      // skins (byte array)
                .u32(0)                                      // lastPaymentTime
                .u16(0)                                      // restrictions[] (structure array)
                .u16(0)                                      // cookies
                .u32(0)                                      // vipSubscriptionId
                .u16(0)                                      // reconnectToSimpleBattleResult absent
                .toByteArray();
    }

    /** AddToGroupResult (10013) / RemoveFromGroupResult (10014) / ReorderGroupResult (1022): single short result. */
    public static byte[] shortResult(int result) {
        return new ByteWriter().u16(result).toByteArray();
    }

    /** ToggleTeamMemberResult (10106): short result, int teamMemberId. */
    public static byte[] toggleTeamMemberResult(int result, int teamMemberId) {
        return new ByteWriter().u16(result).i32(teamMemberId).toByteArray();
    }

    /** SetNameResult (10103, unsigned): short result (0 ok, 1 invalid, 2 taken), byte renameAct, UTF name. */
    public static byte[] setNameResult(int result, int renameAct, String name) {
        return new ByteWriter().u16(result).u8(renameAct & 0xFF).utf(name == null ? "" : name).toByteArray();
    }

    /** Pong (command 10017): empty body. */
    public static byte[] pong() {
        return new byte[0];
    }

    /** LoginError (command 10002): short code. */
    public static byte[] loginError(int code) {
        return new ByteWriter().u16(code).toByteArray();
    }

    /** JoinToChatResult (command 10301): empty ChatMessage[] structure array. */
    public static byte[] joinToChatResult() {
        return new ByteWriter().u16(0).toByteArray();
    }

    /** SteamProductsInfoResponse (command 6006): empty country/currency codes and empty products[]; unsigned. */
    public static byte[] steamProductsInfoResponse() {
        return new ByteWriter().utf("").utf("").u16(0).toByteArray();
    }

    /**
     * GetAchievementsResult (command 13003): profileId echo + achievements (stored achievements merged with the
     * statistics derived from the profile: indices 50..56 = PVP_PLAYED/WON/DRAWS, MISSIONS_PLAYED/WON, WAGERS_EARNED,
     * MISSIONS_EARNED, max of both sources) + boolAchievements + investedAwardPoints + timeSequence; signed on send.
     */
    public static byte[] getAchievementsResult(PlayerProfile profile, String profileId, int investedAwardPoints) {
        Map<Integer, Integer> merged = new java.util.TreeMap<>(profile.achievements);
        for (Map.Entry<Integer, Integer> e : profile.computedStatistics().entrySet()) {
            merged.merge(e.getKey(), e.getValue(), Math::max);
        }
        ByteWriter out = new ByteWriter().utf(profileId).u16(merged.size());
        for (int index : merged.keySet()) {
            out.i32(index);          // achievementsIndex (int array)
        }
        out.u16(merged.size());
        for (int value : merged.values()) {
            out.i32(value);          // achievements (int array)
        }
        out.u16(profile.boolAchievements.size());
        for (int index : profile.boolAchievements) {
            out.i32(index);          // boolAchievements (int array)
        }
        return out.u8(investedAwardPoints) // investedAwardPoints (echo)
                .u32(profile.timeSequence) // timeSequence
                .toByteArray();
    }

    /** ChooseBonusItemResult (13006, signed): short result, int itemId. */
    public static byte[] chooseBonusItemResult(int result, int itemId) {
        return new ByteWriter().u16(result).i32(itemId).toByteArray();
    }

    /** SyncInvestedAwardPointsResult (10041, unsigned): byte points (number of owned bonus items). */
    public static byte[] syncInvestedAwardPointsResult(int points) {
        return new ByteWriter().u8(points & 0xFF).toByteArray();
    }

    /** BuyResetBonusItemsResult (13010, signed): short result, int requestNum (echo). */
    public static byte[] buyResetBonusItemsResult(int result, int requestNum) {
        return new ByteWriter().u16(result).i32(requestNum).toByteArray();
    }

    /** IncreaseAchievementResult (command 13004): updated indices/values, no thresholds, timeSequence echoed; signed. */
    public static byte[] increaseAchievementResult(int[] achievementsIndex, int[] achievementsValues,
                                                   int[] boolAchievements, long timeSequence, int investedAwardPoints) {
        ByteWriter out = intArray(new ByteWriter(), achievementsIndex);          // achievementsIndex
        intArray(out, achievementsValues);                                       // achievementsValues
        out.u16(0);                                                              // thresholdAchievmensIndex
        out.u16(0);                                                              // thresholdAchievmensOldValues
        intArray(out, boolAchievements);                                         // boolAchievements
        return out.u32(timeSequence) // timeSequence (= request timeScale)
                .u8(investedAwardPoints) // investedAwardPoints
                .toByteArray();
    }

    private static ByteWriter intArray(ByteWriter out, int[] values) {
        out.u16(values.length);
        for (int value : values) {
            out.i32(value);
        }
        return out;
    }

    /** StartBattleResult (command 10006): battleId + empty reagentsForBattle (byte vector); signed on send. */
    public static byte[] startBattleResult(long battleId) {
        return new ByteWriter().u32(battleId).u16(0).toByteArray();
    }

    /** GenericAwardStructure award kinds (client AwardTypes). */
    public static final int AWARD_MONEY = 1;
    public static final int AWARD_REAL_MONEY = 2;
    public static final int AWARD_EXPERIENCE = 11;

    /** GenericAwardStructure wire record: short awardKind, int count, int itemId. */
    public record Award(int kind, int count, int itemId) {
    }

    /** EndBattleResult (command 10121): validateResult=0 (OK), echoed ids/sessionKey + awards[]; signed on send. */
    public static byte[] endBattleResult(int result, int battleId, int missionId, String sessionKey, List<Award> awards) {
        ByteWriter out = new ByteWriter()
                .u16(0)               // validateResult OK
                .i32(result)          // result (echo)
                .i32(battleId)        // battleId (echo)
                .u16(missionId)       // missionId (echo)
                .u16(awards.size());
        for (Award a : awards) {
            out.u16(1).u16(a.kind()).i32(a.count()).i32(a.itemId()); // GenericAwardStructure
        }
        return out.utf(sessionKey).toByteArray(); // sessionKey (echo)
    }

    /**
     * ShopResult (command 10003): result + added WeaponStructure[] {id,count} + added stuff ids (hats/artifacts)
     * + temporalStuff ids (rented hats/artifacts, short array); signed on send.
     */
    public static byte[] shopResult(int result, List<int[]> weapons, List<Integer> stuff, List<Integer> temporalStuff) {
        ByteWriter out = new ByteWriter().u16(result).u16(weapons.size());
        for (int[] w : weapons) {
            out.u16(8).i32(w[0]).i32(w[1]); // WeaponStructure {int id, int count}
        }
        out.u16(stuff.size());
        for (int id : stuff) {
            out.u16(id);
        }
        out.u16(temporalStuff.size()); // temporalStuff (short array, read as shorts by the client)
        for (int id : temporalStuff) {
            out.u16(id);
        }
        return out.toByteArray();
    }

    /**
     * DistributePointsResult (command 10015): short result (0 SUCCESS / 1 ERROR / 2 NOT_ENOUGH_POINTS); unsigned.
     * The client adds the sent armor/attack deltas to its profile locally, so only the result is on the wire.
     */
    public static byte[] distributePointsResult(int result) {
        return new ByteWriter().u16(result).toByteArray();
    }

    /** ReagentsForProfile (command 10085): dense int vector of reagent counts (index = reagent id); unsigned. */
    public static byte[] reagentsForProfile(PlayerProfile profile) {
        int[] reagents = reagentVector(profile);
        return new ByteWriter().u16(reagents.length).bytes(intVector(reagents)).toByteArray();
    }

    /**
     * UpgradeWeaponResult (10086) / DowngradeWeaponResult (10088): short recipeId (echo), short result
     * (0 = SUCCESS); signed on send (client reads 4 bytes, then verifies the 16-byte signature).
     */
    public static byte[] craftResult(int recipeId, int result) {
        return new ByteWriter().u16(recipeId).u16(result).toByteArray();
    }

    /**
     * AssembleEquipResult (10099): short equipId, short familyId, short result (0 = SUCCESS), UTF token ("" ->
     * the client's checkSecure only verifies the signature); signed on send. Layout: AssembleEquipResultBinarySerializer.
     */
    public static byte[] assembleEquipResult(int equipId, int familyId, int result) {
        return new ByteWriter().u16(equipId).u16(familyId).u16(result).utf("").toByteArray();
    }

    /** Dense reagent counts indexed by reagent id (0 for absent ids), as the client's reagentBackpack expects. */
    private static int[] reagentVector(PlayerProfile profile) {
        int max = -1;
        for (Map.Entry<Integer, Integer> e : profile.reagents.entrySet()) {
            if (e.getKey() != null && e.getKey() >= 0 && e.getValue() != null && e.getValue() > 0) {
                max = Math.max(max, e.getKey());
            }
        }
        if (max < 0) {
            return new int[0];
        }
        int[] counts = new int[max + 1];
        for (Map.Entry<Integer, Integer> e : profile.reagents.entrySet()) {
            if (e.getKey() != null && e.getKey() >= 0 && e.getKey() <= max && e.getValue() != null && e.getValue() > 0) {
                counts[e.getKey()] = e.getValue();
            }
        }
        return counts;
    }

    /** Int vector wire format: each element as a 4-byte int (the caller writes the short count first). */
    private static byte[] intVector(int[] values) {
        ByteWriter out = new ByteWriter();
        for (int value : values) {
            out.i32(value);
        }
        return out.toByteArray();
    }

    /**
     * EndTurnResponse (command 10120): short result (0 = SUCCESS), uint battleId, short turnNum, short lastTurnNum;
     * unsigned. Layout: EndTurnResponseBinarySerializer.deserializeCommand.
     */
    public static byte[] endTurnResponse(int result, long battleId, int turnNum, int lastTurnNum) {
        return new ByteWriter().u16(result).u32(battleId).u16(turnNum).u16(lastTurnNum).toByteArray();
    }

    /** BuyRaceResult (command 10028): result, empty CostStructure[], sessionKey echo, race id, races left; signed. */
    public static byte[] buyRaceResult(int result, String sessionKey, int raceId, int races) {
        return new ByteWriter()
                .u16(result)          // result (0 = SUCCESS, 1 = ERROR, 3 = NOT_ENOUGH_MONEY)
                .u16(0)               // cost: CostStructure[] (empty)
                .utf(sessionKey)      // sessionKey (echo)
                .u16(raceId)          // race.getId()
                .u16(races)           // races
                .toByteArray();
    }

    /** SelectStuffResultStructure wire record: int profileId, short resultHat, hatId, resultArtifact, artifactId. */
    public record SelectResult(int profileId, int resultHat, int hatId, int resultArtifact, int artifactId) {
    }

    /** SelectStuffResult (command 10022): SelectStuffResultStructure[] (12-byte payloads); signed on send. */
    public static byte[] selectStuffResult(List<SelectResult> results) {
        ByteWriter out = new ByteWriter().u16(results.size());
        for (SelectResult r : results) {
            out.u16(12).i32(r.profileId()).u16(r.resultHat()).u16(r.hatId())
                    .u16(r.resultArtifact()).u16(r.artifactId());
        }
        return out.toByteArray();
    }

    /** ChatMessageEvent (command 10302): state=0 + ChatMessage structure echoing the posted message; unsigned. */
    public static byte[] chatMessageEvent(long profileId, int action, String profileName, String message) {
        byte[] fields = new ByteWriter()
                .u32(CHAT_MESSAGE_IDS.incrementAndGet())          // id
                .u16(action)                                      // action
                .i32((int) (System.currentTimeMillis() / 1000L))  // logDate
                .i32((int) profileId)                             // profileId
                .utf("")                                          // profileStringId (falls back to profileId)
                .utf(profileName)                                 // profileName
                .utf(message)                                     // message
                .utf("")                                          // params
                .toByteArray();
        return new ByteWriter().u16(0).u16(fields.length).bytes(fields).toByteArray();
    }

    /**
     * ArenaResult (command 10004): 10 battles left, learning mission id, boss progress and no cooldown timer; unsigned.
     * curCooperativeMissionId drives the solo boss list (client §_-x1k§.§_-32J§: last completed boss id, 0 if none),
     * bossWinAwardToken &gt; 0 means bosses are available (no "completed today" lock).
     */
    /**
     * Super-boss (heroic) combos, one per difficulty card: {bossId1, bossId2, mapId}. Index 0..3 = Нормально / Горячо /
     * Самое пекло / Армагеддон (client {@code §_-31p§}). The client takes the composition ONLY from here
     * (ArenaResult.heroicStructures -> §_-G6§), not from StartBattle missionId; both boss ids are solo bosses 1..27 and
     * are unlocked when bossId <= curSoloMissionId (client §_-V2M§.§_-oD§).
     */
    public static final int[][] HEROIC_MISSIONS = {
            {1, 1, 3},   // Фермер + Фермер (sand)
            {2, 3, 5},   // Охотник + Маньяки (bamboo)
            {4, 6, 11},  // Шахтёр + Сержант (pirate)
            {7, 9, 33},  // Старейшина демонов + Шаман (hell)
    };

    /** Map of each heroic difficulty card (index 0..3 = Нормально / Горячо / Самое пекло / Армагеддон). */
    public static final int[] HEROIC_MAPS = {3, 5, 11, 33};
    /** Boss pool per difficulty card: solo bosses 1..27 only (lower cards draw from the easier half of the pool). */
    public static final int[][] HEROIC_BOSS_RANGES = {{1, 9}, {4, 15}, {8, 21}, {14, 27}};

    /**
     * Daily heroic (super-boss) rotation: the 4 {@code ArenaResult.heroicStructures} combos depend only on the UTC
     * day (same day -> same list for every player/reconnect; next UTC day -> a new set). Each card keeps its map and
     * draws two distinct bosses from its range of the 1..27 pool using a seed derived from the day number.
     */
    public static int[][] heroicMissionsForDay(long utcDay) {
        java.util.Random rnd = new java.util.Random(utcDay * 0x9E3779B97F4A7C15L ^ 0x5DEECE66DL);
        int[][] combos = new int[4][3];
        for (int slot = 0; slot < 4; slot++) {
            int lo = HEROIC_BOSS_RANGES[slot][0];
            int hi = HEROIC_BOSS_RANGES[slot][1];
            int span = hi - lo + 1;
            int first = lo + rnd.nextInt(span);
            int second = lo + rnd.nextInt(span - 1);
            if (second >= first) {
                second++;
            }
            combos[slot][0] = first;
            combos[slot][1] = second;
            combos[slot][2] = HEROIC_MAPS[slot];
        }
        return combos;
    }

    /**
     * Index 0..3 of the heroic difficulty card matching a PvP CreateBattleRequest (mapId + missionIds) on the given
     * UTC day (used for the super-boss victory award), or -1 when the request matches neither today's nor the
     * previous day's rotation (a battle started just before midnight).
     */
    public static int heroicIndex(int mapId, int[] missionIds, long utcDay) {
        if (missionIds == null || missionIds.length < 2) {
            return -1;
        }
        for (long day = utcDay - 1; day <= utcDay; day++) {
            int[][] combos = heroicMissionsForDay(day);
            for (int slot = 0; slot < combos.length; slot++) {
                if (combos[slot][2] == mapId && combos[slot][0] == missionIds[0] && combos[slot][1] == missionIds[1]) {
                    return slot;
                }
            }
        }
        return -1;
    }

    public static byte[] arenaResult(int curSoloMissionId, int curCooperativeMissionId, int bossWinAwardToken,
                                     int[][] heroicMissions) {
        ByteWriter w = new ByteWriter()
                .i32(10)             // battlesCount
                .u16(curSoloMissionId) // curSoloMissionId (short: 0 or last completed learning mission -1..-5)
                .u16(curCooperativeMissionId) // curCooperativeMissionId (short: last completed solo boss 101..106 or 0)
                .u8(1)               // bossAvailable
                .u8(1)               // superBossAvailable
                .u16(heroicMissions.length); // heroicStructures (HeroicMissionStructure vector)
        for (int[] m : heroicMissions) {
            byte[] body = new ByteWriter().u16(2).u16(m[0]).u16(m[1]).u32(m[2]).toByteArray();
            w.u16(body.length).bytes(body); // structure: short len (client skips it), bossIds short vector, mapId uint
        }
        return w
                .i32(0)              // delay
                .i32(0)              // restoreBattlesDelay
                .u16(0)              // restrictedWagers (short array)
                .u16(0)              // restrictedWagersLeftTime (int array)
                .u16(0)              // heroicMissionDailyProgresses (structure array)
                .i32(0)              // defeatContributionMoney
                .utf("")             // extraBattlesTimetable
                .i32(0)              // wagerWinAwardToken
                .i32(bossWinAwardToken) // bossWinAwardToken (> 0: bosses can be fought without a daily cooldown)
                .toByteArray();
    }

    /** SteamTransactionInitResponse (command 6002): order id + transaction id, RU/RUB, errorCode=0; unsigned. */
    public static byte[] steamTransactionInitResponse(int orderId, String transactionId) {
        return new ByteWriter()
                .i32(orderId)          // purchaseOrderId
                .utf(transactionId)    // purchaseTransactionId
                .utf("RU")             // countryCode
                .utf("RUB")            // currencyCode
                .utf("")               // socialParams
                .i32(0)                // errorCode (0 = OK)
                .utf("")               // errorMessage
                .toByteArray();
    }

    /** SteamTransactionCommitResponse (command 6004): offline SUCCESS + credited moneyType/count and awards; signed on send. */
    public static byte[] steamTransactionCommitResponse(int moneyType, String item, int count, List<Award> awards,
                                                        String sessionKey, int result, int orderId, String transactionId) {
        ByteWriter out = new ByteWriter()
                .u16(moneyType)        // 0 = REAL_MONEY (rubies), 1 = MONEY (foozles)
                .utf(item)             // productCode (echo)
                .i32(count)            // granted amount
                .u16(awards.size());
        for (Award a : awards) {
            out.u16(1).u16(a.kind()).i32(a.count()).i32(a.itemId()); // GenericAwardStructure
        }
        return out.utf("")             // note
                .utf(sessionKey)       // sessionKey (echo)
                .u16(result)           // result (0 = Result.SUCCESS)
                .i32(orderId)          // purchaseOrderId (echo)
                .utf(transactionId)    // purchaseTransactionId (echo)
                .toByteArray();
    }

    /** GetRatingResult (command 10019): empty rating list, profile rating, previous/current place, echoed type/wager; unsigned. */
    public static byte[] getRatingResult(int rating, int oldPlace, int place, int ratingType, int battleWager) {
        return new ByteWriter()
                .u16(0)            // userProfileStructures (RatingProfileStructure array, empty: no remote players)
                .i32(rating)       // rating
                .i32(oldPlace)     // oldPlace (previous place reported for this profile)
                .i32(place)        // place (rank among local saves, 0 while rating is 0)
                .u16(ratingType)   // ratingType (short, echo)
                .u16(battleWager)  // battleWager (short, echo)
                .toByteArray();
    }

    /** BuyReactionRateResult (command 10037): short result (0 = SUCCESS), int reactionRateCount, int reactionRateLevel. */
    public static byte[] buyReactionRateResult(int result, int reactionRateCount, int reactionRateLevel) {
        return new ByteWriter().u16(result).i32(reactionRateCount).i32(reactionRateLevel).toByteArray();
    }

    /** PumpReactionRateResult (command 10032): byte result (0 = OK). */
    public static byte[] pumpReactionRateResult(int result) {
        return new ByteWriter().u8(result).toByteArray();
    }

    /** PumpReactionRatesResult (command 10033): PumpReactionRateStructure[] {uint friendId, byte result}. */
    public static byte[] pumpReactionRatesResult(List<long[]> friends) {
        ByteWriter out = new ByteWriter().u16(friends.size());
        for (long[] friend : friends) {
            out.u16(6).u32(friend[0]).u8((int) friend[1]); // length prefix + PumpReactionRateStructure
        }
        return out.toByteArray();
    }

    /** WhoPumpedReactionResult (command 10034): three ProfileDoubleKeyStructure[] arrays {uint longId, UTF socialIds}. */
    public static byte[] whoPumpedReactionResult(List<Long> today, List<Long> yesterday, List<Long> twoDaysAgo) {
        ByteWriter out = new ByteWriter();
        profileIds(out, today);
        profileIds(out, yesterday);
        profileIds(out, twoDaysAgo);
        return out.toByteArray();
    }

    private static void profileIds(ByteWriter out, List<Long> ids) {
        out.u16(ids.size());
        for (long id : ids) {
            byte[] fields = new ByteWriter().u32(id).utf(STEAM_SOCIAL_SERVER_CODE + "#" + id).toByteArray();
            out.u16(fields.length).bytes(fields); // structure-array length prefix + ProfileDoubleKeyStructure
        }
    }

    /** SearchTheHouseResult (command 10021): byte result, int value, byte availableSearchKeys, uint friendId (echo); signed. */
    public static byte[] searchTheHouseResult(int result, int value, int availableSearchKeys, long friendId) {
        return new ByteWriter().u8(result).i32(value).u8(availableSearchKeys).u32(friendId).toByteArray();
    }

    /** WormStructure (length-prefixed) owned by the profile; a new profile uses raceId 2 (Boxer) in lobby and learning. */
    private static byte[] worm(PlayerProfile profile) {
        PlayerProfile.Worm worm = profile.worm;
        return worm(profile.id, worm.armor, worm.attack, worm.level, worm.experience, worm.hatId, worm.raceId,
                worm.skin, worm.artifactId, worm.name, worm.teamMemberType, worm.isActive);
    }

    /** Hired team member (UserProfileStructure.wormsGroup entry after the owner): ownerId = member's profile id. */
    private static byte[] teamMemberWorm(PlayerProfile.TeamMember m) {
        return worm(m.profileId, m.armor, m.attack, m.level, m.experience, m.hatId, m.raceId, 0, m.artifactId, m.name,
                m.teamMemberType, m.isActive);
    }

    private static byte[] worm(long ownerId, int armor, int attack, int level, int experience, int hatId, int raceId,
                               int skin, int artifactId, String name, int teamMemberType, boolean isActive) {
        byte[] fields = new ByteWriter()
                .i32((int) ownerId)                              // ownerId
                .u8(armor)                                       // armor
                .u8(attack)                                      // attack
                .u8(level)                                       // level
                .i32(experience)                                 // experience
                .u16(hatId)                                      // hatId
                .u8(raceId)                                      // raceId (2 = Boxer by default; race 0 has no char graphics)
                .u8(skin)                                        // skin
                .u16(artifactId)                                 // artifactId
                .utf(STEAM_SOCIAL_SERVER_CODE + "#" + ownerId)   // socialOwnerIds
                .utf(name)                                       // name
                .u16(teamMemberType)                             // teamMemberType
                .u8(isActive ? 1 : 0)                            // isActive
                .toByteArray();
        return new ByteWriter().u16(fields.length).bytes(fields).toByteArray();
    }

    /**
     * SimpleProfileStructure (SimpleProfileStructureBinarySerializer) for GetFriendsForBossResult: id, name, armor,
     * attack, level, money, realMoney, reactionRate, rating, groupCount, hatId, raceId, artifactId, socialOwnerIds,
     * clanMember (ClanMemberStructure or null), rank byte, skin byte, vipExpiryTime int.
     */
    public static byte[] simpleProfile(PlayerProfile p, Clan clan) {
        ByteWriter out = new ByteWriter()
                .i32((int) p.id)
                .utf(p.worm.name)
                .i32(p.worm.armor)
                .i32(p.worm.attack)
                .i32(p.worm.level)
                .i32(p.money)
                .i32(p.realMoney)
                .i32(p.reactionRate)
                .i32(p.rating)
                .i32(1) // groupCount: the starter team has one worm
                .u16(p.worm.hatId)
                .u16(p.worm.raceId)
                .u16(p.worm.artifactId)
                .utf(STEAM_SOCIAL_SERVER_CODE + "#" + p.id);
        Clan.Member member = clan == null ? null : clan.member((int) p.id);
        if (member == null) {
            out.u16(0); // clanMember: null structure
        } else {
            byte[] cm = ClanPayloads.clanMemberStructure(clan, member);
            out.u16(cm.length).bytes(cm);
        }
        return out.u8(0) // rank (SimpleProfileStructure.rank)
                .u8(p.worm.skin)
                .i32(p.rentedActiveUntil) // vipExpiryTime
                .toByteArray();
    }

    /**
     * GetFriendsForBossResult (1093): SimpleProfileStructure[] profiles (structure array: short count + short length
     * + fields each) + short[] states (short count + shorts; 0 = STATE_SUCCESS, 1 = STATE_EXCEED_BATTLES,
     * 2 = STATE_MISSION_LOCKED).
     */
    public static byte[] getFriendsForBossResult(List<byte[]> simpleProfiles, int[] states) {
        ByteWriter out = new ByteWriter().u16(simpleProfiles.size());
        for (byte[] profile : simpleProfiles) {
            out.u16(profile.length).bytes(profile);
        }
        out.u16(states.length);
        for (int state : states) {
            out.u16(state);
        }
        return out.toByteArray();
    }

    /** ProfilesResult (10005): UserProfileStructure[] (structure vector: short count + short length + fields each). */
    public static byte[] profilesResult(List<byte[]> profileStructures) {
        ByteWriter out = new ByteWriter().u16(profileStructures.size());
        for (byte[] structure : profileStructures) {
            out.u16(structure.length).bytes(structure);
        }
        return out.toByteArray();
    }

    /** One UserProfileStructure payload (without the outer short length prefix) for GetProfiles responses. */
    public static byte[] userProfileStructure(PlayerProfile profile, Clan clan) {
        return userProfile(profile, clan);
    }

    /** UserProfileStructure built from the persistent profile (clan != null adds UserProfileStructure.clanMember). */
    private static byte[] userProfile(PlayerProfile profile, Clan clan) {
        byte[] rented = new ByteWriter()
                .i32(profile.rentedActiveUntil)                  // activeUntil
                .u16(profile.rentedWeapons.size()).bytes(shortArray(profile.rentedWeapons)) // weapons (short array)
                .u16(profile.rentedStuff.size()).bytes(shortArray(profile.rentedStuff))     // stuff (short array)
                .toByteArray();
        ByteWriter out = new ByteWriter()
                .u32(profile.id)                                 // id
                .i32(profile.money)                              // money
                .i32(profile.realMoney)                          // realMoney
                .i32(profile.rating)                             // rating
                .u16(1 + profile.team.size()).bytes(worm(profile)); // wormsGroup[]: owner's worm + hired team members
        for (PlayerProfile.TeamMember member : profile.team) {
            out.bytes(teamMemberWorm(member));
        }
        out.u16(profile.weapons.size());                    // weaponRecordList (id/count pairs)
        for (Map.Entry<Integer, Integer> e : profile.weapons.entrySet()) {
            out.u16(e.getKey()).u16(e.getValue());
        }
        out.u16(profile.stuff.size()).bytes(shortArray(profile.stuff)); // stuff (short array)
        out.u16(profile.temporalItems.size() * 6);           // temporalStuff: byte length, 6 bytes per item
        for (PlayerProfile.TemporalItem item : profile.temporalItems) {
            out.u16(item.stuffId).i32(item.expireDate);      // short stuffId + int expireDate (Unix seconds)
        }
        out.i32(profile.reactionRate);                       // reactionRate
        out.utf(STEAM_SOCIAL_SERVER_CODE + "#" + profile.id); // socialIds
        out.u16(profile.recipes.size()).bytes(shortArray(profile.recipes)); // recipes (short array)
        Clan.Member member = clan == null ? null : clan.member((int) profile.id);
        // clanMember: ClanMemberStructure; never null — the client dereferences it after LoginClanEnterAccount
        byte[] clanMember = ClanPayloads.clanMemberStructure(member == null ? null : clan, member);
        out.u16(1).bytes(clanMember); // writeStructure flag (short 1 = non-null; the client's readStructure checks == 0)
        out.u8(0);                                           // extraGroupSlotsCount
        out.u16(rented.length).bytes(rented);                // rentedItems: RentedItemsStructure (must not be null)
        out.i32(profile.rankPoints);                         // rankPoints
        out.u8(profile.bestRank);                            // bestRank
        return out.toByteArray();
    }

    private static byte[] shortArray(List<Integer> values) {
        ByteWriter out = new ByteWriter();
        for (int value : values) {
            out.u16(value);
        }
        return out.toByteArray();
    }

    /** ClanInviteStructure fields (no structure length prefix): ClanInviteStructureBinarySerializer. */
    public static byte[] clanInviteFields(PlayerProfile.ClanInvite inv) {
        byte[] emblem = new ByteWriter().u16(inv.clanEmblem.size()).bytes(uintVector(inv.clanEmblem)).toByteArray();
        return new ByteWriter()
                .i32(inv.clanId)
                .utf(inv.clanName == null ? "" : inv.clanName)
                .u16(emblem.length).bytes(emblem) // short byteLen + uint vector (count + uint32 each)
                .u32(inv.inviterId)
                .utf(inv.inviterSocialId == null || inv.inviterSocialId.isEmpty() ? "12#" + inv.inviterId : inv.inviterSocialId)
                .u16(inv.inviterRank)
                .utf(inv.inviterName == null ? "" : inv.inviterName)
                .i32(inv.inviteDate)
                .toByteArray();
    }

    /** EnterAccount.invites (structure vector): short count, then per invite short 1 + ClanInviteStructure fields. */
    public static byte[] inviteVector(PlayerProfile profile) {
        ByteWriter out = new ByteWriter().u16(profile.invites.size());
        for (PlayerProfile.ClanInvite inv : profile.invites) {
            out.u16(1).bytes(clanInviteFields(inv));
        }
        return out.toByteArray();
    }

    /** InviteFriendToClan (94, server -> client push): short 1 + ClanInviteStructure fields (unsigned). */
    public static byte[] inviteFriendToClan(PlayerProfile.ClanInvite inv) {
        return new ByteWriter().u16(1).bytes(clanInviteFields(inv)).toByteArray();
    }

    private static byte[] uintVector(java.util.List<Integer> values) {
        ByteWriter out = new ByteWriter();
        for (Integer value : values) {
            out.u32(value == null ? 0 : value);
        }
        return out.toByteArray();
    }
}
