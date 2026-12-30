package ru.wormix.bombix.server;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.wormix.bombix.server.protocol.ByteReader;
import ru.wormix.bombix.server.protocol.ByteWriter;
import ru.wormix.bombix.server.protocol.Command;
import ru.wormix.bombix.server.protocol.FrameCodec;
import ru.wormix.bombix.server.protocol.FrameHeader;
import ru.wormix.bombix.server.protocol.PvpPayloads;
import ru.wormix.bombix.server.protocol.StubPayloads;
import ru.wormix.bombix.server.store.PlayerProfile;
import ru.wormix.bombix.server.store.ProfileStore;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PvP (battle) TCP server tests: the Steam client starts super-boss ("heroic") fights on 127.0.0.1:60802 by
 * CreateBattleRequest(1001, wager 14 PVE_PARTNER / 12 PVE_FRIEND, missionIds = [bossId1, bossId2], mapId) ->
 * BattleCreated(2006) -> ReadyForBattle(1023) -> StarPvptBattle(2001) -> PvpStartTurn(1019, turn 1).
 */
class PvpServerIntegrationTest {
    private static final String SECRET = "integration-test-secret";

    @TempDir
    static Path tempDir;

    private static BombixServer server;
    private static ServerConfig serverConfig;
    private static int pvpPort;

    @BeforeAll
    static void startServer() throws Exception {
        Path configFile = tempDir.resolve("config.properties");
        String config = String.join("\n",
                "host=127.0.0.1",
                "port=0",
                "pvp.port=0",
                "secretKey=" + SECRET,
                "tls.keystore=certs/test.p12",
                "tls.keystorePassword=changeit",
                "websocket.path=/wormix-steam-1.0/wss/",
                "websocket.subprotocol=wormix-steam-1.0");
        Files.writeString(configFile, config, StandardCharsets.UTF_8);
        ServerConfig cfg = ServerConfig.load(configFile);
        serverConfig = cfg;
        server = new BombixServer(cfg);
        server.start();
        pvpPort = server.pvpPort();
        assertTrue(pvpPort > 0, "ephemeral PvP port must be bound");
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    @BeforeEach
    void cleanPlayersDir() throws Exception {
        // A previous test's closed PvP socket may still finish saving a profile (PvpEndBattle on disconnect), so retry.
        for (int attempt = 0; attempt < 40; attempt++) {
            try {
                for (Path dir : new Path[]{serverConfig.playersDir(), serverConfig.clansDir()}) {
                    if (Files.exists(dir)) {
                        try (var walk = Files.walk(dir)) {
                            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                                Files.deleteIfExists(p);
                            }
                        }
                    }
                }
                return;
            } catch (IOException busy) {
                Thread.sleep(50);
            }
        }
    }

    @Test
    void heroicCombosAreTwoSoloBossesPerDifficulty() {
        int[][] base = StubPayloads.HEROIC_MISSIONS;
        assertEquals(4, base.length, "Нормально / Горячо / Самое пекло / Армагеддон (base combos)");
        assertArrayEquals(new int[]{1, 1, 3}, base[0], "base Нормально = Фермер + Фермер, map 3");
        for (long day : new long[]{20_000L, 20_001L}) {
            int[][] combos = StubPayloads.heroicMissionsForDay(day);
            assertEquals(4, combos.length, "Нормально / Горячо / Самое пекло / Армагеддон");
            for (int slot = 0; slot < combos.length; slot++) {
                int[] combo = combos[slot];
                assertEquals(3, combo.length, "bossId1, bossId2, mapId");
                assertTrue(combo[0] >= 1 && combo[0] <= 27 && combo[1] >= 1 && combo[1] <= 27, "solo bosses 1..27");
                assertEquals(StubPayloads.HEROIC_MAPS[slot], combo[2], "mapId of the difficulty card");
            }
        }
        assertTrue(!Arrays.deepEquals(StubPayloads.heroicMissionsForDay(20_000L),
                StubPayloads.heroicMissionsForDay(20_001L)), "rotation changes on the next UTC day");
        assertEquals(PvpPayloads.BATTLE_TYPE_PVE_PARTNER, PvpPayloads.battleTypeForWager(14));
        assertEquals(PvpPayloads.BATTLE_TYPE_PVE_FRIEND, PvpPayloads.battleTypeForWager(12));
        assertEquals(0, PvpPayloads.battleTypeForWager(15));
    }

    @Test
    void pvpStartsFarmersSuperbossSoloPartnerBattle() throws Exception {
        PlayerProfile profile = new PlayerProfile(10001);
        profile.worm.name = "Player";
        profile.money = 733300;
        profile.rating = 9000;
        profile.completedMissions.add(1); // solo boss "Фермер" passed -> combo [1, 1] is available for the client
        seedSave(profile);
        try (PvpClient pvp = connectPvp()) {
            pvp.sendCreateBattle(10001, 3, 14, new int[]{1, 1}, new long[]{10001}, new int[]{0});
            Frame created = pvp.readFrame();
            assertArrayEquals(new int[]{3, 1, 1}, pvp.parseCreatedEcho(created), "mapId 3 + Фермер & Фермер combo [1, 1]");
            ByteReader r = new ByteReader(created.body);
            assertEquals(PvpPayloads.BATTLE_TYPE_PVE_PARTNER, r.u16()); // "Случайный напарник" (wager 14)
            long battleId = r.u32();
            assertTrue(battleId >= 900_000, "PvP battle ids live in their own range");
            assertEquals(14, r.u16()); // wager
            assertEquals(3, r.i32());  // mapId
            assertEquals(2, r.u16());  // missionIds count
            assertEquals(1, r.u16());  // bossId1 = Фермер
            assertEquals(1, r.u16());  // bossId2 = Фермер
            assertEquals(1, r.u16());  // playerStructs count
            int structLen = r.u16();
            byte[] struct = new byte[structLen];
            for (int i = 0; i < structLen; i++) {
                struct[i] = (byte) r.u8();
            }
            assertArrayEquals(PvpPayloads.pvpProfileStructure(profile, null, 0, 0), struct,
                    "PvpProfileStructure = UserProfileStructure + socialName/playerNum/teamNum/extras");
            r.i32(); // seed
            assertEquals(0, r.u16()); // reagentsForBattle
            assertEquals(0, r.u16()); // questId
            assertPreCalculatedPoints(r, 0);
            assertEquals(0, r.remaining());

            byte[] ready = new ByteWriter().u32(battleId).toByteArray();
            Frame start = pvp.sendAndRead(Command.PVP_READY_FOR_BATTLE, ready, true);
            assertEquals(Command.PVP_START_BATTLE, start.id, "StarPvptBattle (2001)");
            ByteReader sr = new ByteReader(start.body);
            assertEquals(battleId, sr.u32());
            assertEquals(PvpPayloads.SESSION_KEY, sr.utf());
            assertEquals(0, sr.u8()); // playerNum
            assertEquals(0, sr.remaining());

            Frame turn = pvp.readFrame();
            assertEquals(Command.PVP_START_TURN, turn.id, "PvpStartTurn (1019) is sent after the scene is loaded");
            assertTrue(turn.signatureValid, "PvpStartTurn is signed");
            ByteReader tr = new ByteReader(turn.body);
            assertEquals(battleId, tr.i32());
            assertEquals(0, tr.u8());  // nextPlayerNum = local player
            assertEquals(1, tr.u16()); // turnNum
            assertEquals(0, tr.u16()); // commandNum
            assertEquals(0, tr.u16()); // droppedNums
            assertEquals(0, tr.remaining());
        }
    }

