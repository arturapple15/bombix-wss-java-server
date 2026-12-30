package ru.wormix.bombix.server.store;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Persistent player profile (players/&lt;profileId&gt;.json). Mirrors the client's UserProfileStructure
 * (wormsGroup, money, realMoney, weaponRecordList, stuff, recipes, rentedItems) plus achievements and
 * battle/learning progress. Contains no secrets.
 */
public final class PlayerProfile {
    /** Experience needed to reach the next level (index = current level); copied from the client level table. */
    static final int[] EXP_TO_NEXT = {
            0, 20, 40, 70, 100, 130, 160, 190, 220, 250, 280, 310, 340, 370, 400, 430, 470, 510, 550, 590,
            630, 670, 710, 750, 790, 830, 930, 1030, 1130, 1230, 1330, 1430, 1530, 1640, 1750, 1860, 1970,
            2080, 2190, 2300, 2450, 2600, 2750, 2900, 3050, 3200, 3350, 3500, 3650, 3800, 4000, 4200, 4400,
            4600, 4800, 5000, 5200, 5400, 5600, 5800, 6000, 6250, 6500, 6750, 7000, 7250, 7500, 7750, 8000,
            8250, 8500, 8750, 9000, 9320, 9640, 9960, 10280, 10600, 10920, 11240, 11560, 11880, 12200, 12600,
            13000, 13400, 13800, 14200, 14600, 15000, 15600, 16200, 16800, 17400, 18000, 18800, 19600, 20400,
            21200, 22000
    };
    /** Starter balance of a fresh profile: 10000 foozles and 50 rubies (existing saves keep their own values). */
    public static final int STARTER_MONEY = 10000;
    public static final int STARTER_REAL_MONEY = 50;
    /** Starter race of a new profile (and therefore of the learning missions -1..-5): 2 = Boxer (client §_-R2P§). */
    public static final int DEFAULT_RACE_ID = 2;
    /** Level-up bonus ({@code §_-t1j§.§_-SF§} and {@code §_-t1j§.§_-UL§} in the client). */
    public static final int LEVEL_UP_MONEY = 150;
    /** Stat point pool of a fresh profile: the client's {@code §_-N1X§} total (60), free = total - armor - attack. */
    public static final int STARTER_STAT_POINTS = 60;
    /** Extra unspent stat points granted for every level gained (server-side extension; the client shows 60 - armor - attack). */
    public static final int LEVEL_UP_POINTS = 2;
    /** Rating leagues (client §_-rO§.§_-y1z§ and §_-t4§.§_-E1§): minimum rating per league, lowest first. */
    public static final int[] LEAGUE_MIN_RATING = {10, 50, 200, 500, 2000, 10000};
    /** Localization keys of the leagues (rating < 10 has no league). */
    public static final String[] LEAGUE_KEYS = {"LOWER_RATING_LEAGUE", "FIGHTER_RATING_LEAGUE",
            "VETERAN_RATING_LEAGUE", "MASTER_RATING_LEAGUE", "ACE_RATING_LEAGUE", "RUBY_RATING_LEAGUE"};

    /** League index 0..5 for the rating, or -1 when the rating is below the first league (10). */
    public static int leagueForRating(int rating) {
        for (int i = LEAGUE_MIN_RATING.length - 1; i >= 0; i--) {
            if (rating >= LEAGUE_MIN_RATING[i]) {
                return i;
            }
        }
        return -1;
    }

    public static String leagueKey(int league) {
        return league >= 0 && league < LEAGUE_KEYS.length ? LEAGUE_KEYS[league] : "";
    }

    static int levelUpRubies(int level) {
        if (level > 30) {
            return level % 10 == 0 ? 10 : 1;
        }
        return 0;
    }

