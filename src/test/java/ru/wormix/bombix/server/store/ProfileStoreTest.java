package ru.wormix.bombix.server.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProfileStoreTest {
    @TempDir
    Path tempDir;

    @Test
    void jsonRoundTripsNestedValuesAndEscapes() {
        String text = "{\n  \"id\": 1,\n  \"name\": \"Player \\\"quoted\\\" \\n\",\n  \"ratio\": 1.5,\n"
                + "  \"ok\": true,\n  \"none\": null,\n  \"list\": [1, -2, \"x\"],\n  \"empty\": [],\n  \"obj\": {}\n}";
        Object parsed = Json.parse(text);
        String again = Json.stringify(parsed);
        assertEquals(parsed, Json.parse(again));
        assertTrue(again.contains("\\\"quoted\\\""), again);
        assertTrue(again.contains("\"ratio\": 1.5"), again);
        assertEquals("x", ((java.util.List<?>) ((java.util.Map<?, ?>) parsed).get("list")).get(2));
    }

    @Test
    void profileRoundTripsAndLevelsUpLikeTheClient() {
        PlayerProfile p = new PlayerProfile(10001);
        p.weapons.put(1, -1);
        p.stuff.add(7);
        p.achievements.put(17, 10);
        p.completedLearning.add(-1);
        p.award(40, 12); // 12 exp: level 1, 12/20
        assertEquals(1, p.worm.level);
        assertEquals(12, p.worm.experience);
        p.award(30, 12); // 24 exp: level 2 with 4 leftover (threshold level 1 = 20)
        assertEquals(2, p.worm.level);
        assertEquals(4, p.worm.experience);
        assertEquals(PlayerProfile.STARTER_MONEY + 70 + PlayerProfile.LEVEL_UP_MONEY, p.money);
        assertEquals(PlayerProfile.STARTER_STAT_POINTS + PlayerProfile.LEVEL_UP_POINTS, p.statPoints,
                "one level-up grants LEVEL_UP_POINTS on top of the 60-point starter pool");

        PlayerProfile back = PlayerProfile.fromJson(Json.parse(Json.stringify(p.toJson())));
        assertEquals(p.statPoints, back.statPoints);
        assertEquals(p.money, back.money);
        assertEquals(p.worm.level, back.worm.level);
        assertEquals(p.worm.experience, back.worm.experience);
        assertEquals(-1, back.weapons.get(1));
        assertEquals(java.util.List.of(7), back.stuff);
        assertEquals(10, back.achievements.get(17));
        assertEquals(java.util.List.of(-1), back.completedLearning);
    }

    @Test
    void profileRoundTripsEveryPersistedField() {
        PlayerProfile p = new PlayerProfile(10001);
        p.money = 123456;
        p.realMoney = 789;
        p.rating = 321;
        p.reactionRate = 17;
        p.statPoints = 42;
        p.rankPoints = 55;
        p.bestRank = 9;
        p.rentedActiveUntil = 1_900_000_000;
        p.rentedWeapons.add(52);
        p.rentedStuff.add(31);
        p.worm.armor = 2;
        p.worm.attack = 3;
        p.worm.level = 7;
        p.worm.experience = 33;
        p.worm.hatId = 1003;
        p.worm.raceId = 2;
        p.worm.skin = 4;
        p.worm.artifactId = 2001;
        p.worm.name = "Tester";
        p.worm.teamMemberType = 1;
        p.worm.isActive = false;
        p.weapons.put(1, -1);
        p.weapons.put(7, 2);
        p.stuff.add(1003);
        p.stuff.add(2001);
        p.temporalItems.add(new PlayerProfile.TemporalItem(1110, 1_800_000_000));
        p.reagents.put(4, 15);
        p.reagents.put(50, 3);
        p.recipes.add(5);
        p.achievements.put(17, 10);
        p.achievements.put(3, 250);
        p.boolAchievements.add(8);
        p.investedAwardPoints = 2;
        p.timeSequence = 42;
        p.battlesPlayed = 6;
        p.completedMissions.add(0);
        p.completedMissions.add(3);
        p.completedLearning.add(-1);
        p.completedLearning.add(-2);
        java.util.Map<String, Object> purchase = new java.util.LinkedHashMap<>();
        purchase.put("id", 1L);
        purchase.put("count", -1L);
        purchase.put("moneyType", 1L);
        p.purchases.add(purchase);
        java.util.Map<String, Object> payment = new java.util.LinkedHashMap<>();
        payment.put("productCode", "instant_ruby_5");
        payment.put("orderId", 5001);
        payment.put("transactionId", "offline-5001-abcd");
        payment.put("moneyType", 0);
        payment.put("count", 5);
        p.payments.add(payment);
        p.pumpedFriends.put(10002L, 3);
        java.util.Map<String, Object> pumpedBy = new java.util.LinkedHashMap<>();
        pumpedBy.put("friendId", 10002L);
        pumpedBy.put("day", 20_000L);
        p.pumpedBy.add(pumpedBy);

        String json = Json.stringify(p.toJson());
        PlayerProfile back = PlayerProfile.fromJson(Json.parse(json));

        assertEquals(123456, back.money);
        assertEquals(789, back.realMoney);
        assertEquals(321, back.rating);
        assertEquals(17, back.reactionRate);
        assertEquals(42, back.statPoints);
        assertEquals(55, back.rankPoints);
        assertEquals(9, back.bestRank);
        assertEquals(1_900_000_000, back.rentedActiveUntil);
        assertEquals(java.util.List.of(52), back.rentedWeapons);
        assertEquals(java.util.List.of(31), back.rentedStuff);
        assertEquals(2, back.worm.armor);
        assertEquals(3, back.worm.attack);
        assertEquals(7, back.worm.level);
        assertEquals(33, back.worm.experience);
        assertEquals(1003, back.worm.hatId);
        assertEquals(2, back.worm.raceId);
        assertEquals(4, back.worm.skin);
        assertEquals(2001, back.worm.artifactId);
        assertEquals("Tester", back.worm.name);
        assertEquals(1, back.worm.teamMemberType);
        assertEquals(false, back.worm.isActive);
        assertEquals(-1, back.weapons.get(1));
        assertEquals(2, back.weapons.get(7));
        assertEquals(java.util.List.of(1003, 2001), back.stuff);
        assertEquals(1, back.temporalItems.size());
        assertEquals(1110, back.temporalItems.get(0).stuffId);
        assertEquals(1_800_000_000, back.temporalItems.get(0).expireDate);
        assertEquals(15, back.reagents.get(4));
        assertEquals(3, back.reagents.get(50));
        assertEquals(java.util.List.of(5), back.recipes);
        assertEquals(10, back.achievements.get(17));
        assertEquals(250, back.achievements.get(3));
        assertEquals(java.util.List.of(8), back.boolAchievements);
        assertEquals(2, back.investedAwardPoints);
        assertEquals(42, back.timeSequence);
        assertEquals(6, back.battlesPlayed);
        assertEquals(java.util.List.of(0, 3), back.completedMissions);
        assertEquals(java.util.List.of(-1, -2), back.completedLearning);
        assertEquals(1, back.purchases.size());
        assertEquals(-1L, back.purchases.get(0).get("count"));
        assertEquals(1, back.payments.size());
        assertEquals("instant_ruby_5", back.payments.get(0).get("productCode"));
        assertEquals(3, back.pumpedFriends.get(10002L));
        assertEquals(1, back.pumpedBy.size());
        assertEquals(20_000L, ((Number) back.pumpedBy.get(0).get("day")).longValue());
        for (String key : java.util.List.of("\"money\"", "\"realMoney\"", "\"rating\"", "\"reactionRate\"",
                "\"statPoints\"", "\"rentedItems\"", "\"weaponRecordList\"", "\"stuff\"", "\"temporalStuff\"",
                "\"reagents\"", "\"recipes\"", "\"achievements\"",
                "\"completedMissions\"", "\"completedLearning\"", "\"purchases\"", "\"payments\"",
                "\"pumpedFriends\"", "\"pumpedBy\"")) {
            assertTrue(json.contains(key), "JSON must contain " + key + ": " + json);
        }
        assertTrue(json.contains("\"hatId\": 1003") && json.contains("\"artifactId\": 2001"), json);
    }

    @Test
    void curSoloMissionIdFollowsContiguousLearningProgress() {
        PlayerProfile p = new PlayerProfile(10001);
        assertEquals(0, p.curSoloMissionId());
        p.completedLearning.add(-2);
        assertEquals(0, p.curSoloMissionId(), "-1 missing: -2 alone is not a contiguous progress");
        p.completedLearning.clear();
        p.completedLearning.add(-1);
        assertEquals(-1, p.curSoloMissionId());
        p.completedLearning.add(-2);
        assertEquals(-2, p.curSoloMissionId());
        for (int id = -3; id >= -5; id--) {
            p.completedLearning.add(id);
        }
        assertEquals(-5, p.curSoloMissionId(), "-5 means all learning missions are done");
        p.completedMissions.add(1);
        assertEquals(1, p.curSoloMissionId(), "solo boss 1 done: boss progress takes over the shared solo mission id");
        p.completedMissions.add(2);
        assertEquals(2, p.curSoloMissionId(), "boss 2 done -> the client offers boss 3");
    }

    @Test
    void leagueFollowsTheClientRatingThresholds() {
        assertEquals(-1, PlayerProfile.leagueForRating(0));
        assertEquals(-1, PlayerProfile.leagueForRating(9));
        assertEquals(0, PlayerProfile.leagueForRating(10));
        assertEquals(0, PlayerProfile.leagueForRating(49));
        assertEquals(1, PlayerProfile.leagueForRating(50));
        assertEquals(2, PlayerProfile.leagueForRating(200));
        assertEquals(3, PlayerProfile.leagueForRating(500));
        assertEquals(4, PlayerProfile.leagueForRating(2000));
        assertEquals(5, PlayerProfile.leagueForRating(10000));
        assertEquals(5, PlayerProfile.leagueForRating(999999));
        assertEquals("LOWER_RATING_LEAGUE", PlayerProfile.leagueKey(0));
        assertEquals("RUBY_RATING_LEAGUE", PlayerProfile.leagueKey(5));
        assertEquals("", PlayerProfile.leagueKey(-1));

        PlayerProfile p = new PlayerProfile(10001);
        p.rating = 250;
        p.lastPlace = 3;
        java.util.Map<String, Object> json = p.toJson();
        assertEquals(2, json.get("league"), "250 >= 200 -> VETERAN_RATING_LEAGUE");
        PlayerProfile back = PlayerProfile.fromJson(Json.parse(Json.stringify(json)));
        assertEquals(2, back.league);
        assertEquals(3, back.lastPlace);
        assertEquals("VETERAN_RATING_LEAGUE", PlayerProfile.leagueKey(back.league));
    }

    @Test
    void curBossMissionIdFollowsContiguousBossProgress() {
        PlayerProfile p = new PlayerProfile(10001);
        assertEquals(0, p.curBossMissionId());
        p.completedMissions.add(102);
        assertEquals(0, p.curBossMissionId(), "boss 101 missing: 102 alone is not a contiguous progress");
        p.completedMissions.clear();
        p.completedMissions.add(101);
        assertEquals(101, p.curBossMissionId());
        p.completedMissions.add(102);
        assertEquals(102, p.curBossMissionId());
        p.completedMissions.add(0); // regular missions do not affect boss progress
        assertEquals(102, p.curBossMissionId());
        for (int id = 103; id <= 106; id++) {
            p.completedMissions.add(id);
        }
        assertEquals(106, p.curBossMissionId(), "all solo bosses done");
    }

    @Test
    void savesWithoutStatPointsGetTheClientsFreePool() {
        PlayerProfile legacy = new PlayerProfile(10001);
        legacy.worm.armor = 5;
        legacy.worm.attack = 7;
        java.util.Map<String, Object> old = legacy.toJson();
        old.remove("statPoints");
        String json = Json.stringify(old);
        assertTrue(!json.contains("\"statPoints\""), json);
        PlayerProfile loaded = PlayerProfile.fromJson(Json.parse(json));
        assertEquals(PlayerProfile.STARTER_STAT_POINTS - 12, loaded.statPoints, "free pool = 60 - armor - attack");
    }

    @Test
    void complexWeaponLevelEncodingMatchesTheClient() {
        assertEquals(-11, PlayerProfile.encodeWeaponLevel(1));
        assertEquals(-12, PlayerProfile.encodeWeaponLevel(2));
        assertEquals(-14, PlayerProfile.encodeWeaponLevel(4));
        assertEquals(1, PlayerProfile.decodeWeaponLevel(-11, 4));
        assertEquals(2, PlayerProfile.decodeWeaponLevel(-12, 4));
        assertEquals(4, PlayerProfile.decodeWeaponLevel(-14, 4));
        assertEquals(4, PlayerProfile.decodeWeaponLevel(-1, 4), "count -1 means max level");
        assertEquals(1, PlayerProfile.decodeWeaponLevel(0, 4), "non-negative count falls back to level 1");
        assertEquals(1, PlayerProfile.decodeWeaponLevel(2, 4));
        assertEquals(1, PlayerProfile.decodeWeaponLevel(-99, 4));
    }

    @Test
    void storeUpdateTouchesOnlyExistingProfiles() throws Exception {
        ProfileStore store = new ProfileStore(tempDir.resolve("players"));
        PlayerProfile p = store.load(10001);
        p.reactionRate = 2;
        assertTrue(store.save(p));
        assertTrue(store.exists(10001));
        assertTrue(store.update(10001, target -> target.reactionRate++));
        assertEquals(3, store.load(10001).reactionRate);
        assertTrue(!store.exists(10002));
        assertTrue(!store.update(10002, target -> target.reactionRate++));
        assertTrue(!Files.exists(store.file(10002)), "update must not create a save for an unknown profile");
    }

    @Test
    void storeSavesLoadsAndRecoversFromCorruptFile() throws Exception {
        ProfileStore store = new ProfileStore(tempDir.resolve("players"));
        PlayerProfile p = store.load(10001);
        assertEquals(PlayerProfile.STARTER_MONEY, p.money);
        p.money = 12345;
        p.weapons.put(1, -1);
        assertTrue(store.save(p));
        Path file = store.file(10001);
        assertTrue(Files.isRegularFile(file));
        assertEquals(12345, store.load(10001).money);
        assertEquals(-1, store.load(10001).weapons.get(1));

        Files.writeString(file, "{ broken json", StandardCharsets.UTF_8);
        PlayerProfile recovered = store.load(10001);
        assertEquals(PlayerProfile.STARTER_MONEY, recovered.money);
        assertTrue(Files.isRegularFile(tempDir.resolve("players").resolve("10001.json.bad")));
    }
}