    @Test
    void pvpFriendCoopBattleCarriesBothProfiles() throws Exception {
        PlayerProfile me = new PlayerProfile(10001);
        me.worm.name = "Alpha";
        seedSave(me);
        PlayerProfile friend = new PlayerProfile(10002);
        friend.worm.name = "Beta";
        seedSave(friend);
        try (PvpClient pvp = connectPvp()) {
            // PVE_FRIEND (wager 12): "Выбрать друга" -> coop/super-boss battle with the chosen local friend profile
            pvp.sendCreateBattle(10001, 3, 12, new int[]{1, 1}, new long[]{10001, 10002}, new int[]{0, 0});
            // PVE_FRIEND: CallToBattle (2002) comes first (the client is on "Ожидание ответа от: <friend>")
            Frame call = pvp.readFrame();
            assertEquals(Command.PVP_CALL_TO_BATTLE, call.id, "CallToBattle (2002)");
            assertFalse(call.signatureValid, "CallToBattle is unsigned");
            ByteReader cr = new ByteReader(call.body);
            assertEquals(10001, cr.u32()); // caller profileId
            assertEquals(12, cr.u16());    // wager PVE_FRIEND
            long callBattleId = cr.u32();
            assertTrue(callBattleId >= 900_000);
            assertEquals(3, cr.i32());     // mapId
            assertEquals(2, cr.u16());     // missionIds
            assertEquals(1, cr.u16());
            assertEquals(1, cr.u16());
            assertEquals(2, cr.u16());     // participantStructs: self + friend
            for (int i = 0; i < 2; i++) {
                int len = cr.u16();
                byte[] struct = new byte[len];
                for (int j = 0; j < len; j++) {
                    struct[j] = (byte) cr.u8();
                }
                PlayerProfile expected = i == 0 ? me : friend;
                assertArrayEquals(PvpPayloads.pvpProfileStructure(expected, null, i, 0), struct,
                        "CallToBattle participantStructs[" + i + "] = " + expected.worm.name);
            }
            assertEquals(PvpPayloads.PVE_CLIENT_PARAMS, cr.utf()); // clientParams JSON
            assertEquals(0, cr.remaining());

            Frame created = pvp.readFrame();
            assertArrayEquals(new int[]{3, 1, 1}, pvp.parseCreatedEcho(created));
            ByteReader r = new ByteReader(created.body);
            assertEquals(PvpPayloads.BATTLE_TYPE_PVE_FRIEND, r.u16());
            long battleId = r.u32();
            assertEquals(callBattleId, battleId, "BattleCreated carries the same battleId as CallToBattle");
            assertEquals(12, r.u16());
            assertEquals(3, r.i32());
            assertEquals(2, r.u16());
            assertEquals(1, r.u16());
            assertEquals(1, r.u16());
            assertEquals(2, r.u16()); // playerStructs: self + friend
            for (int i = 0; i < 2; i++) {
                int len = r.u16();
                byte[] struct = new byte[len];
                for (int j = 0; j < len; j++) {
                    struct[j] = (byte) r.u8();
                }
                PlayerProfile expected = i == 0 ? me : friend;
                assertArrayEquals(PvpPayloads.pvpProfileStructure(expected, null, i, 0), struct,
                        "playerStructs[" + i + "] = " + expected.worm.name + " with playerNum=" + i);
            }
        }
    }

    @Test
    void pveSuperBossOnlineTurnCycleAndPvpEndBattleAward() throws Exception {
        long day = System.currentTimeMillis() / 1000L / 86400L;
        int[] combo = StubPayloads.heroicMissionsForDay(day)[0]; // slot 0 "Нормально" of today's rotation
        PlayerProfile profile = new PlayerProfile(10001);
        profile.worm.level = 30;
        profile.money = 1000;
        profile.battlesPlayed = 2;
        profile.battlesWon = 1;
        seedSave(profile);
        try (PvpClient pvp = connectPvp()) {
            pvp.sendCreateBattle(10001, combo[2], 14, new int[]{combo[0], combo[1]}, new long[]{10001}, new int[]{0});
            Frame created = pvp.readFrame();
            assertEquals(Command.PVP_BATTLE_CREATED, created.id);
            long battleId = battleIdOf(created);
            Frame start = pvp.sendAndRead(Command.PVP_READY_FOR_BATTLE, new ByteWriter().u32(battleId).toByteArray(), true);
            assertEquals(Command.PVP_START_BATTLE, start.id);
            Frame turn1 = pvp.readFrame();
            assertEquals(Command.PVP_START_TURN, turn1.id, "turn 1 after the client loaded the battle scene");
            assertEquals(1, new ByteReader(turn1.body).u16() >= 0 ? turnNum(turn1) : -1);

            // Turn 1 with both sides alive: [player 100%, boss squad 100%] -> server starts turn 2.
            Frame turn2 = pvp.sendAndRead(Command.PVP_END_TURN, endTurnBody(battleId, 1, 7, 0, 100, 100), true);
            assertEquals(Command.PVP_START_TURN, turn2.id, "PvpEndTurn in online PvE answers PvpStartTurn(turn+1)");
            assertTrue(turn2.signatureValid);
            ByteReader tr = new ByteReader(turn2.body);
            assertEquals(battleId, tr.i32());
            assertEquals(0, tr.u8());  // nextPlayerNum = local player
            assertEquals(2, tr.u16()); // turnNum
            assertEquals(0, tr.u16()); // commandNum
            assertEquals(0, tr.u16()); // droppedNums
            assertEquals(0, tr.remaining());

            // Turn 2: boss squad at 0% -> PvpEndBattle WINNER with slot 0 awards (100 foozles, 50 exp, 2 BADGE,
            // 2 BANDAGE + 2 ANTITOXIN shots, BLUE_YETI hat 1111).
            Frame end = pvp.sendAndRead(Command.PVP_END_TURN, endTurnBody(battleId, 2, 8, 0, 100, 0), true);
            assertEquals(Command.PVP_END_BATTLE, end.id, "PvpEndBattle (1021)");
            assertTrue(end.signatureValid, "PvpEndBattle is signed");
            ByteReader er = new ByteReader(end.body);
            assertEquals(battleId, er.u32());
            assertEquals(2, er.u16()); // turnNum
            assertEquals(0, er.u16()); // commandNum
            assertEquals(PvpPayloads.RESULT_WINNER, er.u16());
            assertEquals(0, er.i32()); // ratingPoints (PvE gives no rating)
            assertEquals(0, er.i32()); // rankPoints
            assertEquals(6, er.u16()); // awards
            int[][] expectedAwards = {{1, 100, 0}, {11, 50, 0}, {7, 2, 50}, {5, 2, 72}, {5, 2, 80}, {8, 1, 1111}};
            for (int[] a : expectedAwards) {
                assertEquals(1, er.u16()); // GenericAwardStructure length marker
                assertEquals(a[0], er.u16(), "award kind");
                assertEquals(a[1], er.i32(), "award count");
                assertEquals(a[2], er.i32(), "award itemId");
            }
            assertEquals(1, er.u8()); // confirmed
            assertEquals(0, er.remaining());
        }
        PlayerProfile saved = loadSave(10001);
        assertEquals(1100, saved.money, "1000 + 100 foozles super-boss award (level 30: no level-up bonus)");
        assertEquals(50, saved.worm.experience);
        assertEquals(Integer.valueOf(2), saved.weapons.get(72), "BANDAGE shots added");
        assertEquals(Integer.valueOf(2), saved.weapons.get(80), "ANTITOXIN shots added");
        assertEquals(Integer.valueOf(2), saved.reagents.get(50), "2 BADGE reagents");
        assertTrue(saved.stuff.contains(1111), "BLUE_YETI hat granted");
        assertTrue(saved.completedMissions.contains(combo[0]) && saved.completedMissions.contains(combo[1]));
        assertEquals(3, saved.battlesPlayed);
        assertEquals(2, saved.battlesWon);
        assertEquals(100, saved.missionsEarned);
    }

    private static int turnNum(Frame turn) {
        ByteReader r = new ByteReader(turn.body);
        r.i32();
        r.u8();
        return r.u16();
    }