    /**
     * Client level-up reward table (config.§_-R20§.§_-x16§(level)): new level -> {weaponId, count}, where -1 is an
     * infinite weapon and a positive count is added to the owned shots/uses (client §_-tw§.§_-YM§/§_-YL§).
     */
    static final int[][][] LEVEL_REWARD_WEAPONS = {
            {}, {}, {{11, 2}}, {{45, -1}, {16, -1}}, {{5, -1}, {29, -1}, {14, -1}},
            {{9, -1}, {34, -1}, {42, -1}}, {{10, -1}, {11, 2}, {33, -1}}, {{44, -1}, {53, -1}, {38, -1}},
            {{35, -1}, {27, 2}}, {{23, -1}, {66, 2}}, {{52, -1}, {43, 2}}, {{55, -1}, {28, 2}},
            {{63, 3}}, {{50, -1}, {56, 2}}, {{51, 2}}, {{27, 2}}, {{32, 2}}, {{58, 2}},
            {{11, 3}}, {{66, 2}}, {{36, 2}}, {{67, 2}}, {{24, 2}}, {{64, 3}}, {{32, 3}},
            {{36, 2}}, {{64, 3}}, {{67, 3}}, {{63, 3}}, {{64, 2}, {62, 3}}, {{32, 2}, {28, 2}}
    };

    /** Weapons granted for reaching the given level; empty when the client table has no entry. */
    public static int[][] levelRewardWeapons(int level) {
        return level >= 0 && level < LEVEL_REWARD_WEAPONS.length ? LEVEL_REWARD_WEAPONS[level] : new int[0][];
    }

    /** One worm of UserProfileStructure.wormsGroup (own worm has ownerId == id). */
    public static final class Worm {
        public int armor;
        public int attack;
        public int level = 1;
        public int experience;
        public int hatId;
        public int raceId = DEFAULT_RACE_ID;
        public int skin;
        public int artifactId;
        public String name = "Player";
        public int teamMemberType;
        public boolean isActive = true;
    }

    public long id;
    public int money = STARTER_MONEY;
    public int realMoney = STARTER_REAL_MONEY;
    public int rating;
    /** League index derived from rating (0..5, -1 = none); the client computes it itself from EnterAccount.rating. */
    public int league = -1;
    /** Last reported rating place (GetRatingResult.oldPlace on the next call). */
    public int lastPlace;
    public int reactionRate;
    /** Clan id (clans/&lt;clanId&gt;.json), 0 = not in a clan; the rank/donations live in the clan members list. */
    public int clanId;
    /** Unspent stat points distributed by DistributePoints(14) into worm.armor / worm.attack. */
    public int statPoints = STARTER_STAT_POINTS;
    public int rankPoints;
    public int bestRank;
    public int rentedActiveUntil;
    public final List<Integer> rentedWeapons = new ArrayList<>();
    public final List<Integer> rentedStuff = new ArrayList<>();
    /** Rented hats/artifacts: UserProfileStructure.temporalStuff ({stuffId, expireDate} = Unix seconds). */
    public static final class TemporalItem {
        public int stuffId;
        public int expireDate;

        public TemporalItem(int stuffId, int expireDate) {
            this.stuffId = stuffId;
            this.expireDate = expireDate;
        }
    }

    public final List<TemporalItem> temporalItems = new ArrayList<>();
    public Worm worm = new Worm();

    /**
     * Hired team members (AddToGroup(12)): a local friend/clanmate profile id, or a bot id from BotCatalog
     * (negative, teamMemberType 4), hired into the squad. Sent in UserProfileStructure.wormsGroup after the
     * owner's worm (ownerId = profileId, teamMemberType 1 = friend, 2/3 = clanmate, 4 = bot/mercenary).
     */
    public static final class TeamMember {
        public long profileId;
        public String name = "Player";
        public int teamMemberType = 1;
        public int raceId = DEFAULT_RACE_ID;
        public int hatId;
        public int artifactId;
        public int level = 1;
        public int armor;
        public int attack;
        public int experience;
        public boolean isActive = true;
    }

