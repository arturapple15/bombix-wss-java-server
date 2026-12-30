package ru.wormix.bombix.server.store;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Offline mapping of Steam product codes (client SteamBankController.§_-m22§) to granted resources:
 * the bank "Покупка" page sends instant_ruby_* / instant_fuzy_*, "Вклады" sends daily_ruby* / daily_fuzy*.
 */
class SteamProductsTest {
    @Test
    void instantRubyAndFoozleProductsGrantExactAmounts() {
        String[] rubyCodes = {"instant_ruby_5", "instant_ruby_11", "instant_ruby_30", "instant_ruby_65",
                "instant_ruby_140", "instant_ruby_375", "instant_ruby_800"};
        int[] rubies = {5, 11, 30, 65, 140, 375, 800};
        for (int i = 0; i < rubyCodes.length; i++) {
            SteamProducts.Grant g = SteamProducts.grantFor(rubyCodes[i]);
            assertNotNull(g, rubyCodes[i]);
            assertEquals(0, g.moneyType(), rubyCodes[i] + " -> rubies");
            assertEquals(rubies[i], g.count(), rubyCodes[i]);
            assertEquals("rubies", g.kind());
        }
        String[] foozleCodes = {"instant_fuzy_500", "instant_fuzy_1100", "instant_fuzy_3000", "instant_fuzy_6500",
                "instant_fuzy_14000", "instant_fuzy_37500", "instant_fuzy_80000"};
        int[] foozles = {500, 1100, 3000, 6500, 14000, 37500, 80000};
        for (int i = 0; i < foozleCodes.length; i++) {
            SteamProducts.Grant g = SteamProducts.grantFor(foozleCodes[i]);
            assertNotNull(g, foozleCodes[i]);
            assertEquals(1, g.moneyType(), foozleCodes[i] + " -> foozles");
            assertEquals(foozles[i], g.count(), foozleCodes[i]);
            assertEquals("foozles", g.kind());
        }
    }

    @Test
    void dailyDepositsGrantRubiesAndFoozles() {
        assertEquals(0, SteamProducts.grantFor("daily_ruby10").moneyType());
        assertEquals(10, SteamProducts.grantFor("daily_ruby10").count());
        assertEquals(220, SteamProducts.grantFor("daily_ruby220").count());
        assertEquals(1, SteamProducts.grantFor("daily_fuzy1000").moneyType());
        assertEquals(1000, SteamProducts.grantFor("daily_fuzy1000").count());
        assertEquals(5000, SteamProducts.grantFor("daily_fuzy5000").count());
        assertEquals(22000, SteamProducts.grantFor("daily_fuzy22000").count());
    }

    @Test
    void clanDonationProductsCreditClanTreasury() {
        // Bank "Казна клана": §_-tq§.createBonusOption(CLAN_DONATION_1..4, count, bonus, price) = count + bonus
        assertEquals(40, SteamProducts.clanDonationFor("clan_donate_1"));
        assertEquals(85, SteamProducts.clanDonationFor("clan_donate_2"));
        assertEquals(185, SteamProducts.clanDonationFor("clan_donate_3"));
        assertEquals(490, SteamProducts.clanDonationFor("clan_donate_4"));
        assertNull(SteamProducts.grantFor("clan_donate_1"), "clan donations must not credit the player's own balance");
        assertEquals(0, SteamProducts.clanDonationFor("instant_ruby_5"));
        assertEquals(0, SteamProducts.clanDonationFor("vip7"));
        assertEquals(0, SteamProducts.clanDonationFor(""));
        assertEquals(0, SteamProducts.clanDonationFor(null));
    }

    @Test
    void nonCurrencyProductsAreAcknowledgedWithoutGrant() {
        for (String code : new String[]{"rename", "vip7", "vip30", "stickers_1", "stickers_2",
                "craft_box_1", "craft_box_2", "clan_donate_1", "clan_donate_2", "clan_donate_3", "clan_donate_4",
                "", "instant_ruby_", "instant_ruby_x"}) {
            assertNull(SteamProducts.grantFor(code), code);
        }
    }
}