    @Test
    void pveFriendBossBattleWinLossAndSurrender() throws Exception {
        PlayerProfile me = new PlayerProfile(10001);
        me.worm.level = 30;
        me.money = 1000;
        seedSave(me);
        seedSave(new PlayerProfile(10002));
        // Win: PVE_FRIEND (wager 12) boss 1 with friend 10002; health = [player, friend, boss squad].
        try (PvpClient pvp = connectPvp()) {
            pvp.sendCreateBattle(10001, 3, 12, new int[]{1}, new long[]{10001, 10002}, new int[]{0, 0});
            Frame call = pvp.readFrame();
            assertEquals(Command.PVP_CALL_TO_BATTLE, call.id);
            Frame created = pvp.readFrame();
            assertEquals(Command.PVP_BATTLE_CREATED, created.id);
            long battleId = battleIdOf(created);
            Frame start = pvp.sendAndRead(Command.PVP_READY_FOR_BATTLE, new ByteWriter().u32(battleId).toByteArray(), true);
            assertEquals(Command.PVP_START_BATTLE, start.id);
            Frame turn1 = pvp.readFrame();
            assertEquals(Command.PVP_START_TURN, turn1.id);
            assertEquals(1, turnNum(turn1));

            // Turn 1: everyone alive [100, 100, 100] -> PvpStartTurn turn 2.
            Frame turn2 = pvp.sendAndRead(Command.PVP_END_TURN, endTurnBody(battleId, 1, 3, 0, 100, 100, 100), true);
            assertEquals(Command.PVP_START_TURN, turn2.id);
            assertEquals(2, turnNum(turn2));

            // Turn 2: friend is at 0% but the player and boss are alive -> battle continues (turn 3).
            Frame turn3 = pvp.sendAndRead(Command.PVP_END_TURN, endTurnBody(battleId, 2, 4, 0, 100, 0, 100), true);
            assertEquals(Command.PVP_START_TURN, turn3.id);
            assertEquals(3, turnNum(turn3));

            // Turn 3: boss squad at 0% -> WINNER with the boss award (90 foozles, 50 exp, 1 BADGE).
            Frame end = pvp.sendAndRead(Command.PVP_END_TURN, endTurnBody(battleId, 3, 5, 0, 100, 0, 0), true);
            assertEquals(Command.PVP_END_BATTLE, end.id);
            ByteReader er = new ByteReader(end.body);
            assertEquals(battleId, er.u32());
            assertEquals(3, er.u16());
            assertEquals(0, er.u16());
            assertEquals(PvpPayloads.RESULT_WINNER, er.u16());
            assertEquals(0, er.i32());
            assertEquals(0, er.i32());
            assertEquals(3, er.u16()); // money 90, exp 50, BADGE 1
            int[][] expected = {{1, 90, 0}, {11, 50, 0}, {7, 1, 50}};
            for (int[] a : expected) {
                assertEquals(1, er.u16());
                assertEquals(a[0], er.u16());
                assertEquals(a[1], er.i32());
                assertEquals(a[2], er.i32());
            }
            assertEquals(1, er.u8());
            assertEquals(0, er.remaining());
        }
        PlayerProfile won = loadSave(10001);
        assertEquals(1090, won.money, "1000 + 90 foozles boss award");
        assertEquals(50, won.worm.experience);
        assertEquals(Integer.valueOf(1), won.reagents.get(50), "1 BADGE");
        assertTrue(won.completedMissions.contains(1));
        assertEquals(1, won.battlesPlayed);
        assertEquals(1, won.battlesWon);
        assertEquals(90, won.missionsEarned);

        // Loss: all player squads at 0% -> NOT_WINNER without awards; the battle still counts as played.
        try (PvpClient pvp = connectPvp()) {
            pvp.sendCreateBattle(10001, 3, 12, new int[]{1}, new long[]{10001, 10002}, new int[]{0, 0});
            pvp.readFrame(); // CallToBattle
            Frame created = pvp.readFrame();
            long battleId = battleIdOf(created);
            pvp.sendAndRead(Command.PVP_READY_FOR_BATTLE, new ByteWriter().u32(battleId).toByteArray(), true);
            pvp.readFrame(); // PvpStartTurn turn 1
            Frame end = pvp.sendAndRead(Command.PVP_END_TURN, endTurnBody(battleId, 1, 2, 0, 0, 0, 100), true);
            assertEquals(Command.PVP_END_BATTLE, end.id);
            ByteReader er = new ByteReader(end.body);
            assertEquals(battleId, er.u32());
            assertEquals(1, er.u16());
            assertEquals(0, er.u16());
            assertEquals(PvpPayloads.RESULT_NOT_WINNER, er.u16());
            assertEquals(0, er.i32());
            assertEquals(0, er.i32());
            assertEquals(0, er.u16(), "no awards on a loss");
            assertEquals(1, er.u8());
            assertEquals(0, er.remaining());
        }
        PlayerProfile lost = loadSave(10001);
        assertEquals(1090, lost.money, "loss grants no foozles");
        assertEquals(1, lost.battlesWon);
        assertEquals(2, lost.battlesPlayed);
        assertEquals(50, lost.worm.experience, "loss grants no exp (still 50 from the win)");

        // Surrender: PvpDropPlayer(1006) in an active PvE battle -> NOT_WINNER (no awards).
        try (PvpClient pvp = connectPvp()) {
            pvp.sendCreateBattle(10001, 3, 14, new int[]{1}, new long[]{10001}, new int[]{0});
            Frame created = pvp.readFrame();
            long battleId = battleIdOf(created);
            pvp.sendAndRead(Command.PVP_READY_FOR_BATTLE, new ByteWriter().u32(battleId).toByteArray(), true);
            pvp.readFrame(); // PvpStartTurn turn 1
            Frame end = pvp.sendAndRead(Command.PVP_DROP_PLAYER,
                    new ByteWriter().u8(0).u32(battleId).u16(1).toByteArray(), false);
            assertEquals(Command.PVP_END_BATTLE, end.id);
            ByteReader er = new ByteReader(end.body);
            er.u32();
            er.u16();
            er.u16();
            assertEquals(PvpPayloads.RESULT_NOT_WINNER, er.u16());
            assertEquals(0, er.i32());
            assertEquals(0, er.i32());
            assertEquals(0, er.u16());
        }
        assertEquals(1090, loadSave(10001).money);
        assertEquals(3, loadSave(10001).battlesPlayed);
    }