    public final List<TeamMember> team = new ArrayList<>();
    /** weaponRecordList: weapon id -> count (-1 = infinite). Insertion ordered. */
    public final Map<Integer, Integer> weapons = new LinkedHashMap<>();
    /** Weapons granted by the last award() for levels gained (weapon id -> added count or -1); for logging only. */
    public final Map<Integer, Integer> lastLevelRewardWeapons = new LinkedHashMap<>();
    /** stuff short array: hat/artifact/reagent ids owned by the profile. */
    public final List<Integer> stuff = new ArrayList<>();
    /** Craft reagents: reagent id -> count (EnterAccount.reagents dense int vector, index = reagent id). */
    public final Map<Integer, Integer> reagents = new LinkedHashMap<>();
    /** Upgraded weapon recipes (UserProfileStructure.recipes): positive recipe id = upgrade owned. */
    public final List<Integer> recipes = new ArrayList<>();
    /** Pending clan invite (EnterAccount.invites / server push InviteFriendToClan(94)); removed when joining. */
    public static final class ClanInvite {
        public int clanId;
        public String clanName = "";
        public final List<Integer> clanEmblem = new ArrayList<>();
        public long inviterId;
        public String inviterSocialId = "";
        public int inviterRank;
        public String inviterName = "";
        public int inviteDate;
    }

    public final List<ClanInvite> invites = new ArrayList<>();
    /** Achievements: index -> cumulative value. */
    public final Map<Integer, Integer> achievements = new TreeMap<>();
    public final List<Integer> boolAchievements = new ArrayList<>();
    public int investedAwardPoints;
    public int timeSequence;
    public int battlesPlayed;
    public int battlesWon;
    public int battlesDraw;
    /** Foozles earned in PvP duels (statistics index 55, WAGERS_EARNED). */
    public int wagersEarned;
    /** Foozles earned in missions/battles (statistics index 56, MISSIONS_EARNED). */
    public int missionsEarned;
    /** Bought boss-path progress (BuyUnlockMission): bosses up to this id are treated as passed in ArenaResult. */
    public int unlockedSoloMissionId;
    public int unlockedCoopMissionId;
    public final List<Integer> completedMissions = new ArrayList<>();
    public final List<Integer> completedLearning = new ArrayList<>();
    /** BuyShopItems purchases: {id, count, moneyType}. */
    public final List<Map<String, Object>> purchases = new ArrayList<>();
    /** Offline Steam payments: {productCode, orderId, transactionId}. */
    public final List<Map<String, Object>> payments = new ArrayList<>();
    /** PumpReactionRate/Rates history of this profile: friend profile id -> times pumped. */
    public final Map<Long, Integer> pumpedFriends = new LinkedHashMap<>();
    /** Who pumped this profile: {friendId, day} (day = Unix time / 86400), kept for the 3 days GetWhoPumpedReaction shows. */
    public final List<Map<String, Object>> pumpedBy = new ArrayList<>();

    public PlayerProfile(long id) {
        this.id = id;
        this.worm.name = "Player";
    }

    /** Client level-up rule (ProfileLoader.experience): threshold = EXP_TO_NEXT[level], leftover carries over. */
    public void addExperience(int exp) {
        if (exp <= 0) {
            return;
        }
        worm.experience += exp;
        while (worm.level + 1 < EXP_TO_NEXT.length && worm.experience >= EXP_TO_NEXT[worm.level]) {
            worm.experience -= EXP_TO_NEXT[worm.level];
            worm.level++;
        }
        if (worm.level + 1 < EXP_TO_NEXT.length) {
            worm.experience = Math.min(worm.experience, EXP_TO_NEXT[worm.level]);
        }
    }

    /**
     * Complex weapon level to weaponRecordList count encoding (client WeaponStructure mapping): a complex weapon
     * record stores count = -10 - level (level 1 -> -11, level 2 -> -12, ...); count -1 means the maximum level.
     */
    public static int encodeWeaponLevel(int level) {
        return -10 - Math.max(1, level);
    }

    /** Decodes a complex weapon's weaponRecordList count back to its level (1..maxLevel). */
    public static int decodeWeaponLevel(int count, int maxLevel) {
        if (count == -1) {
            return Math.max(1, maxLevel);
        }
        if (count >= -10 - maxLevel && count < -10) {
            return -count - 10;
        }
        return 1;
    }

