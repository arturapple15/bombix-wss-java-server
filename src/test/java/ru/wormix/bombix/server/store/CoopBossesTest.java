package ru.wormix.bombix.server.store;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoopBossesTest {
    @Test
    void coopBossRewardsMatchClientConfig() {
        assertTrue(CoopBosses.isCoopBoss(101));
        assertTrue(CoopBosses.isCoopBoss(106));
        assertFalse(CoopBosses.isCoopBoss(100));
        assertFalse(CoopBosses.isCoopBoss(107));
        assertEquals(6, CoopBosses.baseRewards().size());

        // Paladin 101: replay/older boss gives the base reward F 80 + 30 exp + WATERMELON/BUNKER_BUSTER shots + BOSS_PALADIN.
        CoopBosses.Reward paladinBase = CoopBosses.rewardFor(101, 101);
        assertNotNull(paladinBase);
        assertEquals("Paladin", paladinBase.name());
        assertEquals(80, paladinBase.money());
        assertEquals(0, paladinBase.realMoney());
        assertEquals(30, paladinBase.exp());
        assertArrayEquals(new int[]{24, 58}, paladinBase.weaponIds());
        assertArrayEquals(new int[]{1, 1}, paladinBase.weaponCounts());
        assertArrayEquals(new int[]{1068}, paladinBase.stuffIds());
        assertFalse(CoopBosses.isNext(101, 101), "101 is already completed -> base reward");
        assertFalse(CoopBosses.isNext(101, 105));

        // Next coop boss 101 (progress 0 or 100): second reward set 1 ruby + 60 exp + doubled weapons + BOSS_PALADIN.
        CoopBosses.Reward paladinNext = CoopBosses.rewardFor(101, 0);
        assertNotNull(paladinNext);
        assertTrue(CoopBosses.isNext(101, 0));
        assertTrue(CoopBosses.isNext(101, 100));
        assertEquals(0, paladinNext.money());
        assertEquals(1, paladinNext.realMoney());
        assertEquals(60, paladinNext.exp());
        assertArrayEquals(new int[]{24, 58}, paladinNext.weaponIds());
        assertArrayEquals(new int[]{2, 2}, paladinNext.weaponCounts());
        assertArrayEquals(new int[]{1068}, paladinNext.stuffIds());

        for (int id = 101; id <= 106; id++) {
            CoopBosses.Reward next = CoopBosses.rewardFor(id, id - 1);
            CoopBosses.Reward base = CoopBosses.rewardFor(id, id);
            assertNotNull(next, "next reward for " + id);
            assertNotNull(base, "base reward for " + id);
            assertTrue(CoopBosses.isNext(id, id - 1), "boss " + id + " with progress " + (id - 1) + " is next");
            assertFalse(CoopBosses.isNext(id, id), "boss " + id + " with progress " + id + " is a replay");
            assertEquals(id <= 102 ? 1 : 2, next.realMoney(), "second reward rubies for " + id);
            assertEquals(0, next.money(), "second reward has no foozles for " + id);
            assertTrue(base.money() >= 80 && base.exp() >= 30, "base reward for " + id);
            assertEquals(1, base.stuffIds().length, "artifact/hat for " + id);
        }
        assertNull(CoopBosses.rewardFor(1, 0));
        assertNull(CoopBosses.rewardFor(107, 0));
    }
}