    @Test
    void ratedDuelMatchmakingTurnCycleAndPvpEndBattleAwards() throws Exception {
        PlayerProfile alpha = new PlayerProfile(10001);
        alpha.worm.name = "Alpha";
        alpha.rating = 100;
        alpha.money = 1000;
        seedSave(alpha);
        PlayerProfile beta = new PlayerProfile(10002);
        beta.worm.name = "Beta";
        beta.rating = 100;
        beta.money = 1000;
        seedSave(beta);
        PlayerProfile savedAlpha = loadSave(10001);
        PlayerProfile savedBeta = loadSave(10002);

        try (PvpClient a = connectPvp(); PvpClient b = connectPvp()) {
            // Rated duel wager 1 = DUEL_15 (15 foozles, 3 rating): the first player waits in the queue.
            a.sendCreateBattle(10001, 5, PvpPayloads.WAGER_DUEL_15, new int[]{0}, new long[]{10001}, new int[]{0});
            Thread.sleep(200); // Alpha must be queued first -> playerNum 0
            b.sendCreateBattle(10002, 5, PvpPayloads.WAGER_DUEL_15, new int[]{0}, new long[]{10002}, new int[]{0});
            Frame createdA = a.readFrame();
            Frame createdB = b.readFrame();
            for (Frame f : new Frame[]{createdA, createdB}) {
                assertEquals(Command.PVP_BATTLE_CREATED, f.id);
                assertTrue(f.signatureValid, "BattleCreated must be signed");
                ByteReader r = new ByteReader(f.body);
                assertEquals(PvpPayloads.BATTLE_TYPE_WAGER_PVP_DUEL, r.u16()); // WAGER_PVP_DUEL = 4
                long battleId = r.u32();
                assertTrue(battleId >= 900_000);
                assertEquals(PvpPayloads.WAGER_DUEL_15, r.u16()); // wager 1
                assertEquals(5, r.i32()); // mapId of the first queued player
                assertEquals(1, r.u16());
                assertEquals(0, r.u16()); // missionIds = [0]
                assertEquals(2, r.u16()); // playerStructs: Alpha (player 0) + Beta (player 1)
                int len0 = r.u16();
                byte[] s0 = new byte[len0];
                for (int i = 0; i < len0; i++) {
                    s0[i] = (byte) r.u8();
                }
                int len1 = r.u16();
                byte[] s1 = new byte[len1];
                for (int i = 0; i < len1; i++) {
                    s1[i] = (byte) r.u8();
                }
                assertArrayEquals(PvpPayloads.pvpProfileStructure(savedAlpha, null, 0, 0), s0, "Alpha: playerNum 0, teamNum 0");
                assertArrayEquals(PvpPayloads.pvpProfileStructure(savedBeta, null, 1, 1), s1, "Beta: playerNum 1, teamNum 1");
                r.i32(); // seed
                assertEquals(0, r.u16()); // reagentsForBattle
                assertEquals(0, r.u16()); // questId
                assertPreCalculatedPoints(r, PvpPayloads.duelRating(PvpPayloads.WAGER_DUEL_15));
                assertEquals(0, r.remaining());
            }
            long battleId = battleIdOf(createdA);
            assertEquals(battleId, battleIdOf(createdB), "both players share the battleId");

            // ReadyForBattle -> StarPvptBattle(playerNum) for each; after both are ready: PvpStartTurn turn 1.
            Frame startA = a.sendAndRead(Command.PVP_READY_FOR_BATTLE, new ByteWriter().u32(battleId).toByteArray(), true);
            assertEquals(Command.PVP_START_BATTLE, startA.id);
            assertEquals(battleId, new ByteReader(startA.body).u32());
            ByteReader sa = new ByteReader(startA.body);
            sa.u32();
            assertEquals(PvpPayloads.SESSION_KEY, sa.utf());
            assertEquals(0, sa.u8()); // playerNum 0 for Alpha
            Frame startB = b.sendAndRead(Command.PVP_READY_FOR_BATTLE, new ByteWriter().u32(battleId).toByteArray(), true);
            ByteReader sb = new ByteReader(startB.body);
            sb.u32();
            sb.utf();
            assertEquals(1, sb.u8()); // playerNum 1 for Beta

            for (PvpClient c : new PvpClient[]{a, b}) {
                Frame turn = c.readFrame();
                assertEquals(Command.PVP_START_TURN, turn.id, "PvpStartTurn (1019)");
                assertTrue(turn.signatureValid, "PvpStartTurn is signed");
                ByteReader tr = new ByteReader(turn.body);
                assertEquals(battleId, tr.i32());
                assertEquals(0, tr.u8());  // nextPlayerNum = 0 (Alpha starts)
                assertEquals(1, tr.u16()); // turn 1
                assertEquals(0, tr.u16()); // commandNum
                assertEquals(0, tr.u16()); // droppedNums
                assertEquals(0, tr.remaining());
            }

            // PvpActionEx from Alpha is relayed unchanged (same playerNum/commandNum) to Beta only.
            byte[] action = new ByteWriter().u32(10).u32(25).u16(1).u16(1).u32(battleId).u8(0).u16(0).toByteArray();
            a.sendRaw(Command.PVP_ACTION_EX, action, true);
            Frame relayedAction = b.readFrame();
            assertEquals(Command.PVP_ACTION_EX, relayedAction.id);
            assertTrue(relayedAction.signatureValid, "relayed PvpActionEx must be signed");
            assertArrayEquals(action, relayedAction.body, "PvpActionEx relayed unchanged");

            // Alpha ends turn 1 (both participants alive: health [100, 100]) -> relayed to Beta, then turn 2 starts.
            byte[] endTurn1 = endTurnBody(battleId, 1, 2, 0, 100, 100);
            a.sendRaw(Command.PVP_END_TURN, endTurn1, true);
            Frame relayedEnd = b.readFrame();
            assertEquals(Command.PVP_END_TURN, relayedEnd.id);
            assertTrue(relayedEnd.signatureValid, "relayed PvpEndTurn must be signed");
            assertArrayEquals(endTurn1, relayedEnd.body, "PvpEndTurn relayed unchanged");
            for (PvpClient c : new PvpClient[]{a, b}) {
                Frame turn = c.readFrame();
                assertEquals(Command.PVP_START_TURN, turn.id, "next turn PvpStartTurn");
                assertTrue(turn.signatureValid);
                ByteReader tr = new ByteReader(turn.body);
                assertEquals(battleId, tr.i32());
                assertEquals(1, tr.u8(), "nextPlayerNum alternates to Beta");
                assertEquals(2, tr.u16(), "turn 2");
                assertEquals(0, tr.u16(), "commandNum");
                assertEquals(0, tr.u16(), "droppedNums");
                assertEquals(0, tr.remaining());
            }

            // Beta ends turn 2 with its own participant at 0% health -> Alpha wins: PvpEndBattle to both.
            byte[] endTurn2 = endTurnBody(battleId, 2, 3, 1, 100, 0);
            b.sendRaw(Command.PVP_END_TURN, endTurn2, true);
            Frame relayedEnd2 = a.readFrame();
            assertEquals(Command.PVP_END_TURN, relayedEnd2.id);
            assertTrue(relayedEnd2.signatureValid);
            assertArrayEquals(endTurn2, relayedEnd2.body);

            Frame endA = a.readFrame();
            assertEquals(Command.PVP_END_BATTLE, endA.id, "PvpEndBattle (1021) to Alpha");
            assertTrue(endA.signatureValid, "PvpEndBattle must be signed");
            ByteReader ra = new ByteReader(endA.body);
            assertEquals(battleId, ra.u32());
            assertEquals(2, ra.u16()); // turnNum
            assertEquals(0, ra.u16()); // commandNum
            assertEquals(PvpPayloads.RESULT_WINNER, ra.u16());
            assertEquals(PvpPayloads.duelRating(PvpPayloads.WAGER_DUEL_15), ra.i32(), "+3 rating");
            assertEquals(0, ra.i32()); // rankPoints
            assertEquals(1, ra.u16()); // one award: 15 foozles
            assertEquals(1, ra.u16());
            assertEquals(StubPayloads.AWARD_MONEY, ra.u16());
            assertEquals(12, ra.i32(), "12 foozles prize (PvpTab «Выигрыш» for the 15 stake)");
            assertEquals(0, ra.i32()); // itemId
            assertEquals(1, ra.u8(), "confirmed");
            assertEquals(0, ra.remaining());

            Frame endB = b.readFrame();
            assertEquals(Command.PVP_END_BATTLE, endB.id);
            assertTrue(endB.signatureValid);
            ByteReader rb = new ByteReader(endB.body);
            assertEquals(battleId, rb.u32());
            assertEquals(2, rb.u16());
            assertEquals(0, rb.u16());
            assertEquals(PvpPayloads.RESULT_NOT_WINNER, rb.u16());
            assertEquals(-PvpPayloads.duelRating(PvpPayloads.WAGER_DUEL_15), rb.i32(), "-3 rating");
            assertEquals(0, rb.i32());
            assertEquals(0, rb.u16(), "no awards for the loser");
            assertEquals(1, rb.u8(), "confirmed");
            assertEquals(0, rb.remaining());
        }

        // Profiles are updated and saved: rating/league/place, prize money, battlesPlayed.
        PlayerProfile savedA = loadSave(10001);
        assertEquals(103, savedA.rating);
        assertEquals(PlayerProfile.leagueForRating(103), savedA.league);
        assertEquals(1012, savedA.money, "1000 + 12 foozles prize");
        assertEquals(1, savedA.battlesPlayed);
        assertEquals(1, savedA.battlesWon);
        assertEquals(0, savedA.battlesDraw);
        assertEquals(12, savedA.wagersEarned, "duel prize counted in WAGERS_EARNED statistics");
        PlayerProfile savedB = loadSave(10002);
        assertEquals(97, savedB.rating);
        assertEquals(PlayerProfile.leagueForRating(97), savedB.league);
        assertEquals(1000, savedB.money);
        assertEquals(1, savedB.battlesPlayed);
        assertEquals(0, savedB.battlesWon);
        assertEquals(0, savedB.wagersEarned);
        assertEquals(1, new ProfileStore(serverConfig.playersDir()).placeOf(10001, 103), "Alpha is now first");
        assertEquals(2, new ProfileStore(serverConfig.playersDir()).placeOf(10002, 97), "Beta is second");
    }

    @Test
    void ratedDuelDrawSendsFullPvpEndBattleAndSavesBothProfiles() throws Exception {
        PlayerProfile alpha = new PlayerProfile(10001);
        alpha.worm.name = "Alpha";
        alpha.rating = 500;
        alpha.money = 1000;
        seedSave(alpha);
        PlayerProfile beta = new PlayerProfile(10002);
        beta.worm.name = "Beta";
        beta.rating = 500;
        beta.money = 1000;
        seedSave(beta);
        try (PvpClient a = connectPvp(); PvpClient b = connectPvp()) {
            // Wager 3 = DUEL_300 (240 foozles prize, 21 rating): preCalculatedPoints must carry +21 / -21 / 0.
            a.sendCreateBattle(10001, 9, PvpPayloads.WAGER_DUEL_300, new int[]{0}, new long[]{10001}, new int[]{0});
            Thread.sleep(200);
            b.sendCreateBattle(10002, 9, PvpPayloads.WAGER_DUEL_300, new int[]{0}, new long[]{10002}, new int[]{0});
            Frame createdA = a.readFrame();
            Frame createdB = b.readFrame();
            for (Frame f : new Frame[]{createdA, createdB}) {
                ByteReader r = new ByteReader(f.body);
                assertEquals(PvpPayloads.BATTLE_TYPE_WAGER_PVP_DUEL, r.u16());
                r.u32();
                assertEquals(PvpPayloads.WAGER_DUEL_300, r.u16());
                r.i32();
                r.u16();
                r.u16();
                assertEquals(2, r.u16());
                r.skip(r.u16());
                r.skip(r.u16());
                r.i32();
                assertEquals(0, r.u16());
                assertEquals(0, r.u16());
                assertPreCalculatedPoints(r, 21);
                assertEquals(0, r.remaining(), "BattleCreated consumed completely");
            }
            long battleId = battleIdOf(createdA);
            a.sendRaw(Command.PVP_READY_FOR_BATTLE, new ByteWriter().u32(battleId).toByteArray(), true);
            a.readFrame(); // StarPvptBattle
            b.sendRaw(Command.PVP_READY_FOR_BATTLE, new ByteWriter().u32(battleId).toByteArray(), true);
            b.readFrame(); // StarPvptBattle
            a.readFrame(); // PvpStartTurn
            b.readFrame(); // PvpStartTurn

            // Double KO: both participants at 0% -> DRAW_GAME to both, no award, rating unchanged, battlesDraw++.
            byte[] endTurn = endTurnBody(battleId, 1, 4, 0, 0, 0);
            a.sendRaw(Command.PVP_END_TURN, endTurn, true);
            Frame relayed = b.readFrame();
            assertEquals(Command.PVP_END_TURN, relayed.id);
            for (PvpClient c : new PvpClient[]{a, b}) {
                Frame end = c.readFrame();
                assertEquals(Command.PVP_END_BATTLE, end.id);
                assertTrue(end.signatureValid, "PvpEndBattle is signed");
                ByteReader r = new ByteReader(end.body);
                assertEquals(battleId, r.u32());
                assertEquals(1, r.u16()); // turnNum
                assertEquals(0, r.u16()); // commandNum
                assertEquals(PvpPayloads.RESULT_DRAW_GAME, r.u16());
                assertEquals(0, r.i32(), "ratingPoints 0 on a draw");
                assertEquals(0, r.i32(), "rankPoints 0");
                assertEquals(0, r.u16(), "no awards on a draw");
                assertEquals(1, r.u8(), "confirmed");
                assertEquals(0, r.remaining());
            }
        }
        for (long id : new long[]{10001, 10002}) {
            PlayerProfile saved = loadSave(id);
            assertEquals(500, saved.rating, "rating unchanged on a draw");
            assertEquals(1000, saved.money, "no prize on a draw");
            assertEquals(1, saved.battlesPlayed);
            assertEquals(0, saved.battlesWon);
            assertEquals(1, saved.battlesDraw);
            assertEquals(0, saved.wagersEarned);
        }
    }

