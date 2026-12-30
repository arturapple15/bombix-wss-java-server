package ru.wormix.bombix.server.store;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Offline mapping of Steam product codes (SteamBankController.§_-m22§) to granted resources. */
public final class SteamProducts {
    /** moneyType uses the client's money-type enum: 0 = REAL_MONEY (rubies), 1 = MONEY (foozles). */
    public record Grant(int moneyType, int count, String kind) {
    }

    private static final Pattern RUBY_OR_FUZY = Pattern.compile("^(instant|daily)_(ruby|fuzy)_?(\\d+)$");

    private SteamProducts() {
    }

    /**
     * "instant_ruby_5" -> 5 rubies, "instant_fuzy_500" -> 500 foozles, "daily_ruby10" -> 10 rubies,
     * "daily_fuzy1000" -> 1000 foozles. Other codes (vip7, rename, stickers_1, craft_box_1, clan_donate_1)
     * return null: the transaction is still acknowledged, but no automatic grant is applied.
     */
    public static Grant grantFor(String productCode) {
        Matcher m = RUBY_OR_FUZY.matcher(productCode);
        if (!m.matches()) {
            return null;
        }
        int count = Integer.parseInt(m.group(3));
        return "fuzy".equals(m.group(2))
                ? new Grant(1, count, "foozles")
                : new Grant(0, count, "rubies");
    }

    /**
     * Bank "Казна клана" products (client §_-e2G§.§_-tq§ lines 137-140: createBonusOption(CLAN_DONATION_1..4, count,
     * bonus, price) = 30+10, 65+20, 140+45, 375+115 rubies). Offline commit credits this amount to the clan treasury.
     * Returns 0 for non-clan-donation codes.
     */
    public static int clanDonationFor(String productCode) {
        if (productCode == null) {
            return 0;
        }
        return switch (productCode) {
            case "clan_donate_1" -> 40;
            case "clan_donate_2" -> 85;
            case "clan_donate_3" -> 185;
            case "clan_donate_4" -> 490;
            default -> 0;
        };
    }
}
