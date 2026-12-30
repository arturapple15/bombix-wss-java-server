package ru.wormix.bombix.server.store;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BotCatalogTest {
    @Test
    void catalogMatchesClientMercConfig() {
        assertEquals(41, BotCatalog.size(), "client config/§_-3b§ has 41 bots with ids -1..-41");
        BotCatalog.Bot ace = BotCatalog.find(-41);
        assertNotNull(ace);
        assertEquals("Туз", ace.name(), "MERC_NAME_41 from bot.names_ru.xml");
        assertEquals(30, ace.level());
        assertEquals(3, ace.raceId());
        assertEquals(38, ace.armor());
        assertEquals(22, ace.attack());
        assertEquals(1057, ace.hatId());
        assertEquals(0, ace.artifactId());
        assertEquals(5000, ace.foozlePrice());
        assertEquals(50, ace.rubyPrice());
        assertEquals(5000, ace.priceFor(1), "moneyType 1 = foozles");
        assertEquals(50, ace.priceFor(0), "moneyType 0 = rubies");

        for (int id = -1; id >= -41; id--) {
            BotCatalog.Bot bot = BotCatalog.find(id);
            assertNotNull(bot, "bot " + id);
            assertEquals(id, bot.id());
            assertFalse(bot.name().isBlank(), "bot " + id + " name");
            assertTrue(bot.level() >= 1 && bot.level() <= 30, "bot " + id + " level");
            assertEquals(60, bot.armor() + bot.attack(), "client bots have 60 total armor+attack: " + id);
            assertTrue(bot.foozlePrice() > 0 && bot.rubyPrice() > 0, "bot " + id + " prices");
        }
        assertNull(BotCatalog.find(0));
        assertNull(BotCatalog.find(777));
        assertNull(BotCatalog.find(-42));
    }
}