    @Test
    void ratedDuelSurrenderAndQueueCancel() throws Exception {
        PlayerProfile a = new PlayerProfile(10001);
        a.rating = 100;
        a.money = 1000;
        seedSave(a);
        PlayerProfile b = new PlayerProfile(10002);
        b.rating = 100;
        b.money = 1000;
        seedSave(b);
        seedSave(new PlayerProfile(10003));
        seedSave(new PlayerProfile(10004));
        seedSave(new PlayerProfile(10005));

        try (PvpClient ca = connectPvp(); PvpClient cb = connectPvp()) {
            // Wager 2 = DUEL_50 (50 foozles, 7 rating).
            ca.sendCreateBattle(10001, 7, PvpPayloads.WAGER_DUEL_50, new int[]{0}, new long[]{10001}, new int[]{0});
            Thread.sleep(200); // 10001 is queued first -> playerNum 0
            cb.sendCreateBattle(10002, 7, PvpPayloads.WAGER_DUEL_50, new int[]{0}, new long[]{10002}, new int[]{0});
            Frame fa = ca.readFrame();
            Frame fb = cb.readFrame();
            assertEquals(Command.PVP_BATTLE_CREATED, fa.id);
            assertEquals(Command.PVP_BATTLE_CREATED, fb.id);
            long battleId = battleIdOf(fa);
            ca.sendRaw(Command.PVP_READY_FOR_BATTLE, new ByteWriter().u32(battleId).toByteArray(), true);
            ca.readFrame(); // StarPvptBattle
            cb.sendRaw(Command.PVP_READY_FOR_BATTLE, new ByteWriter().u32(battleId).toByteArray(), true);
            cb.readFrame(); // StarPvptBattle
            ca.readFrame(); // PvpStartTurn
            cb.readFrame(); // PvpStartTurn

            // Beta surrenders (PvpDropPlayer type SURRENDER = 1) -> Alpha wins by walkover, both get PvpEndBattle.
            cb.sendRaw(Command.PVP_DROP_PLAYER, new ByteWriter().u8(1).u32(battleId).u16(1).toByteArray(), false);
            Frame endA = ca.readFrame();
            assertEquals(Command.PVP_END_BATTLE, endA.id);
            assertTrue(endA.signatureValid);
            ByteReader ra = new ByteReader(endA.body);
            ra.u32();
            ra.u16();
            ra.u16();
            assertEquals(PvpPayloads.RESULT_WINNER, ra.u16());
            assertEquals(7, ra.i32(), "+7 rating for DUEL_50");
            ra.i32();
            assertEquals(1, ra.u16());
            assertEquals(1, ra.u16());
            assertEquals(StubPayloads.AWARD_MONEY, ra.u16());
            assertEquals(40, ra.i32(), "40 foozles prize (PvpTab «Выигрыш» for the 50 stake)");
            Frame endB = cb.readFrame();
            assertEquals(Command.PVP_END_BATTLE, endB.id);
            ByteReader rb = new ByteReader(endB.body);
            rb.u32();
            rb.u16();
            rb.u16();
            assertEquals(PvpPayloads.RESULT_NOT_WINNER, rb.u16());
            assertEquals(-7, rb.i32());
            rb.i32();
            assertEquals(0, rb.u16());
            assertEquals(1, rb.u8());
        }
        assertEquals(107, loadSave(10001).rating);
        assertEquals(1040, loadSave(10001).money);
        assertEquals(93, loadSave(10002).rating);
        assertEquals(1000, loadSave(10002).money);

        // Queue cancel: 10003 queues wager 3 = DUEL_300 and cancels; 10004 + 10005 are matched with each other.
        try (PvpClient c3 = connectPvp(); PvpClient c4 = connectPvp(); PvpClient c5 = connectPvp()) {
            c3.sendCreateBattle(10003, 9, PvpPayloads.WAGER_DUEL_300, new int[]{0}, new long[]{10003}, new int[]{0});
            c3.sendRaw(Command.PVP_CANCEL_BATTLE, new ByteWriter().u32(0).i32(0).toByteArray(), true);
            Thread.sleep(150);
            c4.sendCreateBattle(10004, 9, PvpPayloads.WAGER_DUEL_300, new int[]{0}, new long[]{10004}, new int[]{0});
            Thread.sleep(200);
            c5.sendCreateBattle(10005, 9, PvpPayloads.WAGER_DUEL_300, new int[]{0}, new long[]{10005}, new int[]{0});
            Frame f4 = c4.readFrame();
            Frame f5 = c5.readFrame();
            assertEquals(Command.PVP_BATTLE_CREATED, f4.id);
            assertEquals(Command.PVP_BATTLE_CREATED, f5.id);
            ByteReader r = new ByteReader(f4.body);
            assertEquals(PvpPayloads.BATTLE_TYPE_WAGER_PVP_DUEL, r.u16());
            r.u32();
            assertEquals(PvpPayloads.WAGER_DUEL_300, r.u16());
            assertEquals(9, r.i32());
            r.u16();
            r.u16();
            assertEquals(2, r.u16(), "matched with 10005, not with the cancelled 10003");
            int l0 = r.u16();
            r.skip(l0);
            int l1 = r.u16();
            r.skip(l1);
            // no frame for 10003 (it is no longer in the queue)
        }
    }

    private static long battleIdOf(Frame created) {
        ByteReader r = new ByteReader(created.body);
        r.u16(); // battleType
        return r.u32();
    }

    /** BattleCreated.preCalculatedPoints: count 3; each short 1 + int ratingPoints + int rankPoints ([0] WIN, [1] LOSE, [2] DRAW). */
    private static void assertPreCalculatedPoints(ByteReader r, int expectedRating) {
        assertEquals(3, r.u16(), "preCalculatedPoints: [0] WINNER, [1] NOT_WINNER, [2] DRAW_GAME");
        assertEquals(1, r.u16());
        assertEquals(expectedRating, r.i32(), "WINNER ratingPoints");
        assertEquals(0, r.i32(), "WINNER rankPoints");
        assertEquals(1, r.u16());
        assertEquals(-expectedRating, r.i32(), "NOT_WINNER ratingPoints");
        assertEquals(0, r.i32(), "NOT_WINNER rankPoints");
        assertEquals(1, r.u16());
        assertEquals(0, r.i32(), "DRAW_GAME ratingPoints");
        assertEquals(0, r.i32(), "DRAW_GAME rankPoints");
    }

    /** PvpEndTurn (1014) body: turnNum, commandNum, battleId, playerNum, empty arrays, health percentages. */
    private static byte[] endTurnBody(long battleId, int turnNum, int commandNum, int playerNum, int... health) {
        ByteWriter w = new ByteWriter()
                .u16(turnNum).u16(commandNum).u32(battleId).u8(playerNum)
                .u16(0)      // eliminated (byte array)
                .u16(0)      // collectedReagents (byte array)
                .u16(0)      // items (WeaponStructure[])
                .i32(0)      // battleState
                .u8(0)       // forced
                .u16(0)      // banType
                .utf("")     // banNote
                .u16(0)      // droppedUnits (byte array)
                .u16(health.length);
        for (int h : health) {
            w.u16(h);
        }
        return w.toByteArray();
    }

    private static PlayerProfile loadSave(long profileId) {
        return new ProfileStore(serverConfig.playersDir()).load(profileId);
    }

