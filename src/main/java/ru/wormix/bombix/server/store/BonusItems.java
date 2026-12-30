package ru.wormix.bombix.server.store;

/**
 * Award-tab bonus items (client {@code §_-82U§.§_-K6§.§_-i9§}): 9 items chosen for every 1000 award points
 * (W). {@code level} is the order in which the items become selectable: the client enables a cell when
 * {@code level <= ownedBonusItems + 1}. Weapons (id &lt; 1000) are granted as infinite ({@code count -1}),
 * hats (1000..1999) and artifacts (2000..2999) go to {@code stuff} and are worn immediately.
 */
public final class BonusItems {
    /** itemId + level pairs in the client's award order (level 1 first). */
    public static final int[] ITEM_IDS = {62, 63, 64, 68, 1027, 67, 2022, 1034, 77};
    public static final int[] LEVELS = {1, 1, 2, 2, 3, 3, 4, 4, 4};

    private BonusItems() {
    }

    public static int levelOf(int itemId) {
        for (int i = 0; i < ITEM_IDS.length; i++) {
            if (ITEM_IDS[i] == itemId) {
                return LEVELS[i];
            }
        }
        return -1;
    }

    public static boolean isWeapon(int itemId) {
        return itemId > 0 && itemId < 1000;
    }

    public static boolean isHat(int itemId) {
        return itemId >= 1000 && itemId <= 1999;
    }

    public static boolean isArtifact(int itemId) {
        return itemId >= 2000 && itemId <= 2999;
    }

    /** True when the profile already owns this bonus item (infinite weapon or hat/artifact in stuff). */
    public static boolean owns(PlayerProfile p, int itemId) {
        if (levelOf(itemId) < 0) {
            return false;
        }
        if (isWeapon(itemId)) {
            Integer count = p.weapons.get(itemId);
            return count != null && count == -1;
        }
        return p.stuff.contains(itemId);
    }

    /** Number of bonus items owned by the profile (client's "invested award points"). */
    public static int ownedCount(PlayerProfile p) {
        int count = 0;
        for (int id : ITEM_IDS) {
            if (owns(p, id)) {
                count++;
            }
        }
        return count;
    }
}