    /**
     * Adds money and experience (with the client's level-up bonus: +150 foozles, rubies for level > 30 and the
     * client level-reward table weapons, e.g. level 2 -> DRILL id 11 x2; they are persisted in weaponRecordList).
     */
    public boolean award(int money, int exp) {
        int oldLevel = worm.level;
        this.money += money;
        addExperience(exp);
        lastLevelRewardWeapons.clear();
        for (int level = oldLevel + 1; level <= worm.level; level++) {
            this.money += LEVEL_UP_MONEY;
            this.realMoney += levelUpRubies(level);
            this.statPoints += LEVEL_UP_POINTS;
            for (int[] reward : levelRewardWeapons(level)) {
                int id = reward[0];
                int add = reward[1];
                Integer old = this.weapons.get(id);
                if (old != null && old != -1 && old < 0) {
                    continue; // complex weapon encoding (-10-level): never overwritten by a level reward
                }
                if (add == -1 || (old != null && old == -1)) {
                    this.weapons.put(id, -1);
                    lastLevelRewardWeapons.put(id, -1);
                } else {
                    this.weapons.put(id, (old == null ? 0 : old) + add);
                    lastLevelRewardWeapons.merge(id, add, Integer::sum);
                }
            }
        }
        return worm.level > oldLevel;
    }

    /**
     * ArenaResult.curSoloMissionId: progress of the solo mission list (client {@code §_-N1o§().§_-91k§}).
     * Solo bosses have ids 1..27 (§_-32m§.FARMER = 1, Hunter = 2, ...): once a boss is defeated the last contiguous
     * completed boss id is returned (boss 1 -&gt; client offers boss 2, client §_-x1k§.§_-32J§). Before any boss it
     * drives the learning mission picker ({@code §_-623§.§_-Z15§}): 0 when nothing is done, otherwise the last
     * contiguous completed learning mission (-1 after -1, ..., -5 after all five).
     */
    public int curSoloMissionId() {
        int boss = 0;
        for (int id = 1; id <= 27; id++) {
            if (!completedMissions.contains(id)) {
                break;
            }
            boss = id;
        }
        boss = Math.max(boss, Math.min(26, unlockedSoloMissionId)); // bought path: boss unlockedSoloMissionId+1 is open
        if (boss > 0) {
            return boss;
        }
        int last = 0;
        for (int id = -1; id >= -5; id--) {
            if (!completedLearning.contains(id)) {
                break;
            }
            last = id;
        }
        return last;
    }

    /**
     * ArenaResult.curCooperativeMissionId for the big boss list 101..106 (client {@code §_-9b§().§_-91k§}): 0 when
     * none is done, otherwise the last contiguous completed one. No daily cooldown is applied to them either.
     */
    public int curBossMissionId() {
        int last = 0;
        for (int id = 101; id <= 106; id++) {
            if (!completedMissions.contains(id)) {
                break;
            }
            last = id;
        }
        return Math.max(last, Math.min(105, unlockedCoopMissionId));
    }

    /**
     * Statistics tab values (achievement indices 50..56 of client {@code §_-Dy§}) derived from the profile fields:
     * PVP_PLAYED, PVP_WON, PVP_DRAWS, MISSIONS_PLAYED, MISSIONS_WON, WAGERS_EARNED, MISSIONS_EARNED. Kills by race and
     * other counters stay as stored by IncreaseAchievements(3003) (0 when never reported).
     */
    public Map<Integer, Integer> computedStatistics() {
        Map<Integer, Integer> stats = new LinkedHashMap<>();
        putStat(stats, 50, battlesPlayed);                                   // PVP_PLAYED
        putStat(stats, 51, battlesWon);                                      // PVP_WON
        putStat(stats, 52, battlesDraw);                                     // PVP_DRAWS
        putStat(stats, 53, battlesPlayed);                                   // MISSIONS_PLAYED
        putStat(stats, 54, completedMissions.size() + completedLearning.size()); // MISSIONS_WON
        putStat(stats, 55, wagersEarned);                                    // WAGERS_EARNED
        putStat(stats, 56, missionsEarned);                                  // MISSIONS_EARNED
        return stats;
    }

