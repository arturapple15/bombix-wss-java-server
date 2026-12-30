package ru.wormix.bombix.server.store;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Client level-up reward table (config.§_-R20§.§_-x16§): level 2 -> DRILL 11 x2 and all levels 2..30. */
class PlayerProfileLevelRewardsTest {
    @Test
    void levelTwoGrantsDrillAndAllLevelsTwoToThirtyAreAppliedInOrder() {
        PlayerProfile p = new PlayerProfile(10001);
        Map<Integer, Integer> expected = new LinkedHashMap<>();
        for (int level = 2; level <= 30; level++) {
            assertTrue(p.award(0, PlayerProfile.EXP_TO_NEXT[level - 1]), "level up to " + level);
            assertEquals(level, p.worm.level);
            assertEquals(0, p.worm.experience);
            Map<Integer, Integer> expectedThisLevel = new LinkedHashMap<>();
            for (int[] reward : PlayerProfile.levelRewardWeapons(level)) {
                int id = reward[0];
                int add = reward[1];
                int old = expected.getOrDefault(id, 0);
                int merged = add == -1 || old == -1 ? -1 : old + add;
                expected.put(id, merged);
                expectedThisLevel.put(id, merged == -1 ? -1 : add);
            }
            assertEquals(expectedThisLevel, p.lastLevelRewardWeapons, "weapons logged for level " + level);
            if (level == 2) {
                assertEquals(2, p.weapons.get(11), "level 2 grants DRILL id 11 x2");
            }
            if (level == 6) {
                assertEquals(4, p.weapons.get(11), "level 6 grants DRILL x2 again -> 4 uses");
            }
            if (level == 18) {
                assertEquals(7, p.weapons.get(11), "level 18 grants DRILL x3 -> 7 uses");
            }
        }
        assertEquals(expected, p.weapons, "weaponRecordList matches the client level table for levels 1..30");
        assertEquals(-1, p.weapons.get(45), "level 3 SHURIKEN infinite");
        assertEquals(-1, p.weapons.get(16), "level 3 PNEUMATIC_DRILL infinite");
        assertEquals(4, p.weapons.get(66), "ANTIFREEZE 66: +2 (level 9) +2 (level 19)");
        assertEquals(4, p.weapons.get(27), "AIR_STRIKE 27: +2 (level 8) +2 (level 15)");
        assertEquals(6, p.weapons.get(63), "HOPPING_BAZOOKA 63: +3 (level 12) +3 (level 28)");
        assertEquals(7, p.weapons.get(32), "FIREWORK 32: +2 (16) +3 (24) +2 (30)");
        assertEquals(8, p.weapons.get(64), "HELICOPTER 64: +3 (23) +3 (26) +2 (29)");
        for (Map.Entry<Integer, Integer> e : p.weapons.entrySet()) {
            assertTrue(e.getValue() == -1 || e.getValue() > 0, "only -1 or positive counts: " + p.weapons);
        }
        PlayerProfile back = PlayerProfile.fromJson(Json.parse(Json.stringify(p.toJson())));
        assertEquals(p.weapons, back.weapons, "level rewards survive the JSON save/load round trip");
    }

    @Test
    void levelRewardsMergeWithOwnedWeaponsAndKeepInfiniteWeaponsInfinite() {
        PlayerProfile positive = new PlayerProfile(10002);
        positive.weapons.put(11, 1); // already owns 1 DRILL use
        positive.award(0, PlayerProfile.EXP_TO_NEXT[1]);
        assertEquals(2, positive.worm.level);
        assertEquals(3, positive.weapons.get(11), "1 existing use + 2 reward = 3");

        PlayerProfile infinite = new PlayerProfile(10003);
        infinite.weapons.put(11, -1); // infinite DRILL (e.g. from a purchase/rent)
        infinite.award(0, PlayerProfile.EXP_TO_NEXT[1]);
        assertEquals(-1, infinite.weapons.get(11), "infinite DRILL stays infinite, never becomes a positive count");
        assertEquals(Map.of(11, -1), infinite.lastLevelRewardWeapons);

        // No level gained -> no reward, lastLevelRewardWeapons is cleared and weapons are untouched.
        infinite.award(0, 5);
        assertEquals(2, infinite.worm.level);
        assertTrue(infinite.lastLevelRewardWeapons.isEmpty());
        assertEquals(-1, infinite.weapons.get(11));
        assertFalse(infinite.weapons.containsKey(45));
    }
}
