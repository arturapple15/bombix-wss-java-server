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
 * Offline shop and race catalog. The client BuyShopItems/BuyRace requests carry only ids and moneyType,
 * so prices, kinds and rental durations come from this server-side table.
 *
 * <p>Items are generated from the client configs (weapons: {@code c2f/mr}, hats: {@code v1e/x1A},
 * artifacts: {@code R1v/yz}) into {@code /shop-catalog.tsv} and loaded once from the classpath.</p>
 */
public final class ShopCatalog {
    public enum Kind { WEAPON, HAT, ARTIFACT }

    /**
     * Catalog item. {@code foozlePrice} is charged for moneyType 1 (MONEY), {@code rubyPrice} for moneyType 0
     * (REAL_MONEY); 0 means the item is not sold for that currency (missing client price or the 9999 dummy).
     * {@code temporalMinutes > 0} marks a rented hat/artifact that expires {@code temporalMinutes} after purchase.
     * {@code maxLevel} is the complex weapon upgrade cap (client getMaxLevel() = infinite.maxShots; 1 otherwise).
     */
    public record Item(long id, Kind kind, int foozlePrice, int rubyPrice, int temporalMinutes, int maxLevel,
                       boolean infinite, boolean complex, boolean hiddenInShop, String name) {
        public int priceFor(int moneyType) {
            return moneyType == 0 ? rubyPrice : foozlePrice;
        }

        public boolean temporal() {
            return temporalMinutes > 0;
        }
    }

    /** Race price from the client char config (BuyRace): foozles for moneyType 1, rubies for moneyType 0. */
    public record Race(long id, String name, int foozlePrice, int rubyPrice) {
        public int priceFor(int moneyType) {
            return moneyType == 0 ? rubyPrice : foozlePrice;
        }
    }

    private static final Map<Long, Item> ITEMS;
    private static final Map<Long, Race> RACES;

    static {
        Map<Long, Item> items = new LinkedHashMap<>();
        try (InputStream in = ShopCatalog.class.getResourceAsStream("/shop-catalog.tsv")) {
            if (in == null) {
                throw new IllegalStateException("shop-catalog.tsv is missing from the classpath");
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] f = line.split("\t", -1);
                if (f.length < 10) {
                    throw new IllegalStateException("bad shop-catalog.tsv line: " + line);
                }
                long id = Long.parseLong(f[0]);
                Kind kind = switch (f[1]) {
                    case "weapon" -> Kind.WEAPON;
                    case "hat" -> Kind.HAT;
                    case "artifact" -> Kind.ARTIFACT;
                    default -> throw new IllegalStateException("bad kind in shop-catalog.tsv: " + f[1]);
                };
                items.put(id, new Item(id, kind, Integer.parseInt(f[2]), Integer.parseInt(f[3]),
                        Integer.parseInt(f[4]), Integer.parseInt(f[5]), "1".equals(f[6]), "1".equals(f[7]),
                        "1".equals(f[8]), f[9]));
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot read shop-catalog.tsv", e);
        }
        ITEMS = Collections.unmodifiableMap(items);

        // Races from the client char config (config/R2P): id -> foozles/rubies. New profiles start as race 2 (Boxer,
        // PlayerProfile.DEFAULT_RACE_ID), so every race of the char config can be bought, Zombie (5) included.
        Map<Long, Race> races = new LinkedHashMap<>();
        races.put(2L, new Race(2, "RACE_BOXER_NAME", 300, 3));
        races.put(3L, new Race(3, "RACE_DEMON_NAME", 2000, 20));
        races.put(4L, new Race(4, "RACE_RABBIT_NAME", 1600, 16));
        races.put(5L, new Race(5, "RACE_ZOMBIE_NAME", 1200, 12));
        races.put(6L, new Race(6, "RACE_CAT_NAME", 2500, 25));
        races.put(7L, new Race(7, "RACE_DRAGON_NAME", 2600, 26));
        RACES = Collections.unmodifiableMap(races);
    }

    private ShopCatalog() {
    }

    public static Item find(long id) {
        return ITEMS.get(id);
    }

    public static int size() {
        return ITEMS.size();
    }

    public static Race findRace(long id) {
        return RACES.get(id);
    }
}