    @Test
    void pveFriendOnlineTwoPlayersGetNotificationTurnsAndPvpEndBattleAward() throws Exception {
        PlayerProfile caller = new PlayerProfile(10001);
        caller.worm.name = "Alpha";
        caller.worm.level = 30;
        caller.money = 1000;
        seedSave(caller);
        PlayerProfile friend = new PlayerProfile(10002);
        friend.worm.name = "Beta";
        friend.worm.level = 30;
        friend.money = 1000;
        seedSave(friend);
        try (WssServerIntegrationTest.TestWsClient ws = new WssServerIntegrationTest.TestWsClient(
                server.port(), "/wormix-steam-1.0/wss/", "wormix-steam-1.0")) {
            // Friend 10002 is online on the main WSS server (LAN friend).
            byte[] login = new ByteWriter().u32(10002).u32(0).utf("auth-key").u16(0).u8(12).toByteArray();
            ws.sendCommand(Command.LOGIN, login, true);
            WsCmd acc = readWsCommand(ws);
            assertEquals(Command.ENTER_ACCOUNT, acc.id(), "friend WSS login -> EnterAccount");

            try (PvpClient a = connectPvp(); PvpClient b = connectPvp()) {
                // Caller 10001 starts PVE_FRIEND (wager 12) with online friend 10002: caller gets CallToBattle only.
                a.sendCreateBattle(10001, 3, 12, new int[]{1}, new long[]{10001, 10002}, new int[]{0, 0});
                Frame callA = a.readFrame();
                assertEquals(Command.PVP_CALL_TO_BATTLE, callA.id, "CallToBattle (2002) to caller PvP connection");
                assertFalse(callA.signatureValid, "CallToBattle is unsigned");
                ByteReader cr = new ByteReader(callA.body);
                assertEquals(10001, cr.u32());
                assertEquals(12, cr.u16());
                long battleId = cr.u32();
                assertTrue(battleId >= 900_000);

                // The invited friend receives CallToBattle(2002) on its WSS session, not only the caller.
                WsCmd callWs = readWsCommand(ws);
                assertEquals(Command.PVP_CALL_TO_BATTLE, callWs.id(), "CallToBattle(2002) pushed to friend WSS");
                assertArrayEquals(callA.body, callWs.body, "caller and friend get the same CallToBattle payload");
                ByteReader fr = new ByteReader(callWs.body);
                assertEquals(10001, fr.u32());
                assertEquals(12, fr.u16());
                assertEquals(battleId, fr.u32());
                assertEquals(3, fr.i32());
                assertEquals(1, fr.u16());
                assertEquals(1, fr.u16());
                assertEquals(2, fr.u16(), "participantStructs: caller + friend");
                for (int i = 0; i < 2; i++) {
                    fr.skip(fr.u16());
                }
                assertEquals(PvpPayloads.PVE_CLIENT_PARAMS, fr.utf());

                // Friend accepts via JoinToBattle(1002) on its own PvP connection -> BattleCreated to both.
                b.sendRaw(Command.PVP_JOIN_TO_BATTLE, pvpLoginBody(10002, "Beta", (int) battleId), true);
                Frame createdA = a.readFrame();
                Frame createdB = b.readFrame();
                for (Frame created : new Frame[]{createdA, createdB}) {
                    assertEquals(Command.PVP_BATTLE_CREATED, created.id, "BattleCreated(2006) after JoinToBattle");
                    assertTrue(created.signatureValid, "BattleCreated is signed");
                    ByteReader r = new ByteReader(created.body);
                    assertEquals(PvpPayloads.BATTLE_TYPE_PVE_FRIEND, r.u16());
                    assertEquals(battleId, r.u32());
                    assertEquals(12, r.u16());
                    assertEquals(3, r.i32());
                    assertEquals(1, r.u16());
                    assertEquals(1, r.u16());
                    assertEquals(2, r.u16(), "playerStructs: caller + friend");
                }

                // Both ready -> StarPvptBattle playerNum 0 / 1, then PvpStartTurn turn 1 to both.
                a.sendRaw(Command.PVP_READY_FOR_BATTLE, new ByteWriter().u32(battleId).toByteArray(), true);
                Frame startA = a.readFrame();
                assertEquals(Command.PVP_START_BATTLE, startA.id);
                ByteReader sa = new ByteReader(startA.body);
                assertEquals(battleId, sa.u32());
                assertEquals(PvpPayloads.SESSION_KEY, sa.utf());
                assertEquals(0, sa.u8(), "caller playerNum 0");
                b.sendRaw(Command.PVP_READY_FOR_BATTLE, new ByteWriter().u32(battleId).toByteArray(), true);
                Frame startB = b.readFrame();
                assertEquals(Command.PVP_START_BATTLE, startB.id);
                ByteReader sb = new ByteReader(startB.body);
                assertEquals(battleId, sb.u32());
                assertEquals(PvpPayloads.SESSION_KEY, sb.utf());
                assertEquals(1, sb.u8(), "friend playerNum 1");
                for (PvpClient c : new PvpClient[]{a, b}) {
                    Frame turn1 = c.readFrame();
                    assertEquals(Command.PVP_START_TURN, turn1.id, "PvpStartTurn turn 1");
                    assertTrue(turn1.signatureValid);
                    ByteReader tr = new ByteReader(turn1.body);
                    assertEquals(battleId, tr.i32());
                    assertEquals(0, tr.u8(), "caller starts");
                    assertEquals(1, tr.u16());
                    assertEquals(0, tr.u16());
                    assertEquals(0, tr.u16());
                    assertEquals(0, tr.remaining());
                }

                // Turn 1 (caller): PvpEndTurn relayed to friend; both get PvpStartTurn turn 2 for the friend.
                byte[] end1 = endTurnBody(battleId, 1, 1, 0, 100, 100, 100);
                a.sendRaw(Command.PVP_END_TURN, end1, true);
                Frame relay1 = b.readFrame();
                assertEquals(Command.PVP_END_TURN, relay1.id, "caller PvpEndTurn relayed to friend");
                assertArrayEquals(end1, relay1.body);
                for (PvpClient c : new PvpClient[]{a, b}) {
                    Frame turn2 = c.readFrame();
                    assertEquals(Command.PVP_START_TURN, turn2.id);
                    assertTrue(turn2.signatureValid);
                    ByteReader tr = new ByteReader(turn2.body);
                    assertEquals(battleId, tr.i32());
                    assertEquals(1, tr.u8(), "nextPlayerNum=1: second player gets the turn");
                    assertEquals(2, tr.u16());
                    assertEquals(0, tr.u16());
                    assertEquals(0, tr.u16());
                    assertEquals(0, tr.remaining());
                }

                // Turn 2 (friend): PvpEndTurn relayed to caller; both get PvpStartTurn turn 3 for the caller.
                byte[] end2 = endTurnBody(battleId, 2, 2, 1, 100, 100, 100);
                b.sendRaw(Command.PVP_END_TURN, end2, true);
                Frame relay2 = a.readFrame();
                assertEquals(Command.PVP_END_TURN, relay2.id, "friend PvpEndTurn relayed to caller");
                assertArrayEquals(end2, relay2.body);
                for (PvpClient c : new PvpClient[]{a, b}) {
                    Frame turn3 = c.readFrame();
                    assertEquals(Command.PVP_START_TURN, turn3.id);
                    ByteReader tr = new ByteReader(turn3.body);
                    assertEquals(battleId, tr.i32());
                    assertEquals(0, tr.u8(), "nextPlayerNum=0: back to the caller");
                    assertEquals(3, tr.u16());
                    assertEquals(0, tr.u16());
                    assertEquals(0, tr.u16());
                    assertEquals(0, tr.remaining());
                }

                // Turn 3 (caller): enemy squad at 0% -> PvpEndBattle WINNER + boss award (90 foozles, 50 exp, 1 BADGE) to both.
                byte[] end3 = endTurnBody(battleId, 3, 3, 0, 100, 100, 0);
                a.sendRaw(Command.PVP_END_TURN, end3, true);
                Frame relay3 = b.readFrame();
                assertEquals(Command.PVP_END_TURN, relay3.id);
                assertArrayEquals(end3, relay3.body);
                for (PvpClient c : new PvpClient[]{a, b}) {
                    Frame end = c.readFrame();
                    assertEquals(Command.PVP_END_BATTLE, end.id, "PvpEndBattle (1021) to both players");
                    assertTrue(end.signatureValid, "PvpEndBattle is signed");
                    ByteReader er = new ByteReader(end.body);
                    assertEquals(battleId, er.u32());
                    assertEquals(3, er.u16());
                    assertEquals(0, er.u16());
                    assertEquals(PvpPayloads.RESULT_WINNER, er.u16());
                    assertEquals(0, er.i32());
                    assertEquals(0, er.i32());
                    assertEquals(3, er.u16(), "awards: money, exp, BADGE");
                    int[][] expected = {{1, 90, 0}, {11, 50, 0}, {7, 1, 50}};
                    for (int[] aw : expected) {
                        assertEquals(1, er.u16());
                        assertEquals(aw[0], er.u16());
                        assertEquals(aw[1], er.i32());
                        assertEquals(aw[2], er.i32());
                    }
                    assertEquals(1, er.u8(), "confirmed");
                    assertEquals(0, er.remaining());
                }
            }
            for (long id : new long[]{10001, 10002}) {
                PlayerProfile saved = loadSave(id);
                assertEquals(1090, saved.money, "1000 + 90 foozles boss award for profile " + id);
                assertEquals(50, saved.worm.experience, "50 exp for profile " + id);
                assertEquals(Integer.valueOf(1), saved.reagents.get(50), "1 BADGE for profile " + id);
                assertTrue(saved.completedMissions.contains(1), "boss 1 completed for profile " + id);
                assertEquals(1, saved.battlesPlayed, "battlesPlayed for profile " + id);
                assertEquals(1, saved.battlesWon, "battlesWon for profile " + id);
                assertEquals(90, saved.missionsEarned, "missionsEarned for profile " + id);
            }

            // RejectBattleOffer(1003): friend declines -> caller gets BattleCreationFailure(REJECTED = 2).
            try (PvpClient a = connectPvp(); PvpClient b = connectPvp()) {
                a.sendCreateBattle(10001, 3, 12, new int[]{1}, new long[]{10001, 10002}, new int[]{0, 0});
                Frame call = a.readFrame();
                assertEquals(Command.PVP_CALL_TO_BATTLE, call.id);
                ByteReader cr = new ByteReader(call.body);
                cr.u32();
                cr.u16();
                long rejectedId = cr.u32();
                WsCmd wsCall = readWsCommand(ws);
                assertEquals(Command.PVP_CALL_TO_BATTLE, wsCall.id);
                byte[] reject = new ByteWriter().bytes(pvpLoginBody(10002, "Beta", (int) rejectedId)).u8(1).toByteArray();
                b.sendRaw(Command.PVP_REJECT_BATTLE_OFFER, reject, true);
                Frame failure = a.readFrame();
                assertEquals(Command.PVP_BATTLE_CREATION_FAILURE, failure.id, "BattleCreationFailure (2003)");
                assertFalse(failure.signatureValid, "BattleCreationFailure is unsigned");
                ByteReader fr = new ByteReader(failure.body);
                assertEquals(rejectedId, fr.u32());
                assertEquals(10002, fr.u32(), "refuserId = friend who declined");
                assertEquals(0, fr.u8());
                assertEquals(2, fr.u16(), "CallToBattleResultType.REJECTED");
                assertEquals(0, fr.remaining());
            }
        }
    }

