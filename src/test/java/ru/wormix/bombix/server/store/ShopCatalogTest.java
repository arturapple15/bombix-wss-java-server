package ru.wormix.bombix.server.store;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Checks the generated shop-catalog.tsv against the client item configs with a few landmark items. */
class ShopCatalogTest {
    @Test
    void loadsWeaponsHatsAndArtifactsWithBothCurrencies() {
        assertEquals(162, ShopCatalog.size());

        ShopCatalog.Item bazooka = ShopCatalog.find(1);
        assertNotNull(bazooka);
        assertEquals(ShopCatalog.Kind.WEAPON, bazooka.kind());
        assertEquals(10, bazooka.foozlePrice());
        assertEquals(0, bazooka.rubyPrice());
        assertEquals(10, bazooka.priceFor(1));
        assertEquals(0, bazooka.priceFor(0));
        assertTrue(bazooka.infinite());
        assertFalse(bazooka.complex());
        assertFalse(bazooka.temporal());

        ShopCatalog.Item uzi = ShopCatalog.find(7);
        assertEquals(ShopCatalog.Kind.WEAPON, uzi.kind());
        assertEquals(400, uzi.foozlePrice());
        assertEquals(4, uzi.rubyPrice());
        assertTrue(uzi.infinite());
        assertTrue(uzi.complex());
        assertEquals(4, uzi.maxLevel(), "client getMaxLevel() = infinite.maxShots");
        assertEquals(2, ShopCatalog.find(53).maxLevel(), "GIRDER has two upgrade levels");
        assertEquals(1, bazooka.maxLevel());

        ShopCatalog.Item bandage = ShopCatalog.find(72);
        assertEquals(ShopCatalog.Kind.WEAPON, bandage.kind());
        assertEquals(0, bandage.foozlePrice());
        assertEquals(1, bandage.rubyPrice());
        assertFalse(bandage.infinite());

        // Consumable weapons: infinite=false, complex=false, maxLevel=1; prices are per use/shot.
        ShopCatalog.Item drill = ShopCatalog.find(11);
        assertNotNull(drill);
        assertEquals(ShopCatalog.Kind.WEAPON, drill.kind());
        assertFalse(drill.infinite());
        assertFalse(drill.complex());
        assertEquals(1, drill.maxLevel());
        assertEquals(60, drill.priceFor(1), "DRILL is sold for 60 foozles");
        assertEquals(0, drill.priceFor(0), "DRILL is not sold for rubies");
        ShopCatalog.Item antitoxin = ShopCatalog.find(80);
        assertNotNull(antitoxin);
        assertFalse(antitoxin.infinite());
        assertEquals(0, antitoxin.priceFor(1));
        assertEquals(1, antitoxin.priceFor(0), "ANTITOXIN is sold for 1 ruby per use");
        for (long id : new long[]{84, 93, 101, 103, 104}) {
            ShopCatalog.Item special = ShopCatalog.find(id);
            assertNotNull(special, "special consumable " + id);
            assertEquals(ShopCatalog.Kind.WEAPON, special.kind());
            assertFalse(special.infinite(), "special consumable " + id + " must not be converted to infinite");
            assertFalse(special.complex());
            assertEquals(1, special.maxLevel());
            assertTrue(special.hiddenInShop());
            assertEquals(1, special.foozlePrice());
            assertEquals(1, special.rubyPrice());
        }

        ShopCatalog.Item farmer = ShopCatalog.find(1003);
        assertEquals(ShopCatalog.Kind.HAT, farmer.kind());
        assertEquals(500, farmer.foozlePrice());
        assertEquals(5, farmer.rubyPrice());

        ShopCatalog.Item gentleman = ShopCatalog.find(1006);
        assertEquals(ShopCatalog.Kind.HAT, gentleman.kind());
        assertEquals(0, gentleman.foozlePrice());
        assertEquals(12, gentleman.rubyPrice());

        ShopCatalog.Item shield = ShopCatalog.find(2001);
        assertEquals(ShopCatalog.Kind.ARTIFACT, shield.kind());
        assertEquals(1000, shield.foozlePrice());
        assertEquals(10, shield.rubyPrice());

        ShopCatalog.Item brokenSword = ShopCatalog.find(2003);
        assertEquals(ShopCatalog.Kind.ARTIFACT, brokenSword.kind());
        assertEquals(16, brokenSword.rubyPrice());
    }

    @Test
    void marksRentedHatsAsTemporalAndSkipsDummyPrices() {
        ShopCatalog.Item pumpkin = ShopCatalog.find(1110);
        assertNotNull(pumpkin);
        assertEquals(ShopCatalog.Kind.HAT, pumpkin.kind());
        assertEquals(60, pumpkin.temporalMinutes());
        assertTrue(pumpkin.temporal());

        assertNull(ShopCatalog.find(1108), "hat with no price and the 9999 dummy must not be sold");
        assertNull(ShopCatalog.find(2016), "boss artifact with dummy prices must not be sold");
        assertNull(ShopCatalog.find(10035), "catalog does not resolve custom weapon skins");
    }

    @Test
    void knowsRacePricesFromTheClientCharConfig() {
        assertEquals(300, ShopCatalog.findRace(2).foozlePrice());
        assertEquals(3, ShopCatalog.findRace(2).rubyPrice());
        assertEquals(2000, ShopCatalog.findRace(3).priceFor(1));
        assertEquals(20, ShopCatalog.findRace(3).priceFor(0));
        assertEquals(16, ShopCatalog.findRace(4).rubyPrice());
        assertEquals(2500, ShopCatalog.findRace(6).foozlePrice());
        assertEquals(26, ShopCatalog.findRace(7).rubyPrice());
        assertEquals(1200, ShopCatalog.findRace(5).foozlePrice(), "Zombie is buyable now that Boxer is the starter");
        assertEquals(12, ShopCatalog.findRace(5).rubyPrice());
        assertNull(ShopCatalog.findRace(99));
    }
}
