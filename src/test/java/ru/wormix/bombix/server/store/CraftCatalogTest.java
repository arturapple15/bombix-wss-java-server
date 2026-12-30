package ru.wormix.bombix.server.store;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftCatalogTest {
    @Test
    void catalogSizesMatchTheClientConfigs() {
        assertEquals(32, CraftCatalog.reagentCount(), "reagents 0..10, 20..26, 40..44, 50, 5001..5008");
        assertEquals(97, CraftCatalog.recipeCount(), "all weapon upgrade recipes of §_-Y2S§ (1..123, no drops)");
        assertEquals(14, CraftCatalog.equipCount(), "craftable hats/artifacts of §_-9d§");
    }

    @Test
    void everyRecipeIsWellFormedAndSledgehammerBranchesArePresent() {
        for (CraftCatalog.Recipe recipe : CraftCatalog.recipes().values()) {
            assertTrue(recipe.id() > 0 && recipe.prevUpgradeId() > 0 && recipe.upgradeId() > 0, "recipe " + recipe.id());
            assertTrue(recipe.prevUpgradeId() != recipe.upgradeId(), "recipe " + recipe.id() + " must change the weapon");
            assertTrue(recipe.requiredLevel() >= 1 && recipe.level() >= 1, "recipe " + recipe.id());
            assertEquals(recipe.reagentIds().length, recipe.reagentAmounts().length, "recipe " + recipe.id());
            assertTrue(recipe.reagentIds().length > 0, "recipe " + recipe.id() + " needs reagents");
            for (int i = 0; i < recipe.reagentIds().length; i++) {
                assertNotNull(CraftCatalog.findReagent(recipe.reagentIds()[i]), "recipe " + recipe.id() + " reagent");
                assertTrue(CraftCatalog.reagentPrice(recipe.reagentIds()[i]) > 0,
                        "recipe " + recipe.id() + " reagent " + recipe.reagentIds()[i] + " must be buyable for rubies");
                assertTrue(recipe.reagentAmounts()[i] > 0, "recipe " + recipe.id());
            }
        }
        // Recipes dropped by the old generator (no "description" / prev+upgrade via _temp_* variables in §_-Y2S§):
        // Sledgehammer ("Кувалда") branches 47 -> 393 and 47 -> 399, teleport 349 -> 350 and air blocker 107 -> 423.
        CraftCatalog.Recipe sledge1 = CraftCatalog.findRecipe(93);
        assertNotNull(sledge1);
        assertEquals(47, sledge1.prevUpgradeId(), "SLEDGEHAMMER");
        assertEquals(393, sledge1.upgradeId(), "SLEDGEHAMMER_UPG_1");
        assertEquals(1, sledge1.requiredLevel());
        assertEquals(44, sledge1.missingRubies(Map.of()), "20*100 + 8*150 + 8*150 = 4400 -> 44 rubies");
        CraftCatalog.Recipe sledge2 = CraftCatalog.findRecipe(99);
        assertNotNull(sledge2);
        assertEquals(47, sledge2.prevUpgradeId());
        assertEquals(399, sledge2.upgradeId(), "SLEDGEHAMMER_UPG_1B");
        assertEquals(63, sledge2.missingRubies(Map.of()), "25*50 + 25*100 + 25*100 = 6250 -> 63 rubies");
        assertEquals(349, CraftCatalog.findRecipe(50).prevUpgradeId(), "EMERGENCY_TELEPORT_UPG_1");
        assertEquals(350, CraftCatalog.findRecipe(50).upgradeId(), "EMERGENCY_TELEPORT_UPG_2");
        assertEquals(107, CraftCatalog.findRecipe(123).prevUpgradeId(), "AIR_BLOCKER");
        assertEquals(423, CraftCatalog.findRecipe(123).upgradeId(), "AIR_BLOCKER_UPG_1B");
        assertEquals(50, CraftCatalog.findRecipe(123).missingRubies(Map.of()));
    }

    @Test
    void recipesAndEquipsNeverTouchConsumableOrInfiniteWeaponsIncorrectly() {
        // Client §_-mr§ consumable weapons (infinite=false): DRILL 11, BANDAGE 72, ANTITOXIN 80 + hidden special ones.
        java.util.Set<Integer> consumables = java.util.Set.of(11, 72, 80, 84, 93, 101, 103, 104);
        for (int id : consumables) {
            assertNotNull(ShopCatalog.find(id), "consumable weapon " + id);
            assertFalse(ShopCatalog.find(id).infinite(), "consumable weapon " + id + " has infinite=false");
            assertFalse(ShopCatalog.find(id).complex());
            assertEquals(1, ShopCatalog.find(id).maxLevel());
        }
        // Every recipe input/output that is a shop weapon must be an infinite (non-consumable) weapon:
        // UpgradeWeapon/DowngradeWeapon write count -1 via CraftUtil.addUpgradedWeaponInBackpack.
        for (CraftCatalog.Recipe recipe : CraftCatalog.recipes().values()) {
            for (int id : new int[]{recipe.prevUpgradeId(), recipe.upgradeId()}) {
                assertFalse(consumables.contains(id), "recipe " + recipe.id() + " must not touch consumable " + id);
                ShopCatalog.Item item = ShopCatalog.find(id);
                if (item != null) {
                    assertEquals(ShopCatalog.Kind.WEAPON, item.kind(), "recipe " + recipe.id() + " weapon " + id);
                    assertTrue(item.infinite(), "recipe " + recipe.id() + " must only upgrade infinite weapons: " + id);
                }
            }
        }
        for (CraftCatalog.Equip equip : java.util.List.of(
                CraftCatalog.findEquip(1500), CraftCatalog.findEquip(2520))) {
            for (CraftCatalog.Requirement req : equip.reagents()) {
                assertFalse(consumables.contains(req.id()), "equip family " + equip.familyId() + " uses only equip/reagents");
            }
        }
    }

    @Test
    void recipesReagentsAndEquipsMatchLandmarks() {
        CraftCatalog.Recipe r1 = CraftCatalog.findRecipe(1);
        assertNotNull(r1);
        assertEquals(5, r1.prevUpgradeId(), "CL_GRENADE");
        assertEquals(301, r1.upgradeId(), "CL_GRENADE_UPG_1");
        assertEquals(1, r1.requiredLevel());
        assertEquals(1, r1.level());
        assertEquals(3, r1.reagentIds().length);
        assertEquals(30, r1.missingRubies(Map.of()), "15*50 + 25*50 + 10*100 = 3000 -> 30 rubies");
        assertEquals(10, r1.missingRubies(Map.of(3, 25, 4, 15)), "only reagent 26 x10 is missing -> 1000/100 = 10");
        assertEquals(0, r1.missingRubies(Map.of(3, 25, 4, 15, 26, 10)), "all reagents in stock -> free");
        assertEquals(23, r1.missingRubies(Map.of(4, 15)), "missing 25*50 + 10*100 = 2250 -> ceil = 23");
        assertNull(CraftCatalog.findRecipe(9999));

        assertEquals(500, CraftCatalog.findReagent(50).price(), "BADGE costs 500 reagent units");
        assertEquals(150, CraftCatalog.findReagent(44).price(), "TITAN_BAR");
        assertEquals(0, CraftCatalog.reagentPrice(5001), "boss-drop reagents have no price");
        assertNull(CraftCatalog.findReagent(11));

        CraftCatalog.Equip samurai = CraftCatalog.findEquip(1500);
        assertNotNull(samurai);
        assertEquals(CraftCatalog.Kind.HAT, samurai.kind());
        assertEquals("HAT.CRAFT_SAMURAI_HELM", samurai.name());
        assertEquals(800, samurai.price());
        assertEquals(8, samurai.realPrice());
        assertEquals(1600, samurai.remakePrice());
        assertEquals(16, samurai.remakeRealPrice());
        assertEquals(1501, samurai.equipId(), "NORMAL prefix = familyId + 1 (§_-41c§.§_-b1D§)");
        assertEquals(2, samurai.reagents().size());
        assertEquals(1011, samurai.reagents().get(0).id());
        assertTrue(samurai.reagents().get(0).equipItem(), "hat ingredient comes from stuff");
        assertEquals(50, samurai.reagents().get(1).id());
        assertFalse(samurai.reagents().get(1).equipItem(), "BADGE is a reagent");
        assertTrue(samurai.isFamilyItem(1505));
        assertFalse(samurai.isFamilyItem(1506));

        assertEquals(CraftCatalog.Kind.ARTIFACT, CraftCatalog.findEquip(2520).kind());
        assertNull(CraftCatalog.findEquip(1530), "family without craftCost is not craftable");
    }
}