    private static byte[] pvpLoginBody(long profileId, String name, int battleId) {
        return new ByteWriter()
                .u32(profileId)
                .utf("12#" + profileId)
                .u8(12)
                .utf("auth-key")
                .utf(name)
                .u16(1)
                .u32(battleId)
                .toByteArray();
    }

    private record WsCmd(int id, byte[] body) {
    }

    private static WsCmd readWsCommand(WssServerIntegrationTest.TestWsClient ws) throws Exception {
        WssServerIntegrationTest.TestWsClient.Frame frame = ws.readBinary();
        assertNotNull(frame, "expected WSS binary frame");
        ByteBuf buf = Unpooled.wrappedBuffer(frame.payload());
        try {
            FrameHeader header = FrameHeader.decode(buf);
            byte[] body = new byte[header.length()];
            buf.readBytes(body);
            return new WsCmd(header.commandId(), body);
        } finally {
            buf.release();
        }
    }

    @Test
    void coopBossPaladinLanInviteTwoSessionsTurnsRewardAndPersist() throws Exception {
        PlayerProfile caller = new PlayerProfile(10001);
        caller.worm.name = "Alpha";
        caller.worm.level = 30;
        caller.money = 1000;
        caller.realMoney = 100;
        caller.completedMissions.add(101); // coop progress 101 -> Paladin replay gives base reward set
        seedSave(caller);
        PlayerProfile friend = new PlayerProfile(10002);
        friend.worm.name = "Beta";
        friend.worm.level = 30;
        friend.money = 1000;
        friend.realMoney = 100;
        friend.completedMissions.add(101);
        seedSave(friend);
        try (WssServerIntegrationTest.TestWsClient ws = new WssServerIntegrationTest.TestWsClient(
                server.port(), "/wormix-steam-1.0/wss/", "wormix-steam-1.0")) {
            byte[] login = new ByteWriter().u32(10002).u32(0).utf("auth-key").u16(0).u8(12).toByteArray();
            ws.sendCommand(Command.LOGIN, login, true);
            assertEquals(Command.ENTER_ACCOUNT, readWsCommand(ws).id());

            try (PvpClient a = connectPvp(); PvpClient b = connectPvp()) {
                // Coop boss Paladin (missionId 101), wager 12 PVE_FRIEND, mapId 3, teamIds [0, 0].
                a.sendCreateBattle(10001, 3, 12, new int[]{101}, new long[]{10001, 10002}, new int[]{0, 0});
                Frame callA = a.readFrame();
                assertEquals(Command.PVP_CALL_TO_BATTLE, callA.id);
                ByteReader cr = new ByteReader(callA.body);
                assertEquals(10001, cr.u32());
                assertEquals(12, cr.u16());
                long battleId = cr.u32();
                WsCmd callWs = readWsCommand(ws);
                assertEquals(Command.PVP_CALL_TO_BATTLE, callWs.id, "friend WSS receives CallToBattle for Paladin 101");
                assertArrayEquals(callA.body, callWs.body);
                ByteReader wf = new ByteReader(callWs.body);
                wf.u32();
                wf.u16();
                assertEquals(battleId, wf.u32());
                assertEquals(3, wf.i32());
                assertEquals(1, wf.u16());
                assertEquals(101, wf.u16(), "GetFriendsForBoss/ChooseFriend menu passes coop boss id 101");
                assertEquals(2, wf.u16());
                wf.skip(wf.u16());
                wf.skip(wf.u16());
                assertEquals(PvpPayloads.PVE_CLIENT_PARAMS, wf.utf());

                b.sendRaw(Command.PVP_JOIN_TO_BATTLE, pvpLoginBody(10002, "Beta", (int) battleId), true);
                for (Frame created : new Frame[]{a.readFrame(), b.readFrame()}) {
                    assertEquals(Command.PVP_BATTLE_CREATED, created.id);
                    assertTrue(created.signatureValid);
                    ByteReader r = new ByteReader(created.body);
                    assertEquals(PvpPayloads.BATTLE_TYPE_PVE_FRIEND, r.u16());
                    assertEquals(battleId, r.u32());
                    assertEquals(12, r.u16());
                    assertEquals(3, r.i32());
                    assertEquals(1, r.u16());
                    assertEquals(101, r.u16(), "BattleCreated.missionIds = [101] Paladin");
                    assertEquals(2, r.u16());
                }

                a.sendRaw(Command.PVP_READY_FOR_BATTLE, new ByteWriter().u32(battleId).toByteArray(), true);
                Frame startA = a.readFrame();
                assertEquals(Command.PVP_START_BATTLE, startA.id);
                ByteReader sa = new ByteReader(startA.body);
                sa.u32();
                sa.utf();
                assertEquals(0, sa.u8(), "caller playerNum 0");
                b.sendRaw(Command.PVP_READY_FOR_BATTLE, new ByteWriter().u32(battleId).toByteArray(), true);
                Frame startB = b.readFrame();
                assertEquals(Command.PVP_START_BATTLE, startB.id);
                ByteReader sb = new ByteReader(startB.body);
                sb.u32();
                sb.utf();
                assertEquals(1, sb.u8(), "friend playerNum 1");
                for (PvpClient c : new PvpClient[]{a, b}) {
                    Frame turn1 = c.readFrame();
                    assertEquals(Command.PVP_START_TURN, turn1.id);
                    ByteReader tr = new ByteReader(turn1.body);
                    assertEquals(battleId, tr.i32());
                    assertEquals(0, tr.u8());
                    assertEquals(1, tr.u16());
                    assertEquals(0, tr.u16());
                    assertEquals(0, tr.u16());
                    assertEquals(0, tr.remaining());
                }

                // Turn 1 (caller) -> relayed to friend; both get turn 2 with nextPlayerNum=1 (friend).
                byte[] end1 = endTurnBody(battleId, 1, 1, 0, 100, 100, 100);
                a.sendRaw(Command.PVP_END_TURN, end1, true);
                Frame relay1 = b.readFrame();
                assertEquals(Command.PVP_END_TURN, relay1.id);
                assertArrayEquals(end1, relay1.body);
                for (PvpClient c : new PvpClient[]{a, b}) {
                    Frame turn2 = c.readFrame();
                    assertEquals(Command.PVP_START_TURN, turn2.id);
                    ByteReader tr = new ByteReader(turn2.body);
                    assertEquals(battleId, tr.i32());
                    assertEquals(1, tr.u8(), "nextPlayerNum=1: friend turn");
                    assertEquals(2, tr.u16());
                    assertEquals(0, tr.u16());
                    assertEquals(0, tr.u16());
                    assertEquals(0, tr.remaining());
                }

                // Turn 2 (friend) -> relayed to caller; both get turn 3 with nextPlayerNum=0 (caller).
                byte[] end2 = endTurnBody(battleId, 2, 2, 1, 100, 100, 100);
                b.sendRaw(Command.PVP_END_TURN, end2, true);
                Frame relay2 = a.readFrame();
                assertEquals(Command.PVP_END_TURN, relay2.id);
                assertArrayEquals(end2, relay2.body);
                for (PvpClient c : new PvpClient[]{a, b}) {
                    Frame turn3 = c.readFrame();
                    assertEquals(Command.PVP_START_TURN, turn3.id);
                    ByteReader tr = new ByteReader(turn3.body);
                    assertEquals(battleId, tr.i32());
                    assertEquals(0, tr.u8());
                    assertEquals(3, tr.u16());
                    assertEquals(0, tr.u16());
                    assertEquals(0, tr.u16());
                    assertEquals(0, tr.remaining());
                }

                // Turn 3 (caller) kills Paladin -> PvpEndBattle WINNER with Paladin base awards to BOTH profiles.
                byte[] end3 = endTurnBody(battleId, 3, 3, 0, 100, 100, 0);
                a.sendRaw(Command.PVP_END_TURN, end3, true);
                Frame relay3 = b.readFrame();
                assertEquals(Command.PVP_END_TURN, relay3.id);
                assertArrayEquals(end3, relay3.body);
                for (PvpClient c : new PvpClient[]{a, b}) {
                    Frame end = c.readFrame();
                    assertEquals(Command.PVP_END_BATTLE, end.id, "PvpEndBattle (1021) to both players");
                    assertTrue(end.signatureValid, "PvpEndBattle is signed");
                    ByteReader er = new ByteReader(end.body);
                    assertEquals(battleId, er.u32());
                    assertEquals(3, er.u16());
                    assertEquals(0, er.u16());
                    assertEquals(PvpPayloads.RESULT_WINNER, er.u16());
                    assertEquals(0, er.i32());
                    assertEquals(0, er.i32());
                    assertEquals(5, er.u16(), "Paladin: money 80, exp 30, WATERMELON 24x1, BUNKER_BUSTER 58x1, BOSS_PALADIN 1068");
                    int[][] expected = {{1, 80, 0}, {11, 30, 0}, {5, 1, 24}, {5, 1, 58}, {8, 1, 1068}};
                    for (int[] aw : expected) {
                        assertEquals(1, er.u16());
                        assertEquals(aw[0], er.u16());
                        assertEquals(aw[1], er.i32());
                        assertEquals(aw[2], er.i32());
                    }
                    assertEquals(1, er.u8(), "confirmed");
                    assertEquals(0, er.remaining());
                }
            }
        }
        // Restart: fresh ProfileStore reads both saved profiles with Paladin reward.
        ProfileStore restarted = new ProfileStore(serverConfig.playersDir());
        for (long id : new long[]{10001, 10002}) {
            PlayerProfile saved = restarted.load(id);
            assertEquals(1080, saved.money, "1000 + 80 foozles for profile " + id);
            assertEquals(100, saved.realMoney, "no rubies for the base Paladin reward, profile " + id);
            assertEquals(30, saved.worm.experience, "30 exp for profile " + id);
            assertEquals(Integer.valueOf(1), saved.weapons.get(24), "WATERMELON for profile " + id);
            assertEquals(Integer.valueOf(1), saved.weapons.get(58), "BUNKER_BUSTER for profile " + id);
            assertTrue(saved.stuff.contains(1068), "BOSS_PALADIN artifact for profile " + id);
            assertTrue(saved.completedMissions.contains(101), "Paladin completed for profile " + id);
            assertEquals(1, saved.battlesPlayed, "battlesPlayed for profile " + id);
            assertEquals(1, saved.battlesWon, "battlesWon for profile " + id);
            assertEquals(80, saved.missionsEarned, "missionsEarned for profile " + id);
        }
    }