    private static void putStat(Map<Integer, Integer> stats, int index, int value) {
        if (value > 0) {
            stats.put(index, value);
        }
    }

    public Map<String, Object> toJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("id", id);
        root.put("money", money);
        root.put("realMoney", realMoney);
        this.league = leagueForRating(rating);
        root.put("rating", rating);
        root.put("league", league);
        root.put("lastPlace", lastPlace);
        root.put("reactionRate", reactionRate);
        root.put("clanId", clanId);
        root.put("statPoints", statPoints);
        root.put("rankPoints", rankPoints);
        root.put("bestRank", bestRank);

        Map<String, Object> rented = new LinkedHashMap<>();
        rented.put("activeUntil", rentedActiveUntil);
        rented.put("weapons", rentedWeapons);
        rented.put("stuff", rentedStuff);
        root.put("rentedItems", rented);

        Map<String, Object> w = new LinkedHashMap<>();
        w.put("ownerId", id);
        w.put("armor", worm.armor);
        w.put("attack", worm.attack);
        w.put("level", worm.level);
        w.put("experience", worm.experience);
        w.put("hatId", worm.hatId);
        w.put("raceId", worm.raceId);
        w.put("skin", worm.skin);
        w.put("artifactId", worm.artifactId);
        w.put("name", worm.name);
        w.put("teamMemberType", worm.teamMemberType);
        w.put("isActive", worm.isActive);
        List<Object> worms = new ArrayList<>();
        worms.add(w);
        root.put("wormsGroup", worms);
        List<Object> teamJson = new ArrayList<>();
        for (TeamMember m : team) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("profileId", m.profileId);
            t.put("name", m.name);
            t.put("teamMemberType", m.teamMemberType);
            t.put("raceId", m.raceId);
            t.put("hatId", m.hatId);
            t.put("artifactId", m.artifactId);
            t.put("level", m.level);
            t.put("armor", m.armor);
            t.put("attack", m.attack);
            t.put("experience", m.experience);
            t.put("isActive", m.isActive);
            teamJson.add(t);
        }
        root.put("team", teamJson);

        List<Object> weaponList = new ArrayList<>();
        for (Map.Entry<Integer, Integer> e : weapons.entrySet()) {
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("id", e.getKey());
            rec.put("count", e.getValue());
            weaponList.add(rec);
        }
        root.put("weaponRecordList", weaponList);
        root.put("stuff", stuff);
        List<Object> temporal = new ArrayList<>();
        for (TemporalItem item : temporalItems) {
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("stuffId", item.stuffId);
            rec.put("expireDate", item.expireDate);
            temporal.add(rec);
        }
        root.put("temporalStuff", temporal);
        Map<String, Object> reagentMap = new LinkedHashMap<>();
        for (Map.Entry<Integer, Integer> e : reagents.entrySet()) {
            reagentMap.put(String.valueOf(e.getKey()), e.getValue());
        }
        root.put("reagents", reagentMap);
        root.put("recipes", recipes);
        List<Object> inviteList = new ArrayList<>();
        for (ClanInvite inv : invites) {
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("clanId", inv.clanId);
            rec.put("clanName", inv.clanName);
            rec.put("clanEmblem", inv.clanEmblem);
            rec.put("profileId", inv.inviterId);
            rec.put("stringProfileId", inv.inviterSocialId);
            rec.put("rank", inv.inviterRank);
            rec.put("name", inv.inviterName);
            rec.put("inviteDate", inv.inviteDate);
            inviteList.add(rec);
        }
        root.put("invites", inviteList);

        List<Object> ach = new ArrayList<>();
        for (Map.Entry<Integer, Integer> e : achievements.entrySet()) {
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("index", e.getKey());
            rec.put("value", e.getValue());
            ach.add(rec);
        }
        root.put("achievements", ach);
        root.put("boolAchievements", boolAchievements);
        root.put("investedAwardPoints", investedAwardPoints);
        root.put("timeSequence", timeSequence);

        root.put("battlesPlayed", battlesPlayed);
        root.put("battlesWon", battlesWon);
        root.put("battlesDraw", battlesDraw);
        root.put("wagersEarned", wagersEarned);
        root.put("missionsEarned", missionsEarned);
        root.put("unlockedSoloMissionId", unlockedSoloMissionId);
        root.put("unlockedCoopMissionId", unlockedCoopMissionId);
        root.put("completedMissions", completedMissions);
        root.put("completedLearning", completedLearning);
        root.put("purchases", purchases);
        root.put("payments", payments);
        Map<String, Object> pumped = new LinkedHashMap<>();
        for (Map.Entry<Long, Integer> e : pumpedFriends.entrySet()) {
            pumped.put(String.valueOf(e.getKey()), e.getValue());
        }
        root.put("pumpedFriends", pumped);
        root.put("pumpedBy", pumpedBy);
        return root;
    }

    @SuppressWarnings("unchecked")
    public static PlayerProfile fromJson(Object parsed) {
        if (!(parsed instanceof Map<?, ?> raw)) {
            throw new IllegalArgumentException("Profile JSON root must be an object");
        }
        Map<String, Object> json = (Map<String, Object>) raw;
        PlayerProfile p = new PlayerProfile(num(json, "id", 0));
        p.money = num(json, "money", STARTER_MONEY);
        p.realMoney = num(json, "realMoney", STARTER_REAL_MONEY);
        p.rating = num(json, "rating", 0);
        p.league = leagueForRating(p.rating); // always derived from rating so edited saves stay consistent
        p.lastPlace = num(json, "lastPlace", 0);
        p.reactionRate = num(json, "reactionRate", 0);
        p.clanId = num(json, "clanId", 0);
        p.rankPoints = num(json, "rankPoints", 0);
        p.bestRank = num(json, "bestRank", 0);
        if (json.get("rentedItems") instanceof Map<?, ?> rented) {
            p.rentedActiveUntil = num(rented, "activeUntil", 0);
            addInts(p.rentedWeapons, rented.get("weapons"));
            addInts(p.rentedStuff, rented.get("stuff"));
        }
        if (json.get("wormsGroup") instanceof List<?> worms && !worms.isEmpty() && worms.get(0) instanceof Map<?, ?> w) {
            p.worm.armor = num(w, "armor", 0);
            p.worm.attack = num(w, "attack", 0);
            p.worm.level = Math.max(1, num(w, "level", 1));
            p.worm.experience = num(w, "experience", 0);
            p.worm.hatId = num(w, "hatId", 0);
            p.worm.raceId = num(w, "raceId", DEFAULT_RACE_ID);
            p.worm.skin = num(w, "skin", 0);
            p.worm.artifactId = num(w, "artifactId", 0);
            p.worm.name = str(w, "name", "Player");
            p.worm.teamMemberType = num(w, "teamMemberType", 0);
            p.worm.isActive = !Boolean.FALSE.equals(w.get("isActive"));
        }
        // Saves without statPoints get the client's free pool (60 - already distributed armor/attack).
        p.statPoints = Math.max(0, num(json, "statPoints",
                STARTER_STAT_POINTS - p.worm.armor - p.worm.attack));
        if (json.get("weaponRecordList") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> rec) {
                    p.weapons.put(num(rec, "id", 0), num(rec, "count", 0));
                }
            }
        }
        addInts(p.stuff, json.get("stuff"));
        if (json.get("temporalStuff") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> rec) {
                    p.temporalItems.add(new TemporalItem(num(rec, "stuffId", 0), num(rec, "expireDate", 0)));
                }
            }
        }
        if (json.get("reagents") instanceof Map<?, ?> reagentMap) {
            for (Map.Entry<?, ?> e : reagentMap.entrySet()) {
                try {
                    int reagentId = Integer.parseInt(String.valueOf(e.getKey()));
                    if (e.getValue() instanceof Number n && n.intValue() > 0) {
                        p.reagents.put(reagentId, n.intValue());
                    }
                } catch (NumberFormatException ignored) {
                    // skip a non-numeric key from a hand-edited save
                }
            }
        }
        addInts(p.recipes, json.get("recipes"));
        if (json.get("invites") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> rec) {
                    ClanInvite inv = new ClanInvite();
                    inv.clanId = num(rec, "clanId", 0);
                    inv.clanName = str(rec, "clanName", "");
                    if (rec.get("clanEmblem") instanceof List<?> emblem) {
                        for (Object e : emblem) {
                            inv.clanEmblem.add(((Number) e).intValue());
                        }
                    }
                    inv.inviterId = num(rec, "profileId", 0);
                    inv.inviterSocialId = str(rec, "stringProfileId", inv.inviterId == 0 ? "" : "12#" + inv.inviterId);
                    inv.inviterRank = num(rec, "rank", 0);
                    inv.inviterName = str(rec, "name", "");
                    inv.inviteDate = num(rec, "inviteDate", 0);
                    if (inv.clanId != 0) {
                        p.invites.add(inv);
                    }
                }
            }
        }
        if (json.get("achievements") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> rec) {
                    p.achievements.put(num(rec, "index", 0), num(rec, "value", 0));
                }
            }
        }
        addInts(p.boolAchievements, json.get("boolAchievements"));
        p.investedAwardPoints = num(json, "investedAwardPoints", 0);
        p.timeSequence = num(json, "timeSequence", 0);
        p.battlesPlayed = num(json, "battlesPlayed", 0);
        p.battlesWon = num(json, "battlesWon", 0);
        p.battlesDraw = num(json, "battlesDraw", 0);
        p.wagersEarned = num(json, "wagersEarned", 0);
        p.missionsEarned = num(json, "missionsEarned", 0);
        p.unlockedSoloMissionId = num(json, "unlockedSoloMissionId", 0);
        p.unlockedCoopMissionId = num(json, "unlockedCoopMissionId", 0);
        addInts(p.completedMissions, json.get("completedMissions"));
        addInts(p.completedLearning, json.get("completedLearning"));
        addObjects(p.purchases, json.get("purchases"));
        addObjects(p.payments, json.get("payments"));
        if (json.get("pumpedFriends") instanceof Map<?, ?> pumped) {
            for (Map.Entry<?, ?> e : pumped.entrySet()) {
                try {
                    long friendId = Long.parseLong(String.valueOf(e.getKey()));
                    if (e.getValue() instanceof Number n) {
                        p.pumpedFriends.put(friendId, n.intValue());
                    }
                } catch (NumberFormatException ignored) {
                    // skip a non-numeric key from a hand-edited save
                }
            }
        }
        addObjects(p.pumpedBy, json.get("pumpedBy"));
        if (json.get("team") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> rec) {
                    TeamMember m = new TeamMember();
                    m.profileId = num(rec, "profileId", 0);
                    m.name = str(rec, "name", "Player");
                    m.teamMemberType = num(rec, "teamMemberType", 1);
                    m.raceId = num(rec, "raceId", DEFAULT_RACE_ID);
                    m.hatId = num(rec, "hatId", 0);
                    m.artifactId = num(rec, "artifactId", 0);
                    m.level = Math.max(1, num(rec, "level", 1));
                    m.armor = num(rec, "armor", 0);
                    m.attack = num(rec, "attack", 0);
                    m.experience = num(rec, "experience", 0);
                    m.isActive = !Boolean.FALSE.equals(rec.get("isActive"));
                    if (m.profileId != 0) {
                        p.team.add(m);
                    }
                }
            }
        }
        return p;
    }

    private static int num(Map<?, ?> map, String key, int def) {
        Object v = map.get(key);
        return v instanceof Number n ? n.intValue() : def;
    }

    private static String str(Map<?, ?> map, String key, String def) {
        Object v = map.get(key);
        return v instanceof String s ? s : def;
    }

    private static void addInts(List<Integer> target, Object value) {
        if (value instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Number n) {
                    target.add(n.intValue());
                }
            }
        }
    }

    private static void addObjects(List<Map<String, Object>> target, Object value) {
        if (value instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : m.entrySet()) {
                        copy.put(String.valueOf(e.getKey()), e.getValue());
                    }
                    target.add(copy);
                }
            }
        }
    }
}
