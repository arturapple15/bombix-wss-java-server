package ru.wormix.bombix.server.store;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Offline crafting catalog generated from the client configs (like {@link ShopCatalog}):
 * weapon upgrade recipes ({@code §_-d1e§/§_-Y2S§} recipe config), reagent prices ({@code §_-y1y§/§_-221§})
 * and crafted hats/artifacts ({@code §_-327§/§_-9d§} families). Loaded once from the classpath.
 */
public final class CraftCatalog {
    public enum Kind { HAT, ARTIFACT }

    /** Reagent config entry: id, localization name key, price in "reagent value" units (rubies = ceil(value / 100)). */
    public record Reagent(int id, String name, int price) {
    }

    /** Weapon upgrade recipe: {@code prevUpgradeId} weapon -> {@code upgradeId} weapon for the given reagents. */
    public record Recipe(int id, int prevUpgradeId, int upgradeId, int requiredLevel, int level,
                         int[] reagentIds, int[] reagentAmounts) {
        /** Client §_-V1W§.§_-ja§: ceil(sum(missing amount * reagent price) / 100) rubies buy the missing reagents. */
        public int missingRubies(Map<Integer, Integer> inventory) {
            long value = 0;
            for (int i = 0; i < reagentIds.length; i++) {
                int missing = reagentAmounts[i] - inventory.getOrDefault(reagentIds[i], 0);
                if (missing > 0) {
                    value += (long) missing * CraftCatalog.reagentPrice(reagentIds[i]);
                }
            }
            return (int) ((value + 99) / 100);
        }
    }

    /** One crafting ingredient: item id (reagent or hat/artifact) and amount. */
    public record Requirement(int id, int amount) {
        /** Hats (1000..1999) and artifacts (2000..2999) are wardrobe items, everything else is a reagent. */
        public boolean equipItem() {
            return id >= 1000 && id < 3000;
        }
    }

    /**
     * Crafted equip family ({@code AssembleEquip(99)}): five prefix item ids familyId+1..familyId+5 (client
     * {@code §_-41c§.§_-b1D§()}); the server always produces the base prefix familyId+1 (NORMAL).
     */
    public record Equip(Kind kind, int familyId, String name, int price, int realPrice, List<Requirement> reagents,
                        int remakePrice, int remakeRealPrice, List<Requirement> remakeReagents) {
        public int equipId() {
            return familyId + 1;
        }

        public boolean isFamilyItem(int id) {
            return id >= familyId + 1 && id <= familyId + 5;
        }
    }

    private static final Map<Integer, Reagent> REAGENTS = new LinkedHashMap<>();
    private static final Map<Integer, Recipe> RECIPES = new LinkedHashMap<>();
    private static final Map<Integer, Equip> EQUIPS = new LinkedHashMap<>();

    static {
        try {
            for (String line : read("/craft-reagents.tsv")) {
                String[] f = line.split("\t", -1);
                if (f.length < 3) {
                    throw new IllegalStateException("bad craft-reagents.tsv line: " + line);
                }
                int id = Integer.parseInt(f[0]);
                REAGENTS.put(id, new Reagent(id, f[1], Integer.parseInt(f[2])));
            }
            for (String line : read("/craft-recipes.tsv")) {
                String[] f = line.split("\t", -1);
                if (f.length < 6) {
                    throw new IllegalStateException("bad craft-recipes.tsv line: " + line);
                }
                List<int[]> reagents = parseRequirements(f[5]);
                int[] ids = new int[reagents.size()];
                int[] amounts = new int[reagents.size()];
                for (int i = 0; i < reagents.size(); i++) {
                    ids[i] = reagents.get(i)[0];
                    amounts[i] = reagents.get(i)[1];
                }
                int id = Integer.parseInt(f[0]);
                RECIPES.put(id, new Recipe(id, Integer.parseInt(f[1]), Integer.parseInt(f[2]),
                        Integer.parseInt(f[3]), Integer.parseInt(f[4]), ids, amounts));
            }
            for (String line : read("/craft-equip.tsv")) {
                String[] f = line.split("\t", -1);
                if (f.length < 9) {
                    throw new IllegalStateException("bad craft-equip.tsv line: " + line);
                }
                Kind kind = switch (f[0]) {
                    case "HAT" -> Kind.HAT;
                    case "ARTIFACT" -> Kind.ARTIFACT;
                    default -> throw new IllegalStateException("bad kind in craft-equip.tsv: " + f[0]);
                };
                int familyId = Integer.parseInt(f[1]);
                EQUIPS.put(familyId, new Equip(kind, familyId, f[2], Integer.parseInt(f[3]), Integer.parseInt(f[4]),
                        parseEquipRequirements(f[5]), Integer.parseInt(f[6]), Integer.parseInt(f[7]),
                        parseEquipRequirements(f[8])));
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot read craft catalog", e);
        }
    }

    private CraftCatalog() {
    }

    private static List<String> read(String resource) throws IOException {
        try (InputStream in = CraftCatalog.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException(resource + " is missing from the classpath");
            }
            List<String> lines = new ArrayList<>();
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isBlank() && !line.startsWith("#")) {
                    lines.add(line);
                }
            }
            return lines;
        }
    }

    /** Parses "id:qty;id:qty" into {id, qty} pairs. */
    private static List<int[]> parseRequirements(String text) {
        List<int[]> out = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        for (String part : text.split(";")) {
            String[] kv = part.split(":");
            out.add(new int[]{Integer.parseInt(kv[0]), Integer.parseInt(kv[1])});
        }
        return out;
    }

    private static List<Requirement> parseEquipRequirements(String text) {
        List<Requirement> out = new ArrayList<>();
        for (int[] pair : parseRequirements(text)) {
            out.add(new Requirement(pair[0], pair[1]));
        }
        return out;
    }

    public static Reagent findReagent(int id) {
        return REAGENTS.get(id);
    }

    public static int reagentPrice(int id) {
        Reagent reagent = REAGENTS.get(id);
        return reagent == null ? 0 : reagent.price();
    }

    public static Recipe findRecipe(int id) {
        return RECIPES.get(id);
    }

    public static Equip findEquip(int familyId) {
        return EQUIPS.get(familyId);
    }

    public static int recipeCount() {
        return RECIPES.size();
    }

    public static int reagentCount() {
        return REAGENTS.size();
    }

    public static int equipCount() {
        return EQUIPS.size();
    }

    public static Map<Integer, Reagent> reagents() {
        return Collections.unmodifiableMap(REAGENTS);
    }

    public static Map<Integer, Recipe> recipes() {
        return Collections.unmodifiableMap(RECIPES);
    }
}