    @Test
    void pvpRejectsBadSignatureAndUnsupportedWager() throws Exception {
        seedSave(new PlayerProfile(10001));
        try (PvpClient pvp = connectPvp()) {
            // CreateBattleRequest with a broken signature: logged as FAILED and the connection is closed
            ByteWriter body = createBattleBody(10001, 3, 14, new int[]{1, 1}, new long[]{10001}, new int[]{0});
            pvp.sendRaw(Command.PVP_CREATE_BATTLE_REQUEST, body.toByteArray(), false);
            assertEquals(-1, pvp.in.read(), "connection must be closed on a bad signature");
        }
        try (PvpClient pvp = connectPvp()) {
            // wager 15 is not a local PvE wager -> BattleCreationFailure (2003) reason SERVER_ERROR (0)
            pvp.sendRaw(Command.PVP_CREATE_BATTLE_REQUEST,
                    createBattleBody(10001, 3, 15, new int[]{1, 1}, new long[]{10001}, new int[]{0}).toByteArray(), true);
            Frame failure = pvp.readFrame();
            assertEquals(Command.PVP_BATTLE_CREATION_FAILURE, failure.id);
            ByteReader r = new ByteReader(failure.body);
            assertEquals(0, r.u32()); // battleId
            assertEquals(10001, r.u32()); // refuserId
            assertEquals(0, r.u8());  // socialNetId
            assertEquals(PvpPayloads.CREATION_FAILURE_SERVER_ERROR, r.u16());
            assertEquals(0, r.remaining());
        }
        try (PvpClient pvp = connectPvp()) {
            // unknown battleId in ReadyForBattle -> BattleCreationFailure instead of StarPvptBattle
            Frame failure = pvp.sendAndRead(Command.PVP_READY_FOR_BATTLE,
                    new ByteWriter().u32(123).toByteArray(), true);
            assertEquals(Command.PVP_BATTLE_CREATION_FAILURE, failure.id);
        }
    }

    private static void seedSave(PlayerProfile profile) {
        assertTrue(new ProfileStore(serverConfig.playersDir()).save(profile));
    }

    private static ByteWriter createBattleBody(long profileId, int mapId, int wager, int[] missions, long[] players,
                                               int[] teams) {
        ByteWriter body = new ByteWriter()
                .u32(profileId)
                .utf(StubPayloads.STEAM_SOCIAL_SERVER_CODE + "#" + profileId)
                .u8(StubPayloads.STEAM_SOCIAL_SERVER_CODE)
                .utf("auth-key")
                .utf("Player")
                .u16(1) // mainServerId
                .u32(mapId)
                .u16(wager)
                .u16(missions.length);
        for (int mission : missions) {
            body.u16(mission);
        }
        body.u16(players.length);
        for (long player : players) {
            body.u32(player);
        }
        body.u16(teams.length);
        for (int team : teams) {
            body.u8(team);
        }
        return body.utf("{\"isRandomMap\":false,\"isRandomWeapons\":false}").u8(0); // friendSocialNetId
    }

    private static PvpClient connectPvp() throws IOException {
        PvpClient client = new PvpClient(pvpPort);
        client.in = new BufferedInputStream(client.socket.getInputStream());
        client.out = client.socket.getOutputStream();
        return client;
    }

    private record Frame(int id, byte[] body, boolean signatureValid) {
    }

    /** Minimal raw-TCP PvP client: same 7-byte Bombix header, MD5(body + secretKey) for signed frames. */
    private static final class PvpClient implements AutoCloseable {
        final Socket socket;
        InputStream in;
        OutputStream out;

        PvpClient(int port) throws IOException {
            socket = new Socket("127.0.0.1", port);
            socket.setSoTimeout(6000);
        }

        void sendCreateBattle(long profileId, int mapId, int wager, int[] missions, long[] players, int[] teams)
                throws IOException {
            sendRaw(Command.PVP_CREATE_BATTLE_REQUEST,
                    createBattleBody(profileId, mapId, wager, missions, players, teams).toByteArray(), true);
        }

        /** {mapId, missionId1, missionId2...} as echoed by BattleCreated (skips battleType/battleId/wager). */
        int[] parseCreatedEcho(Frame created) {
            assertEquals(Command.PVP_BATTLE_CREATED, created.id);
            assertTrue(created.signatureValid, "BattleCreated must be signed");
            ByteReader r = new ByteReader(created.body);
            r.u16(); // battleType
            r.u32(); // battleId
            r.u16(); // wager
            int actualMapId = r.i32();
            int n = r.u16();
            int[] echoed = new int[n + 1];
            echoed[0] = actualMapId;
            for (int i = 0; i < n; i++) {
                echoed[i + 1] = r.u16();
            }
            return echoed;
        }

        Frame sendAndRead(int commandId, byte[] body, boolean signed) throws IOException {
            sendRaw(commandId, body, signed);
            return readFrame();
        }

        void sendRaw(int commandId, byte[] body, boolean signed) throws IOException {
            byte[] frameBody = signed ? FrameCodec.withSignature(body, SECRET) : body;
            ByteBuf frame = FrameCodec.encode(commandId, frameBody);
            byte[] bytes = new byte[frame.readableBytes()];
            frame.readBytes(bytes);
            frame.release();
            out.write(bytes);
            out.flush();
        }

        Frame readFrame() throws IOException {
            byte[] hdr = readExact(7);
            int word = ((hdr[1] & 0xFF) << 8) | (hdr[2] & 0xFF);
            long dword = ((long) (hdr[3] & 0xFF) << 24) | ((hdr[4] & 0xFF) << 16) | ((hdr[5] & 0xFF) << 8)
                    | (hdr[6] & 0xFF);
            int id = word & 0x7FFF;
            int length = (int) (dword & 0x3FFFFFFF);
            byte[] body = readExact(length);
            boolean valid;
            if (body.length >= 16) {
                valid = FrameCodec.verifySignature(body, SECRET);
            } else {
                valid = false; // unsigned
            }
            byte[] payload = body.length >= FrameCodec.MD5_LENGTH && valid
                    ? Arrays.copyOf(body, body.length - FrameCodec.MD5_LENGTH) : body;
            return new Frame(id, payload, valid);
        }

        private byte[] readExact(int n) throws IOException {
            byte[] buf = new byte[n];
            int offset = 0;
            while (offset < n) {
                int read = in.read(buf, offset, n - offset);
                if (read < 0) {
                    throw new java.io.EOFException("connection closed");
                }
                offset += read;
            }
            return buf;
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
