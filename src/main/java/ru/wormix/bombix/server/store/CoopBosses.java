package ru.wormix.bombix.server.store;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Coop ("big") bosses 101..106 from the client coop store {@code §_-99§} / {@code §_-32m§}:
 * 101 Paladin, 102 Hacker, 103 Thieves, 104 Psionics, 105 Phantoms, 106 Archdemon.
 *
 * <p>Each record has two reward sets in the client config: base ({@code §_-21N§}: foozles + exp + weapon
 * shots + artifact/hat) and the second set ({@code §_-g1S§}: rubies + exp + doubled weapons + artifact) used
 * when the boss is the next coop boss ({@code missionId == max(100, coopProgress) + 1}, client
 * {@code §_-K2V§.§_-Q2W§} / {@code §_-Mt§}). Completed coop bosses (with bossWinAwardToken &gt; 0) remain
 * playable and give the base reward; a win adds the boss id to {@code completedMissions}.</p>
 */
public final class CoopBosses {
    public static final int OFFSET = 100;
    public static final int FIRST_ID = 101;
    public static final int LAST_ID = 106;

    /** One reward set: foozles OR rubies, exp, weapon shot counts and artifact/hat ids. */
    public record Reward(int missionId, String name, int money, int realMoney, int exp,
                         int[] weaponIds, int[] weaponCounts, int[] stuffIds) {
    }

    private static final Map<Integer, Reward> BASE = new LinkedHashMap<>();
    private static final Map<Integer, Reward> SECOND = new LinkedHashMap<>();

    private static void base(int id, String name, int money, int exp, int[] weapons, int[] counts, int stuff) {
        BASE.put(id, new Reward(id, name, money, 0, exp, weapons, counts, new int[]{stuff}));
    }

    private static void second(int id, String name, int rubies, int exp, int[] weapons, int[] counts, int stuff) {
        SECOND.put(id, new Reward(id, name, 0, rubies, exp, weapons, counts, new int[]{stuff}));
    }

    static {
        // §_-99§ records: base §_-6§(...) and second §_-6§(rubies, exp, x2 weapons, artifact/hat).
        base(101, "Paladin", 80, 30, new int[]{24, 58}, new int[]{1, 1}, 1068);          // WATERMELON, BUNKER_BUSTER, BOSS_PALADIN
        base(102, "Hacker", 80, 30, new int[]{64, 107}, new int[]{1, 1}, 1069);         // HELICOPTER, AIR_BLOCKER, BOSS_HACKER
        base(103, "Thieves", 90, 40, new int[]{72, 24, 26}, new int[]{2, 2, 2}, 1072);  // BANDAGE, WATERMELON, TELEPORT, BOSS_THIEF
        base(104, "Psionics", 90, 40, new int[]{80, 65, 28}, new int[]{2, 2, 1}, 1076); // ANTITOXIN, UFO, METEOR, BOSS_PSI_TELEPATHIST
        base(105, "Phantoms", 100, 50, new int[]{72, 75, 36}, new int[]{2, 1, 1}, 1073); // BANDAGE, BLIZZARD, CAT_STRIKE, BOSS_PHANTOM
        base(106, "Archdemon", 100, 50, new int[]{80, 67, 70}, new int[]{2, 1, 1}, 2007); // ANTITOXIN, FORCE_FIELD, ANVIL, SHIELD_ARCHDEMON
        second(101, "Paladin", 1, 60, new int[]{24, 58}, new int[]{2, 2}, 1068);
        second(102, "Hacker", 1, 60, new int[]{64, 107}, new int[]{2, 2}, 1069);
        second(103, "Thieves", 2, 80, new int[]{72, 24, 26}, new int[]{4, 3, 3}, 1072);
        second(104, "Psionics", 2, 80, new int[]{80, 65, 28}, new int[]{4, 3, 2}, 1076);
        second(105, "Phantoms", 2, 100, new int[]{72, 75, 36}, new int[]{4, 2, 2}, 1073);
        second(106, "Archdemon", 2, 100, new int[]{80, 67, 70}, new int[]{4, 2, 2}, 2007);
    }

    private CoopBosses() {
    }

    public static boolean isCoopBoss(int missionId) {
        return missionId >= FIRST_ID && missionId <= LAST_ID;
    }

    /** True when missionId is the next coop boss after coopProgress (base 100): premium (second) reward. */
    public static boolean isNext(int missionId, int coopProgress) {
        return missionId == Math.max(OFFSET, coopProgress) + 1;
    }

    /** Reward for a coop boss win: second reward for the next coop boss, base reward for replays/older bosses. */
    public static Reward rewardFor(int missionId, int coopProgress) {
        if (!isCoopBoss(missionId)) {
            return null;
        }
        return isNext(missionId, coopProgress) ? SECOND.get(missionId) : BASE.get(missionId);
    }

    public static Map<Integer, Reward> baseRewards() {
        return Collections.unmodifiableMap(BASE);
    }
}
