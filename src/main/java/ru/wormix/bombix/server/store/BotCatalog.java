package ru.wormix.bombix.server.store;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Offline bot (mercenary) catalog for the team hire dialog tab «Боты» (teamMemberType 4).
 * Generated from the client config {@code config.§_-3b§.§_-hF§} into {@code /bots.tsv}:
 * 41 bots with negative ids (-1..-41), level, localized name ({@code bot.names_ru.xml} MERC_NAME_N),
 * race, armor, attack, hat/artifact ids and prices in foozles (moneyType 1) / rubies (moneyType 0).
 *
 * <p>The client sends only the bot id in AddToGroup(12) ({@code teamMemberId}, signed int), so stats and
 * prices must come from this server-side table. Bots are persisted in {@code PlayerProfile.team} with the
 * same negative id and sent in {@code UserProfileStructure.wormsGroup} (ownerId = bot id, teamMemberType 4).</p>
 */
public final class BotCatalog {
    /** One bot: id is negative (client UserProfile id), prices are foozles (moneyType 1) and rubies (moneyType 0). */
    public record Bot(int id, int level, String name, int raceId, int armor, int attack, int hatId,
                      int artifactId, int foozlePrice, int rubyPrice) {
        public int priceFor(int moneyType) {
            return moneyType == 0 ? rubyPrice : foozlePrice;
        }
    }

    private static final Map<Integer, Bot> BOTS;

    static {
        Map<Integer, Bot> bots = new LinkedHashMap<>();
        try (InputStream in = BotCatalog.class.getResourceAsStream("/bots.tsv")) {
            if (in == null) {
                throw new IllegalStateException("bots.tsv is missing from the classpath");
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] f = line.split("\t", -1);
                if (f.length < 10) {
                    throw new IllegalStateException("bad bots.tsv line: " + line);
                }
                int id = Integer.parseInt(f[0]);
                if (id >= 0) {
                    throw new IllegalStateException("bot id must be negative in bots.tsv: " + id);
                }
                bots.put(id, new Bot(id, Integer.parseInt(f[1]), f[2], Integer.parseInt(f[3]),
                        Integer.parseInt(f[4]), Integer.parseInt(f[5]), Integer.parseInt(f[6]),
                        Integer.parseInt(f[7]), Integer.parseInt(f[8]), Integer.parseInt(f[9])));
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot read bots.tsv", e);
        }
        BOTS = Collections.unmodifiableMap(bots);
    }

    private BotCatalog() {
    }

    public static Bot find(long id) {
        if (id < Integer.MIN_VALUE || id > Integer.MAX_VALUE) {
            return null;
        }
        return BOTS.get((int) id);
    }

    public static int size() {
        return BOTS.size();
    }
}
