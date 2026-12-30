package ru.wormix.bombix.server;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.wormix.bombix.server.protocol.ByteReader;
import ru.wormix.bombix.server.protocol.ByteWriter;
import ru.wormix.bombix.server.protocol.ClanPayloads;
import ru.wormix.bombix.server.protocol.Command;
import ru.wormix.bombix.server.protocol.FrameCodec;
import ru.wormix.bombix.server.protocol.FrameHeader;
import ru.wormix.bombix.server.protocol.StubPayloads;
import ru.wormix.bombix.server.store.Clan;
import ru.wormix.bombix.server.store.CraftCatalog;
import ru.wormix.bombix.server.store.Json;
import ru.wormix.bombix.server.store.PlayerProfile;
import ru.wormix.bombix.server.store.ProfileStore;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * End-to-end WSS test using a raw TLS + WebSocket client (masked client frames, handshake headers,
 * WebSocket ping/pong and Bombix command framing are all checked on the wire).
 */
class WssServerIntegrationTest {
    private static final String SECRET = "integration-test-secret";
    private static final String WS_PATH = "/wormix-steam-1.0/wss/";
    private static final String SUBPROTOCOL = "wormix-steam-1.0";

    @TempDir
    static Path tempDir;

    private static BombixServer server;
    private static ServerConfig serverConfig;
    private static int port;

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
                "websocket.path=" + WS_PATH,
                "websocket.subprotocol=" + SUBPROTOCOL);
        Files.writeString(configFile, config, StandardCharsets.UTF_8);

        ServerConfig cfg = ServerConfig.load(configFile);
        serverConfig = cfg;
        server = new BombixServer(cfg);
        server.start();
        port = server.port();
        assertTrue(port > 0, "ephemeral port must be bound");
        assertTrue(Files.isRegularFile(tempDir.resolve("certs/test.p12")), "self-signed keystore must be generated");
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    /** Each test starts with an empty players.dir and clans.dir so logins create fresh starter profiles. */
    @BeforeEach
    void cleanPlayersDir() throws IOException {
        for (Path dir : new Path[]{serverConfig.playersDir(), serverConfig.clansDir()}) {
            if (Files.exists(dir)) {
                try (var walk = Files.walk(dir)) {
                    for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(p);
                    }
                }
            }
        }
    }

    /** Saves a prepared clan into clans/&lt;id&gt;.json before a test logs in. */
    private static void seedClan(ru.wormix.bombix.server.store.Clan clan) {
        assertTrue(new ru.wormix.bombix.server.store.ClanStore(serverConfig.clansDir()).save(clan));
    }

    private static ru.wormix.bombix.server.store.Clan loadClan(int clanId) throws IOException {
        Path file = serverConfig.clansDir().resolve(clanId + ".json");
        assertTrue(Files.isRegularFile(file), "expected clan save " + file);
        String json = Files.readString(file, StandardCharsets.UTF_8);
        return ru.wormix.bombix.server.store.Clan.fromJson(Json.parse(json));
    }

    @Test
    void handshakeReturns101WithSubprotocolAndWebSocketPingGetsPong() throws Exception {
        try (TestWsClient client = connect()) {
            String headers = client.responseHeaders();
            assertTrue(headers.startsWith("HTTP/1.1 101"), headers);
            String lower = headers.toLowerCase(Locale.ROOT);
            assertTrue(lower.contains("upgrade: websocket"), headers);
            assertTrue(lower.contains("sec-websocket-protocol: " + SUBPROTOCOL), headers);
            assertTrue(lower.contains("sec-websocket-accept: " + client.expectedAccept().toLowerCase(Locale.ROOT)), headers);

            byte[] payload = "keepalive".getBytes(StandardCharsets.UTF_8);
            client.sendFrame(0x9, payload, true);
            TestWsClient.Frame pong = client.readFrame();
            assertNotNull(pong);
            assertEquals(0xA, pong.opcode());
            assertArrayEquals(payload, pong.payload());
        }
    }

    @Test
    void connectLoginAndPingFlowReturnsSignedStubs() throws Exception {
        try (TestWsClient client = connect()) {
            // Ping(16) -> Pong(10017), empty unsigned body
            client.sendCommand(Command.PING, new byte[0], false);
            Decoded pong = decode(client.readBinary());
            assertEquals(Command.PONG, pong.id);
            assertEquals(0, pong.body.length);

            // Unknown command -> LoginError(10002) with code 3
            client.sendCommand(250, new byte[]{0, 0}, false);
            Decoded unknown = decode(client.readBinary());
            assertEquals(Command.LOGIN_ERROR, unknown.id);
            assertEquals(Command.ERR_INTERNAL, new ByteReader(unknown.body).u16());
            assertEquals(2, unknown.body.length);

            // Connect(27) -> ConnectResult(1027), signed
            byte[] connectBody = new ByteWriter()
                    .utf("76561198000000001")
                    .utf("auth-key")
                    .u16(0)
                    .u16(12)
                    .toByteArray();
            client.sendCommand(Command.CONNECT, connectBody, true);
            Decoded connectResult = decode(client.readBinary());
            assertEquals(Command.CONNECT_RESULT, connectResult.id);
            assertTrue(FrameCodec.verifySignature(connectResult.body, SECRET), "ConnectResult must be signed");
            byte[] connectPayload = FrameCodec.stripSignature(connectResult.body);
            assertEquals(7, connectPayload.length);
            ByteReader cr = new ByteReader(connectPayload);
            assertEquals(0, cr.u16()); // userProfileStructures.length
            assertEquals(0, cr.u16()); // onlineFriends
            assertEquals(0, cr.u16()); // friends
            assertEquals(0, cr.u8());  // connectAwardGranted
            assertEquals(0, cr.remaining());

            // Login(1) -> EnterAccount(10001), signed, with a parseable stub body
            byte[] loginBody = new ByteWriter()
                    .u32(10001)
                    .u32(0)
                    .utf("auth-key")
                    .u16(0)
                    .u8(12)
                    .toByteArray();
            client.sendCommand(Command.LOGIN, loginBody, true);
            Decoded enterAccount = decode(client.readBinary());
            assertEquals(Command.ENTER_ACCOUNT, enterAccount.id);
            assertTrue(FrameCodec.verifySignature(enterAccount.body, SECRET), "EnterAccount must be signed");

            EnterAccountView view = parseEnterAccount(FrameCodec.stripSignature(enterAccount.body));
            assertEquals(10001L, view.profileId);
            assertEquals(1, view.profileCount);
            assertEquals(0, view.loginAwards);
            assertEquals(0, view.onlineFriends);
            assertEquals(0, view.friends);
            assertEquals(32, view.sessionKey.length(), "sessionKey must be a generated 32-char token");
            assertEquals(0, view.availableSearchKeys);
            assertEquals(0, view.reagents);
            assertEquals(0, view.soloMissionId);
            assertEquals(0, view.coopMissionId);
            assertEquals(0, view.invites);
            assertEquals(0, view.renameAct);
            assertTrue(view.serverTime > 1_600_000_000L, "serverTime must be current Unix time");
            assertEquals(0, view.activeBackpackConfig);
            assertEquals(0, view.loginSequence);
            assertEquals(0, view.races);
            assertEquals(0, view.selectRaceTime);
            assertEquals(0, view.deposits);
            assertEquals(0, view.skins);
            assertEquals(0, view.lastPaymentTime);
            assertEquals(0, view.restrictions);
            assertEquals(0, view.cookies);
            assertEquals(0, view.vipSubscriptionId);
            assertEquals(0, view.reconnect);
            assertEquals(0, view.remaining, "stub body must be consumed completely by the client layout");
        }
    }

    @Test
    void joinToChatReturnsEmptyHistoryAndDisconnectClosesConnection() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.JOIN_TO_CHAT, new byte[0], false);
            Decoded result = decode(client.readBinary());
            assertEquals(Command.JOIN_TO_CHAT_RESULT, result.id);
            assertArrayEquals(new byte[]{0, 0}, result.body);

            client.sendCommand(Command.DISCONNECT, new ByteWriter().u16(12).toByteArray(), false);
            assertTrue(client.awaitClose(), "server must close the connection after Disconnect");
        }
    }

    @Test
    void steamProductsInfoRequestReturnsEmptyProducts() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.STEAM_PRODUCTS_INFO_REQUEST, new byte[0], false);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.STEAM_PRODUCTS_INFO_RESPONSE, response.id);
            assertEquals(6, response.body.length, "SteamProductsInfoResponse must be unsigned");
            ByteReader r = new ByteReader(response.body);
            assertEquals("", r.utf()); // countryCode
            assertEquals("", r.utf()); // currencyCode
            assertEquals(0, r.u16());  // products[] (structure array)
            assertEquals(0, r.remaining());
        }
    }

    @Test
    void getAchievementsReturnsSignedEmptyResult() throws Exception {
        try (TestWsClient client = connect()) {
            byte[] body = new ByteWriter().utf("76561198000000001").u8(7).toByteArray();
            client.sendCommand(Command.GET_ACHIEVEMENTS, body, true);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.GET_ACHIEVEMENTS_RESULT, response.id);
            assertTrue(FrameCodec.verifySignature(response.body, SECRET), "GetAchievementsResult must be signed");
            ByteReader r = new ByteReader(FrameCodec.stripSignature(response.body));
            assertEquals("76561198000000001", r.utf()); // profileId echoed
            assertEquals(0, r.u16()); // achievementsIndex (int array)
            assertEquals(0, r.u16()); // achievements (int array)
            assertEquals(0, r.u16()); // boolAchievements (int array)
            assertEquals(7, r.u8());  // investedAwardPoints echoed
            assertEquals(0, r.u32()); // timeSequence
            assertEquals(0, r.remaining());
        }
    }

    @Test
    void getAchievementsWithoutSignatureIsRejected() throws Exception {
        try (TestWsClient client = connect()) {
            byte[] body = new ByteWriter().utf("76561198000000001").u8(7).toByteArray();
            client.sendCommand(Command.GET_ACHIEVEMENTS, body, false); // missing MD5 of body+key
            Decoded error = decode(client.readBinary());
            assertEquals(Command.LOGIN_ERROR, error.id);
            assertEquals(Command.ERR_INCORRECT_KEY, new ByteReader(error.body).u16());
            assertTrue(client.awaitClose());
        }
    }

    @Test
    void getFriendListPageReturnsEmptyList() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.GET_FRIEND_LIST_PAGE, new ByteWriter().i32(0).toByteArray(), false);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.GET_FRIEND_LIST_PAGE_RESULT, response.id);
            assertArrayEquals(new byte[]{0, 0}, response.body);
        }
    }

    @Test
    void crashLogGetsNoResponseAndConnectionStaysUsable() throws Exception {
        try (TestWsClient client = connect()) {
            byte[] body = new ByteWriter().utf("AIR").utf("76561198000000001").utf("TypeError: test\n at Foo()").toByteArray();
            client.sendCommand(Command.CRASH_LOG, body, false);
            // CrashLog is diagnostic only: the next reply on the wire must be the Pong for this Ping.
            client.sendCommand(Command.PING, new byte[0], false);
            Decoded pong = decode(client.readBinary());
            assertEquals(Command.PONG, pong.id);
        }
    }

    @Test
    void getArenaReturnsStubArenaResult() throws Exception {
        long dayBefore = System.currentTimeMillis() / 1000L / 86400L;
        int[][] heroic;
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.GET_ARENA, new byte[0], false);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.ARENA_RESULT, response.id);
            ByteReader r = new ByteReader(response.body);
            assertEquals(10, r.i32()); // battlesCount
            assertEquals(0, r.u16());  // curSoloMissionId
            assertEquals(0, r.u16());  // curCooperativeMissionId (boss progress)
            assertEquals(1, r.u8());   // bossAvailable
            assertEquals(1, r.u8());   // superBossAvailable
            heroic = readHeroicStructures(r);
            assertEquals(4, heroic.length, "4 difficulty combos");
            assertEquals(0, r.i32());  // delay
            assertEquals(0, r.i32());  // restoreBattlesDelay
            assertEquals(0, r.u16());  // restrictedWagers (short array)
            assertEquals(0, r.u16());  // restrictedWagersLeftTime (int array)
            assertEquals(0, r.u16());  // heroicMissionDailyProgresses
            assertEquals(0, r.i32());  // defeatContributionMoney
            assertEquals("", r.utf()); // extraBattlesTimetable
            assertEquals(0, r.i32());  // wagerWinAwardToken
            assertEquals(1, r.i32());  // bossWinAwardToken > 0: bosses have no daily cooldown
            assertEquals(0, r.remaining());
        }
        long dayAfter = System.currentTimeMillis() / 1000L / 86400L;
        assertTrue(Arrays.deepEquals(heroic, StubPayloads.heroicMissionsForDay(dayBefore))
                        || Arrays.deepEquals(heroic, StubPayloads.heroicMissionsForDay(dayAfter)),
                "heroicStructures must be the UTC-day rotation of the current day");
    }

    @Test
    void heroicRotationChangesOncePerUtcDayAndUsesBossesFromPool1To27() {
        int[][] day1 = StubPayloads.heroicMissionsForDay(20_000L);
        int[][] day1Again = StubPayloads.heroicMissionsForDay(20_000L);
        int[][] day2 = StubPayloads.heroicMissionsForDay(20_001L);
        assertArrayEquals(day1[0], day1Again[0], "same UTC day -> same rotation card 0");
        assertArrayEquals(day1[3], day1Again[3], "same UTC day -> same rotation card 3");
        assertEquals(4, day1.length, "4 difficulty combos per day");
        assertTrue(!Arrays.deepEquals(day1, day2), "next UTC day -> different heroicStructures");
        assertTrue(!Arrays.deepEquals(day1, StubPayloads.heroicMissionsForDay(20_002L)));
        for (long day : new long[]{19_999L, 20_000L, 20_001L, 20_002L, 20_003L, 21_000L}) {
            int[][] combos = StubPayloads.heroicMissionsForDay(day);
            for (int slot = 0; slot < combos.length; slot++) {
                int[] combo = combos[slot];
                assertEquals(3, combo.length, "bossId1, bossId2, mapId");
                assertEquals(StubPayloads.HEROIC_MAPS[slot], combo[2], "difficulty map is kept (slot " + slot + ")");
                assertTrue(combo[0] >= 1 && combo[0] <= 27 && combo[1] >= 1 && combo[1] <= 27,
                        "boss ids come from solo bosses 1..27, day " + day + " slot " + slot);
                assertTrue(combo[0] != combo[1], "two distinct bosses in a combo");
                int lo = StubPayloads.HEROIC_BOSS_RANGES[slot][0];
                int hi = StubPayloads.HEROIC_BOSS_RANGES[slot][1];
                assertTrue(combo[0] >= lo && combo[0] <= hi && combo[1] >= lo && combo[1] <= hi,
                        "slot range " + lo + ".." + hi + ", day " + day);
            }
            // The request of a battle started on that day maps back to the same difficulty card.
            for (int slot = 0; slot < combos.length; slot++) {
                assertEquals(slot, StubPayloads.heroicIndex(combos[slot][2],
                        new int[]{combos[slot][0], combos[slot][1]}, day), "heroicIndex day " + day);
            }
        }
    }

    @Test
    void learningProgressIsPersistedAndDrivesArenaCurSoloMissionId() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            assertEquals(0, arenaCurSoloMissionId(client), "no learning missions done yet");

            winMission(client, -1);
            winMission(client, -2);
            assertEquals(-2, arenaCurSoloMissionId(client), "after -1 and -2 the client must be offered -3");
        }
        assertEquals(List.of(-1, -2), loadSave(10001).completedLearning, "completedLearning is saved to JSON");

        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            assertEquals(-2, arenaCurSoloMissionId(client), "survives relogin (ArenaResult is the only carrier)");

            winMission(client, -3);
            winMission(client, -4);
            winMission(client, -5);
            assertEquals(-5, arenaCurSoloMissionId(client), "all learning missions done -> client shows none");
        }
        assertEquals(List.of(-1, -2, -3, -4, -5), loadSave(10001).completedLearning);
    }

    /**
     * Learning missions -1/-2 -> level 2: the client grants level rewards itself from config.§_-R20§ (level 2 ->
     * DRILL id 11 x2) in §_-tw§.§_-YM§, so EndBattleResult carries only money/exp awards while the server mirrors the
     * table into weaponRecordList and saves it; after a restart EnterAccount returns DRILL 11 x2.
     */
    @Test
    void learningMissionsLevelTwoGrantsDrillRewardAndPersistsAfterRestart() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            winMission(client, -1); // 12 exp -> still level 1 (threshold 20), no level reward yet
            PlayerProfile afterFirst = loadSave(10001);
            assertEquals(1, afterFirst.worm.level);
            assertEquals(12, afterFirst.worm.experience);
            assertFalse(afterFirst.weapons.containsKey(11), "level 2 is not reached yet");
            assertEquals(List.of(-1), afterFirst.completedLearning);

            startBattle(client, -2);
            byte[] body = new ByteWriter().u32(101 + 1).u16(0).i32(0).i32(101).u16((-2) & 0xFFFF)
                    .u16(0).u16(0).utf("").u16(0).u16(12).u16(1).i32(0).i32(0).u16(0).utf("session-1").toByteArray();
            client.sendCommand(Command.END_BATTLE, body, true);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.END_BATTLE_RESULT, response.id);
            assertTrue(FrameCodec.verifySignature(response.body, SECRET), "EndBattleResult must be signed");
            ByteReader r = new ByteReader(FrameCodec.stripSignature(response.body));
            assertEquals(0, r.u16()); // validateResult OK
            assertEquals(102, r.i32()); // result echoed
            assertEquals(101, r.i32()); // battleId echoed
            assertEquals(0xFFFE, r.u16()); // missionId -2 echoed
            assertEquals(2, r.u16(), "awards: money 40 + experience 12 (no weapon: client adds level rewards itself)");
            assertEquals(1, r.u16());
            assertEquals(1, r.u16()); // AWARD_MONEY
            assertEquals(40, r.i32());
            assertEquals(0, r.i32());
            assertEquals(1, r.u16());
            assertEquals(11, r.u16()); // AWARD_EXPERIENCE
            assertEquals(12, r.i32());
            assertEquals(0, r.i32());
            assertEquals("session-1", r.utf());
            assertEquals(0, r.remaining());

            PlayerProfile saved = loadSave(10001);
            assertEquals(2, saved.worm.level, "12 + 12 = 24 exp -> level 2 with 4 leftover");
            assertEquals(4, saved.worm.experience);
            assertEquals(List.of(-1, -2), saved.completedLearning);
            assertEquals(Integer.valueOf(2), saved.weapons.get(11), "level 2 reward DRILL id 11 x2 is saved");
        }
        // Restart: EnterAccount sends weapon 11 count 2 back (shop/battle bag use the same weaponRecordList).
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(2, reloaded.level);
            assertEquals(4, reloaded.experience);
            assertEquals(1, reloaded.weapons().size());
            assertArrayEquals(new int[]{11, 2}, reloaded.weapons().get(0), "DRILL 11 x2 after restart");
        }
    }

    /** Sends EndBattle (signed) with a win for the learning mission and consumes EndBattleResult. */
    private static void winMission(TestWsClient client, int missionId) throws Exception {
        byte[] body = new ByteWriter().u32(101 + 1).u16(0).i32(0).i32(101).u16(missionId & 0xFFFF)
                .u16(0).u16(0).utf("").u16(0).u16(12).u16(1).i32(0).i32(0).u16(0).utf("session-1").toByteArray();
        client.sendCommand(Command.END_BATTLE, body, true);
        assertEquals(Command.END_BATTLE_RESULT, decode(client.readBinary()).id);
    }

    /** Builds EndBattle(84) with used weapons (WeaponStructure array), collectedReagents and totalUsedItems empty. */
    private static byte[] endBattleBody(int battleId, int missionId, int[][] items, int[] reagentIds, int outcome) {
        ByteWriter out = new ByteWriter().u32((battleId + outcome) & 0xFFFFFFFFL).u16(0).i32(0).i32(battleId)
                .u16(missionId & 0xFFFF).u16(items.length);
        for (int[] w : items) {
            out.u16(1).i32(w[0]).i32(w[1]); // structure marker + WeaponStructure {int id, int count}
        }
        out.u16(0).utf("").u16(reagentIds.length);
        for (int id : reagentIds) {
            out.u8(id);
        }
        return out.u16(12).u16(1).i32(0).i32(0).u16(0).utf("session-1").toByteArray();
    }

    /** GetArena -> ArenaResult(10004): signed-short curSoloMissionId right after battlesCount. */
    private static int arenaCurSoloMissionId(TestWsClient client) throws Exception {
        client.sendCommand(Command.GET_ARENA, new byte[0], false);
        Decoded response = decode(client.readBinary());
        assertEquals(Command.ARENA_RESULT, response.id);
        ByteReader r = new ByteReader(response.body);
        assertEquals(10, r.i32()); // battlesCount
        return (short) r.u16();
    }

    /** heroicStructures (HeroicMissionStructure vector): short len (skipped by client), bossIds short vector, mapId uint. */
    private static int[][] readHeroicStructures(ByteReader r) {
        int n = r.u16();
        int[][] out = new int[n][];
        for (int i = 0; i < n; i++) {
            r.u16(); // structure length prefix
            assertEquals(2, r.u16(), "super-boss combo has exactly two bosses");
            int b1 = r.u16();
            int b2 = r.u16();
            int mapId = r.i32();
            out[i] = new int[]{b1, b2, mapId};
        }
        return out;
    }

    /** Boss-relevant parts of ArenaResult(10004): solo/coop mission ids, availability flags and award tokens. */
    private record ArenaBossState(int curSolo, int curCoop, int bossAvailable, int superBoss, int wagerToken,
                                  int bossToken) {
    }

    private static ArenaBossState arenaBossState(TestWsClient client) throws Exception {
        client.sendCommand(Command.GET_ARENA, new byte[0], false);
        Decoded response = decode(client.readBinary());
        assertEquals(Command.ARENA_RESULT, response.id);
        ByteReader r = new ByteReader(response.body);
        assertEquals(10, r.i32()); // battlesCount
        int curSolo = (short) r.u16();
        int curCoop = (short) r.u16();
        int bossAvailable = r.u8();
        int superBoss = r.u8();
        assertEquals(4, readHeroicStructures(r).length); // heroicStructures
        r.i32(); // delay
        r.i32(); // restoreBattlesDelay
        assertEquals(0, r.u16()); // restrictedWagers
        assertEquals(0, r.u16()); // restrictedWagersLeftTime
        assertEquals(0, r.u16()); // heroicMissionDailyProgresses
        r.i32(); // defeatContributionMoney
        assertEquals("", r.utf()); // extraBattlesTimetable
        int wagerToken = r.i32();
        int bossToken = r.i32();
        assertEquals(0, r.remaining());
        return new ArenaBossState(curSolo, curCoop, bossAvailable, superBoss, wagerToken, bossToken);
    }

    /** StartBattle(6): unsigned short missionId -> signed StartBattleResult(10006); returns the assigned battleId. */
    private static long startBattle(TestWsClient client, int missionId) throws Exception {
        client.sendCommand(Command.START_BATTLE, new ByteWriter().u16(missionId).toByteArray(), false);
        Decoded response = decode(client.readBinary());
        assertEquals(Command.START_BATTLE_RESULT, response.id);
        assertTrue(FrameCodec.verifySignature(response.body, SECRET), "StartBattleResult must be signed");
        ByteReader r = new ByteReader(FrameCodec.stripSignature(response.body));
        long battleId = r.u32();
        assertTrue(battleId > 0);
        assertEquals(0, r.u16()); // reagentsForBattle
        return battleId;
    }

    @Test
    void startBattleReturnsSignedStartBattleResult() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.START_BATTLE, new ByteWriter().u16(5).toByteArray(), false);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.START_BATTLE_RESULT, response.id);
            assertTrue(FrameCodec.verifySignature(response.body, SECRET), "StartBattleResult must be signed");
            ByteReader r = new ByteReader(FrameCodec.stripSignature(response.body));
            assertTrue(r.u32() > 0);  // battleId
            assertEquals(0, r.u16()); // reagentsForBattle (byte vector, empty)
            assertEquals(0, r.remaining());
        }
    }

    @Test
    void endBattleReturnsSignedEndBattleResultWithSessionKeyEcho() throws Exception {
        try (TestWsClient client = connect()) {
            byte[] body = new ByteWriter().u32(111).u16(0).i32(0).i32(101).u16(5)
                    .u16(0)             // items (WeaponStructure array)
                    .u16(0).utf("")     // banType, banNote
                    .u16(0)             // collectedReagents
                    .u16(12).u16(3)     // elapsed, totalTurnsCount
                    .i32(0).i32(0)      // totalDamageToPlayer, totalDamageToBoss
                    .u16(0)             // totalUsedItems
                    .utf("session-1")   // sessionKey
                    .toByteArray();
            client.sendCommand(Command.END_BATTLE, body, true);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.END_BATTLE_RESULT, response.id);
            assertTrue(FrameCodec.verifySignature(response.body, SECRET), "EndBattleResult must be signed");
            ByteReader r = new ByteReader(FrameCodec.stripSignature(response.body));
            assertEquals(0, r.u16());          // validateResult OK
            assertEquals(111, r.i32());        // result echoed
            assertEquals(101, r.i32());        // battleId echoed
            assertEquals(5, r.u16());          // missionId echoed
            assertEquals(0, r.u16());          // award (empty structure array)
            assertEquals("session-1", r.utf()); // sessionKey echoed
            assertEquals(0, r.remaining());
        }
    }

    @Test
    void buyShopItemsReturnsSignedSuccessShopResult() throws Exception {
        try (TestWsClient client = connect()) {
            // 99999 is not in ShopCatalog: acknowledged (SUCCESS) but only stored as purchase history, nothing charged.
            byte[] items = new ByteWriter().u16(12).u32(99999).i32(1).i32(0).toByteArray();
            byte[] body = new ByteWriter().u16(1).bytes(items).toByteArray();
            client.sendCommand(Command.BUY_SHOP_ITEMS, body, false);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.SHOP_RESULT, response.id);
            assertTrue(FrameCodec.verifySignature(response.body, SECRET), "ShopResult must be signed");
            ByteReader r = new ByteReader(FrameCodec.stripSignature(response.body));
            assertEquals(0, r.u16()); // result SUCCESS
            assertEquals(0, r.u16()); // weapons
            assertEquals(0, r.u16()); // stuff
            assertEquals(0, r.u16()); // temporalStuff
            assertEquals(0, r.remaining());
        }
        PlayerProfile saved = loadSave(10001);
        assertEquals(StubPayloads.STARTER_MONEY, saved.money, "unknown items must not be charged");
        assertEquals(StubPayloads.STARTER_REAL_MONEY, saved.realMoney);
        assertTrue(saved.weapons.isEmpty());
        assertEquals(1, saved.purchases.size());
        assertEquals(99999L, saved.purchases.get(0).get("id"));
    }

    @Test
    void increaseAchievementsReturnsSignedResultEchoingTimeScale() throws Exception {
        try (TestWsClient client = connect()) {
            byte[] body = new ByteWriter().utf("session-1")
                    .u16(1).i32(5)      // achievementsIndex
                    .u16(1).i32(10)     // achievementsRise
                    .u16(0)             // boolAchievements
                    .u32(42)            // timeScale
                    .toByteArray();
            client.sendCommand(Command.INCREASE_ACHIEVEMENTS, body, true);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.INCREASE_ACHIEVEMENT_RESULT, response.id);
            assertTrue(FrameCodec.verifySignature(response.body, SECRET), "IncreaseAchievementResult must be signed");
            ByteReader r = new ByteReader(FrameCodec.stripSignature(response.body));
            assertEquals(1, r.u16());  // achievementsIndex
            assertEquals(5, r.i32());
            assertEquals(1, r.u16());  // achievementsValues (cumulative value 0 + rise 10)
            assertEquals(10, r.i32());
            assertEquals(0, r.u16());  // thresholdAchievmensIndex
            assertEquals(0, r.u16());  // thresholdAchievmensOldValues
            assertEquals(0, r.u16());  // boolAchievements
            assertEquals(42, r.u32()); // timeSequence echoes request timeScale
            assertEquals(0, r.u8());   // investedAwardPoints
            assertEquals(0, r.remaining());
        }
    }

    @Test
    void purchaseIsPersistedToPlayerJsonAndReloadedOnLogin() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot starter = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(StubPayloads.STARTER_MONEY, starter.money);
            assertTrue(starter.weapons.isEmpty());

            // Р‘Р°Р·СѓРєР° (id 1), infinite count -1, moneyType 1 (MONEY): known item, costs 10 foozles.
            byte[] body = new ByteWriter().u16(1).u16(12).u32(1).i32(-1).i32(1).toByteArray();
            client.sendCommand(Command.BUY_SHOP_ITEMS, body, false);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.SHOP_RESULT, response.id);
            ByteReader r = new ByteReader(FrameCodec.stripSignature(response.body));
            assertEquals(0, r.u16());  // result SUCCESS
            assertEquals(1, r.u16());  // weapons
            assertEquals(8, r.u16());  // WeaponStructure length prefix
            assertEquals(1, r.i32());  // weapon id
            assertEquals(-1, r.i32()); // weapon count (infinite)
            assertEquals(0, r.u16());  // stuff
            assertEquals(0, r.u16());  // temporalStuff
            assertEquals(0, r.remaining());
        }
        Path save = serverConfig.playersDir().resolve("10001.json");
        assertTrue(Files.isRegularFile(save), "players/10001.json must be written after login/purchase");
        String json = Files.readString(save, StandardCharsets.UTF_8);
        assertTrue(json.contains("\"money\": " + (StubPayloads.STARTER_MONEY - 10)), "purchase must be charged on the server: " + json);
        assertTrue(json.contains("\"id\": 1"), "weaponRecordList must contain the bought weapon");
        assertTrue(!json.contains(SECRET), "profile JSON must never contain the secret key");

        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(StubPayloads.STARTER_MONEY - 10, reloaded.money, "saved balance must be returned by EnterAccount");
            assertEquals(StubPayloads.STARTER_REAL_MONEY, reloaded.realMoney);
            assertEquals(1, reloaded.weapons.size());
            assertArrayEquals(new int[]{1, -1}, reloaded.weapons.get(0));
        }
    }

    @Test
    void buyShopItemsChargesFoozlesAndRubiesAndGrantsWeaponsHatsArtifacts() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount

            // One cart: Р‘Р°Р·СѓРєР° (weapon 1, infinite, 10 foozles), UZI (weapon 7, complex, 4 rubies),
            // С€Р°РїРєР° FARMER (hat 1003, 500 foozles), Р°СЂС‚РµС„Р°РєС‚ WOODEN_SHIELD (artifact 2001, 10 rubies).
            byte[] body = new ByteWriter().u16(4)
                    .u16(12).u32(1).i32(-1).i32(1)
                    .u16(12).u32(7).i32(1).i32(0)
                    .u16(12).u32(1003).i32(1).i32(1)
                    .u16(12).u32(2001).i32(1).i32(0)
                    .toByteArray();
            client.sendCommand(Command.BUY_SHOP_ITEMS, body, false);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.SHOP_RESULT, response.id);
            assertTrue(FrameCodec.verifySignature(response.body, SECRET), "ShopResult must be signed");
            ByteReader r = new ByteReader(FrameCodec.stripSignature(response.body));
            assertEquals(0, r.u16()); // result SUCCESS
            assertEquals(2, r.u16()); // weapons
            assertEquals(8, r.u16()); assertEquals(1, r.i32()); assertEquals(-1, r.i32()); // Р‘Р°Р·СѓРєР° x -1
            assertEquals(8, r.u16()); assertEquals(7, r.i32()); assertEquals(1, r.i32());  // UZI level 1
            assertEquals(2, r.u16()); // stuff (hat + artifact)
            assertEquals(1003, r.u16());
            assertEquals(2001, r.u16());
            assertEquals(0, r.u16()); // temporalStuff
            assertEquals(0, r.remaining());
        }
        PlayerProfile saved = loadSave(10001);
        assertEquals(StubPayloads.STARTER_MONEY - 10 - 500, saved.money, "foozles: Р‘Р°Р·СѓРєР° 10 + С€Р°РїРєР° 500");
        assertEquals(StubPayloads.STARTER_REAL_MONEY - 4 - 10, saved.realMoney, "rubies: UZI 4 + Р°СЂС‚РµС„Р°РєС‚ 10");
        assertEquals(-1, saved.weapons.get(1));
        assertEquals(-11, saved.weapons.get(7), "complex weapon level 1 is stored as -10 - level = -11");
        assertEquals(List.of(1003, 2001), saved.stuff);
        assertEquals(1003, saved.worm.hatId, "bought hat is worn and saved");
        assertEquals(2001, saved.worm.artifactId, "bought artifact is worn and saved");
        assertTrue(saved.temporalItems.isEmpty());
        assertEquals(4, saved.purchases.size());
        assertEquals(1003L, saved.purchases.get(2).get("id"));
        assertEquals(1L, saved.purchases.get(2).get("moneyType"));

        // Relaunch: EnterAccount carries balance, weapons, stuff and the worn hat/artifact.
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(StubPayloads.STARTER_MONEY - 510, reloaded.money);
            assertEquals(StubPayloads.STARTER_REAL_MONEY - 14, reloaded.realMoney);
            assertEquals(2, reloaded.weapons.size());
            assertArrayEquals(new int[]{1, -1}, reloaded.weapons.get(0));
            assertArrayEquals(new int[]{7, -11}, reloaded.weapons.get(1), "UZI level 1 -> count -11 on the wire");
            assertEquals(List.of(1003, 2001), reloaded.stuff);
            assertEquals(1003, reloaded.hatId);
            assertEquals(2001, reloaded.artifactId);
            assertTrue(reloaded.temporal.isEmpty());

            // Second purchase: UZI level 2 for foozles (400) and BANDAGE (consumable, 1 ruby each) x2 then x3.
            byte[] uziAgain = new ByteWriter().u16(1).u16(12).u32(7).i32(1).i32(1).toByteArray();
            client.sendCommand(Command.BUY_SHOP_ITEMS, uziAgain, false);
            ByteReader w = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(0, w.u16());
            assertEquals(1, w.u16());
            assertEquals(8, w.u16()); assertEquals(7, w.i32()); assertEquals(1, w.i32()); // delta = 1 level
            assertEquals(0, w.u16());
            assertEquals(0, w.u16());

            byte[] bandage2 = new ByteWriter().u16(1).u16(12).u32(72).i32(2).i32(0).toByteArray();
            client.sendCommand(Command.BUY_SHOP_ITEMS, bandage2, false);
            ByteReader b2 = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(0, b2.u16());
            assertEquals(1, b2.u16());
            assertEquals(8, b2.u16()); assertEquals(72, b2.i32()); assertEquals(2, b2.i32()); // delta = 2 uses
            byte[] bandage3 = new ByteWriter().u16(1).u16(12).u32(72).i32(3).i32(0).toByteArray();
            client.sendCommand(Command.BUY_SHOP_ITEMS, bandage3, false);
            ByteReader b3 = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(0, b3.u16());
            assertEquals(1, b3.u16());
            assertEquals(8, b3.u16()); assertEquals(72, b3.i32()); assertEquals(3, b3.i32());
        }
        saved = loadSave(10001);
        assertEquals(StubPayloads.STARTER_MONEY - 510 - 400, saved.money);
        assertEquals(StubPayloads.STARTER_REAL_MONEY - 14 - 2 - 3, saved.realMoney);
        assertEquals(-12, saved.weapons.get(7), "complex weapon levels accumulate: level 2 -> -10 - 2 = -12");
        assertEquals(5, saved.weapons.get(72), "consumable weapon uses accumulate");
        assertEquals(7, saved.purchases.size());
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(StubPayloads.STARTER_MONEY - 910, reloaded.money);
            assertEquals(StubPayloads.STARTER_REAL_MONEY - 19, reloaded.realMoney);
            assertEquals(3, reloaded.weapons.size());
            assertArrayEquals(new int[]{7, -12}, reloaded.weapons.get(1), "UZI level 2 -> count -12 on the wire");
            assertArrayEquals(new int[]{72, 5}, reloaded.weapons.get(2));
        }
    }

    /**
     * Consumable weapons (ShopCatalog infinite=false): DRILL 11 (60 foozles), BANDAGE 72 / ANTITOXIN 80 (1 ruby) use
     * positive weaponRecordList counts that accumulate; complex weapons keep the -10 - level encoding; a restart
     * returns both unchanged on the EnterAccount wire. Invalid counts are clamped to 1 use (never negative).
     */
    @Test
    void consumableWeaponsBuyAccumulateClampAndSurviveRestartWithComplexWeapons() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            // Cart: DRILL (11) x2 for foozles, BANDAGE (72) x3 for rubies, UZI (7, complex) level 1 for rubies.
            byte[] cart = new ByteWriter().u16(3)
                    .u16(12).u32(11).i32(2).i32(1)
                    .u16(12).u32(72).i32(3).i32(0)
                    .u16(12).u32(7).i32(1).i32(0)
                    .toByteArray();
            client.sendCommand(Command.BUY_SHOP_ITEMS, cart, false);
            Decoded resp = decode(client.readBinary());
            assertEquals(Command.SHOP_RESULT, resp.id);
            assertTrue(FrameCodec.verifySignature(resp.body, SECRET), "ShopResult must be signed");
            ByteReader r = new ByteReader(FrameCodec.stripSignature(resp.body));
            assertEquals(0, r.u16());
            assertEquals(3, r.u16(), "three weapons added");
            assertEquals(8, r.u16()); assertEquals(11, r.i32()); assertEquals(2, r.i32());
            assertEquals(8, r.u16()); assertEquals(72, r.i32()); assertEquals(3, r.i32());
            assertEquals(8, r.u16()); assertEquals(7, r.i32()); assertEquals(1, r.i32());
            assertEquals(0, r.u16());
            assertEquals(0, r.u16());
            assertEquals(0, r.remaining());
            PlayerProfile saved = loadSave(10001);
            assertEquals(2, saved.weapons.get(11), "DRILL consumable uses accumulate");
            assertEquals(3, saved.weapons.get(72), "BANDAGE consumable uses accumulate");
            assertEquals(-11, saved.weapons.get(7), "complex UZI level 1 is stored as -10 - level = -11");
            assertEquals(StubPayloads.STARTER_MONEY - 120, saved.money, "2 x 60 foozles for DRILL");
            assertEquals(StubPayloads.STARTER_REAL_MONEY - 3 - 4, saved.realMoney, "BANDAGE 3 x 1 + UZI 4 rubies");
        }
        // Restart: EnterAccount carries DRILL 2, BANDAGE 3 and UZI -11 unchanged.
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(3, reloaded.weapons().size());
            assertArrayEquals(new int[]{11, 2}, reloaded.weapons().get(0));
            assertArrayEquals(new int[]{72, 3}, reloaded.weapons().get(1));
            assertArrayEquals(new int[]{7, -11}, reloaded.weapons().get(2), "complex count stays -10-level after restart");

            // Invalid negative count is clamped to 1 use and priced as 1 unit: DRILL 2 + 1 = 3, never negative.
            byte[] clamped = new ByteWriter().u16(1).u16(12).u32(11).i32(-5).i32(1).toByteArray();
            client.sendCommand(Command.BUY_SHOP_ITEMS, clamped, false);
            ByteReader cr = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(0, cr.u16());
            assertEquals(1, cr.u16());
            assertEquals(8, cr.u16()); assertEquals(11, cr.i32()); assertEquals(1, cr.i32());
            PlayerProfile saved = loadSave(10001);
            assertEquals(3, saved.weapons.get(11), "negative count adds 1 use, not -5");
            assertEquals(StubPayloads.STARTER_MONEY - 180, saved.money, "clamped purchase costs 1 x 60 foozles");
            assertEquals(3, saved.weapons.get(72));
            assertEquals(-11, saved.weapons.get(7));
        }
        PlayerProfile persisted = new ProfileStore(serverConfig.playersDir()).load(10001);
        assertEquals(3, persisted.weapons.get(11));
        assertEquals(3, persisted.weapons.get(72));
        assertEquals(-11, persisted.weapons.get(7));
    }

    /**
     * EndBattle.items = client gameMaster.§_-s1u§() (player's used WeaponStructure {id,count}): positive consumable
     * counts decrease by the used amount on any outcome, clamp at 0 (entry removed), never go negative; infinite (-1)
     * and complex (-10-level) entries and collectedReagents are handled separately; the result persists after restart.
     */
    @Test
    void consumableWeaponsConsumedOnEndBattleNeverNegativeAndPersist() throws Exception {
        PlayerProfile seeded = new PlayerProfile(10001);
        seeded.weapons.put(11, 3);   // DRILL consumable x3
        seeded.weapons.put(72, 2);   // BANDAGE consumable x2
        seeded.weapons.put(1, -1);   // BAZOOKA infinite
        seeded.weapons.put(7, -12);  // UZI complex level 2 (-10 - 2)
        seeded.reagents.put(4, 1);
        seedSave(seeded);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            int battleId = (int) startBattle(client, 5);
            PlayerProfile afterStart = loadSave(10001);
            assertEquals(3, afterStart.weapons.get(11), "StartBattle itself does not consume weapons");
            assertEquals(2, afterStart.weapons.get(72));
            // Win: use DRILL 2 of 3, BANDAGE 5 (over-use clamps to 0), list infinite/complex ids (ignored), collect reagent 4.
            byte[] end = endBattleBody(battleId, 5, new int[][]{{11, 2}, {72, 5}, {1, 9}, {7, 9}}, new int[]{4}, 1);
            client.sendCommand(Command.END_BATTLE, end, true);
            Decoded resp = decode(client.readBinary());
            assertEquals(Command.END_BATTLE_RESULT, resp.id);
            assertTrue(FrameCodec.verifySignature(resp.body, SECRET), "EndBattleResult must be signed");
            PlayerProfile saved = loadSave(10001);
            assertEquals(1, saved.weapons.get(11), "3 - 2 = 1 DRILL use left");
            assertFalse(saved.weapons.containsKey(72), "2 - 5 clamps to 0 and removes the BANDAGE entry");
            assertEquals(-1, saved.weapons.get(1), "infinite weapon is never consumed");
            assertEquals(-12, saved.weapons.get(7), "complex weapon -10-level encoding is never consumed");
            assertEquals(2, saved.reagents.get(4), "collected reagent 4 is still added: 1 + 1");
            for (int count : saved.weapons.values()) {
                assertTrue(count == -1 || count < -10 || count > 0, "no zero/negative consumable counts: " + saved.weapons);
            }
        }
        // Restart: the decremented count is returned by EnterAccount; BANDAGE is gone, infinite/complex unchanged.
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(3, reloaded.weapons().size());
            assertArrayEquals(new int[]{11, 1}, reloaded.weapons().get(0));
            assertArrayEquals(new int[]{1, -1}, reloaded.weapons().get(1));
            assertArrayEquals(new int[]{7, -12}, reloaded.weapons().get(2));
            startBattle(client, 5);
            // Losing battle also consumes: last DRILL use over-used (5) -> removed, never -4.
            client.sendCommand(Command.END_BATTLE, endBattleBody(900, 5, new int[][]{{11, 5}, {72, 1}}, new int[0], -1), true);
            decode(client.readBinary());
            PlayerProfile afterLoss = loadSave(10001);
            assertFalse(afterLoss.weapons.containsKey(11), "last DRILL use is spent on a loss too");
            assertFalse(afterLoss.weapons.containsKey(72), "empty BANDAGE is not recreated");
            assertEquals(-1, afterLoss.weapons.get(1));
            assertEquals(-12, afterLoss.weapons.get(7));
            startBattle(client, 5);
            // Already empty/infinite/complex ids in a later endpoint change nothing and stay non-negative.
            client.sendCommand(Command.END_BATTLE, endBattleBody(901, 5, new int[][]{{11, 1}, {1, 1}, {7, 1}}, new int[0], 1), true);
            decode(client.readBinary());
            PlayerProfile afterRepeat = loadSave(10001);
            assertFalse(afterRepeat.weapons.containsKey(11));
            assertEquals(-1, afterRepeat.weapons.get(1));
            assertEquals(-12, afterRepeat.weapons.get(7));
        }
    }

    /** Consumable weapons coexist with UpgradeWeapon/DowngradeWeapon/AssembleEquip and survive a restart intact. */
    @Test
    void consumableWeaponsSurviveUpgradeDowngradeAndAssembleEquip() throws Exception {
        PlayerProfile seeded = new PlayerProfile(10001);
        seeded.weapons.put(11, 2);    // DRILL consumable
        seeded.weapons.put(72, 3);    // BANDAGE consumable
        seeded.weapons.put(7, -11);   // UZI complex level 1 -> recipe 34: 7 -> 334 (reagents 2:4, 4:4, 6:6)
        seeded.reagents.put(2, 4);
        seeded.reagents.put(4, 4);
        seeded.reagents.put(6, 6);
        seeded.stuff.add(1011);       // SAMURAI_HAT ingredient for family 1500 (1011 + BADGE 50:2, 800 foozles)
        seeded.reagents.put(50, 2);
        seedSave(seeded);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            client.sendCommand(Command.UPGRADE_WEAPON, new ByteWriter().u16(34).toByteArray(), false);
            ByteReader up = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(34, up.u16());
            assertEquals(0, up.u16());
            PlayerProfile saved = loadSave(10001);
            assertEquals(2, saved.weapons.get(11), "DRILL untouched by UpgradeWeapon");
            assertEquals(3, saved.weapons.get(72), "BANDAGE untouched by UpgradeWeapon");
            assertFalse(saved.weapons.containsKey(7));
            assertEquals(-1, saved.weapons.get(334), "upgraded weapon is infinite (-1)");
            assertEquals(List.of(34), saved.recipes);

            client.sendCommand(Command.ASSEMBLE_EQUIP, new ByteWriter().u16(1500).u16(1).toByteArray(), false);
            ByteReader eq = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(1501, eq.u16());
            assertEquals(1500, eq.u16());
            assertEquals(0, eq.u16());
            saved = loadSave(10001);
            assertEquals(2, saved.weapons.get(11));
            assertEquals(3, saved.weapons.get(72));
            assertEquals(-1, saved.weapons.get(334));
            assertTrue(saved.stuff.contains(1501));

            client.sendCommand(Command.DOWNGRADE_WEAPON, new ByteWriter().u16(34).toByteArray(), false);
            ByteReader down = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(34, down.u16());
            assertEquals(0, down.u16());
            saved = loadSave(10001);
            assertEquals(2, saved.weapons.get(11), "DRILL untouched by DowngradeWeapon");
            assertEquals(3, saved.weapons.get(72), "BANDAGE untouched by DowngradeWeapon");
            assertFalse(saved.weapons.containsKey(334));
            assertEquals(-1, saved.weapons.get(7), "downgraded complex weapon is infinite max level (-1), as in the client");
            assertTrue(saved.recipes.isEmpty());
        }
        // Restart/relogin: counts and encodings are served back unchanged on the EnterAccount wire.
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(3, reloaded.weapons().size());
            assertArrayEquals(new int[]{11, 2}, reloaded.weapons().get(0));
            assertArrayEquals(new int[]{72, 3}, reloaded.weapons().get(1));
            assertArrayEquals(new int[]{7, -1}, reloaded.weapons().get(2));
            assertEquals(StubPayloads.STARTER_REAL_MONEY - 5, reloaded.realMoney, "downgrade costs 5 rubies");
            assertEquals(StubPayloads.STARTER_MONEY - 800, reloaded.money, "samurai hat craft costs 800 foozles");
        }
    }

    @Test
    void buyShopItemsRejectsWhenNotEnoughMoneyAndSkipsUnsupportedCurrency() throws Exception {
        PlayerProfile poor = new PlayerProfile(10001);
        poor.money = 5;
        poor.realMoney = 0;
        seedSave(poor);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount

            // Р‘Р°Р·СѓРєР° for 10 foozles with only 5: NOT_ENOUGH_MONEY (3), nothing charged or granted.
            byte[] bazooka = new ByteWriter().u16(1).u16(12).u32(1).i32(-1).i32(1).toByteArray();
            client.sendCommand(Command.BUY_SHOP_ITEMS, bazooka, false);
            ByteReader r = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(3, r.u16()); // NOT_ENOUGH_MONEY
            assertEquals(0, r.u16()); // weapons
            assertEquals(0, r.u16()); // stuff
            assertEquals(0, r.u16()); // temporalStuff
            assertEquals(0, r.remaining());

            // HAT.ACE (1000) has only a foozle price; a ruby request is skipped (history only, no charge/grant).
            byte[] aceForRubies = new ByteWriter().u16(1).u16(12).u32(1000).i32(1).i32(0).toByteArray();
            client.sendCommand(Command.BUY_SHOP_ITEMS, aceForRubies, false);
            ByteReader s = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(0, s.u16()); // SUCCESS with nothing granted
            assertEquals(0, s.u16());
            assertEquals(0, s.u16());
            assertEquals(0, s.u16());
        }
        PlayerProfile saved = loadSave(10001);
        assertEquals(5, saved.money, "failed purchase must not charge");
        assertEquals(0, saved.realMoney);
        assertTrue(saved.weapons.isEmpty());
        assertTrue(saved.stuff.isEmpty());
        assertEquals(0, saved.worm.hatId);
        assertEquals(1, saved.purchases.size(), "only the skipped history-only item is recorded");
        assertEquals(1000L, saved.purchases.get(0).get("id"));
    }

    @Test
    void temporalHatPurchaseIsSavedAndReturnedOnRelogin() throws Exception {
        long before = System.currentTimeMillis() / 1000L;
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount

            // HAT.PUMPKIN_RED (1110): 1 foozle, rented for 60 minutes (client config temporalTime=60).
            byte[] body = new ByteWriter().u16(1).u16(12).u32(1110).i32(1).i32(1).toByteArray();
            client.sendCommand(Command.BUY_SHOP_ITEMS, body, false);
            ByteReader r = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(0, r.u16()); // SUCCESS
            assertEquals(0, r.u16()); // weapons
            assertEquals(1, r.u16()); // stuff
            assertEquals(1110, r.u16());
            assertEquals(1, r.u16()); // temporalStuff
            assertEquals(1110, r.u16());
            assertEquals(0, r.remaining());
        }
        long after = System.currentTimeMillis() / 1000L;
        PlayerProfile saved = loadSave(10001);
        assertEquals(StubPayloads.STARTER_MONEY - 1, saved.money);
        assertEquals(List.of(1110), saved.stuff);
        assertEquals(1110, saved.worm.hatId);
        assertEquals(1, saved.temporalItems.size());
        assertEquals(1110, saved.temporalItems.get(0).stuffId);
        int expire = saved.temporalItems.get(0).expireDate;
        assertTrue(expire >= before + 3600 && expire <= after + 3600, "expireDate must be now + 60 minutes, got " + expire);

        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(StubPayloads.STARTER_MONEY - 1, reloaded.money);
            assertEquals(List.of(1110), reloaded.stuff);
            assertEquals(1110, reloaded.hatId);
            assertEquals(1, reloaded.temporal.size());
            assertEquals(1110, reloaded.temporal.get(0).stuffId());
            assertEquals(expire, reloaded.temporal.get(0).expireDate());
        }
    }

    @Test
    void reactionCommandsPersistReactionRatePumpedFriendsAndWhoPumped() throws Exception {
        seedSave(new PlayerProfile(10002)); // another local player who will be pumped
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount

            // BuyReactionRate(4): client price REACTION (0 foozles, 1 ruby) * count / 3 = 1 ruby.
            client.sendCommand(Command.BUY_REACTION_RATE, new ByteWriter().i32(4).toByteArray(), false);
            ByteReader b = new ByteReader(decode(client.readBinary()).body);
            assertEquals(0, b.u16());  // result SUCCESS
            assertEquals(4, b.i32());  // reactionRateCount echo
            assertEquals(4, b.i32());  // reactionRateLevel
            assertEquals(0, b.remaining());

            // Too expensive (1_000_000 rubies > 49 left): NOT_ENOUGH_MONEY (3), reactionRate unchanged.
            client.sendCommand(Command.BUY_REACTION_RATE, new ByteWriter().i32(3_000_000).toByteArray(), false);
            ByteReader poor = new ByteReader(decode(client.readBinary()).body);
            assertEquals(3, poor.u16());        // result NOT_ENOUGH_MONEY
            assertEquals(3_000_000, poor.i32()); // reactionRateCount echo
            assertEquals(4, poor.i32());        // reactionRateLevel unchanged
            assertEquals(0, poor.remaining());

            // PumpReactionRate(83, signed): pump friend 10002.
            client.sendCommand(Command.PUMP_REACTION_RATE, new ByteWriter().u32(10002).utf("Player").toByteArray(), true);
            Decoded pump = decode(client.readBinary());
            assertEquals(Command.PUMP_REACTION_RATE_RESULT, pump.id);
            assertEquals(0, new ByteReader(pump.body).u8());

            // PumpReactionRates(82, signed): friend 10002 again + unknown 555 (no local save) -> OK for both.
            client.sendCommand(Command.PUMP_REACTION_RATES, new ByteWriter().u16(2).u32(10002).u32(555).toByteArray(), true);
            ByteReader ps = new ByteReader(decode(client.readBinary()).body);
            assertEquals(2, ps.u16());
            assertEquals(6, ps.u16()); assertEquals(10002, ps.u32()); assertEquals(0, ps.u8());
            assertEquals(6, ps.u16()); assertEquals(555, ps.u32()); assertEquals(0, ps.u8());
            assertEquals(0, ps.remaining());

            // Pumping the own profile raises the own reactionRate (4 -> 5).
            client.sendCommand(Command.PUMP_REACTION_RATE, new ByteWriter().u32(10001).utf("Player").toByteArray(), true);
            assertEquals(0, new ByteReader(decode(client.readBinary()).body).u8());
        }
        PlayerProfile me = loadSave(10001);
        assertEquals(5, me.reactionRate, "4 bought + 1 self pump");
        assertEquals(PlayerProfile.STARTER_REAL_MONEY - 1, me.realMoney, "BuyReactionRate(4) costs 4 / 3 = 1 ruby");
        assertEquals(2, me.pumpedFriends.get(10002L), "10002 pumped by PumpReactionRate and PumpReactionRates");
        assertEquals(1, me.pumpedFriends.get(555L));
        assertEquals(1, me.pumpedFriends.get(10001L), "self pump is recorded too");
        assertTrue(me.pumpedBy.isEmpty());
        PlayerProfile friend = loadSave(10002);
        assertEquals(2, friend.reactionRate, "pumped twice by 10001 (10002->0, 10002->1)");
        assertEquals(1, friend.pumpedBy.size(), "one pumpedBy entry per pumper per day");
        assertEquals(10001L, friend.pumpedBy.get(0).get("friendId"));

        // Relaunch of 10001: EnterAccount restores reactionRate and rubies.
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(5, reloaded.reactionRate);
            assertEquals(PlayerProfile.STARTER_REAL_MONEY - 1, reloaded.realMoney);
        }

        // Player 10002 (Login with explicit id 10002) sees who pumped them today.
        try (TestWsClient client = connect()) {
            byte[] login = new ByteWriter().u32(10002).u32(0).utf("auth-key").u16(0).u8(12).toByteArray();
            client.sendCommand(Command.LOGIN, login, true);
            ProfileSnapshot other = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(10002L, other.id);
            assertEquals(2, other.reactionRate);

            client.sendCommand(Command.GET_WHO_PUMPED_REACTION, new byte[]{1}, false);
            Decoded who = decode(client.readBinary());
            assertEquals(Command.WHO_PUMPED_REACTION_RESULT, who.id);
            ByteReader w = new ByteReader(who.body);
            assertEquals(1, w.u16());  // todayPumped
            assertEquals(14, w.u16()); // ProfileDoubleKeyStructure length: uint + UTF "12#10001"
            assertEquals(10001, w.u32());
            assertEquals("12#10001", w.utf());
            assertEquals(0, w.u16());  // yesterdayPumped
            assertEquals(0, w.u16());  // twoDaysAgoPumped
            assertEquals(0, w.remaining());
        }
    }

    @Test
    void buyRaceChargesAndPersistsSelectedRace() throws Exception {
        PlayerProfile lowRubies = new PlayerProfile(10001);
        lowRubies.realMoney = 5;
        seedSave(lowRubies);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount

            // Demon (3) for 20 rubies with only 5: NOT_ENOUGH_MONEY (3), race stays Boxer (2, the starter race).
            client.sendCommand(Command.BUY_RACE, new ByteWriter().u16(3).u16(0).toByteArray(), false);
            Decoded rejected = decode(client.readBinary());
            assertEquals(Command.BUY_RACE_RESULT, rejected.id);
            assertTrue(FrameCodec.verifySignature(rejected.body, SECRET), "BuyRaceResult must be signed");
            ByteReader poor = new ByteReader(FrameCodec.stripSignature(rejected.body));
            assertEquals(3, poor.u16());   // NOT_ENOUGH_MONEY
            assertEquals(0, poor.u16());   // cost[]
            assertEquals("", poor.utf());  // sessionKey
            assertEquals(3, poor.u16());   // raceId echo
            assertEquals(0, poor.u16());   // races
            assertEquals(0, poor.remaining());
        }
        PlayerProfile saved = loadSave(10001);
        assertEquals(5, saved.realMoney);
        assertEquals(PlayerProfile.DEFAULT_RACE_ID, saved.worm.raceId, "failed race purchase must not change the race");

        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount

            // Zombie (5) for foozles: 1200 foozles (buyable now that Boxer is the starter race).
            client.sendCommand(Command.BUY_RACE, new ByteWriter().u16(5).u16(1).toByteArray(), false);
            Decoded ok = decode(client.readBinary());
            assertEquals(Command.BUY_RACE_RESULT, ok.id);
            assertTrue(FrameCodec.verifySignature(ok.body, SECRET), "BuyRaceResult must be signed");
            ByteReader r = new ByteReader(FrameCodec.stripSignature(ok.body));
            assertEquals(0, r.u16()); // SUCCESS
            assertEquals(0, r.u16()); // cost[]
            assertEquals("", r.utf());
            assertEquals(5, r.u16()); // raceId
            assertEquals(1, r.u16()); // races
            assertEquals(0, r.remaining());

            // Unknown race and the non-shop bot race (8) are rejected with ERROR (1).
            client.sendCommand(Command.BUY_RACE, new ByteWriter().u16(99).u16(0).toByteArray(), false);
            assertEquals(1, new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body)).u16());
            client.sendCommand(Command.BUY_RACE, new ByteWriter().u16(8).u16(0).toByteArray(), false);
            assertEquals(1, new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body)).u16());
        }
        saved = loadSave(10001);
        assertEquals(StubPayloads.STARTER_MONEY - 1200, saved.money, "Zombie costs 1200 foozles");
        assertEquals(5, saved.realMoney);
        assertEquals(5, saved.worm.raceId);

        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(StubPayloads.STARTER_MONEY - 1200, reloaded.money);
            assertEquals(5, reloaded.realMoney);
            assertEquals(5, reloaded.raceId);
        }
    }

    @Test
    void selectStuffSavesOwnHatAndArtifactAndSignsReply() throws Exception {
        PlayerProfile seeded = new PlayerProfile(10001);
        seeded.stuff.add(1003); // HAT.FARMER
        seeded.stuff.add(2001); // ARTIFACT.WOODEN_SHIELD
        seedSave(seeded);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount

            // Own profile equips owned hat 1003 + artifact 2001; unknown team member 555 gets ERROR per field.
            byte[] body = new ByteWriter().u16(2)
                    .u16(12).i32(10001).u16(1003).u16(2001)
                    .u16(12).i32(555).u16(1003).u16(2001)
                    .toByteArray();
            client.sendCommand(Command.SELECT_STUFF, body, false);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.SELECT_STUFF_RESULT, response.id);
            assertTrue(FrameCodec.verifySignature(response.body, SECRET), "SelectStuffResult must be signed");
            ByteReader r = new ByteReader(FrameCodec.stripSignature(response.body));
            assertEquals(2, r.u16()); // structure count
            assertEquals(12, r.u16()); // SelectStuffResultStructure length
            assertEquals(10001, r.i32());
            assertEquals(0, r.u16()); // resultHat SUCCESS
            assertEquals(1003, r.u16());
            assertEquals(0, r.u16()); // resultArtifact SUCCESS
            assertEquals(2001, r.u16());
            assertEquals(12, r.u16());
            assertEquals(555, r.i32());
            assertEquals(1, r.u16()); // resultHat ERROR
            assertEquals(1003, r.u16());
            assertEquals(1, r.u16()); // resultArtifact ERROR
            assertEquals(2001, r.u16());
            assertEquals(0, r.remaining());
        }
        PlayerProfile saved = loadSave(10001);
        assertEquals(1003, saved.worm.hatId);
        assertEquals(2001, saved.worm.artifactId);

        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(1003, reloaded.hatId);
            assertEquals(2001, reloaded.artifactId);

            // Unowned hat 1004 is rejected (hatId stays 1003); artifact 0 unequips the artifact.
            byte[] body = new ByteWriter().u16(1).u16(12).i32(10001).u16(1004).u16(0).toByteArray();
            client.sendCommand(Command.SELECT_STUFF, body, false);
            ByteReader r = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(1, r.u16());
            assertEquals(12, r.u16());
            assertEquals(10001, r.i32());
            assertEquals(1, r.u16()); // resultHat ERROR (not owned)
            assertEquals(1004, r.u16());
            assertEquals(0, r.u16()); // resultArtifact SUCCESS (unequip)
            assertEquals(0, r.u16());
            assertEquals(0, r.remaining());
        }
        saved = loadSave(10001);
        assertEquals(1003, saved.worm.hatId);
        assertEquals(0, saved.worm.artifactId);
    }

    @Test
    void distributePointsSpendsStatPointsAndPersistsStats() throws Exception {
        try (TestWsClient client = connect()) {
            // Fresh profile: 60 stat points (client В§_-N1XВ§ total), armor=0, attack=0.
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount

            // Legit request: 10 armor + 15 attack -> SUCCESS (0), unsigned 2-byte reply.
            client.sendCommand(Command.DISTRIBUTE_POINTS, new ByteWriter().i32(10).i32(15).toByteArray(), false);
            Decoded ok = decode(client.readBinary());
            assertEquals(Command.DISTRIBUTE_POINTS_RESULT, ok.id);
            assertTrue(!FrameCodec.verifySignature(ok.body, SECRET), "DistributePointsResult is unsigned");
            ByteReader r = new ByteReader(ok.body);
            assertEquals(0, r.u16());
            assertEquals(0, r.remaining());

            // More than the remaining 35 points -> NOT_ENOUGH_POINTS (2), profile unchanged.
            client.sendCommand(Command.DISTRIBUTE_POINTS, new ByteWriter().i32(30).i32(10).toByteArray(), false);
            assertEquals(2, new ByteReader(decode(client.readBinary()).body).u16());

            // Negative delta -> ERROR (1).
            client.sendCommand(Command.DISTRIBUTE_POINTS, new ByteWriter().i32(-1).i32(0).toByteArray(), false);
            assertEquals(1, new ByteReader(decode(client.readBinary()).body).u16());
        }
        PlayerProfile saved = loadSave(10001);
        assertEquals(10, saved.worm.armor);
        assertEquals(15, saved.worm.attack);
        assertEquals(35, saved.statPoints, "60 - 10 - 15");

        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(10, reloaded.armor(), "worm.armor must survive relogin");
            assertEquals(15, reloaded.attack(), "worm.attack must survive relogin");

            // Remaining 35 points can all be spent: 20 armor + 15 attack -> statPoints 0.
            client.sendCommand(Command.DISTRIBUTE_POINTS, new ByteWriter().i32(20).i32(15).toByteArray(), false);
            assertEquals(0, new ByteReader(decode(client.readBinary()).body).u16());
            // pool is empty now -> NOT_ENOUGH_POINTS even for 1 point.
            client.sendCommand(Command.DISTRIBUTE_POINTS, new ByteWriter().i32(1).i32(0).toByteArray(), false);
            assertEquals(2, new ByteReader(decode(client.readBinary()).body).u16());
        }
        saved = loadSave(10001);
        assertEquals(30, saved.worm.armor);
        assertEquals(30, saved.worm.attack);
        assertEquals(0, saved.statPoints);
    }

    @Test
    void bossMissionsHaveNoCooldownAndAreSavedInCompletedMissions() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount

            ArenaBossState fresh = arenaBossState(client);
            assertEquals(0, fresh.curSolo(), "nothing done yet: the client offers solo boss 1 (FARMER)");
            assertTrue(fresh.bossAvailable() == 1 && fresh.bossToken() > 0,
                    "bossWinAwardToken > 0: the first solo boss is offered without a daily cooldown");

            // The same boss can be started twice in a row (no cooldown / no 'already completed' lock).
            long firstBattle = startBattle(client, 1);
            long secondBattle = startBattle(client, 1);
            assertTrue(firstBattle != secondBattle, "every StartBattle gets a fresh battleId");

            winMission(client, 1);
            PlayerProfile saved = loadSave(10001);
            assertEquals(List.of(1), saved.completedMissions, "solo boss FARMER has mission id 1 (§_-32m§.FARMER)");
            assertEquals(PlayerProfile.STARTER_MONEY + 30, saved.money, "win reward is granted");

            ArenaBossState afterBoss1 = arenaBossState(client);
            assertEquals(1, afterBoss1.curSolo(), "boss 1 done -> curSoloMissionId 1 -> the client offers boss 2");
            assertEquals(1, afterBoss1.bossToken(), "still no cooldown for the next boss");

            // Replaying a finished boss is accepted by the server too: completedMissions stays a set, reward repeats.
            startBattle(client, 1);
            winMission(client, 1);
            saved = loadSave(10001);
            assertEquals(List.of(1), saved.completedMissions, "a repeated win must not duplicate the mission id");
            assertEquals(PlayerProfile.STARTER_MONEY + 60, saved.money, "a repeated boss battle is rewarded again");

            startBattle(client, 2);
            winMission(client, 2);
            assertEquals(List.of(1, 2), loadSave(10001).completedMissions);
            assertEquals(2, arenaBossState(client).curSolo(), "boss 2 done -> the client offers boss 3");
        }
    }

    // ===================== Clans =====================

    private record MemberView(int profileId, int rank, String name, boolean online, int donation, int donationSeason,
                              int cashedMedals, boolean expelPermit, boolean muteMode, int hostProfileId) {
    }

    private record ClanView(int id, String name, int level, int size, int rating, int seasonRating, int joinRating,
                            List<Integer> emblem, String description, int reviewState, int topPlace, int prevPlace,
                            List<MemberView> members, boolean exitClosed, int treasury, int medalPrice, int cashedMedals) {
        MemberView member(int profileId) {
            for (MemberView m : members) {
                if (m.profileId() == profileId) {
                    return m;
                }
            }
            return null;
        }
    }

    private record ChatView(int actionCode, int publisherId, String publisherName, int memberId, String memberName,
                            String params) {
    }

    private record NewsView(int publisherId, String publisherName, String text) {
    }

    private record ClanLoginView(int result, ClanView clan, List<ChatView> chat, List<NewsView> news, int startSeason,
                                 int finishSeason, int remaining) {
    }

    /** Mirrors ClanMemberTOBinarySerializer. */
    private static MemberView readMemberView(ByteReader r) {
        int profileId = r.i32();
        assertEquals(String.valueOf(profileId), r.utf(), "socialProfileId");
        r.i32(); // clanId
        int rank = r.u16();
        String name = r.utf();
        boolean online = r.u8() != 0;
        r.i32(); r.i32(); r.i32(); r.i32(); // rating, seasonRating, oldPlace, lastLoginTime
        int donation = r.i32();
        int donationSeason = r.i32();
        r.i32(); // donationPrevSeason
        int cashed = r.i32();
        boolean permit = r.u8() != 0;
        boolean mute = r.u8() != 0;
        r.u32(); // joinDate
        int host = r.i32();
        r.i32(); r.i32(); // weeklyRating, yesterdayRating
        return new MemberView(profileId, rank, name, online, donation, donationSeason, cashed, permit, mute, host);
    }

    /** Mirrors ClanTOBinarySerializer (with the short structure flag/length prefix). */
    private static ClanView readClanView(ByteReader r) {
        assertTrue(r.u16() > 0, "ClanTO structure flag must be non-zero");
        int id = r.i32();
        String name = r.utf();
        int level = r.i32();
        int size = r.i32();
        int rating = r.i32();
        int seasonRating = r.i32();
        int joinRating = r.i32();
        r.i32(); // createDate
        int emblemBytes = r.u16();
        assertEquals(2, emblemBytes % 4, "emblem byte block is 2 bytes count + uint32 values");
        int emblemCount = r.u16();
        assertEquals(emblemBytes, 2 + emblemCount * 4);
        List<Integer> emblem = new ArrayList<>();
        for (int i = 0; i < emblemCount; i++) {
            emblem.add((int) r.u32());
        }
        String description = r.utf();
        int reviewState = r.u16();
        int topPlace = r.i32();
        int prevPlace = r.i32();
        int memberCount = r.u16();
        List<MemberView> members = new ArrayList<>();
        for (int i = 0; i < memberCount; i++) {
            assertTrue(r.u16() > 0, "ClanMemberTO structure flag");
            members.add(readMemberView(r));
        }
        boolean exitClosed = r.u8() != 0;
        int treasury = r.i32();
        int medalPrice = r.u8();
        int cashed = r.i32();
        return new ClanView(id, name, level, size, rating, seasonRating, joinRating, emblem, description, reviewState,
                topPlace, prevPlace, members, exitClosed, treasury, medalPrice, cashed);
    }

    private static ChatView readChatView(ByteReader r) {
        int actionCode = r.i32();
        r.i32(); // logDate
        assertEquals(12, r.u16()); // publisherSocialId (STEAM)
        int publisherId = r.i32();
        String publisherName = r.utf();
        assertEquals(12, r.u16()); // memberSocialId
        int memberId = r.i32();
        String memberName = r.utf();
        String params = r.utf();
        return new ChatView(actionCode, publisherId, publisherName, memberId, memberName, params);
    }

    private static ClanLoginView readClanLogin(byte[] body) {
        ByteReader r = new ByteReader(body);
        int result = r.u16();
        if (result != 0) {
            return new ClanLoginView(result, null, List.of(), List.of(), 0, 0, r.remaining());
        }
        ClanView clan = readClanView(r);
        List<ChatView> chat = new ArrayList<>();
        int chatCount = r.u16();
        for (int i = 0; i < chatCount; i++) {
            assertTrue(r.u16() > 0);
            chat.add(readChatView(r));
        }
        List<NewsView> news = new ArrayList<>();
        int newsCount = r.u16();
        for (int i = 0; i < newsCount; i++) {
            assertTrue(r.u16() > 0);
            r.i32(); // logDate
            assertEquals(12, r.u16()); // publisherSocialId
            int publisherId = r.i32();
            String publisherName = r.utf();
            news.add(new NewsView(publisherId, publisherName, r.utf()));
        }
        int start = r.i32();
        int finish = r.i32();
        return new ClanLoginView(result, clan, chat, news, start, finish, r.remaining());
    }

    private static List<ClanView> readClanVector(ByteReader r) {
        int count = r.u16();
        List<ClanView> clans = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            clans.add(readClanView(r));
        }
        return clans;
    }

    private static byte[] clanLoginBody(int clanId) {
        // LoginCreateClanRequest (7002): UTF clanName, short byteLen + uint vector emblem, UTF clanDescription
        ByteWriter out = new ByteWriter().utf("Тестовый клан");
        out.u16(2 + 4 * 4).u16(4).u32(1).u32(2).u32(3).u32(4); // emblem [1, 2, 3, 4]
        return out.utf("Описание клана").toByteArray();
    }

    private static Clan sampleClan(int id, String name, int seasonRating) {
        Clan c = new Clan(id);
        c.name = name;
        c.level = 1;
        c.rating = seasonRating;
        c.seasonRating = seasonRating;
        c.createDate = 1_700_000_000;
        c.emblem.addAll(List.of(1, 2, 3, 4));
        c.description = "desc";
        c.treasury = 100;
        c.medalPrice = 10;
        return c;
    }

    @Test
    void topClansListAndSummaryReturnLocalClans() throws Exception {
        Clan strong = sampleClan(1, "Стальные волки", 1450);
        strong.topPlace = 1;
        strong.members.add(new Clan.Member(10002, "Alpha", Clan.RANK_LEADER));
        strong.members.add(new Clan.Member(10003, "Beta", Clan.RANK_OFFICER));
        strong.treasury = 500;
        Clan weak = sampleClan(2, "Ночные кошки", 320);
        weak.topPlace = 2;
        weak.members.add(new Clan.Member(10004, "Gamma", Clan.RANK_LEADER));
        seedClan(strong);
        seedClan(weak);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount

            // TopClans (7117): bool season
            client.sendCommand(Command.CLAN_TOP, new ByteWriter().u8(1).toByteArray(), false);
            Decoded top = decode(client.readBinary());
            assertEquals(Command.CLAN_TOP_RESULT, top.id);
            assertTrue(!FrameCodec.verifySignature(top.body, SECRET), "clan responses are unsigned");
            ByteReader r = new ByteReader(top.body);
            assertEquals(0, r.u16()); // OK
            List<ClanView> clans = readClanVector(r);
            assertEquals(2, clans.size());
            assertEquals(1, clans.get(0).id(), "sorted by seasonRating desc");
            assertEquals("Стальные волки", clans.get(0).name());
            assertEquals(2, clans.get(0).size());
            assertEquals(500, clans.get(0).treasury());
            assertEquals(10, clans.get(0).medalPrice());
            assertEquals(2, clans.get(1).id());
            assertEquals(2, r.u16()); // oldPlaces[]
            assertEquals(1, r.i32());
            assertEquals(2, r.i32());
            assertEquals(0, r.i32()); // own rating (not in a clan)
            assertEquals(0, r.i32()); // oldPlace
            assertEquals(0, r.i32()); // playerClanPosition
            int start = (int) r.u32();
            int finish = (int) r.u32();
            assertTrue(start > 0 && finish > start, "season dates");
            assertTrue(r.i32() >= 0); // seasonId
            assertEquals(0, r.remaining());

            // ListClans (7113): UTF searchPhrase, short[] reviewStates, int offset, int limit
            client.sendCommand(Command.CLAN_LIST, new ByteWriter().utf("кош").u16(0).i32(0).i32(20).toByteArray(), false);
            Decoded list = decode(client.readBinary());
            assertEquals(Command.CLAN_LIST_RESULT, list.id);
            ByteReader lr = new ByteReader(list.body);
            assertEquals(0, lr.u16());
            List<ClanView> found = readClanVector(lr);
            assertEquals(1, found.size());
            assertEquals("Ночные кошки", found.get(0).name());
            assertEquals(0, lr.remaining());

            // GetJoinClansMainRequest (98): empty body -> all clans
            client.sendCommand(Command.GET_JOIN_CLANS_MAIN, new byte[0], false);
            Decoded joinMain = decode(client.readBinary());
            assertEquals(Command.GET_JOIN_CLANS_MAIN_RESULT, joinMain.id);
            ByteReader jr = new ByteReader(joinMain.body);
            assertEquals(2, readClanVector(jr).size());
            assertEquals(0, jr.remaining());

            // ClanSummary (7112): int clanId, int scope -> ClanTO with members
            client.sendCommand(Command.CLAN_SUMMARY, new ByteWriter().i32(1).i32(0xFFFF).toByteArray(), false);
            Decoded summary = decode(client.readBinary());
            assertEquals(Command.CLAN_SUMMARY_RESULT, summary.id);
            ByteReader sr = new ByteReader(summary.body);
            assertEquals(0, sr.u16());
            ClanView clan = readClanView(sr);
            assertEquals(1, clan.id());
            assertEquals(2, clan.members().size());
            assertEquals("Alpha", clan.members().get(0).name());
            assertEquals(Clan.RANK_LEADER, clan.members().get(0).rank());
            assertEquals(0, sr.remaining());

            // Unknown clan -> result ERR_NOT_FOUND (109) and no ClanTO
            client.sendCommand(Command.CLAN_SUMMARY, new ByteWriter().i32(99).i32(0xFFFF).toByteArray(), false);
            ByteReader nr = new ByteReader(decode(client.readBinary()).body);
            assertEquals(109, nr.u16());
            assertEquals(0, nr.remaining());
        }
    }

    @Test
    void clanCreateChatNewsAndDeleteFlowWorksAndPersists() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot fresh = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(0, fresh.clanId(), "fresh profile is not in a clan (zeroed ClanMemberStructure)");
            assertEquals(0, fresh.clanRank());
            assertEquals("", fresh.clanName());

            // LoginCreateClan (7002) -> LoginClanEnterAccount (17001): new clan 1 with the creator as leader
            client.sendCommand(Command.CLAN_LOGIN_CREATE, clanLoginBody(1), false);
            Decoded created = decode(client.readBinary());
            assertEquals(Command.CLAN_LOGIN_RESULT, created.id);
            ClanLoginView view = readClanLogin(created.body);
            assertEquals(0, view.result());
            assertEquals(1, view.clan().id());
            assertEquals("Тестовый клан", view.clan().name());
            assertEquals(List.of(1, 2, 3, 4), view.clan().emblem());
            assertEquals("Описание клана", view.clan().description());
            assertEquals(1, view.clan().members().size());
            MemberView leader = view.clan().members().get(0);
            assertEquals(10001, leader.profileId());
            assertEquals(Clan.RANK_LEADER, leader.rank());
            assertEquals(1, view.chat().size(), "clan creation is posted to the chat as an event");
            assertEquals(Command.CLAN_LOGIN_CREATE, view.chat().get(0).actionCode());
            assertTrue(view.startSeason() > 0 && view.finishSeason() > view.startSeason());
            assertEquals(0, view.remaining());
            // the creation event is broadcast after the response
            assertEquals(Command.CLAN_CHAT_MESSAGE_EVENT, decode(client.readBinary()).id);

            // Second creation is rejected: ERR_ALREADY_IN_CLAN (201) via LoginClanErrorResponse (17003)
            client.sendCommand(Command.CLAN_LOGIN_CREATE, clanLoginBody(1), false);
            Decoded rejected = decode(client.readBinary());
            assertEquals(Command.CLAN_LOGIN_ERROR, rejected.id);
            assertEquals(ClanPayloads.ERR_ALREADY_IN_CLAN, new ByteReader(rejected.body).u16());

            // PostToClanChat (7109): UTF text -> 17109 result 0 + IncomingClanMessage (7209) broadcast
            client.sendCommand(Command.CLAN_POST_TO_CHAT, new ByteWriter().utf("Привет, клан!").toByteArray(), false);
            Decoded chatResp = decode(client.readBinary());
            Decoded incoming = decode(client.readBinary());
            assertEquals(Command.CLAN_POST_TO_CHAT_RESULT, chatResp.id);
            assertEquals(0, new ByteReader(chatResp.body).u16());
            assertEquals(Command.CLAN_CHAT_MESSAGE_EVENT, incoming.id);
            ByteReader ir = new ByteReader(incoming.body);
            assertTrue(ir.u16() > 0);
            ChatView chat = readChatView(ir);
            assertEquals(Command.CLAN_POST_TO_CHAT, chat.actionCode());
            assertEquals(10001, chat.publisherId());
            assertEquals("Player", chat.publisherName());
            assertEquals("Привет, клан!", chat.params());
            assertEquals(0, ir.remaining());

            // PostClanNews (7110): UTF text -> 17110 result 0
            client.sendCommand(Command.CLAN_POST_NEWS, new ByteWriter().utf("Первая новость").toByteArray(), false);
            Decoded newsResp = decode(client.readBinary());
            assertEquals(Command.CLAN_POST_NEWS_RESULT, newsResp.id);
            assertEquals(0, new ByteReader(newsResp.body).u16());
        }
        PlayerProfile saved = loadSave(10001);
        assertEquals(1, saved.clanId);
        Clan clan = loadClan(1);
        assertEquals("Тестовый клан", clan.name);
        assertEquals(1, clan.members.size());
        assertEquals(Clan.RANK_LEADER, clan.member(10001).rank);
        assertEquals(2, clan.chat.size(), "creation event + 1 message");
        assertEquals("Привет, клан!", clan.chat.get(1).params);
        assertEquals(1, clan.news.size());
        assertEquals("Первая новость", clan.news.get(0).text);

        // Relogin: EnterAccount carries UserProfileStructure.clanMember, LoginClan (7001) returns chat + news
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(1, reloaded.clanId());
            assertEquals(Clan.RANK_LEADER, reloaded.clanRank());
            assertEquals("Тестовый клан", reloaded.clanName());

            client.sendCommand(Command.CLAN_LOGIN, new byte[0], false);
            Decoded login = decode(client.readBinary());
            assertEquals(Command.CLAN_LOGIN_RESULT, login.id);
            ClanLoginView view = readClanLogin(login.body);
            assertEquals(0, view.result());
            assertEquals(2, view.chat().size());
            assertEquals("Привет, клан!", view.chat().get(1).params());
            assertEquals(1, view.news().size());
            assertEquals("Первая новость", view.news().get(0).text());

            // Put 10 rubies into the treasury, then the leader alone deletes the clan:
            // DeleteClan (7011) -> 17011 result 0 + treasury comeback (10)
            client.sendCommand(Command.CLAN_DONATE, new ByteWriter().i32(10).toByteArray(), false);
            assertEquals(0, new ByteReader(decode(client.readBinary()).body).u16()); // DonateClanResponse
            assertEquals(Command.CLAN_CHAT_MESSAGE_EVENT, decode(client.readBinary()).id); // donate chat event
            client.sendCommand(Command.CLAN_DELETE, new byte[0], false);
            Decoded deleted = decode(client.readBinary());
            assertEquals(Command.CLAN_DELETE_RESULT, deleted.id);
            ByteReader dr = new ByteReader(deleted.body);
            assertEquals(0, dr.u16());
            assertEquals(10, dr.i32(), "treasury 10 comes back to the leader");
        }
        assertTrue(!Files.exists(serverConfig.clansDir().resolve("1.json")), "clan file is deleted");
        assertEquals(0, loadSave(10001).clanId);
        assertEquals(PlayerProfile.STARTER_REAL_MONEY, loadSave(10001).realMoney, "1000 - 10 donated + 10 comeback");
    }

    @Test
    void clanJoinDonateCashMedalsAndChatPersist() throws Exception {
        Clan clan = sampleClan(1, "Стальные волки", 100);
        clan.treasury = 100;
        clan.medalPrice = 10;
        clan.members.add(new Clan.Member(10002, "Alpha", Clan.RANK_LEADER));
        Clan closed = sampleClan(2, "Закрытый", 50);
        closed.isExitClosed = true;
        closed.members.add(new Clan.Member(10003, "Beta", Clan.RANK_LEADER));
        seedClan(clan);
        seedClan(closed);
        PlayerProfile rich = new PlayerProfile(10001);
        rich.realMoney = 1000; // donation flow below spends 150 rubies
        seedSave(rich);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount

            // LoginClan without a clan -> LoginClanErrorResponse (17003) ERR_NOT_IN_CLAN (202)
            client.sendCommand(Command.CLAN_LOGIN, new byte[0], false);
            Decoded noClan = decode(client.readBinary());
            assertEquals(Command.CLAN_LOGIN_ERROR, noClan.id);
            assertEquals(ClanPayloads.ERR_NOT_IN_CLAN, new ByteReader(noClan.body).u16());

            // Join a closed clan -> ERR_CLAN_LOCKED (208)
            client.sendCommand(Command.CLAN_LOGIN_JOIN, new ByteWriter().i32(2).i32(0).toByteArray(), false);
            assertEquals(ClanPayloads.ERR_CLAN_LOCKED, new ByteReader(decode(client.readBinary()).body).u16());

            // Join clan 1: LoginJoinClan (7003) {int clanId, int hostProfileId} -> 17001 + IncomingClanMessage
            client.sendCommand(Command.CLAN_LOGIN_JOIN, new ByteWriter().i32(1).i32(10002).toByteArray(), false);
            Decoded joined = decode(client.readBinary());
            Decoded joinEvent = decode(client.readBinary());
            assertEquals(Command.CLAN_LOGIN_RESULT, joined.id);
            ClanLoginView view = readClanLogin(joined.body);
            assertEquals(0, view.result());
            assertEquals(1, view.clan().id());
            assertEquals(2, view.clan().size(), "leader 10002 + the joined profile");
            MemberView me = view.clan().member(10001);
            assertNotNull(me);
            assertEquals(Clan.RANK_SOLDIER, me.rank());
            assertEquals(10002, me.hostProfileId());
            assertEquals(Command.CLAN_CHAT_MESSAGE_EVENT, joinEvent.id);
            ByteReader er = new ByteReader(joinEvent.body);
            assertTrue(er.u16() > 0);
            assertEquals(Command.CLAN_LOGIN_JOIN, readChatView(er).actionCode());

            // Joining again -> ERR_ALREADY_IN_CLAN (201)
            client.sendCommand(Command.CLAN_LOGIN_JOIN, new ByteWriter().i32(1).i32(0).toByteArray(), false);
            assertEquals(ClanPayloads.ERR_ALREADY_IN_CLAN, new ByteReader(decode(client.readBinary()).body).u16());

            // DonateClan (7121): int donation -> 17121 result 0; rubies -> treasury + member donations + chat event
            client.sendCommand(Command.CLAN_DONATE, new ByteWriter().i32(150).toByteArray(), false);
            Decoded donateResp = decode(client.readBinary());
            Decoded donateEvent = decode(client.readBinary());
            assertEquals(Command.CLAN_DONATE_RESULT, donateResp.id);
            assertEquals(0, new ByteReader(donateResp.body).u16());
            assertEquals(Command.CLAN_CHAT_MESSAGE_EVENT, donateEvent.id);
            ByteReader de = new ByteReader(donateEvent.body);
            assertTrue(de.u16() > 0);
            ChatView donateChat = readChatView(de);
            assertEquals(Command.CLAN_DONATE, donateChat.actionCode());
            assertEquals("150", donateChat.params());

            // Not enough rubies -> ERR_NOT_ENOUGH_MONEY (105)
            client.sendCommand(Command.CLAN_DONATE, new ByteWriter().i32(5000).toByteArray(), false);
            assertEquals(ClanPayloads.ERR_NOT_ENOUGH_MONEY, new ByteReader(decode(client.readBinary()).body).u16());

            // CashMedalsClan (7124): int medals -> 17124; payout = medals * medalPrice from treasury
            client.sendCommand(Command.CLAN_CASH_MEDALS, new ByteWriter().i32(5).toByteArray(), false);
            Decoded cashResp = decode(client.readBinary());
            Decoded cashEvent = decode(client.readBinary());
            assertEquals(Command.CLAN_CASH_MEDALS_RESULT, cashResp.id);
            assertEquals(0, new ByteReader(cashResp.body).u16());
            assertEquals(Command.CLAN_CHAT_MESSAGE_EVENT, cashEvent.id);

            // Too many medals -> ERR_NOT_ENOUGH_TREAS (112)
            client.sendCommand(Command.CLAN_CASH_MEDALS, new ByteWriter().i32(100).toByteArray(), false);
            assertEquals(ClanPayloads.ERR_NOT_ENOUGH_TREAS, new ByteReader(decode(client.readBinary()).body).u16());
        }
        PlayerProfile saved = loadSave(10001);
        assertEquals(1, saved.clanId);
        assertEquals(1000 - 150 + 50, saved.realMoney, "1000 - 150 donation + 5 medals * 10");
        Clan stored = loadClan(1);
        assertEquals(100 + 150 - 50, stored.treasury, "treasury: 100 + 150 donation - 50 payout");
        assertEquals(5, stored.cashedMedals);
        MemberView member = stored.member(10001) == null ? null
                : new MemberView(10001, stored.member(10001).rank, stored.member(10001).name, stored.member(10001).online,
                stored.member(10001).donation, stored.member(10001).donationCurrSeason, stored.member(10001).cashedMedals,
                stored.member(10001).expelPermit, stored.member(10001).muteMode, stored.member(10001).hostProfileId);
        assertNotNull(member);
        assertEquals(150, member.donation());
        assertEquals(150, member.donationSeason());
        assertEquals(5, member.cashedMedals());
        assertEquals("150", stored.chat.get(stored.chat.size() - 2).params, "donation event before cash event");
        assertEquals("5", stored.chat.get(stored.chat.size() - 1).params);

        // Relogin: LoginClan returns the saved treasury, cashed medals and member stats
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            client.sendCommand(Command.CLAN_LOGIN, new byte[0], false);
            ClanLoginView view = readClanLogin(decode(client.readBinary()).body);
            assertEquals(0, view.result());
            assertEquals(200, view.clan().treasury());
            assertEquals(5, view.clan().cashedMedals());
            MemberView me = view.clan().member(10001);
            assertEquals(150, me.donation());
            assertEquals(5, me.cashedMedals());
            assertEquals(3, view.chat().size(), "join + donate + cash events");
        }
    }

    @Test
    void clanLeaderExpelsPromotesMutesAndQuitRules() throws Exception {
        Clan clan = sampleClan(1, "Клан", 100);
        clan.treasury = 40;
        clan.members.add(new Clan.Member(10002, "Alpha", Clan.RANK_LEADER));
        clan.members.add(new Clan.Member(10003, "Beta", Clan.RANK_OFFICER));
        clan.members.add(new Clan.Member(10001, "Player", Clan.RANK_SOLDIER));
        seedClan(clan);
        PlayerProfile leaderProfile = new PlayerProfile(10002);
        leaderProfile.clanId = 1;
        seedSave(leaderProfile);
        PlayerProfile soldierProfile = new PlayerProfile(10001);
        soldierProfile.clanId = 1;
        seedSave(soldierProfile);

        // A soldier cannot donate-as-leader actions: promote/mute/expel are denied (ERR_ACCESS_DENIED 102)
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            client.sendCommand(Command.CLAN_PROMOTE_RANK, new ByteWriter().i32(10001).u16(2).toByteArray(), false);
            ByteReader pr = new ByteReader(decode(client.readBinary()).body);
            assertEquals(ClanPayloads.ERR_ACCESS_DENIED, pr.u16());
            assertEquals(10001, pr.i32());
            assertEquals(Clan.RANK_SOLDIER, pr.u16());

            client.sendCommand(Command.CLAN_SET_MUTE_MODE, new ByteWriter().i32(10003).u8(1).toByteArray(), false);
            assertEquals(ClanPayloads.ERR_ACCESS_DENIED, new ByteReader(decode(client.readBinary()).body).u16());

            // A soldier may quit: QuitClan (7105) -> 17105 OK, removed from the clan, profile.clanId = 0
            client.sendCommand(Command.CLAN_QUIT, new byte[0], false);
            Decoded quit = decode(client.readBinary());
            assertEquals(Command.CLAN_QUIT_RESULT, quit.id);
            assertEquals(0, new ByteReader(quit.body).u16());
            // The leaver is no longer a clan member, so the quit chat event is not sent back to this connection.
        }
        assertEquals(0, loadSave(10001).clanId);
        Clan afterQuit = loadClan(1);
        assertNull(afterQuit.member(10001));
        assertEquals(2, afterQuit.members.size());

        // Leader promotes an officer to leader (transfer): old leader becomes officer
        try (TestWsClient leader = connect()) {
            leader.sendCommand(Command.LOGIN, new ByteWriter().u32(10002).u32(0).utf("").u16(0).u8(0).toByteArray(), true);
            decode(leader.readBinary()); // EnterAccount of profile 10002

            // Promote the leader (10002) is rejected; promote 10003 (officer) to leader (rank 1) transfers leadership
            leader.sendCommand(Command.CLAN_PROMOTE_RANK, new ByteWriter().i32(10003).u16(1).toByteArray(), false);
            Decoded promoted = decode(leader.readBinary());
            Decoded event = decode(leader.readBinary());
            assertEquals(Command.CLAN_PROMOTE_RESULT, promoted.id);
            ByteReader pr = new ByteReader(promoted.body);
            assertEquals(0, pr.u16());
            assertEquals(10003, pr.i32());
            assertEquals(Clan.RANK_LEADER, pr.u16());
            assertEquals(Command.CLAN_CHAT_MESSAGE_EVENT, event.id);

            // Mute 10003 now impossible (leader); mute 10002? self? use expel of non-existing member -> INVALID_ARGUMENT
            leader.sendCommand(Command.CLAN_EXPEL, new ByteWriter().i32(424242).toByteArray(), false);
            ByteReader er = new ByteReader(decode(leader.readBinary()).body);
            assertEquals(ClanPayloads.ERR_INVALID_ARGUMENT, er.u16());
            assertEquals(424242, er.i32());

            // The former leader (now officer) cannot quit while others remain? officers may quit
            leader.sendCommand(Command.CLAN_QUIT, new byte[0], false);
            Decoded quit = decode(leader.readBinary());
            assertEquals(Command.CLAN_QUIT_RESULT, quit.id);
            assertEquals(0, new ByteReader(quit.body).u16());
        }
        Clan afterTransfer = loadClan(1);
        assertEquals(Clan.RANK_LEADER, afterTransfer.member(10003).rank, "10003 is the new leader");
        assertNull(afterTransfer.member(10002), "former leader quit");
        assertEquals(0, loadSave(10002).clanId);
        assertEquals(Clan.RANK_LEADER, afterTransfer.member(10003).rank);
    }

    @Test
    void clanInviteIsStoredPushedToOnlineFriendAndConsumedByJoin() throws Exception {
        Clan clan = sampleClan(1, "Стальные волки", 100);
        clan.members.add(new Clan.Member(10002, "Alpha", Clan.RANK_LEADER));
        seedClan(clan);
        PlayerProfile leader = new PlayerProfile(10002);
        leader.worm.name = "Alpha";
        leader.clanId = 1;
        seedSave(leader);
        PlayerProfile target = new PlayerProfile(10001);
        target.worm.name = "Player";
        seedSave(target);
        byte[] login10002 = new ByteWriter().u32(10002).u32(0).utf("auth-key").u16(0).u8(12).toByteArray();

        try (TestWsClient a = connect(); TestWsClient b = connect()) {
            a.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(a.readBinary()); // EnterAccount 10001
            b.sendCommand(Command.LOGIN, login10002, true);
            decode(b.readBinary()); // EnterAccount 10002

            // Leader invites the online friend: InviteToClan(7102) {clanId, profileId} -> 17102 + push 94 to the friend.
            b.sendCommand(Command.CLAN_INVITE, new ByteWriter().i32(1).i32(10001).toByteArray(), false);
            Decoded inviteResp = decode(b.readBinary());
            assertEquals(Command.CLAN_INVITE_RESULT, inviteResp.id);
            ByteReader ir = new ByteReader(inviteResp.body);
            assertEquals(0, ir.u16()); // result OK
            assertEquals(0, ir.i32()); // interopCode
            assertEquals(1, ir.u16()); // invites[] (ClanInviteTO)
            assertEquals(12, ir.u16()); // structure length marker
            assertEquals(1, ir.i32());
            assertEquals(10001, ir.i32());
            long inviteDate = ir.u32();
            assertTrue(inviteDate > 0);
            assertEquals(0, ir.remaining());

            Decoded push = decode(a.readBinary());
            assertEquals(Command.INVITE_FRIEND_TO_CLAN, push.id, "InviteFriendToClan (94) pushed to the invited online player");
            assertTrue(!FrameCodec.verifySignature(push.body, SECRET), "InviteFriendToClan is unsigned");
            ByteReader pr = new ByteReader(push.body);
            assertEquals(1, pr.u16()); // structure flag
            assertEquals(1, pr.i32()); // clanId
            assertEquals("Стальные волки", pr.utf()); // clanName
            int emblemBytes = pr.u16();
            assertEquals(2 + 4 * clan.emblem.size(), emblemBytes, "clanEmblem: short byteLen + uint vector");
            assertEquals(clan.emblem.size(), pr.u16());
            for (int value : clan.emblem) {
                assertEquals(value & 0xFFFFFFFFL, pr.u32());
            }
            assertEquals(10002, pr.u32()); // inviter profileId
            assertEquals("12#10002", pr.utf()); // stringProfileId
            assertEquals(Clan.RANK_LEADER, pr.u16()); // rank
            assertEquals("Alpha", pr.utf()); // inviter name
            assertEquals(inviteDate, pr.u32()); // inviteDate
            assertEquals(0, pr.remaining());
        }

        // The invite is persisted in the target profile (EnterAccount.invites after relogin).
        PlayerProfile invited = loadSave(10001);
        assertEquals(1, invited.invites.size());
        assertEquals(1, invited.invites.get(0).clanId);
        assertEquals("Стальные волки", invited.invites.get(0).clanName);
        assertEquals(10002, invited.invites.get(0).inviterId);
        assertEquals(Clan.RANK_LEADER, invited.invites.get(0).inviterRank);
        assertEquals("Alpha", invited.invites.get(0).inviterName);
        assertEquals(clan.emblem, invited.invites.get(0).clanEmblem);

        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            Decoded enter = decode(client.readBinary());
            assertEquals(Command.ENTER_ACCOUNT, enter.id);
            assertEquals(1, parseEnterAccountInvites(FrameCodec.stripSignature(enter.body)),
                    "EnterAccount.invites carries the pending ClanInviteStructure");

            // Joining the clan consumes the invite (profile invites are cleared, member added).
            client.sendCommand(Command.CLAN_LOGIN_JOIN, new ByteWriter().i32(1).i32(10002).toByteArray(), false);
            Decoded joined = decode(client.readBinary());
            assertEquals(Command.CLAN_LOGIN_RESULT, joined.id);
            assertEquals(0, readClanLogin(joined.body).result());
            assertEquals(Command.CLAN_CHAT_MESSAGE_EVENT, decode(client.readBinary()).id);
        }
        PlayerProfile afterJoin = loadSave(10001);
        assertEquals(1, afterJoin.clanId);
        assertTrue(afterJoin.invites.isEmpty(), "the invite is removed after joining");
        assertNotNull(loadClan(1).member(10001));

        // Invite for a clan the target cannot have / unknown target is still acknowledged without failing.
        try (TestWsClient b = connect()) {
            b.sendCommand(Command.LOGIN, login10002, true);
            decode(b.readBinary());
            b.sendCommand(Command.CLAN_INVITE, new ByteWriter().i32(1).i32(10002).toByteArray(), false);
            assertEquals(ClanPayloads.ERR_ALREADY_IN_CLAN, new ByteReader(decode(b.readBinary()).body).u16());
        }
    }

    @Test
    void coopBossPaladinSoloStartBattleEndBattleRewardsAndPersists() throws Exception {
        // Replay of a completed Paladin (coop progress 101) -> base reward F 80 / 30 exp / WATERMELON 24 + BUNKER_BUSTER 58 / BOSS_PALADIN 1068.
        PlayerProfile me = new PlayerProfile(10001);
        me.money = 1000;
        me.realMoney = 10;
        me.worm.level = 30;
        me.completedMissions.add(101); // progress 101 -> boss 101 is a replay (base reward set)
        seedSave(me);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            startBattle(client, 101);
            byte[] body = new ByteWriter().u32(101 + 1).u16(0).i32(0).i32(101).u16(101)
                    .u16(0).u16(0).utf("").u16(0).u16(12).u16(1).i32(0).i32(0).u16(0).utf("session-coop").toByteArray();
            client.sendCommand(Command.END_BATTLE, body, true);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.END_BATTLE_RESULT, response.id);
            assertTrue(FrameCodec.verifySignature(response.body, SECRET), "EndBattleResult must be signed");
            ByteReader r = new ByteReader(FrameCodec.stripSignature(response.body));
            assertEquals(0, r.u16());   // validateResult OK
            assertEquals(102, r.i32()); // result echo
            assertEquals(101, r.i32()); // battleId echo
            assertEquals(101, r.u16()); // missionId echo
            assertEquals(5, r.u16(), "Paladin base awards: money 80, exp 30, WATERMELON 24x1, BUNKER_BUSTER 58x1, BOSS_PALADIN 1068");
            int[][] expected = {{1, 80, 0}, {11, 30, 0}, {5, 1, 24}, {5, 1, 58}, {8, 1, 1068}};
            for (int[] a : expected) {
                assertEquals(1, r.u16());
                assertEquals(a[0], r.u16());
                assertEquals(a[1], r.i32());
                assertEquals(a[2], r.i32());
            }
            assertEquals("session-coop", r.utf());
            assertEquals(0, r.remaining());
        }
        // Saved profile + restart (fresh ProfileStore)
        PlayerProfile saved = new ProfileStore(serverConfig.playersDir()).load(10001);
        assertEquals(1080, saved.money, "1000 + 80 foozles");
        assertEquals(10, saved.realMoney, "base reward has no rubies");
        assertEquals(30, saved.worm.experience, "30 exp");
        assertEquals(Integer.valueOf(1), saved.weapons.get(24), "WATERMELON shot");
        assertEquals(Integer.valueOf(1), saved.weapons.get(58), "BUNKER_BUSTER shot");
        assertTrue(saved.stuff.contains(1068), "BOSS_PALADIN artifact");
        assertEquals(List.of(101), saved.completedMissions, "no duplicate");
        assertEquals(1, saved.battlesPlayed);
        assertEquals(1, saved.battlesWon);
        assertEquals(80, saved.missionsEarned);
        assertEquals(101, saved.curBossMissionId());

        // Fresh profile 10004: boss 101 is the next coop boss -> second reward set (1 ruby, 60 exp, 2x weapons, BOSS_PALADIN).
        PlayerProfile fresh = new PlayerProfile(10004);
        fresh.money = 1000;
        fresh.realMoney = 10;
        fresh.worm.level = 30;
        seedSave(fresh);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN, new ByteWriter().u32(10004).u32(0).utf("auth-key").u16(0).u8(12).toByteArray(), true);
            decode(client.readBinary()); // EnterAccount
            startBattle(client, 101);
            byte[] body = new ByteWriter().u32(102).u16(0).i32(0).i32(101).u16(101)
                    .u16(0).u16(0).utf("").u16(0).u16(12).u16(1).i32(0).i32(0).u16(0).utf("session-coop-next").toByteArray();
            client.sendCommand(Command.END_BATTLE, body, true);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.END_BATTLE_RESULT, response.id);
            ByteReader r = new ByteReader(FrameCodec.stripSignature(response.body));
            assertEquals(0, r.u16());
            r.i32();
            r.i32();
            r.u16();
            assertEquals(5, r.u16(), "next/premium Paladin awards: 1 ruby, 60 exp, 24x2, 58x2, 1068");
            int[][] expected = {{2, 1, 0}, {11, 60, 0}, {5, 2, 24}, {5, 2, 58}, {8, 1, 1068}};
            for (int[] a : expected) {
                assertEquals(1, r.u16());
                assertEquals(a[0], r.u16());
                assertEquals(a[1], r.i32());
                assertEquals(a[2], r.i32());
            }
        }
        PlayerProfile savedNext = new ProfileStore(serverConfig.playersDir()).load(10004);
        assertEquals(1000, savedNext.money, "premium reward has no foozles");
        assertEquals(11, savedNext.realMoney, "10 + 1 ruby");
        assertEquals(60, savedNext.worm.experience);
        assertEquals(Integer.valueOf(2), savedNext.weapons.get(24));
        assertEquals(Integer.valueOf(2), savedNext.weapons.get(58));
        assertTrue(savedNext.stuff.contains(1068));
        assertEquals(List.of(101), savedNext.completedMissions);
        assertEquals(101, savedNext.curBossMissionId(), "Paladin completed -> client offers Hacker 102");
    }

    @Test
    void friendsForBossReturnsLocalProfilesAndSuperbossesArePlayable() throws Exception {
        PlayerProfile friend = new PlayerProfile(10002);
        friend.worm.name = "Friend";
        friend.worm.level = 3;
        seedSave(friend);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount

            // GetFriendsForBoss (93): short[] bossIds -> GetFriendsForBossResult (1093) with local friends + states
            client.sendCommand(Command.GET_FRIENDS_FOR_BOSS, new ByteWriter().u16(1).u16(101).toByteArray(), false);
            Decoded friends = decode(client.readBinary());
            assertEquals(Command.GET_FRIENDS_FOR_BOSS_RESULT, friends.id);
            assertTrue(!FrameCodec.verifySignature(friends.body, SECRET), "GetFriendsForBossResult is unsigned");
            ByteReader fr = new ByteReader(friends.body);
            assertEquals(1, fr.u16(), "one local friend (10002)");
            assertTrue(fr.u16() > 0); // SimpleProfileStructure length
            assertEquals(10002, fr.i32());
            assertEquals("Friend", fr.utf());
            fr.i32(); fr.i32(); // armor, attack
            assertEquals(3, fr.i32()); // level
            fr.i32(); fr.i32(); fr.i32(); fr.i32(); // money, realMoney, reactionRate, rating
            fr.i32(); // groupCount
            fr.u16(); fr.u16(); fr.u16(); // hatId, raceId, artifactId
            assertEquals("12#10002", fr.utf()); // socialOwnerIds
            assertEquals(0, fr.u16()); // clanMember (null: not in a clan)
            fr.u8(); fr.u8(); // rank, skin
            fr.i32(); // vipExpiryTime
            assertEquals(1, fr.u16(), "states[] count");
            assertEquals(0, fr.u16(), "STATE_SUCCESS");
            assertEquals(0, fr.remaining());

            // Superboss (co-op) 101 -> StartBattle -> win -> completedMissions + curCooperativeMissionId
            startBattle(client, 101);
            winMission(client, 101);
            ArenaBossState after101 = arenaBossState(client);
            assertEquals(101, after101.curCoop(), "big boss 101 done -> the client offers 102");
            assertEquals(1, after101.bossToken(), "no cooldown for big bosses either");
            assertEquals(List.of(101), loadSave(10001).completedMissions);

            // Replay of 101 is accepted, no duplicate in completedMissions; 102 advances the progress
            startBattle(client, 101);
            winMission(client, 101);
            startBattle(client, 102);
            winMission(client, 102);
            assertEquals(List.of(101, 102), loadSave(10001).completedMissions);
            assertEquals(102, arenaBossState(client).curCoop());
        }
    }

    /** EndTurn (120) body: missionId, battleId, random token, TurnStructure length + turnNum + empty lists, tail. */
    private static byte[] endTurnBody(int battleId, int turnNum) {
        return new ByteWriter().u16(1).u32(battleId).u16(7).u16(8).u16(turnNum) // turnLength = 8 (short + bool + int...)
                .u8(1).i32(0).i32(0).i32(0).u16(0).u16(0).u16(0) // isPlayerTurn, times, damages, empty arrays
                .u16(0).utf("").utf("session-key").toByteArray();
    }

    @Test
    void endTurnIsSignedAndAcknowledgedWithTurnNumbers() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount

            client.sendCommand(Command.END_TURN, endTurnBody(100, 1), true);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.END_TURN_RESPONSE, response.id);
            assertTrue(!FrameCodec.verifySignature(response.body, SECRET), "EndTurnResponse is unsigned");
            ByteReader r = new ByteReader(response.body);
            assertEquals(0, r.u16());   // SUCCESS
            assertEquals(100, r.u32()); // battleId echo
            assertEquals(1, r.u16());   // turnNum echo
            assertEquals(1, r.u16());   // lastTurnNum
            assertEquals(0, r.remaining());

            client.sendCommand(Command.END_TURN, endTurnBody(100, 3), true);
            ByteReader r3 = new ByteReader(decode(client.readBinary()).body);
            assertEquals(0, r3.u16());
            assertEquals(100, r3.u32());
            assertEquals(3, r3.u16());
            assertEquals(3, r3.u16(), "lastTurnNum advances to the newest turn");

            client.sendCommand(Command.END_TURN, endTurnBody(100, 2), true);
            ByteReader r2 = new ByteReader(decode(client.readBinary()).body);
            assertEquals(0, r2.u16());
            assertEquals(100, r2.u32());
            assertEquals(2, r2.u16());
            assertEquals(3, r2.u16(), "an older re-sent turn does not lower lastTurnNum");

            // EndTurn is signed: an unsigned copy is rejected with LoginError code 1 and the connection closes.
            client.sendCommand(Command.END_TURN, endTurnBody(100, 4), false);
            Decoded rejected = decode(client.readBinary());
            assertEquals(Command.LOGIN_ERROR, rejected.id);
            assertEquals(1, new ByteReader(rejected.body).u16());
        }
    }

    @Test
    void upgradeWeaponConsumesReagentsPaysMissingRubiesAndDowngradeReversesIt() throws Exception {
        PlayerProfile seeded = new PlayerProfile(10001);
        seeded.weapons.put(5, -1); // CL_GRENADE: recipe 1 needs 4:15, 3:25, 26:10 and upgrades 5 -> 301
        seeded.reagents.put(0, 7);
        seeded.reagents.put(3, 25);
        seeded.reagents.put(4, 15);
        seedSave(seeded);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            // Dense reagent vector indexed by reagent id: [7, 0, 0, 25, 15].
            assertArrayEquals(new int[]{7, 0, 0, 25, 15},
                    parseEnterAccountReagents(FrameCodec.stripSignature(decode(client.readBinary()).body)));

            // Reagent 26 x10 is missing: 10 * 100 / 100 = 10 rubies; reagents 4 and 3 are consumed.
            client.sendCommand(Command.UPGRADE_WEAPON, new ByteWriter().u16(1).toByteArray(), false);
            Decoded up = decode(client.readBinary());
            assertEquals(Command.UPGRADE_WEAPON_RESULT, up.id);
            assertTrue(FrameCodec.verifySignature(up.body, SECRET), "UpgradeWeaponResult must be signed");
            ByteReader ur = new ByteReader(FrameCodec.stripSignature(up.body));
            assertEquals(1, ur.u16()); // recipeId echo
            assertEquals(0, ur.u16()); // SUCCESS
            assertEquals(0, ur.remaining());

            // Unknown recipe and repeated upgrade are rejected with ERROR (1).
            client.sendCommand(Command.UPGRADE_WEAPON, new ByteWriter().u16(9999).toByteArray(), false);
            ByteReader unknown = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(9999, unknown.u16()); // recipeId echo
            assertEquals(1, unknown.u16());    // ERROR
            client.sendCommand(Command.UPGRADE_WEAPON, new ByteWriter().u16(1).toByteArray(), false);
            ByteReader again = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(1, again.u16()); // recipeId echo
            assertEquals(1, again.u16()); // ERROR: already upgraded

            // Downgrade: 5 rubies, weapon 301 -> 5, 80% of the recipe reagents comes back (12, 20, 8).
            client.sendCommand(Command.DOWNGRADE_WEAPON, new ByteWriter().u16(1).toByteArray(), false);
            Decoded down = decode(client.readBinary());
            assertEquals(Command.DOWNGRADE_WEAPON_RESULT, down.id);
            assertTrue(FrameCodec.verifySignature(down.body, SECRET), "DowngradeWeaponResult must be signed");
            ByteReader dr = new ByteReader(FrameCodec.stripSignature(down.body));
            assertEquals(1, dr.u16());
            assertEquals(0, dr.u16());
            assertEquals(0, dr.remaining());
            client.sendCommand(Command.DOWNGRADE_WEAPON, new ByteWriter().u16(1).toByteArray(), false);
            ByteReader againDown = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(1, againDown.u16()); // recipeId echo
            assertEquals(1, againDown.u16()); // ERROR: not upgraded anymore
        }
        PlayerProfile saved = loadSave(10001);
        assertEquals(PlayerProfile.STARTER_REAL_MONEY - 10 - 5, saved.realMoney, "starter - 10 (missing reagent 26) - 5 (downgrade)");
        assertEquals(-1, saved.weapons.get(5));
        assertTrue(!saved.weapons.containsKey(301), "upgraded weapon is removed by the downgrade");
        assertTrue(saved.recipes.isEmpty());
        assertEquals(7, saved.reagents.get(0), "unrelated reagent is untouched");
        assertEquals(12, saved.reagents.get(4), "15 * 0.8");
        assertEquals(20, saved.reagents.get(3), "25 * 0.8");
        assertEquals(8, saved.reagents.get(26), "10 * 0.8");

        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            int[] vector = parseEnterAccountReagents(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(27, vector.length, "vector is dense up to the largest reagent id (26)");
            assertEquals(7, vector[0]);
            assertEquals(20, vector[3]);
            assertEquals(12, vector[4]);
            assertEquals(8, vector[26]);
        }
    }

    @Test
    void upgradeWithAllReagentsIsFreeAndDowngradeNeedsRubies() throws Exception {
        PlayerProfile seeded = new PlayerProfile(10001);
        seeded.weapons.put(5, -1);
        seeded.reagents.put(3, 25);
        seeded.reagents.put(4, 15);
        seeded.reagents.put(26, 10);
        seedSave(seeded);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            client.sendCommand(Command.UPGRADE_WEAPON, new ByteWriter().u16(1).toByteArray(), false);
            ByteReader up = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(1, up.u16()); // recipeId echo
            assertEquals(0, up.u16()); // SUCCESS, no rubies charged
        }
        PlayerProfile saved = loadSave(10001);
        assertEquals(PlayerProfile.STARTER_REAL_MONEY, saved.realMoney, "no rubies are charged when every reagent is in stock");
        assertTrue(saved.reagents.isEmpty(), "reagents 3, 4 and 26 are consumed");
        assertEquals(-1, saved.weapons.get(301));
        assertEquals(List.of(1), saved.recipes);

        // Not enough rubies for the downgrade (costs 5): NOT_ENOUGH_MONEY (3), profile untouched.
        saved.realMoney = 4;
        seedSave(saved);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            client.sendCommand(Command.DOWNGRADE_WEAPON, new ByteWriter().u16(1).toByteArray(), false);
            ByteReader r = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(1, r.u16());
            assertEquals(3, r.u16());
        }
        PlayerProfile after = loadSave(10001);
        assertEquals(4, after.realMoney);
        assertEquals(List.of(1), after.recipes);
        assertEquals(-1, after.weapons.get(301));
    }

    @Test
    void upgradeWeaponRoundsMissingRubiesUpAndGetReagentsReturnsDenseVector() throws Exception {
        // Recipe 20: weapon 1 -> 320, reagents 4:4, 3:4, 6:2 (each priced 50). Only 1 of reagent 4 is in stock:
        // missing = 3*50 + 4*50 + 2*50 = 450 -> ceil(450 / 100) = 5 rubies (client §_-V1W§.§_-ja§).
        PlayerProfile seeded = new PlayerProfile(10001);
        seeded.weapons.put(1, -1);
        seeded.reagents.put(4, 1);
        seedSave(seeded);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            byte[] body = FrameCodec.stripSignature(decode(client.readBinary()).body);
            ProfileSnapshot first = parseEnterAccountSnapshot(body);
            assertEquals(2, first.raceId, "new profile starts as Boxer");
            assertArrayEquals(new int[]{0, 0, 0, 0, 1}, parseEnterAccountReagents(body));

            // GetReagentsForProfile (85) returns the same dense vector, unsigned.
            client.sendCommand(Command.GET_REAGENTS_FOR_PROFILE, new ByteWriter().u32(10001).toByteArray(), false);
            Decoded rp = decode(client.readBinary());
            assertEquals(Command.REAGENTS_FOR_PROFILE, rp.id);
            assertTrue(!FrameCodec.verifySignature(rp.body, SECRET), "ReagentsForProfile is unsigned");
            ByteReader rv = new ByteReader(rp.body);
            assertEquals(5, rv.u16());
            assertArrayEquals(new int[]{0, 0, 0, 0, 1}, new int[]{rv.i32(), rv.i32(), rv.i32(), rv.i32(), rv.i32()});
            assertEquals(0, rv.remaining());

            client.sendCommand(Command.UPGRADE_WEAPON, new ByteWriter().u16(20).toByteArray(), false);
            Decoded up = decode(client.readBinary());
            assertEquals(Command.UPGRADE_WEAPON_RESULT, up.id);
            assertTrue(FrameCodec.verifySignature(up.body, SECRET), "UpgradeWeaponResult must be signed");
            ByteReader ur = new ByteReader(FrameCodec.stripSignature(up.body));
            assertEquals(20, ur.u16()); // recipeId echo
            assertEquals(0, ur.u16());  // SUCCESS
            assertEquals(0, ur.remaining());
        }
        PlayerProfile saved = loadSave(10001);
        assertEquals(PlayerProfile.STARTER_REAL_MONEY - 5, saved.realMoney, "5 rubies for 9 missing reagent units (450 / 100 rounded up)");
        assertEquals(-1, saved.weapons.get(320));
        assertFalse(saved.weapons.containsKey(1));
        assertEquals(List.of(20), saved.recipes);
        assertTrue(saved.reagents.isEmpty(), "1 present reagent 4 is consumed, the missing units are covered by rubies");

        // Restart (new connection): upgraded weapon and ruby balance are reloaded from the profile JSON.
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(PlayerProfile.STARTER_REAL_MONEY - 5, reloaded.realMoney);
            assertEquals(1, reloaded.weapons.size());
            assertArrayEquals(new int[]{320, -1}, reloaded.weapons.get(0));
        }

        // Not enough rubies for the missing reagents: NOT_ENOUGH_MONEY (3), nothing changes.
        PlayerProfile poor = new PlayerProfile(10001);
        poor.realMoney = 4;
        poor.weapons.put(1, -1);
        seedSave(poor);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            client.sendCommand(Command.UPGRADE_WEAPON, new ByteWriter().u16(20).toByteArray(), false);
            ByteReader r = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(20, r.u16());
            assertEquals(3, r.u16());
        }
        PlayerProfile afterPoor = loadSave(10001);
        assertEquals(4, afterPoor.realMoney);
        assertEquals(-1, afterPoor.weapons.get(1));
        assertFalse(afterPoor.weapons.containsKey(320));
        assertTrue(afterPoor.recipes.isEmpty());
        assertTrue(afterPoor.reagents.isEmpty());
    }

    @Test
    void everyRecipeUpgradesAndDowngradesIncludingSledgehammer() throws Exception {
        assertEquals(97, CraftCatalog.recipeCount(), "all §_-Y2S§ recipes must be in craft-recipes.tsv");
        // Every recipe: buy all reagents for rubies (empty stock) -> result 0, weapon swap, recipe saved;
        // downgrade -> 5 rubies, base weapon back, 80% reagents returned, recipe removed.
        for (CraftCatalog.Recipe recipe : CraftCatalog.recipes().values()) {
            int cost = recipe.missingRubies(Map.of());
            assertTrue(cost <= 100, "recipe " + recipe.id() + " full ruby cost " + cost);
            PlayerProfile seed = new PlayerProfile(10001);
            seed.worm.level = 30;
            seed.realMoney = 1000;
            seed.weapons.put(recipe.prevUpgradeId(), -1);
            seedSave(seed);
            try (TestWsClient client = connect()) {
                client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
                decode(client.readBinary()); // EnterAccount
                client.sendCommand(Command.UPGRADE_WEAPON, new ByteWriter().u16(recipe.id()).toByteArray(), false);
                Decoded up = decode(client.readBinary());
                assertEquals(Command.UPGRADE_WEAPON_RESULT, up.id);
                assertTrue(FrameCodec.verifySignature(up.body, SECRET), "UpgradeWeaponResult must be signed");
                ByteReader ur = new ByteReader(FrameCodec.stripSignature(up.body));
                assertEquals(recipe.id(), ur.u16(), "recipeId echo " + recipe.id());
                assertEquals(0, ur.u16(), "recipe " + recipe.id() + " must upgrade");
                assertEquals(0, ur.remaining());
                PlayerProfile afterUp = loadSave(10001);
                assertEquals(1000 - cost, afterUp.realMoney, "recipe " + recipe.id() + " ruby cost");
                assertFalse(afterUp.weapons.containsKey(recipe.prevUpgradeId()), "recipe " + recipe.id());
                assertEquals(-1, afterUp.weapons.get(recipe.upgradeId()), "recipe " + recipe.id());
                assertEquals(List.of(recipe.id()), afterUp.recipes);
                assertTrue(afterUp.reagents.isEmpty());

                client.sendCommand(Command.DOWNGRADE_WEAPON, new ByteWriter().u16(recipe.id()).toByteArray(), false);
                Decoded down = decode(client.readBinary());
                assertEquals(Command.DOWNGRADE_WEAPON_RESULT, down.id);
                assertTrue(FrameCodec.verifySignature(down.body, SECRET), "DowngradeWeaponResult must be signed");
                ByteReader dr = new ByteReader(FrameCodec.stripSignature(down.body));
                assertEquals(recipe.id(), dr.u16());
                assertEquals(0, dr.u16(), "recipe " + recipe.id() + " must downgrade");
                assertEquals(0, dr.remaining());
            }
            PlayerProfile afterDown = loadSave(10001);
            assertEquals(1000 - cost - 5, afterDown.realMoney, "recipe " + recipe.id() + " downgrade fee");
            assertEquals(-1, afterDown.weapons.get(recipe.prevUpgradeId()));
            assertFalse(afterDown.weapons.containsKey(recipe.upgradeId()));
            assertTrue(afterDown.recipes.isEmpty());
            Map<Integer, Integer> refund = new TreeMap<>();
            for (int i = 0; i < recipe.reagentIds().length; i++) {
                int back = (int) (recipe.reagentAmounts()[i] * 0.8);
                if (back > 0) {
                    refund.put(recipe.reagentIds()[i], back);
                }
            }
            assertEquals(refund, afterDown.reagents, "recipe " + recipe.id() + " 80% refund");
        }

        // Sledgehammer ("Кувалда", recipe 93: 47 -> 393, reagents 20:20, 40:8, 44:8): materials-only craft and
        // NOT_ENOUGH_MONEY for rubies (44) with a complex level-3 weapon count -13; reload keeps the result.
        PlayerProfile stocked = new PlayerProfile(10001);
        stocked.worm.level = 30;
        stocked.weapons.put(47, -13);
        stocked.reagents.put(20, 20);
        stocked.reagents.put(40, 8);
        stocked.reagents.put(44, 8);
        seedSave(stocked);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot before = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(1, before.weapons.size());
            assertArrayEquals(new int[]{47, -13}, before.weapons.get(0), "complex weapon count = -10 - level");
            client.sendCommand(Command.UPGRADE_WEAPON, new ByteWriter().u16(93).toByteArray(), false);
            ByteReader r = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(93, r.u16());
            assertEquals(0, r.u16(), "Sledgehammer upgrades without rubies when all reagents are in stock");
        }
        PlayerProfile crafted = loadSave(10001);
        assertEquals(PlayerProfile.STARTER_REAL_MONEY, crafted.realMoney);
        assertEquals(-1, crafted.weapons.get(393));
        assertFalse(crafted.weapons.containsKey(47));
        assertEquals(List.of(93), crafted.recipes);
        assertTrue(crafted.reagents.isEmpty());

        PlayerProfile poor = new PlayerProfile(10001);
        poor.worm.level = 30;
        poor.realMoney = 43; // recipe 93 needs 44 rubies with an empty reagent stock
        poor.weapons.put(47, -13);
        seedSave(poor);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            client.sendCommand(Command.UPGRADE_WEAPON, new ByteWriter().u16(93).toByteArray(), false);
            ByteReader r = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(93, r.u16());
            assertEquals(3, r.u16(), "NOT_ENOUGH_MONEY: 43 < 44 rubies");
        }
        PlayerProfile unchanged = loadSave(10001);
        assertEquals(43, unchanged.realMoney);
        assertEquals(-13, unchanged.weapons.get(47));
        assertFalse(unchanged.weapons.containsKey(393));
        assertTrue(unchanged.recipes.isEmpty());

        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(43, reloaded.realMoney);
            assertArrayEquals(new int[]{47, -13}, reloaded.weapons.get(0));
        }
    }

    @Test
    void assembleEquipCraftsHatsWithFoozlesRubiesMissingReagentsAndRemake() throws Exception {
        // Foozles path: hat 1011 + 2 BADGE (id 50) + 800 foozles -> 1501 (NORMAL prefix of family 1500).
        PlayerProfile seeded = new PlayerProfile(10001);
        seeded.stuff.add(1011);
        seeded.reagents.put(50, 5);
        seedSave(seeded);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            client.sendCommand(Command.ASSEMBLE_EQUIP, new ByteWriter().u16(1500).u16(1).toByteArray(), false);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.ASSEMBLE_EQUIP_RESULT, response.id);
            assertTrue(FrameCodec.verifySignature(response.body, SECRET), "AssembleEquipResult must be signed");
            ByteReader r = new ByteReader(FrameCodec.stripSignature(response.body));
            assertEquals(1501, r.u16()); // equipId
            assertEquals(1500, r.u16()); // familyId echo
            assertEquals(0, r.u16());    // SUCCESS
            assertEquals("", r.utf());   // token is empty -> the client only checks the signature
            assertEquals(0, r.remaining());
        }
        PlayerProfile saved = loadSave(10001);
        assertEquals(PlayerProfile.STARTER_MONEY - 800, saved.money);
        assertEquals(PlayerProfile.STARTER_REAL_MONEY, saved.realMoney);
        assertEquals(1501, saved.worm.hatId, "the crafted hat is worn");
        assertEquals(List.of(1501), saved.stuff, "ingredient hat 1011 is consumed, 1501 replaces the family items");
        assertEquals(3, saved.reagents.get(50));

        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            int[] vector = parseEnterAccountReagents(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(51, vector.length);
            assertEquals(3, vector[50]);

            // Remake (family item 1501 already owned): remakeCost 1600 foozles and 3 BADGE.
            client.sendCommand(Command.ASSEMBLE_EQUIP, new ByteWriter().u16(1500).u16(1).toByteArray(), false);
            ByteReader rr = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(1501, rr.u16());
            assertEquals(1500, rr.u16());
            assertEquals(0, rr.u16());
        }
        saved = loadSave(10001);
        assertEquals(PlayerProfile.STARTER_MONEY - 800 - 1600, saved.money, "remake uses remakeCost.price");
        assertTrue(saved.reagents.isEmpty());
        assertEquals(List.of(1501), saved.stuff);

        // Rubies path with a missing reagent: 1005 (hat) + 1030 (hat) required, 5 BADGE missing.
        // realprice 12 + ceil(5 * 500 / 100) = 12 + 25 = 37 rubies -> 1511 (family 1510).
        PlayerProfile rubySeed = new PlayerProfile(10001);
        rubySeed.stuff.add(1030);
        rubySeed.stuff.add(1005);
        seedSave(rubySeed);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            client.sendCommand(Command.ASSEMBLE_EQUIP, new ByteWriter().u16(1510).u16(0).toByteArray(), false);
            ByteReader rr = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(1511, rr.u16());
            assertEquals(1510, rr.u16());
            assertEquals(0, rr.u16());
        }
        saved = loadSave(10001);
        assertEquals(PlayerProfile.STARTER_REAL_MONEY - 37, saved.realMoney, "realprice 12 + 25 rubies for the 5 missing BADGE");
        assertEquals(PlayerProfile.STARTER_MONEY, saved.money, "foozles are not charged on the rubies path");
        assertEquals(1511, saved.worm.hatId);
        assertEquals(List.of(1511), saved.stuff);

        // Rubies path with a partial BADGE stock: 1 of 5 BADGE present (consumed), 4 missing -> 12 + 4 * 500 / 100 = 32.
        PlayerProfile partialSeed = new PlayerProfile(10001);
        partialSeed.stuff.add(1030);
        partialSeed.stuff.add(1005);
        partialSeed.reagents.put(50, 1);
        seedSave(partialSeed);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            client.sendCommand(Command.ASSEMBLE_EQUIP, new ByteWriter().u16(1510).u16(0).toByteArray(), false);
            ByteReader rr = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(1511, rr.u16());
            assertEquals(1510, rr.u16());
            assertEquals(0, rr.u16());
        }
        saved = loadSave(10001);
        assertEquals(PlayerProfile.STARTER_REAL_MONEY - 32, saved.realMoney, "realprice 12 + 20 rubies for the 4 missing BADGE");
        assertTrue(saved.reagents.isEmpty(), "the present BADGE is consumed, the missing ones are covered by rubies");
        assertEquals(List.of(1511), saved.stuff);

        // Boss-drop reagents (5001..5008) have no ruby price: the client disables the craft button when one is missing
        // (EquipTopPanel.§_-AU§), so the server rejects the rubies path too instead of charging only realprice.
        // Family 1520 needs hats 1075 + 1015, reagent 5004 x1 and 8 BADGE (realprice 18 rubies).
        PlayerProfile bossSeed = new PlayerProfile(10001);
        bossSeed.stuff.add(1075);
        bossSeed.stuff.add(1015);
        bossSeed.reagents.put(50, 8);
        seedSave(bossSeed);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            client.sendCommand(Command.ASSEMBLE_EQUIP, new ByteWriter().u16(1520).u16(0).toByteArray(), false);
            ByteReader rr = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(0, rr.u16(), "equipId 0 on failure");
            assertEquals(1520, rr.u16());
            assertEquals(1, rr.u16(), "ERROR: boss-drop reagent 5004 is missing and cannot be bought");
        }
        saved = loadSave(10001);
        assertEquals(PlayerProfile.STARTER_REAL_MONEY, saved.realMoney, "rejected craft charges nothing");
        assertEquals(List.of(1075, 1015), saved.stuff);
        assertEquals(Integer.valueOf(8), saved.reagents.get(50));

        bossSeed.reagents.put(5004, 1);
        seedSave(bossSeed);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            // GetReagentsForProfile(85) returns a dense vector up to the largest reagent id (5004 -> 5005 ints).
            client.sendCommand(Command.GET_REAGENTS_FOR_PROFILE, new ByteWriter().u32(10001).toByteArray(), false);
            Decoded rp = decode(client.readBinary());
            assertEquals(Command.REAGENTS_FOR_PROFILE, rp.id);
            ByteReader rv = new ByteReader(rp.body);
            assertEquals(5005, rv.u16());
            int[] vector = new int[5005];
            for (int i = 0; i < vector.length; i++) {
                vector[i] = rv.i32();
            }
            assertEquals(0, rv.remaining());
            assertEquals(8, vector[50]);
            assertEquals(1, vector[5004]);

            client.sendCommand(Command.ASSEMBLE_EQUIP, new ByteWriter().u16(1520).u16(0).toByteArray(), false);
            ByteReader rr = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(1521, rr.u16());
            assertEquals(1520, rr.u16());
            assertEquals(0, rr.u16(), "all requirements in stock: realprice 18 rubies, no surcharge");
        }
        saved = loadSave(10001);
        assertEquals(PlayerProfile.STARTER_REAL_MONEY - 18, saved.realMoney);
        assertEquals(List.of(1521), saved.stuff);
        assertTrue(saved.reagents.isEmpty(), "5004 x1 and 8 BADGE are consumed");
        assertEquals(1521, saved.worm.hatId);

        // Missing equip ingredient and missing reagent on the foozles path are rejected with ERROR (1).
        PlayerProfile poorSeed = new PlayerProfile(10001);
        poorSeed.stuff.add(1011);
        seedSave(poorSeed);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            client.sendCommand(Command.ASSEMBLE_EQUIP, new ByteWriter().u16(1500).u16(1).toByteArray(), false);
            ByteReader rr = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(0, rr.u16()); // equipId 0 on failure
            assertEquals(1500, rr.u16());
            assertEquals(1, rr.u16()); // ERROR: BADGE x2 is missing and foozles cannot cover it
            client.sendCommand(Command.ASSEMBLE_EQUIP, new ByteWriter().u16(1510).u16(0).toByteArray(), false);
            ByteReader missingEquip = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(0, missingEquip.u16());    // equipId 0
            assertEquals(1510, missingEquip.u16()); // familyId echo
            assertEquals(1, missingEquip.u16());    // ERROR: hats 1030/1005 are not owned
            client.sendCommand(Command.ASSEMBLE_EQUIP, new ByteWriter().u16(9999).u16(0).toByteArray(), false);
            ByteReader unknownFamily = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(0, unknownFamily.u16());    // equipId 0
            assertEquals(9999, unknownFamily.u16()); // familyId echo
            assertEquals(1, unknownFamily.u16());    // ERROR: unknown family
        }
        saved = loadSave(10001);
        assertEquals(PlayerProfile.STARTER_MONEY, saved.money);
        assertEquals(PlayerProfile.STARTER_REAL_MONEY, saved.realMoney);
        assertEquals(List.of(1011), saved.stuff);

        // GetReagentsForProfile (85) returns the same dense vector, unsigned.
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.GET_REAGENTS_FOR_PROFILE, new ByteWriter().u32(10001).toByteArray(), false);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.REAGENTS_FOR_PROFILE, response.id);
            assertTrue(!FrameCodec.verifySignature(response.body, SECRET), "ReagentsForProfile is unsigned");
            ByteReader r = new ByteReader(response.body);
            assertEquals(0, r.u16(), "no reagents in the seeded save");
            assertEquals(0, r.remaining());
        }
    }

    @Test
    void winBattleGrantsAwardsAndPersistsLearningMission() throws Exception {
        try (TestWsClient client = connect()) {
            byte[] body = new ByteWriter().u32(101 + 1).u16(0).i32(0).i32(101).u16(0xFFFF) // missionId=-1 (learning), win
                    .u16(0).u16(0).utf("").u16(0).u16(12).u16(1).i32(0).i32(0).u16(0).utf("session-1").toByteArray();
            client.sendCommand(Command.END_BATTLE, body, true);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.END_BATTLE_RESULT, response.id);
            ByteReader r = new ByteReader(FrameCodec.stripSignature(response.body));
            assertEquals(0, r.u16());           // validateResult OK
            assertEquals(102, r.i32());         // result echoed
            assertEquals(101, r.i32());         // battleId echoed
            assertEquals(0xFFFF, r.u16());      // missionId -1 echoed
            assertEquals(2, r.u16());           // awards: money + experience
            assertEquals(1, r.u16());           // award[0] marker
            assertEquals(1, r.u16());           // AWARD_MONEY
            assertEquals(40, r.i32());
            assertEquals(0, r.i32());
            assertEquals(1, r.u16());           // award[1] marker
            assertEquals(11, r.u16());          // AWARD_EXPERIENCE
            assertEquals(12, r.i32());
            assertEquals(0, r.i32());
            assertEquals("session-1", r.utf());
            assertEquals(0, r.remaining());
        }
        String json = Files.readString(serverConfig.playersDir().resolve("10001.json"), StandardCharsets.UTF_8);
        ru.wormix.bombix.server.store.PlayerProfile saved =
                ru.wormix.bombix.server.store.PlayerProfile.fromJson(ru.wormix.bombix.server.store.Json.parse(json));
        assertEquals(StubPayloads.STARTER_MONEY + 40, saved.money);
        assertEquals(12, saved.worm.experience);
        assertEquals(List.of(-1), saved.completedLearning);
        assertEquals(1, saved.battlesPlayed);
        assertEquals(1, saved.battlesWon);
        assertEquals(40, saved.missionsEarned, "learning win adds 40 foozles to MISSIONS_EARNED");
        assertTrue(!json.contains(SECRET), "profile JSON must never contain the secret key");

        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(StubPayloads.STARTER_MONEY + 40, reloaded.money);
            assertEquals(12, reloaded.experience);
            assertEquals(1, reloaded.level);
        }
    }

    @Test
    void steamTransactionInitAndCommitCreditProfileOffline() throws Exception {
        String txId;
        int orderId;
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.STEAM_TRANSACTION_INIT_REQUEST, new ByteWriter().utf("instant_ruby_5").toByteArray(), false);
            Decoded init = decode(client.readBinary());
            assertEquals(Command.STEAM_TRANSACTION_INIT_RESPONSE, init.id);
            ByteReader r = new ByteReader(init.body);
            orderId = r.i32();
            txId = r.utf();
            assertTrue(orderId > 0);
            assertTrue(txId.startsWith("offline-"), txId);
            assertEquals("RU", r.utf()); // countryCode
            assertEquals("RUB", r.utf()); // currencyCode
            assertEquals("", r.utf());   // socialParams
            assertEquals(0, r.i32());    // errorCode
            assertEquals("", r.utf());   // errorMessage
            assertEquals(0, r.remaining());

            // Commit is signed: int purchaseOrderId, UTF purchaseTransactionId, UTF sessionId
            byte[] commit = new ByteWriter().i32(orderId).utf(txId).utf("session-1").toByteArray();
            client.sendCommand(Command.STEAM_TRANSACTION_COMMIT_REQUEST, commit, true);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.STEAM_TRANSACTION_COMMIT_RESPONSE, response.id);
            assertTrue(FrameCodec.verifySignature(response.body, SECRET), "SteamTransactionCommitResponse must be signed");
            ByteReader c = new ByteReader(FrameCodec.stripSignature(response.body));
            assertEquals(0, c.u16());             // moneyType 0 = REAL_MONEY (rubies)
            assertEquals("instant_ruby_5", c.utf());
            assertEquals(5, c.i32());             // count credited
            assertEquals(1, c.u16());             // awards
            assertEquals(1, c.u16());             // award marker
            assertEquals(2, c.u16());             // AWARD_REAL_MONEY
            assertEquals(5, c.i32());
            assertEquals(0, c.i32());
            assertEquals("", c.utf());            // note
            assertEquals("session-1", c.utf());   // sessionKey echo
            assertEquals(0, c.u16());             // result SUCCESS
            assertEquals(orderId, c.i32());       // order id echo
            assertEquals(txId, c.utf());          // transaction id echo
            assertEquals(0, c.remaining());
        }
        ru.wormix.bombix.server.store.PlayerProfile saved = ru.wormix.bombix.server.store.PlayerProfile.fromJson(
                ru.wormix.bombix.server.store.Json.parse(Files.readString(
                        serverConfig.playersDir().resolve("10001.json"), StandardCharsets.UTF_8)));
        assertEquals(StubPayloads.STARTER_REAL_MONEY + 5, saved.realMoney);
        assertEquals(1, saved.payments.size());
        assertEquals("instant_ruby_5", saved.payments.get(0).get("productCode"));

        // Foozles product credits money (moneyType 1) and a second unknown code is acknowledged without a grant.
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.STEAM_TRANSACTION_INIT_REQUEST, new ByteWriter().utf("instant_fuzy_500").toByteArray(), false);
            ByteReader r = new ByteReader(decode(client.readBinary()).body);
            int foozleOrder = r.i32();
            String foozleTx = r.utf();
            client.sendCommand(Command.STEAM_TRANSACTION_COMMIT_REQUEST,
                    new ByteWriter().i32(foozleOrder).utf(foozleTx).utf("session-2").toByteArray(), true);
            ByteReader c = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(1, c.u16());             // moneyType 1 = MONEY (foozles)
            assertEquals("instant_fuzy_500", c.utf());
            assertEquals(500, c.i32());
            assertEquals(1, c.u16());             // one award
            assertEquals(1, c.u16());             // award marker
            assertEquals(1, c.u16());             // AWARD_MONEY
            assertEquals(500, c.i32());
        }
        saved = ru.wormix.bombix.server.store.PlayerProfile.fromJson(ru.wormix.bombix.server.store.Json.parse(
                Files.readString(serverConfig.playersDir().resolve("10001.json"), StandardCharsets.UTF_8)));
        assertEquals(StubPayloads.STARTER_MONEY + 500, saved.money);
        assertEquals(StubPayloads.STARTER_REAL_MONEY + 5, saved.realMoney);
        assertEquals(2, saved.payments.size());

        // Relaunch: EnterAccount returns the credited foozles and rubies from players/10001.json.
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(StubPayloads.STARTER_MONEY + 500, reloaded.money);
            assertEquals(StubPayloads.STARTER_REAL_MONEY + 5, reloaded.realMoney);
        }
    }

    /**
     * Bank page "Покупка" bonus packs, verified in the real client with the patched SWF (srv40/srv41):
     * "Куча рубинов" (10+1) -> instant_ruby_11 (+11 rubies), "Сейф фузов" (50k+30k) -> instant_fuzy_80000
     * (+80000 foozles). The client sends 6001 (unsigned), then 6003 (signed) right after 6002, and applies 6004.
     */
    @Test
    void steamBankBonusPacksCreditRubiesAndFoozles() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.STEAM_TRANSACTION_INIT_REQUEST, new ByteWriter().utf("instant_ruby_11").toByteArray(), false);
            ByteReader init = new ByteReader(decode(client.readBinary()).body);
            int rubyOrder = init.i32();
            String rubyTx = init.utf();
            client.sendCommand(Command.STEAM_TRANSACTION_COMMIT_REQUEST,
                    new ByteWriter().i32(rubyOrder).utf(rubyTx).utf("bank-session-1").toByteArray(), true);
            Decoded rubyResp = decode(client.readBinary());
            assertEquals(Command.STEAM_TRANSACTION_COMMIT_RESPONSE, rubyResp.id);
            assertTrue(FrameCodec.verifySignature(rubyResp.body, SECRET), "SteamTransactionCommitResponse must be signed");
            ByteReader rc = new ByteReader(FrameCodec.stripSignature(rubyResp.body));
            assertEquals(0, rc.u16());              // moneyType 0 = rubies
            assertEquals("instant_ruby_11", rc.utf());
            assertEquals(11, rc.i32());             // bonus pack: 10 + 1
            assertEquals(1, rc.u16());              // one award
            assertEquals(1, rc.u16());
            assertEquals(2, rc.u16());              // AWARD_REAL_MONEY
            assertEquals(11, rc.i32());
            assertEquals(0, rc.i32());

            client.sendCommand(Command.STEAM_TRANSACTION_INIT_REQUEST, new ByteWriter().utf("instant_fuzy_80000").toByteArray(), false);
            ByteReader init2 = new ByteReader(decode(client.readBinary()).body);
            int fzOrder = init2.i32();
            String fzTx = init2.utf();
            client.sendCommand(Command.STEAM_TRANSACTION_COMMIT_REQUEST,
                    new ByteWriter().i32(fzOrder).utf(fzTx).utf("bank-session-2").toByteArray(), true);
            Decoded fzResp = decode(client.readBinary());
            assertEquals(Command.STEAM_TRANSACTION_COMMIT_RESPONSE, fzResp.id);
            assertTrue(FrameCodec.verifySignature(fzResp.body, SECRET), "SteamTransactionCommitResponse must be signed");
            ByteReader fc = new ByteReader(FrameCodec.stripSignature(fzResp.body));
            assertEquals(1, fc.u16());              // moneyType 1 = foozles
            assertEquals("instant_fuzy_80000", fc.utf());
            assertEquals(80000, fc.i32());          // bonus pack: 50000 + 30000
            assertEquals(1, fc.u16());
            assertEquals(1, fc.u16());
            assertEquals(1, fc.u16());              // AWARD_MONEY
            assertEquals(80000, fc.i32());
            assertEquals(0, fc.i32());
        }
        PlayerProfile saved = PlayerProfile.fromJson(Json.parse(Files.readString(
                serverConfig.playersDir().resolve("10001.json"), StandardCharsets.UTF_8)));
        assertEquals(StubPayloads.STARTER_REAL_MONEY + 11, saved.realMoney);
        assertEquals(StubPayloads.STARTER_MONEY + 80000, saved.money);
        assertEquals(2, saved.payments.size());
        assertEquals("instant_ruby_11", saved.payments.get(0).get("productCode"));
        assertEquals("instant_fuzy_80000", saved.payments.get(1).get("productCode"));

        // Relaunch (new connection): EnterAccount returns the credited balances from players/10001.json.
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(StubPayloads.STARTER_MONEY + 80000, reloaded.money);
            assertEquals(StubPayloads.STARTER_REAL_MONEY + 11, reloaded.realMoney);
        }
    }

    /** Runs the offline Steam test flow: 6001 -> 6002 -> 6003 (signed) -> 6004 (signed), optionally + clan chat event. */
    private static void buySteamProduct(TestWsClient client, String productCode, boolean expectClanEvent) throws Exception {
        client.sendCommand(Command.STEAM_TRANSACTION_INIT_REQUEST, new ByteWriter().utf(productCode).toByteArray(), false);
        ByteReader init = new ByteReader(decode(client.readBinary()).body);
        int orderId = init.i32();
        String txId = init.utf();
        client.sendCommand(Command.STEAM_TRANSACTION_COMMIT_REQUEST,
                new ByteWriter().i32(orderId).utf(txId).utf("test-session").toByteArray(), true);
        Decoded commit = decode(client.readBinary());
        assertEquals(Command.STEAM_TRANSACTION_COMMIT_RESPONSE, commit.id);
        assertTrue(FrameCodec.verifySignature(commit.body, SECRET), "SteamTransactionCommitResponse must be signed");
        if (expectClanEvent) {
            Decoded ev = decode(client.readBinary());
            assertEquals(Command.CLAN_CHAT_MESSAGE_EVENT, ev.id, "clan donation posts a 7121 chat event");
            ByteReader er = new ByteReader(ev.body);
            assertTrue(er.u16() > 0);
            assertEquals(Command.CLAN_DONATE, readChatView(er).actionCode());
        }
    }

    /** EndBattle win with collected reagents (byte ids) picked up from craft crates during the battle. */
    private static void winMissionWithReagents(TestWsClient client, int missionId, int[] reagentIds) throws Exception {
        ByteWriter out = new ByteWriter().u32(102).u16(0).i32(0).i32(101).u16(missionId & 0xFFFF)
                .u16(0).u16(0).utf("").u16(reagentIds.length);
        for (int id : reagentIds) {
            out.u8(id);
        }
        byte[] body = out.u16(12).u16(1).i32(0).i32(0).u16(0).utf("session-1").toByteArray();
        client.sendCommand(Command.END_BATTLE, body, true);
        assertEquals(Command.END_BATTLE_RESULT, decode(client.readBinary()).id);
    }

    /**
     * Clan treasury rules mirrored from the client (srv42 real-client run): ChangeClanMedalPrice is leader-only,
     * 1..10 rubies, strictly above the current price and requires treasury >= price*20 (reserve, not a deduction);
     * Bank "Казна клана" products clan_donate_1..4 credit the buyer's clan treasury (+40/85/185/490, member donation,
     * 7121 chat event); CashMedalsClan pays medals * medalPrice from the treasury to the member; member.seasonRating
     * follows the profile rating (1000 rating = 1 medal); ClanSummary carries treasury/medalPrice/cashedMedals.
     */
    @Test
    void clanTreasuryMedalPriceAndSteamDonationRules() throws Exception {
        Clan clan = sampleClan(1, "Казна", 0);
        clan.treasury = 50;
        clan.medalPrice = 1;
        clan.members.add(new Clan.Member(10002, "Alpha", Clan.RANK_LEADER));
        clan.members.add(new Clan.Member(10001, "Player", Clan.RANK_SOLDIER));
        seedClan(clan);
        PlayerProfile leaderProfile = new PlayerProfile(10002);
        leaderProfile.clanId = 1;
        seedSave(leaderProfile);
        PlayerProfile soldier = new PlayerProfile(10001);
        soldier.clanId = 1;
        soldier.rating = 2500; // 1000 rating = 1 medal -> 2 medals available
        seedSave(soldier);

        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            client.sendCommand(Command.CLAN_LOGIN, new byte[0], false);
            ClanLoginView view = readClanLogin(decode(client.readBinary()).body);
            assertEquals(0, view.result());
            assertEquals(50, view.clan().treasury());
            assertEquals(1, view.clan().medalPrice());
            // A soldier cannot change the medal price -> ERR_ACCESS_DENIED (102)
            client.sendCommand(Command.CLAN_CHANGE_MEDAL_PRICE, new ByteWriter().u8(2).toByteArray(), false);
            assertEquals(ClanPayloads.ERR_ACCESS_DENIED, new ByteReader(decode(client.readBinary()).body).u16());
        }
        assertEquals(2500, loadClan(1).member(10001).seasonRating, "LoginClan syncs member.seasonRating from profile rating");

        try (TestWsClient leader = connect()) {
            leader.sendCommand(Command.LOGIN, new ByteWriter().u32(10002).u32(0).utf("auth-key").u16(0).u8(12).toByteArray(), true);
            decode(leader.readBinary()); // EnterAccount 10002
            // price 0 / 11 (outside 1..10) and 1 (not higher than current) -> ERR_INVALID_ARGUMENT (104)
            for (int bad : new int[]{0, 11, 1}) {
                leader.sendCommand(Command.CLAN_CHANGE_MEDAL_PRICE, new ByteWriter().u8(bad).toByteArray(), false);
                assertEquals(ClanPayloads.ERR_INVALID_ARGUMENT, new ByteReader(decode(leader.readBinary()).body).u16(),
                        "price " + bad + " must be rejected");
            }
            // price 3 needs 3*20 = 60 > 50 treasury -> ERR_NOT_ENOUGH_TREAS (112)
            leader.sendCommand(Command.CLAN_CHANGE_MEDAL_PRICE, new ByteWriter().u8(3).toByteArray(), false);
            assertEquals(ClanPayloads.ERR_NOT_ENOUGH_TREAS, new ByteReader(decode(leader.readBinary()).body).u16());
            // price 2: 2*20 = 40 <= 50 -> OK + chat event 7123 params "2"; treasury is a reserve, not a cost
            leader.sendCommand(Command.CLAN_CHANGE_MEDAL_PRICE, new ByteWriter().u8(2).toByteArray(), false);
            Decoded priceResp = decode(leader.readBinary());
            Decoded priceEvent = decode(leader.readBinary());
            assertEquals(Command.CLAN_CHANGE_MEDAL_PRICE_RESULT, priceResp.id);
            assertEquals(0, new ByteReader(priceResp.body).u16());
            assertEquals(Command.CLAN_CHAT_MESSAGE_EVENT, priceEvent.id);
            ByteReader pr = new ByteReader(priceEvent.body);
            assertTrue(pr.u16() > 0);
            ChatView priceChat = readChatView(pr);
            assertEquals(Command.CLAN_CHANGE_MEDAL_PRICE, priceChat.actionCode());
            assertEquals("2", priceChat.params());
            // the same price again -> must be higher -> ERR_INVALID_ARGUMENT
            leader.sendCommand(Command.CLAN_CHANGE_MEDAL_PRICE, new ByteWriter().u8(2).toByteArray(), false);
            assertEquals(ClanPayloads.ERR_INVALID_ARGUMENT, new ByteReader(decode(leader.readBinary()).body).u16());

            // Bank "Казна клана": 6001 clan_donate_1 -> 6002 -> 6003 signed -> 6004 signed + 7121 chat event -> +40
            buySteamProduct(leader, "clan_donate_1", true);
            // price 3 is now allowed: treasury 90 >= 60
            leader.sendCommand(Command.CLAN_CHANGE_MEDAL_PRICE, new ByteWriter().u8(3).toByteArray(), false);
            assertEquals(0, new ByteReader(decode(leader.readBinary()).body).u16());
            assertEquals(Command.CLAN_CHAT_MESSAGE_EVENT, decode(leader.readBinary()).id);
        }
        Clan stored = loadClan(1);
        assertEquals(3, stored.medalPrice);
        assertEquals(90, stored.treasury, "50 + 40 clan_donate_1; price changes need a reserve but do not deduct");
        assertEquals(40, stored.member(10002).donation, "clan_donate counts as the leader's donation");
        PlayerProfile savedLeader = loadSave(10002);
        assertEquals(1, savedLeader.payments.size());
        assertEquals("clan_donate_1", savedLeader.payments.get(0).get("productCode"));
        assertEquals(40L, savedLeader.payments.get(0).get("count"));
        assertEquals(1L, savedLeader.payments.get(0).get("clanId"));
        assertEquals(PlayerProfile.STARTER_REAL_MONEY, savedLeader.realMoney, "clan donation does not touch the buyer's rubies");

        // A profile without a clan buying clan_donate_1: acknowledged, nothing credited, no payment recorded
        try (TestWsClient outsider = connect()) {
            outsider.sendCommand(Command.LOGIN, new ByteWriter().u32(10003).u32(0).utf("auth-key").u16(0).u8(12).toByteArray(), true);
            decode(outsider.readBinary()); // EnterAccount 10003 (fresh, no clan)
            buySteamProduct(outsider, "clan_donate_1", false);
        }
        assertEquals(90, loadClan(1).treasury, "outsider donation changes nothing");
        assertTrue(loadSave(10003).payments.isEmpty(), "not-in-clan donation is not recorded as a payment");

        // Soldier 10001 (rating 2500 -> 2 medals) cashes 2 medals at price 3: treasury 90 - 6 = 84, realMoney +6
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            client.sendCommand(Command.CLAN_LOGIN, new byte[0], false);
            readClanLogin(decode(client.readBinary()).body);
            client.sendCommand(Command.CLAN_CASH_MEDALS, new ByteWriter().i32(2).toByteArray(), false);
            Decoded cashResp = decode(client.readBinary());
            Decoded cashEvent = decode(client.readBinary());
            assertEquals(Command.CLAN_CASH_MEDALS_RESULT, cashResp.id);
            assertEquals(0, new ByteReader(cashResp.body).u16());
            ByteReader cr = new ByteReader(cashEvent.body);
            assertTrue(cr.u16() > 0);
            ChatView cashChat = readChatView(cr);
            assertEquals(Command.CLAN_CASH_MEDALS, cashChat.actionCode());
            assertEquals("2", cashChat.params());
            // 100 medals * 3 = 300 > 84 -> ERR_NOT_ENOUGH_TREAS (112)
            client.sendCommand(Command.CLAN_CASH_MEDALS, new ByteWriter().i32(100).toByteArray(), false);
            assertEquals(ClanPayloads.ERR_NOT_ENOUGH_TREAS, new ByteReader(decode(client.readBinary()).body).u16());
        }
        stored = loadClan(1);
        assertEquals(84, stored.treasury, "90 - 2 medals * 3");
        assertEquals(2, stored.cashedMedals);
        assertEquals(2, stored.member(10001).cashedMedals);
        assertEquals(PlayerProfile.STARTER_REAL_MONEY + 6, loadSave(10001).realMoney, "1000 + 2 medals * 3");

        // ClanSummary (7112) carries treasury, medalPrice, cashedMedals and member donations for the "Инфо" window
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary());
            client.sendCommand(Command.CLAN_SUMMARY, new ByteWriter().i32(1).i32(0).toByteArray(), false);
            Decoded summary = decode(client.readBinary());
            assertEquals(Command.CLAN_SUMMARY_RESULT, summary.id);
            ByteReader sr = new ByteReader(summary.body);
            assertEquals(0, sr.u16());
            ClanView cv = readClanView(sr);
            assertEquals(0, sr.remaining());
            assertEquals(84, cv.treasury());
            assertEquals(3, cv.medalPrice());
            assertEquals(2, cv.cashedMedals());
            assertEquals(2, cv.members().size());
            assertEquals(40, cv.member(10002).donation());
            assertEquals(2, cv.member(10001).cashedMedals());
        }
    }

    /**
     * Clean account from zero to a saved mid-game state: fresh profile -> learning -1..-5 -> shop -> boss "Фермер"
     * with reagent crates -> craft UpgradeWeapon(22) -> create clan -> DonateClan(7121) -> Bank clan_donate_1 (Steam)
     * -> ChangeClanMedalPrice(7123) -> clan chat/news -> achievements -> restart -> rating 2500 -> CashMedalsClan(7124).
     */
    @Test
    void freshAccountLearningShopCraftClanTreasuryChatBossRestartFlow() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot fresh = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(10001, fresh.id);
            assertEquals(PlayerProfile.STARTER_MONEY, fresh.money);
            assertEquals(PlayerProfile.STARTER_REAL_MONEY, fresh.realMoney);
            assertEquals(1, fresh.level);
            assertEquals(2, fresh.raceId, "a new profile starts as Boxer (raceId 2), not Zombie");
            assertEquals(0, fresh.clanId, "clean account starts without a clan");

            // Learning -1..-5: StartBattle(short missionId) + EndBattle win -> 40 foozles + 12 exp each, level-up +150
            for (int missionId = -1; missionId >= -5; missionId--) {
                startBattle(client, missionId);
                winMission(client, missionId);
            }
            PlayerProfile afterLearning = loadSave(10001);
            assertEquals(List.of(-1, -2, -3, -4, -5), afterLearning.completedLearning);
            assertEquals(2, afterLearning.worm.raceId, "learning missions keep the Boxer starter race");
            assertEquals(3, afterLearning.worm.level, "60 exp: 20 (level 2) + 40 (level 3)");
            assertEquals(0, afterLearning.worm.experience);
            assertEquals(PlayerProfile.STARTER_MONEY + 5 * 40 + 2 * PlayerProfile.LEVEL_UP_MONEY, afterLearning.money);
            assertEquals(PlayerProfile.STARTER_REAL_MONEY, afterLearning.realMoney);

            // Shop: Граната (weapon 2, 10 foozles) + Цилиндр (hat 1006, 12 rubies)
            byte[] shop = new ByteWriter().u16(2)
                    .u16(12).u32(2).i32(-1).i32(1)
                    .u16(12).u32(1006).i32(-1).i32(0)
                    .toByteArray();
            client.sendCommand(Command.BUY_SHOP_ITEMS, shop, false);
            Decoded shopResp = decode(client.readBinary());
            assertEquals(Command.SHOP_RESULT, shopResp.id);
            assertTrue(FrameCodec.verifySignature(shopResp.body, SECRET));
            assertEquals(0, new ByteReader(FrameCodec.stripSignature(shopResp.body)).u16());

            // Boss "Фермер" (mission 1): reagents collected from battle crates arrive in EndBattle.collectedReagents
            // (4x reagent 0, 4x reagent 1, 2x reagent 10 = recipe 22 "Ручная бомба": weapon 2 -> 322)
            startBattle(client, 1);
            winMissionWithReagents(client, 1, new int[]{0, 0, 0, 0, 1, 1, 1, 1, 10, 10});
            PlayerProfile afterBoss = loadSave(10001);
            assertEquals(List.of(1), afterBoss.completedMissions);
            assertEquals(Integer.valueOf(4), afterBoss.reagents.get(0));
            assertEquals(Integer.valueOf(4), afterBoss.reagents.get(1));
            assertEquals(Integer.valueOf(2), afterBoss.reagents.get(10));

            // Craft: UpgradeWeapon(86) recipe 22 consumes 0:4, 1:4, 10:2 -> weapon 322, recipes [22], no rubies needed
            client.sendCommand(Command.UPGRADE_WEAPON, new ByteWriter().u16(22).toByteArray(), false);
            Decoded up = decode(client.readBinary());
            assertEquals(Command.UPGRADE_WEAPON_RESULT, up.id);
            assertTrue(FrameCodec.verifySignature(up.body, SECRET));
            ByteReader ur = new ByteReader(FrameCodec.stripSignature(up.body));
            assertEquals(22, ur.u16());
            assertEquals(0, ur.u16());
            PlayerProfile afterCraft = loadSave(10001);
            assertTrue(afterCraft.reagents.isEmpty(), "all recipe reagents consumed");
            assertEquals(-1, afterCraft.weapons.get(322));
            assertFalse(afterCraft.weapons.containsKey(2), "base grenade replaced by the crafted weapon");
            assertEquals(List.of(22), afterCraft.recipes);
            assertEquals(1006, afterCraft.worm.hatId, "bought hat is worn");

            // Clan: LoginCreateClan(7002) -> LoginClanEnterAccount(17001) + creation chat event
            client.sendCommand(Command.CLAN_LOGIN_CREATE, clanLoginBody(1), false);
            Decoded created = decode(client.readBinary());
            assertEquals(Command.CLAN_LOGIN_RESULT, created.id);
            ClanLoginView createdView = readClanLogin(created.body);
            assertEquals(0, createdView.result());
            assertEquals(1, createdView.clan().id());
            assertEquals(Clan.RANK_LEADER, createdView.clan().member(10001).rank());
            assertEquals(Command.CLAN_CHAT_MESSAGE_EVENT, decode(client.readBinary()).id);
            assertEquals(1, loadSave(10001).clanId);

            // DonateClan(7121): 30 rubies from the balance -> treasury 30, member.donation 30, chat event 7121 "30"
            client.sendCommand(Command.CLAN_DONATE, new ByteWriter().i32(30).toByteArray(), false);
            Decoded donateResp = decode(client.readBinary());
            Decoded donateEvent = decode(client.readBinary());
            assertEquals(Command.CLAN_DONATE_RESULT, donateResp.id);
            assertEquals(0, new ByteReader(donateResp.body).u16());
            assertEquals(Command.CLAN_CHAT_MESSAGE_EVENT, donateEvent.id);
            ByteReader dr = new ByteReader(donateEvent.body);
            assertTrue(dr.u16() > 0);
            ChatView dchat = readChatView(dr);
            assertEquals(Command.CLAN_DONATE, dchat.actionCode());
            assertEquals("30", dchat.params());

            // Bank "Казна клана": clan_donate_1 via Steam flow (6001 -> 6002 -> 6003 signed -> 6004 signed) -> +40
            buySteamProduct(client, "clan_donate_1", true);
            assertEquals(70, loadClan(1).treasury);
            assertEquals(70, loadClan(1).member(10001).donation, "30 DonateClan + 40 from clan_donate_1");

            // ChangeClanMedalPrice(7123): 2 rubies/medal (needs treasury >= 40) -> OK + chat event 7123 "2"
            client.sendCommand(Command.CLAN_CHANGE_MEDAL_PRICE, new ByteWriter().u8(2).toByteArray(), false);
            Decoded priceResp = decode(client.readBinary());
            Decoded priceEvent = decode(client.readBinary());
            assertEquals(Command.CLAN_CHANGE_MEDAL_PRICE_RESULT, priceResp.id);
            assertEquals(0, new ByteReader(priceResp.body).u16());
            ByteReader pr = new ByteReader(priceEvent.body);
            assertTrue(pr.u16() > 0);
            ChatView pchat = readChatView(pr);
            assertEquals(Command.CLAN_CHANGE_MEDAL_PRICE, pchat.actionCode());
            assertEquals("2", pchat.params());

            // Clan chat + news (7109/7110)
            client.sendCommand(Command.CLAN_POST_TO_CHAT, new ByteWriter().utf("Всем привет!").toByteArray(), false);
            Decoded chatResp = decode(client.readBinary());
            assertEquals(Command.CLAN_POST_TO_CHAT_RESULT, chatResp.id);
            assertEquals(0, new ByteReader(chatResp.body).u16());
            assertEquals(Command.CLAN_CHAT_MESSAGE_EVENT, decode(client.readBinary()).id);
            client.sendCommand(Command.CLAN_POST_NEWS, new ByteWriter().utf("Первая новость").toByteArray(), false);
            Decoded newsResp = decode(client.readBinary());
            assertEquals(Command.CLAN_POST_NEWS_RESULT, newsResp.id);
            assertEquals(0, new ByteReader(newsResp.body).u16());

            // Achievements: IncreaseAchievements(3003) signed -> cumulative value 10 saved for index 5
            byte[] ach = new ByteWriter().utf("session-1").u16(1).i32(5).u16(1).i32(10).u16(0).u32(42).toByteArray();
            client.sendCommand(Command.INCREASE_ACHIEVEMENTS, ach, true);
            Decoded achResp = decode(client.readBinary());
            assertEquals(Command.INCREASE_ACHIEVEMENT_RESULT, achResp.id);
            assertTrue(FrameCodec.verifySignature(achResp.body, SECRET));
        }

        // The profile earned 2500 rating (1000 rating = 1 medal -> 2 medals); rating is stored in the save (no PvP engine offline).
        PlayerProfile withRating = loadSave(10001);
        withRating.rating = 2500;
        new ProfileStore(serverConfig.playersDir()).save(withRating);

        // Restart (new connection): EnterAccount returns saved progress; LoginClan syncs member.seasonRating = 2500;
        // CashMedalsClan(7124) 2 medals * 2 rubies = 4 -> treasury 140 - 4 = 136, realMoney += 4.
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot reloaded = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(10001, reloaded.id);
            assertEquals(3, reloaded.level);
            assertEquals(2, reloaded.raceId, "Boxer race survives a restart");
            assertEquals(2500, reloaded.rating);
            assertEquals(1, reloaded.clanId);
            assertEquals(Clan.RANK_LEADER, reloaded.clanRank());
            assertEquals("Тестовый клан", reloaded.clanName());
            // money: starter (10000) + 5*40 (learning) + 2*150 (level-ups) - 10 (Граната) + 30 (boss 1) = 10520
            assertEquals(StubPayloads.STARTER_MONEY + 520, reloaded.money);
            // rubies: starter (50) - 12 (Цилиндр) - 30 (DonateClan) = 8 before cashing 2 medals * 2
            assertEquals(StubPayloads.STARTER_REAL_MONEY - 12 - 30, reloaded.realMoney, "before cashing medals: 50 - 12 - 30");
            assertEquals(1006, reloaded.hatId);
            assertTrue(reloaded.stuff.contains(1006));
            assertEquals(4, reloaded.weapons.size(), "level 2/3 rewards 11, 45, 16 + crafted weapon 322");
            assertArrayEquals(new int[]{11, 2}, reloaded.weapons.get(0));
            assertArrayEquals(new int[]{45, -1}, reloaded.weapons.get(1));
            assertArrayEquals(new int[]{16, -1}, reloaded.weapons.get(2));
            assertArrayEquals(new int[]{322, -1}, reloaded.weapons.get(3));

            client.sendCommand(Command.CLAN_LOGIN, new byte[0], false);
            ClanLoginView view = readClanLogin(decode(client.readBinary()).body);
            assertEquals(0, view.result());
            assertEquals(70, view.clan().treasury());
            assertEquals(2, view.clan().medalPrice());
            assertEquals(0, view.clan().cashedMedals());
            assertEquals(1, view.clan().members().size());
            // member donation: 30 (DonateClan) + 40 (clan_donate_1) = 70
            assertEquals(70, view.clan().member(10001).donation());
            // chat: creation, donate 100, clan_donate 40, medal price 2, "Всем привет!"
            assertEquals(5, view.chat().size());
            assertEquals("Всем привет!", view.chat().get(4).params());
            assertEquals(1, view.news().size());
            assertEquals("Первая новость", view.news().get(0).text());

            client.sendCommand(Command.CLAN_CASH_MEDALS, new ByteWriter().i32(2).toByteArray(), false);
            Decoded cashResp = decode(client.readBinary());
            Decoded cashEvent = decode(client.readBinary());
            assertEquals(Command.CLAN_CASH_MEDALS_RESULT, cashResp.id);
            assertEquals(0, new ByteReader(cashResp.body).u16());
            ByteReader cer = new ByteReader(cashEvent.body);
            assertTrue(cer.u16() > 0);
            ChatView cchat = readChatView(cer);
            assertEquals(Command.CLAN_CASH_MEDALS, cchat.actionCode());
            assertEquals("2", cchat.params());
        }
        PlayerProfile saved = loadSave(10001);
        assertEquals(3, saved.worm.level);
        assertEquals(2, saved.worm.raceId, "Boxer starter race is persisted in the profile JSON");
        assertEquals(StubPayloads.STARTER_MONEY + 520, saved.money, "10000 starter + 200 learning + 300 level-ups - 10 shop + 30 boss");
        assertEquals(StubPayloads.STARTER_REAL_MONEY - 12 - 30 + 4, saved.realMoney, "50 starter - 12 hat - 30 DonateClan + 4 for 2 medals * 2");
        assertEquals(1, saved.clanId);
        assertEquals(-1, saved.weapons.get(322));
        assertFalse(saved.weapons.containsKey(2));
        assertEquals(Integer.valueOf(2), saved.weapons.get(11), "level 2 DRILL reward is persisted");
        assertEquals(-1, saved.weapons.get(45), "level 3 SHURIKEN reward is persisted");
        assertEquals(-1, saved.weapons.get(16), "level 3 PNEUMATIC_DRILL reward is persisted");
        assertEquals(List.of(22), saved.recipes);
        assertTrue(saved.reagents.isEmpty());
        assertEquals(List.of(-1, -2, -3, -4, -5), saved.completedLearning);
        assertEquals(List.of(1), saved.completedMissions);
        assertEquals(Integer.valueOf(10), saved.achievements.get(5));
        assertEquals(1, saved.payments.size());
        assertEquals("clan_donate_1", saved.payments.get(0).get("productCode"));
        assertEquals(40L, saved.payments.get(0).get("count"));
        Clan stored = loadClan(1);
        assertEquals(66, stored.treasury, "70 - 2 medals * 2");
        assertEquals(2, stored.medalPrice);
        assertEquals(2, stored.cashedMedals);
        assertEquals(2500, stored.member(10001).seasonRating);
        assertEquals(70, stored.member(10001).donation, "30 DonateClan + 40 clan_donate_1");
        assertEquals(2, stored.member(10001).cashedMedals);
        assertEquals(6, stored.chat.size(), "creation, donate 30, donate 40, price 2, chat text, cash 2");
        assertEquals("2", stored.chat.get(stored.chat.size() - 1).params);
        assertEquals("Всем привет!", stored.chat.get(stored.chat.size() - 2).params);
        assertEquals("Первая новость", stored.news.get(0).text);
    }

    @Test
    void getRatingReturnsEmptyListWithEchoedTypeAndWager() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.GET_RATING, new ByteWriter().u16(1).u16(0).toByteArray(), false);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.GET_RATING_RESULT, response.id);
            ByteReader r = new ByteReader(response.body);
            assertEquals(0, r.u16());  // userProfileStructures (empty)
            assertEquals(0, r.i32());  // rating
            assertEquals(0, r.i32());  // oldPlace
            assertEquals(0, r.i32());  // place
            assertEquals(1, r.u16());  // ratingType echo
            assertEquals(0, r.u16());  // battleWager echo
            assertEquals(0, r.remaining());
        }
    }

    @Test
    void getRatingReportsLeagueAndPlaceAmongLocalSaves() throws Exception {
        PlayerProfile mine = new PlayerProfile(10001);
        mine.rating = 100;
        PlayerProfile stronger = new PlayerProfile(10002);
        stronger.rating = 300;
        PlayerProfile equal = new PlayerProfile(10003);
        equal.rating = 100;
        seedSave(mine);
        seedSave(stronger);
        seedSave(equal);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            client.sendCommand(Command.GET_RATING, new ByteWriter().u16(1).u16(0).toByteArray(), false);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.GET_RATING_RESULT, response.id);
            assertTrue(!FrameCodec.verifySignature(response.body, SECRET), "GetRatingResult is unsigned");
            ByteReader r = new ByteReader(response.body);
            assertEquals(0, r.u16());   // userProfileStructures (empty)
            assertEquals(100, r.i32()); // rating
            assertEquals(2, r.i32());   // oldPlace: first report equals place
            assertEquals(2, r.i32());   // place: 10002 (300) is higher, equal 10003 keeps the lower-id tie-break
            assertEquals(1, r.u16());   // ratingType echo
            assertEquals(0, r.u16());   // battleWager echo
            assertEquals(0, r.remaining());

            // Another local save drops below 100: the next report moves the place 2 -> 1 and oldPlace stays 2.
            stronger.rating = 50;
            seedSave(stronger);
            client.sendCommand(Command.GET_RATING, new ByteWriter().u16(0).u16(10).toByteArray(), false);
            ByteReader r2 = new ByteReader(decode(client.readBinary()).body);
            r2.u16();
            assertEquals(100, r2.i32());
            assertEquals(2, r2.i32(), "oldPlace is the place reported by the previous call");
            assertEquals(1, r2.i32(), "now nobody among local saves has a higher rating");
            assertEquals(0, r2.u16());
            assertEquals(10, r2.u16());
        }
        PlayerProfile saved = loadSave(10001);
        assertEquals(1, saved.league, "rating 100 -> FIGHTER_RATING_LEAGUE (threshold 50)");
        assertEquals(1, saved.lastPlace);
        String json = Files.readString(serverConfig.playersDir().resolve("10001.json"), StandardCharsets.UTF_8);
        assertTrue(json.contains("\"league\": 1") && json.contains("\"lastPlace\": 1"), json);
    }

    @Test
    void reactionCommandsReturnStubsAndPersistReactionRate() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.GET_WHO_PUMPED_REACTION, new byte[]{1}, false);
            Decoded who = decode(client.readBinary());
            assertEquals(Command.WHO_PUMPED_REACTION_RESULT, who.id);
            ByteReader w = new ByteReader(who.body);
            assertEquals(0, w.u16());
            assertEquals(0, w.u16());
            assertEquals(0, w.u16());
            assertEquals(0, w.remaining());

            client.sendCommand(Command.BUY_REACTION_RATE, new ByteWriter().i32(5).toByteArray(), false);
            Decoded buy = decode(client.readBinary());
            assertEquals(Command.BUY_REACTION_RATE_RESULT, buy.id);
            ByteReader b = new ByteReader(buy.body);
            assertEquals(0, b.u16());  // result SUCCESS
            assertEquals(5, b.i32());  // reactionRateCount echo
            assertEquals(5, b.i32());  // reactionRateLevel = profile.reactionRate
            assertEquals(0, b.remaining());

            client.sendCommand(Command.PUMP_REACTION_RATE, new ByteWriter().u32(42).utf("Player").toByteArray(), true);
            Decoded pump = decode(client.readBinary());
            assertEquals(Command.PUMP_REACTION_RATE_RESULT, pump.id);
            assertEquals(0, new ByteReader(pump.body).u8()); // OK

            client.sendCommand(Command.PUMP_REACTION_RATES, new ByteWriter().u16(2).u32(11).u32(22).toByteArray(), true);
            ByteReader ps = new ByteReader(decode(client.readBinary()).body);
            assertEquals(2, ps.u16());  // pumpedFriends
            assertEquals(6, ps.u16());  // PumpReactionRateStructure length
            assertEquals(11, ps.u32());
            assertEquals(0, ps.u8());
            assertEquals(6, ps.u16());
            assertEquals(22, ps.u32());
            assertEquals(0, ps.u8());
            assertEquals(0, ps.remaining());

            client.sendCommand(Command.SEARCH_THE_HOUSE, new ByteWriter().utf("session-1").u32(77).u8(1).toByteArray(), true);
            Decoded search = decode(client.readBinary());
            assertEquals(Command.SEARCH_THE_HOUSE_RESULT, search.id);
            assertTrue(FrameCodec.verifySignature(search.body, SECRET), "SearchTheHouseResult must be signed");
            ByteReader s = new ByteReader(FrameCodec.stripSignature(search.body));
            assertEquals(0, s.u8());   // result EMPTY
            assertEquals(0, s.i32());  // value
            assertEquals(0, s.u8());   // availableSearchKeys
            assertEquals(77, s.u32()); // friendId echo
            assertEquals(0, s.remaining());
        }
    }

    @Test
    void postToChatEchoesChatMessageEventAndLeaveGetsNoReply() throws Exception {
        try (TestWsClient client = connect()) {
            byte[] body = new ByteWriter().u16(2).utf("").utf("hello").toByteArray();
            client.sendCommand(Command.POST_TO_CHAT, body, false);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.CHAT_MESSAGE_EVENT, response.id);
            ByteReader r = new ByteReader(response.body);
            assertEquals(0, r.u16());          // state SUCCESS
            int len = r.u16();
            assertTrue(len > 0);               // ChatMessage structure length prefix
            assertTrue(r.u32() > 0);           // id
            assertEquals(2, r.u16());          // action echoed
            r.i32();                           // logDate
            assertEquals(10001, r.i32());      // profileId
            assertEquals("", r.utf());         // profileStringId
            assertEquals("Player", r.utf());   // profileName (empty -> Player)
            assertEquals("hello", r.utf());    // message
            assertEquals("", r.utf());         // params
            assertEquals(0, r.remaining());
            assertEquals(len, response.body.length - 4); // structure prefix covers the ChatMessage fields
            client.sendCommand(Command.LEAVE_FROM_CHAT, new byte[0], false);
            client.sendCommand(Command.PING, new byte[0], false);
            assertEquals(Command.PONG, decode(client.readBinary()).id); // LeaveFromChat sends no reply
        }
    }

    @Test
    void badSignatureIsRejectedWithLoginError1AndConnectionClosed() throws Exception {
        try (TestWsClient client = connect()) {
            byte[] loginBody = new ByteWriter().u32(10001).u32(0).utf("auth").u16(0).u8(12).toByteArray();
            byte[] signed = FrameCodec.withSignature(loginBody, SECRET);
            signed[signed.length - 1] ^= 0x01; // corrupt the trailing MD5
            client.sendCommand(Command.LOGIN, signed, false); // send as-is, without re-signing

            Decoded error = decode(client.readBinary());
            assertEquals(Command.LOGIN_ERROR, error.id);
            assertEquals(Command.ERR_INCORRECT_KEY, new ByteReader(error.body).u16());
            assertTrue(client.awaitClose(), "server must close the connection after a bad signature");
        }
    }

    @Test
    void connectWithoutSignatureIsRejected() throws Exception {
        try (TestWsClient client = connect()) {
            byte[] connectBody = new ByteWriter().utf("profile").utf("auth").u16(0).u16(12).toByteArray();
            client.sendCommand(Command.CONNECT, connectBody, false); // missing MD5

            Decoded error = decode(client.readBinary());
            assertEquals(Command.LOGIN_ERROR, error.id);
            assertEquals(Command.ERR_INCORRECT_KEY, new ByteReader(error.body).u16());
            assertTrue(client.awaitClose());
        }
    }

    @Test
    void loginByProfileStringIdReturnsSignedEnterAccount() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            Decoded enterAccount = decode(client.readBinary());
            assertEquals(Command.ENTER_ACCOUNT, enterAccount.id);
            assertTrue(FrameCodec.verifySignature(enterAccount.body, SECRET), "EnterAccount must be signed");

            EnterAccountView view = parseEnterAccount(FrameCodec.stripSignature(enterAccount.body));
            assertEquals(10001L, view.profileId, "EnterAccount must carry the 32-bit local stub profile id");
            assertEquals(1, view.profileCount);
            assertEquals(32, view.sessionKey.length());
            assertEquals(0, view.remaining, "stub body must be consumed completely by the client layout");
        }
    }

    @Test
    void loginByProfileStringIdWithBadSignatureIsRejected() throws Exception {
        try (TestWsClient client = connect()) {
            byte[] signed = FrameCodec.withSignature(loginByProfileBody("76561198000000001"), SECRET);
            signed[signed.length - 1] ^= 0x01; // corrupt the trailing MD5
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, signed, false);

            Decoded error = decode(client.readBinary());
            assertEquals(Command.LOGIN_ERROR, error.id);
            assertEquals(Command.ERR_INCORRECT_KEY, new ByteReader(error.body).u16());
            assertTrue(client.awaitClose(), "server must close the connection after a bad signature");
        }
    }

    @Test
    void tlsContextEnablesLegacyAirProtocolAndRsaCipher() throws Exception {
        // The real AIR client only offers TLSv1 + TLS_RSA_WITH_AES_128_CBC_SHA; JDK 25 disables both by default.
        SSLEngine engine = TlsContextFactory.create(serverConfig).newEngine(UnpooledByteBufAllocator.DEFAULT);
        assertTrue(Arrays.asList(engine.getEnabledProtocols()).contains("TLSv1"), "TLSv1 must be enabled");
        assertTrue(Arrays.asList(engine.getEnabledCipherSuites()).contains("TLS_RSA_WITH_AES_128_CBC_SHA"),
                "TLS_RSA_WITH_AES_128_CBC_SHA must be enabled");
        engine.closeOutbound();
    }

    @Test
    void statisticsTabValuesComeFromProfileCountersMergedWithStoredAchievements() throws Exception {
        PlayerProfile seeded = new PlayerProfile(10001);
        seeded.battlesPlayed = 7;
        seeded.battlesWon = 4;
        seeded.battlesDraw = 1;
        seeded.wagersEarned = 120;
        seeded.missionsEarned = 90;
        seeded.completedMissions.addAll(List.of(1, 2, 3));
        seeded.completedLearning.addAll(List.of(-1, -2));
        seeded.achievements.put(51, 5); // client-reported PVP_WON (5) wins over the derived 4
        seeded.achievements.put(66, 9); // KILLED_BOXERS reported by IncreaseAchievements stays untouched
        seedSave(seeded);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.GET_ACHIEVEMENTS, new ByteWriter().utf("76561198000000001").u8(0).toByteArray(), true);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.GET_ACHIEVEMENTS_RESULT, response.id);
            assertTrue(FrameCodec.verifySignature(response.body, SECRET));
            ByteReader r = new ByteReader(FrameCodec.stripSignature(response.body));
            assertEquals("76561198000000001", r.utf());
            int n = r.u16();
            Map<Integer, Integer> values = new TreeMap<>();
            for (int i = 0; i < n; i++) {
                values.put(r.i32(), 0);
            }
            assertEquals(n, r.u16(), "achievementsValues has the same length as achievementsIndex");
            for (int i = 0; i < n; i++) {
                int index = (new ArrayList<>(values.keySet())).get(i);
                values.put(index, r.i32());
            }
            assertEquals(0, r.u16()); // boolAchievements
            r.u8();  // investedAwardPoints
            r.u32(); // timeSequence
            assertEquals(0, r.remaining());
            assertEquals(7, values.get(50), "PVP_PLAYED = battlesPlayed");
            assertEquals(5, values.get(51), "PVP_WON = max(stored 5, battlesWon 4)");
            assertEquals(1, values.get(52), "PVP_DRAWS = battlesDraw");
            assertEquals(7, values.get(53), "MISSIONS_PLAYED = battlesPlayed");
            assertEquals(5, values.get(54), "MISSIONS_WON = completedMissions 3 + completedLearning 2");
            assertEquals(120, values.get(55), "WAGERS_EARNED = wagersEarned");
            assertEquals(90, values.get(56), "MISSIONS_EARNED = missionsEarned");
            assertEquals(9, values.get(66), "KILLED_BOXERS stays as stored by IncreaseAchievements");
        }
        // A fresh profile still gets empty achievement arrays (all computed counters are 0 -> omitted).
        try (TestWsClient client = connect()) {
            seedSave(new PlayerProfile(10002));
            byte[] login = new ByteWriter().u32(10002).u32(0).utf("auth-key").u16(0).u8(12).toByteArray();
            client.sendCommand(Command.LOGIN, login, true);
            decode(client.readBinary()); // EnterAccount
            client.sendCommand(Command.GET_ACHIEVEMENTS, new ByteWriter().utf("12#10002").u8(0).toByteArray(), true);
            ByteReader r = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            r.utf();
            assertEquals(0, r.u16());
            assertEquals(0, r.u16());
        }
    }

    @Test
    void chooseBonusItemGrantsItemsInOrderSyncsInvestedPointsAndResetRemovesThem() throws Exception {
        PlayerProfile rich = new PlayerProfile(10001);
        rich.realMoney = 500;
        seedSave(rich);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount

            // Level-3 hat 1027 cannot be chosen before two earlier bonus items (MIN_REQUIREMENTS_ERROR = 2).
            client.sendCommand(Command.CHOOSE_BONUS_ITEM, new ByteWriter().i32(1027).toByteArray(), true);
            Decoded early = decode(client.readBinary());
            assertEquals(Command.CHOOSE_BONUS_ITEM_RESULT, early.id);
            assertTrue(FrameCodec.verifySignature(early.body, SECRET), "ChooseBonusItemResult must be signed");
            ByteReader er = new ByteReader(FrameCodec.stripSignature(early.body));
            assertEquals(2, er.u16());
            assertEquals(1027, er.i32());
            assertEquals(0, er.remaining());

            // Not a bonus item -> ERROR (1).
            client.sendCommand(Command.CHOOSE_BONUS_ITEM, new ByteWriter().i32(1).toByteArray(), true);
            ByteReader bad = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(1, bad.u16());
            assertEquals(1, bad.i32());

            // Level-1 infinite weapon 62 -> SUCCESS (0); owned = 1, investedAwardPoints = 1.
            client.sendCommand(Command.CHOOSE_BONUS_ITEM, new ByteWriter().i32(62).toByteArray(), true);
            ByteReader ok1 = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(0, ok1.u16());
            assertEquals(62, ok1.i32());
            // The same item again -> ERROR (already owned).
            client.sendCommand(Command.CHOOSE_BONUS_ITEM, new ByteWriter().i32(62).toByteArray(), true);
            ByteReader dup = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(1, dup.u16());
            assertEquals(62, dup.i32());

            // Level-1 weapon 63 -> owned 2; then level-2 weapon 64 and level-2 weapon 68; hat 1027 (level 3) is now allowed.
            client.sendCommand(Command.CHOOSE_BONUS_ITEM, new ByteWriter().i32(63).toByteArray(), true);
            assertEquals(0, new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body)).u16());
            client.sendCommand(Command.CHOOSE_BONUS_ITEM, new ByteWriter().i32(64).toByteArray(), true);
            assertEquals(0, new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body)).u16());
            client.sendCommand(Command.CHOOSE_BONUS_ITEM, new ByteWriter().i32(68).toByteArray(), true);
            assertEquals(0, new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body)).u16());
            client.sendCommand(Command.CHOOSE_BONUS_ITEM, new ByteWriter().i32(1027).toByteArray(), true);
            ByteReader hat = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(0, hat.u16());
            assertEquals(1027, hat.i32());
            PlayerProfile afterChoose = loadSave(10001);
            assertEquals(-1, afterChoose.weapons.get(62));
            assertEquals(-1, afterChoose.weapons.get(63));
            assertEquals(-1, afterChoose.weapons.get(64));
            assertEquals(-1, afterChoose.weapons.get(68));
            assertTrue(afterChoose.stuff.contains(1027), "bonus hat goes to stuff");
            assertEquals(1027, afterChoose.worm.hatId, "bonus hat is worn immediately");
            assertEquals(5, afterChoose.investedAwardPoints);

            // SyncInvestedAwardPoints (57, signed) -> SyncInvestedAwardPointsResult (10041) byte points = owned bonus items.
            client.sendCommand(Command.SYNC_INVESTED_AWARD_POINTS, new ByteWriter().utf("session-1").toByteArray(), true);
            Decoded sync = decode(client.readBinary());
            assertEquals(Command.SYNC_INVESTED_AWARD_POINTS_RESULT, sync.id);
            assertTrue(!FrameCodec.verifySignature(sync.body, SECRET), "SyncInvestedAwardPointsResult is unsigned");
            ByteReader sr = new ByteReader(sync.body);
            assertEquals(5, sr.u8());
            assertEquals(0, sr.remaining());

            // Level-4 artifact 2022 needs owned >= 3 -> allowed now (owned = 5).
            client.sendCommand(Command.CHOOSE_BONUS_ITEM, new ByteWriter().i32(2022).toByteArray(), true);
            assertEquals(0, new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body)).u16());
            PlayerProfile withArtifact = loadSave(10001);
            assertTrue(withArtifact.stuff.contains(2022));
            assertEquals(2022, withArtifact.worm.artifactId);
            assertEquals(6, withArtifact.investedAwardPoints);

            // BuyResetBonusItems (3010, signed): costs 10 rubies, removes all bonus items and zeroes invested points.
            client.sendCommand(Command.BUY_RESET_BONUS_ITEMS, new ByteWriter().i32(777).toByteArray(), true);
            Decoded reset = decode(client.readBinary());
            assertEquals(Command.BUY_RESET_BONUS_ITEMS_RESULT, reset.id);
            assertTrue(FrameCodec.verifySignature(reset.body, SECRET), "BuyResetBonusItemsResult must be signed");
            ByteReader rr = new ByteReader(FrameCodec.stripSignature(reset.body));
            assertEquals(0, rr.u16());
            assertEquals(777, rr.i32(), "requestNum echo");
            assertEquals(0, rr.remaining());
        }
        PlayerProfile reset = loadSave(10001);
        assertEquals(490, reset.realMoney, "500 - 10 rubies for the bonus reset");
        assertEquals(0, reset.investedAwardPoints);
        assertFalse(reset.weapons.containsKey(62));
        assertFalse(reset.weapons.containsKey(63));
        assertFalse(reset.weapons.containsKey(64));
        assertFalse(reset.weapons.containsKey(68));
        assertFalse(reset.stuff.contains(1027));
        assertFalse(reset.stuff.contains(2022));
        assertEquals(0, reset.worm.hatId);
        assertEquals(0, reset.worm.artifactId);

        // Not enough rubies for the reset -> NOT_ENOUGH_MONEY (3), requestNum echoed, nothing removed.
        reset.realMoney = 9;
        reset.weapons.put(62, -1);
        reset.investedAwardPoints = 1;
        seedSave(reset);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary());
            client.sendCommand(Command.BUY_RESET_BONUS_ITEMS, new ByteWriter().i32(778).toByteArray(), true);
            ByteReader rr = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(3, rr.u16());
            assertEquals(778, rr.i32());
        }
        PlayerProfile kept = loadSave(10001);
        assertEquals(-1, kept.weapons.get(62), "failed reset must not remove items");
        assertEquals(1, kept.investedAwardPoints);
        assertEquals(9, kept.realMoney);
    }

    @Test
    void resetParametersRefundsStatPointsAndChargesRubiesOrFoozles() throws Exception {
        PlayerProfile seeded = new PlayerProfile(10001);
        seeded.worm.armor = 30;
        seeded.worm.attack = 30;
        seeded.statPoints = 0;
        seeded.money = 1000;
        seeded.realMoney = 20;
        seedSave(seeded);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount

            // ResetParameters (15, unsigned) moneyType=0 (rubies, 3): armor/attack -> 0, 60 stat points returned.
            client.sendCommand(Command.RESET_PARAMETERS, new ByteWriter().i32(0).toByteArray(), false);
            Decoded r0 = decode(client.readBinary());
            assertEquals(Command.RESET_PARAMETERS_RESULT, r0.id);
            assertTrue(!FrameCodec.verifySignature(r0.body, SECRET), "ResetParametersResult is unsigned");
            assertEquals(0, new ByteReader(r0.body).u16());
            PlayerProfile after0 = loadSave(10001);
            assertEquals(0, after0.worm.armor);
            assertEquals(0, after0.worm.attack);
            assertEquals(60, after0.statPoints);
            assertEquals(17, after0.realMoney, "20 - 3 rubies");
            assertEquals(1000, after0.money);

            // Second reset with nothing spent -> ERROR (1), no charge.
            client.sendCommand(Command.RESET_PARAMETERS, new ByteWriter().i32(1).toByteArray(), false);
            assertEquals(1, new ByteReader(decode(client.readBinary()).body).u16());
            assertEquals(1000, loadSave(10001).money);

            // Distribute the points again (30/30), then reset for foozles: moneyType=1 costs 300 foozles.
            client.sendCommand(Command.DISTRIBUTE_POINTS, new ByteWriter().i32(30).i32(30).toByteArray(), false);
            assertEquals(0, new ByteReader(decode(client.readBinary()).body).u16());
            client.sendCommand(Command.RESET_PARAMETERS, new ByteWriter().i32(1).toByteArray(), false);
            assertEquals(0, new ByteReader(decode(client.readBinary()).body).u16());
            PlayerProfile after1 = loadSave(10001);
            assertEquals(0, after1.worm.armor);
            assertEquals(0, after1.worm.attack);
            assertEquals(60, after1.statPoints);
            assertEquals(700, after1.money, "1000 - 300 foozles");
            assertEquals(17, after1.realMoney);

            // Not enough foozles -> NOT_ENOUGH_MONEY (3); not enough rubies -> 3.
            client.sendCommand(Command.DISTRIBUTE_POINTS, new ByteWriter().i32(10).i32(0).toByteArray(), false);
            assertEquals(0, new ByteReader(decode(client.readBinary()).body).u16());
            after1 = loadSave(10001);
            after1.money = 100;
            after1.realMoney = 2;
            seedSave(after1);
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary());
            client.sendCommand(Command.RESET_PARAMETERS, new ByteWriter().i32(1).toByteArray(), false);
            assertEquals(3, new ByteReader(decode(client.readBinary()).body).u16());
            client.sendCommand(Command.RESET_PARAMETERS, new ByteWriter().i32(0).toByteArray(), false);
            assertEquals(3, new ByteReader(decode(client.readBinary()).body).u16());
        }
        PlayerProfile unchanged = loadSave(10001);
        assertEquals(10, unchanged.worm.armor, "failed resets keep the distributed points");
        assertEquals(100, unchanged.money);
        assertEquals(2, unchanged.realMoney);
    }

    @Test
    void buyUnlockMissionOpensLockedSoloAndBigBossesForRubies() throws Exception {
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ProfileSnapshot fresh = parseEnterAccountSnapshot(FrameCodec.stripSignature(decode(client.readBinary()).body));
            assertEquals(StubPayloads.STARTER_REAL_MONEY, fresh.realMoney);
            assertEquals(0, arenaCurSoloMissionId(client), "fresh profile: no boss/learning progress");

            // "Охотник" (boss 2) with progress 0 costs 10 rubies; result 0, unlockedSoloMissionId = 1.
            client.sendCommand(Command.BUY_UNLOCK_MISSION, new ByteWriter().u16(2).toByteArray(), false);
            Decoded unlocked = decode(client.readBinary());
            assertEquals(Command.BUY_UNLOCK_MISSION_RESULT, unlocked.id);
            assertTrue(!FrameCodec.verifySignature(unlocked.body, SECRET), "BuyUnlockMissionResult is unsigned");
            assertEquals(0, new ByteReader(unlocked.body).u16());
            PlayerProfile saved = loadSave(10001);
            assertEquals(PlayerProfile.STARTER_REAL_MONEY - 10, saved.realMoney);
            assertEquals(1, saved.unlockedSoloMissionId);
            assertEquals(1, arenaCurSoloMissionId(client), "ArenaResult now reports progress 1 -> boss 2 is available");

            // StartBattle(6) for the unlocked boss 2 -> StartBattleResult(10006) with a battleId.
            long battleId = startBattle(client, 2);
            assertTrue(battleId > 0);

            // Boss 2 is already open now: unlocking it again is ERROR (1) and charges nothing.
            client.sendCommand(Command.BUY_UNLOCK_MISSION, new ByteWriter().u16(2).toByteArray(), false);
            assertEquals(1, new ByteReader(decode(client.readBinary()).body).u16());
            assertEquals(PlayerProfile.STARTER_REAL_MONEY - 10, loadSave(10001).realMoney);

            // Boss 4 from progress 1 skips bosses 2 and 3 -> 2 * 10 = 20 rubies; progress becomes 3.
            client.sendCommand(Command.BUY_UNLOCK_MISSION, new ByteWriter().u16(4).toByteArray(), false);
            assertEquals(0, new ByteReader(decode(client.readBinary()).body).u16());
            saved = loadSave(10001);
            assertEquals(PlayerProfile.STARTER_REAL_MONEY - 30, saved.realMoney);
            assertEquals(3, saved.unlockedSoloMissionId);
            assertEquals(3, arenaCurSoloMissionId(client));

            // Big boss 102 from offset 100 costs 10 rubies; curCooperativeMissionId becomes 101.
            client.sendCommand(Command.BUY_UNLOCK_MISSION, new ByteWriter().u16(102).toByteArray(), false);
            assertEquals(0, new ByteReader(decode(client.readBinary()).body).u16());
            ArenaBossState state = arenaBossState(client);
            assertEquals(101, state.curCoop(), "big boss 102 unlocked: curCooperativeMissionId = 101");
            assertEquals(PlayerProfile.STARTER_REAL_MONEY - 40, loadSave(10001).realMoney);

            // Unknown mission id (e.g. 50) -> ERROR (1).
            client.sendCommand(Command.BUY_UNLOCK_MISSION, new ByteWriter().u16(50).toByteArray(), false);
            assertEquals(1, new ByteReader(decode(client.readBinary()).body).u16());
        }

        // Not enough rubies: boss 27 from progress 3 needs 23 * 10 = 230 rubies, profile has only 10 -> result 3.
        PlayerProfile poor = loadSave(10001);
        poor.realMoney = 10;
        seedSave(poor);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            client.sendCommand(Command.BUY_UNLOCK_MISSION, new ByteWriter().u16(27).toByteArray(), false);
            assertEquals(3, new ByteReader(decode(client.readBinary()).body).u16());
        }
        PlayerProfile unchanged = loadSave(10001);
        assertEquals(10, unchanged.realMoney);
        assertEquals(3, unchanged.unlockedSoloMissionId);

        // The bought progress survives a restart (GetArena reads the saved counters).
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            assertEquals(3, arenaCurSoloMissionId(client));
            assertEquals(101, arenaBossState(client).curCoop());
        }
    }

    @Test
    void selectStuffAcceptsCraftedAndBonusHatsFromInventory() throws Exception {
        PlayerProfile seeded = new PlayerProfile(10001);
        seeded.stuff.addAll(List.of(1511, 1501, 2017, 1027)); // crafted hats (not in ShopCatalog), artifact, bonus hat
        seeded.worm.hatId = 1501;
        seeded.worm.artifactId = 2017;
        seedSave(seeded);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            // Real-client request: hatId=1511 (crafted respirator hat), artifactId=2017 (unchanged).
            byte[] body = new ByteWriter().u16(1).u16(12).i32(10001).u16(1511).u16(2017).toByteArray();
            client.sendCommand(Command.SELECT_STUFF, body, false);
            Decoded response = decode(client.readBinary());
            assertEquals(Command.SELECT_STUFF_RESULT, response.id);
            assertTrue(FrameCodec.verifySignature(response.body, SECRET));
            ByteReader r = new ByteReader(FrameCodec.stripSignature(response.body));
            assertEquals(1, r.u16());
            assertEquals(12, r.u16()); // SelectStuffResultStructure length marker
            assertEquals(10001, r.i32());
            assertEquals(0, r.u16(), "crafted hat 1511: resultHat SUCCESS");
            assertEquals(1511, r.u16());
            assertEquals(0, r.u16(), "artifact 2017: resultArtifact SUCCESS");
            assertEquals(2017, r.u16());
            assertEquals(0, r.remaining());
            // Bonus hat 1027 (award item) is also owned -> accepted.
            byte[] bonusHat = new ByteWriter().u16(1).u16(12).i32(10001).u16(1027).u16(2017).toByteArray();
            client.sendCommand(Command.SELECT_STUFF, bonusHat, false);
            ByteReader br = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            br.u16();
            assertEquals(12, br.u16());
            br.i32();
            assertEquals(0, br.u16(), "bonus hat 1027 accepted");
            assertEquals(1027, br.u16());
            // A weapon id or a foreign hat id is rejected with ERROR (1).
            byte[] bad = new ByteWriter().u16(1).u16(12).i32(10001).u16(321).u16(2017).toByteArray();
            client.sendCommand(Command.SELECT_STUFF, bad, false);
            ByteReader xr = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            xr.u16();
            assertEquals(12, xr.u16());
            xr.i32();
            assertEquals(1, xr.u16(), "weapon id 321 is not a hat");
            assertEquals(321, xr.u16());
        }
        PlayerProfile saved = loadSave(10001);
        assertEquals(1027, saved.worm.hatId, "last accepted hat is saved");
        assertEquals(2017, saved.worm.artifactId);
        assertEquals(1, saved.stuff.size() - 3, "rejected request adds nothing");
    }

    /** Mirrors LoginByProfileStringIdBinarySerializer: id, referrerId, authKey, version, ids, socialCode, params, offlineBattles. */
    private static byte[] loginByProfileBody(String id) {
        return new ByteWriter()
                .utf(id)
                .utf("")
                .utf("auth-key")
                .i32(20600)
                .u16(2).utf("111").utf("222")
                .u8(12)
                .u16(2).utf("locale").utf("RU")
                .u16(0)
                .toByteArray();
    }

    @Test
    void commandSplitAcrossWebSocketFragmentsIsReassembled() throws Exception {
        try (TestWsClient client = connect()) {
            ByteBuf encoded = FrameCodec.encode(Command.PING, new byte[0]);
            byte[] frame;
            try {
                frame = new byte[encoded.readableBytes()];
                encoded.readBytes(frame);
            } finally {
                encoded.release();
            }
            client.sendFrame(0x2, Arrays.copyOfRange(frame, 0, 3), false);
            client.sendFrame(0x0, Arrays.copyOfRange(frame, 3, 5), false);
            client.sendFrame(0x0, Arrays.copyOfRange(frame, 5, frame.length), true);

            Decoded pong = decode(client.readBinary());
            assertEquals(Command.PONG, pong.id);
            assertEquals(0, pong.body.length);
        }
    }

    private static TestWsClient connect() throws Exception {
        TestWsClient client = new TestWsClient(port, WS_PATH, SUBPROTOCOL);
        assertTrue(client.responseHeaders().startsWith("HTTP/1.1 101"), client.responseHeaders());
        return client;
    }

    private static final TrustManager[] TRUST_ALL = {new X509TrustManager() {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }};

    private record Decoded(int id, byte[] body) {
    }

    /** Decodes one server command frame and checks the server header and body length consistency. */
    private static Decoded decode(TestWsClient.Frame frame) {
        assertNotNull(frame, "expected a binary frame, got connection close");
        assertEquals(0x2, frame.opcode());
        assertTrue(frame.fin());
        ByteBuf buf = Unpooled.wrappedBuffer(frame.payload());
        try {
            FrameHeader header = FrameHeader.decode(buf);
            assertEquals(buf.readableBytes(), header.length(), "header length must match frame body");
            byte[] body = new byte[header.length()];
            buf.readBytes(body);
            return new Decoded(header.commandId(), body);
        } finally {
            buf.release();
        }
    }

    private record EnterAccountView(long profileId, int profileCount, int loginAwards, int onlineFriends, int friends,
                                    String sessionKey, int availableSearchKeys, int reagents, int soloMissionId,
                                    int coopMissionId, int invites, int renameAct, long serverTime,
                                    int activeBackpackConfig, int loginSequence, int races, long selectRaceTime,
                                    int deposits, int skins, long lastPaymentTime, int restrictions, int cookies,
                                    long vipSubscriptionId, int reconnect, int remaining) {
    }

    /** Mirrors the client's EnterAccountBinarySerializer.deserializeCommand field order. */
    /** Reads only the invites count of EnterAccount (skips the profile, loginAwards, sessionKey and reagents). */
    private static int parseEnterAccountInvites(byte[] body) {
        ByteReader r = new ByteReader(body);
        r.skip(r.u16()); // userProfileStructure (length-prefixed)
        int profiles = r.u16();
        for (int i = 0; i < profiles; i++) {
            r.skip(r.u16());
        }
        assertEquals(0, r.u16()); // loginAwards
        r.u16(); // onlineFriends
        r.u16(); // friends
        r.utf(); // sessionKey
        r.u8();  // availableSearchKeys
        int reagents = r.u16();
        for (int i = 0; i < reagents; i++) {
            r.i32();
        }
        r.u16(); // curSoloMissionId
        r.u16(); // curCooperativeMissionId
        return r.u16(); // invites count
    }

    private static EnterAccountView parseEnterAccount(byte[] body) {
        ByteReader r = new ByteReader(body);
        long profileId = parseProfile(r);
        int profileCount = r.u16();
        assertEquals(1, profileCount);
        assertEquals(profileId, parseProfile(r));
        int loginAwards = r.u16();
        int onlineFriends = r.u16();
        int friends = r.u16();
        String sessionKey = r.utf();
        int availableSearchKeys = r.u8();
        int reagents = r.u16();
        int solo = r.u16();
        int coop = r.u16();
        int invites = r.u16();
        int renameAct = r.u8();
        long serverTime = r.u32();
        assertEquals(0, r.u16()); // backpackConfig1
        assertEquals(0, r.u16()); // backpackConfig2
        assertEquals(0, r.u16()); // backpackConfig3
        int activeBackpackConfig = r.u8();
        assertEquals(0, r.u16()); // hotkeys
        int loginSequence = r.u8();
        int races = r.u16();
        long selectRaceTime = r.u32();
        int deposits = r.u16();
        int skins = r.u16();
        long lastPaymentTime = r.u32();
        int restrictions = r.u16();
        int cookies = r.u16();
        long vip = r.u32();
        int reconnect = r.u16();
        return new EnterAccountView(profileId, profileCount, loginAwards, onlineFriends, friends, sessionKey,
                availableSearchKeys, reagents, solo, coop, invites, renameAct, serverTime, activeBackpackConfig,
                loginSequence, races, selectRaceTime, deposits, skins, lastPaymentTime, restrictions, cookies, vip,
                reconnect, r.remaining());
    }

    /** Mirrors UserProfileStructureBinarySerializer.deserializeStructure, checking the length prefix. */
    private static long parseProfile(ByteReader r) {
        int before = r.remaining();
        int length = r.u16();
        assertTrue(length > 0, "structure length prefix must be non-zero");
        long id = r.u32();
        assertEquals(StubPayloads.STARTER_MONEY, r.i32());     // money
        assertEquals(StubPayloads.STARTER_REAL_MONEY, r.i32()); // realMoney
        assertEquals(0, r.i32()); // rating
        assertEquals(1, r.u16()); // wormsGroup: one worm, otherwise client profile.getRace() is null
        assertTrue(r.u16() > 0);  // worm length prefix
        assertEquals(id, r.i32()); // ownerId
        assertEquals(0, r.u8());  // armor
        assertEquals(0, r.u8());  // attack
        assertEquals(1, r.u8());  // level
        assertEquals(0, r.i32()); // experience
        assertEquals(0, r.u16()); // hatId
        assertEquals(PlayerProfile.DEFAULT_RACE_ID, r.u8()); // raceId (2 = Boxer, the starter race)
        assertEquals(0, r.u8());  // skin
        assertEquals(0, r.u16()); // artifactId
        assertEquals("12#" + id, r.utf()); // socialOwnerIds
        assertTrue(!r.utf().isEmpty());    // name
        assertEquals(0, r.u16()); // teamMemberType
        assertEquals(1, r.u8());  // isActive
        assertEquals(0, r.u16()); // weaponRecordList
        assertEquals(0, r.u16()); // stuff
        assertEquals(0, r.u16()); // temporalStuff
        assertEquals(0, r.i32()); // reactionRate
        assertEquals("12#" + id, r.utf()); // socialIds
        assertEquals(0, r.u16()); // recipes
        // clanMember: ClanMemberStructure (never null; zeroed when the profile is not in a clan)
        assertTrue(r.u16() > 0);  // clanMember structure length prefix
        assertEquals(0, r.u16()); //   rank
        assertEquals(0, r.i32()); //   clanId (0 = not in a clan)
        assertEquals("", r.utf()); //  clanName
        assertEquals(0, r.u16()); //   emblem byte length (empty; Steam build has no extra short here)
        assertEquals(0, r.i32()); //   clanRating
        assertEquals(0, r.i32()); //   clanSeasonRating
        assertEquals(0, r.u16()); //   reviewState
        assertEquals(0, r.i32()); //   prevSeasonTopPlace
        assertEquals(0, r.u8());  // extraGroupSlotsCount
        assertEquals(8, r.u16()); // rentedItems: RentedItemsStructure length prefix (must not be null)
        assertEquals(0, r.i32()); //   activeUntil
        assertEquals(0, r.u16()); //   weapons (short array)
        assertEquals(0, r.u16()); //   stuff (short array)
        assertEquals(0, r.i32()); // rankPoints
        assertEquals(0, r.u8());  // bestRank
        // The prefix stores the structure payload size, excluding the 2-byte prefix itself.
        assertEquals(length, before - r.remaining() - 2, "structure length prefix must match its payload");
        return id;
    }

    private record TemporalSnapshot(int stuffId, int expireDate) {
    }

    private record ProfileSnapshot(long id, int money, int realMoney, int rating, int reactionRate, int level,
                                   int experience, int hatId, int artifactId, int raceId, List<int[]> weapons,
                                   List<Integer> stuff, List<TemporalSnapshot> temporal, int armor, int attack,
                                   int clanId, int clanRank, String clanName) {
    }

    /** Reads players/&lt;id&gt;.json straight from disk and parses it back into a PlayerProfile. */
    private static PlayerProfile loadSave(long profileId) throws IOException {
        Path file = serverConfig.playersDir().resolve(profileId + ".json");
        assertTrue(Files.isRegularFile(file), "expected profile save " + file);
        String json = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(!json.contains(SECRET), "profile JSON must never contain the secret key");
        return PlayerProfile.fromJson(Json.parse(json));
    }

    /** Saves a prepared profile before a test logs in (to check that login reloads it and keeps incrementing it). */
    private static void seedSave(PlayerProfile profile) {
        assertTrue(new ProfileStore(serverConfig.playersDir()).save(profile));
    }

    /**
     * SetName (104, unsigned): UTF name -> SetNameResult (10103, unsigned): short result 0, byte renameAct 0, UTF name.
     * The name is trimmed, stored in PlayerProfile.worm.name and the clan member record, saved, returned in
     * EnterAccount/wormsGroup after relogin, and visible to a LAN friend via GetFriendListPage/GetFriendsForBoss.
     */
    @Test
    void setNameUpdatesProfileClanFriendsAndPersists() throws Exception {
        PlayerProfile me = new PlayerProfile(10001);
        me.worm.name = "Player";
        me.clanId = 1;
        seedSave(me);
        PlayerProfile beta = new PlayerProfile(10002);
        beta.worm.name = "Beta";
        seedSave(beta);
        Clan clan = sampleClan(1, "Клан", 0);
        clan.members.add(new Clan.Member(10001, "Player", Clan.RANK_LEADER));
        clan.members.add(new Clan.Member(10002, "Beta", Clan.RANK_SOLDIER));
        seedClan(clan);
        byte[] login = loginByProfileBody("76561198000000001");
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, login, true);
            Decoded enter = decode(client.readBinary());
            assertEquals(Command.ENTER_ACCOUNT, enter.id);
            assertTrue(FrameCodec.verifySignature(enter.body, SECRET));
            assertEquals("Player", readStructureName(new ByteReader(FrameCodec.stripSignature(enter.body))));

            // Real client sends SetName unsigned (CommandDecoder log: commandId=104, signature=unsigned).
            client.sendCommand(Command.SET_NAME, new ByteWriter().utf("  New Name  ").toByteArray(), false);
            Decoded resp = decode(client.readBinary());
            assertEquals(Command.SET_NAME_RESULT, resp.id);
            ByteReader rr = new ByteReader(resp.body);
            assertEquals(0, rr.u16(), "result 0 = success");
            assertEquals(0, rr.u8(), "renameAct stays 0 (paid rename UI)");
            assertEquals("New Name", rr.utf(), "name is trimmed and echoed");
            assertEquals(0, rr.remaining(), "SetNameResult is unsigned (no MD5 appended)");

            assertEquals("New Name", loadSave(10001).worm.name);
            assertEquals("New Name", loadClan(1).member(10001).name, "clan member name is updated and saved");
            assertEquals("New Name", new ProfileStore(serverConfig.playersDir()).load(10001).worm.name,
                    "name persists in players/10001.json after a store restart");
        }
        // Relogin: EnterAccount (both UserProfileStructure copies + wormsGroup) and clan login show the new name.
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, login, true);
            Decoded enter = decode(client.readBinary());
            ByteReader er = new ByteReader(FrameCodec.stripSignature(enter.body));
            assertEquals("New Name", readStructureName(er));
            assertEquals(1, er.u16(), "second UserProfileStructure copy");
            assertEquals("New Name", readStructureName(er));
            client.sendCommand(Command.CLAN_LOGIN, new byte[0], false);
            ClanLoginView view = readClanLogin(decode(client.readBinary()).body);
            assertEquals(0, view.result());
            assertEquals("New Name", view.clan().member(10001).name());
        }
        // Friend 10002 sees the renamed profile in the friend list and in the coop partner (simple profile) list.
        try (TestWsClient friend = connect()) {
            friend.sendCommand(Command.LOGIN, new ByteWriter().u32(10002).u32(0).utf("auth-key").u16(0).u8(12).toByteArray(), true);
            decode(friend.readBinary()); // EnterAccount 10002
            friend.sendCommand(Command.GET_FRIEND_LIST_PAGE, new ByteWriter().i32(1).toByteArray(), false);
            Decoded page = decode(friend.readBinary());
            assertEquals(Command.GET_FRIEND_LIST_PAGE_RESULT, page.id);
            ByteReader pr = new ByteReader(page.body);
            assertEquals(1, pr.u16());
            assertEquals("New Name", readStructureName(pr));
            assertEquals(0, pr.remaining());
            friend.sendCommand(Command.GET_FRIENDS_FOR_BOSS, new ByteWriter().u16(1).u16(101).toByteArray(), false);
            Decoded boss = decode(friend.readBinary());
            assertEquals(Command.GET_FRIENDS_FOR_BOSS_RESULT, boss.id);
            ByteReader br = new ByteReader(boss.body);
            assertEquals(1, br.u16());
            assertTrue(br.u16() > 0); // simple profile length prefix
            assertEquals(10001, br.i32());
            assertEquals("New Name", br.utf(), "SimpleProfileStructure.name from GetFriendsForBoss");
        }
    }

    /** SetName result codes: 1 = empty/too long/control chars, 2 = name of another local profile, 0 = same/20 chars. */
    @Test
    void setNameRejectsInvalidAndDuplicateNamesWithResultCodes() throws Exception {
        PlayerProfile me = new PlayerProfile(10001);
        me.worm.name = "Player";
        me.clanId = 1;
        seedSave(me);
        PlayerProfile beta = new PlayerProfile(10002);
        beta.worm.name = "Beta";
        seedSave(beta);
        Clan clan = sampleClan(1, "Клан", 0);
        clan.members.add(new Clan.Member(10001, "Player", Clan.RANK_LEADER));
        clan.members.add(new Clan.Member(10002, "Beta", Clan.RANK_SOLDIER));
        seedClan(clan);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount
            for (String bad : new String[]{"   ", "123456789012345678901", "Bad\nName", "Bad\tName"}) {
                client.sendCommand(Command.SET_NAME, new ByteWriter().utf(bad).toByteArray(), false);
                Decoded resp = decode(client.readBinary());
                assertEquals(Command.SET_NAME_RESULT, resp.id);
                ByteReader r = new ByteReader(resp.body);
                assertEquals(1, r.u16(), "invalid name: [" + bad + "]");
                assertEquals(0, r.u8());
                assertEquals("Player", r.utf(), "failure echoes the current name (the client applies result.name)");
                assertEquals(0, r.remaining());
            }
            // Name of another local save (case-insensitive) -> result 2, current name echoed.
            client.sendCommand(Command.SET_NAME, new ByteWriter().utf("beta").toByteArray(), false);
            ByteReader dup = new ByteReader(decode(client.readBinary()).body);
            assertEquals(2, dup.u16());
            assertEquals(0, dup.u8());
            assertEquals("Player", dup.utf());
            assertEquals(0, dup.remaining());
            assertEquals("Player", loadSave(10001).worm.name);
            assertEquals("Player", loadClan(1).member(10001).name);

            // Same as the current name is a no-op success (0).
            client.sendCommand(Command.SET_NAME, new ByteWriter().utf("Player").toByteArray(), false);
            ByteReader same = new ByteReader(decode(client.readBinary()).body);
            assertEquals(0, same.u16());
            assertEquals(0, same.u8());
            assertEquals("Player", same.utf());
            // Boundary: 20 chars is allowed (ChangeNameDialog.maxChars = 20), 21 was rejected above.
            String max = "ABCDEFGHIJKLMNOPQRST";
            assertEquals(20, max.length());
            client.sendCommand(Command.SET_NAME, new ByteWriter().utf(max).toByteArray(), false);
            ByteReader ok = new ByteReader(decode(client.readBinary()).body);
            assertEquals(0, ok.u16());
            assertEquals(0, ok.u8());
            assertEquals(max, ok.utf());
            assertEquals(max, loadSave(10001).worm.name);
            assertEquals("Beta", loadSave(10002).worm.name, "other profiles are untouched");
            assertEquals("Beta", loadClan(1).member(10002).name);
        }
    }

    @Test
    void friendListShowsLocalProfilesOnlineAndOffline() throws Exception {
        byte[] connectBody = new ByteWriter().utf("76561198000000001").utf("auth-key").u16(0).u16(12).toByteArray();
        byte[] login10002 = new ByteWriter().u32(10002).u32(0).utf("auth-key").u16(0).u8(12).toByteArray();
        PlayerProfile beta = new PlayerProfile(10002);
        beta.worm.name = "Beta";
        beta.rating = 700;
        seedSave(beta);
        PlayerProfile gamma = new PlayerProfile(10003);
        gamma.worm.name = "Gamma";
        gamma.rating = 900;
        seedSave(gamma);
        try (TestWsClient first = connect(); TestWsClient second = connect()) {
            // first logs in as 10001: LAN friends = local saves; without sessions order is rating desc (10003, 10002)
            first.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            EnterAccountView enter = parseEnterAccount(FrameCodec.stripSignature(decode(first.readBinary()).body));
            assertEquals(10001L, enter.profileId);
            assertEquals(2, enter.onlineFriends, "LAN friends are reported available for coop (client onlineFriends)");
            assertEquals(2, enter.friends, "two other local saves are LAN friends");

            first.sendCommand(Command.CONNECT, connectBody, true);
            Decoded cr = decode(first.readBinary());
            assertEquals(Command.CONNECT_RESULT, cr.id);
            assertTrue(FrameCodec.verifySignature(cr.body, SECRET));
            ByteReader r = new ByteReader(FrameCodec.stripSignature(cr.body));
            assertEquals(2, r.u16(), "ConnectResult userProfileStructures");
            assertFriendStructure(r, 10003, 900, 0);
            assertFriendStructure(r, 10002, 700, 0);
            assertEquals(2, r.u16()); // onlineFriends: all LAN friends are available
            assertEquals(2, r.u16()); // friends
            assertEquals(0, r.u8());  // connectAwardGranted
            assertEquals(0, r.remaining());

            // GetFriendListPage(1) -> 10018: page 1 = first 9 friends (unsigned, structure vector), same order
            first.sendCommand(Command.GET_FRIEND_LIST_PAGE, new ByteWriter().i32(1).toByteArray(), false);
            Decoded page = decode(first.readBinary());
            assertEquals(Command.GET_FRIEND_LIST_PAGE_RESULT, page.id);
            ByteReader pr = new ByteReader(page.body);
            assertEquals(2, pr.u16());
            assertFriendStructure(pr, 10003, 900, 0);
            assertFriendStructure(pr, 10002, 700, 0);
            assertEquals(0, pr.remaining());
            // page 2 (27 per page from offset 9) is empty for two friends
            first.sendCommand(Command.GET_FRIEND_LIST_PAGE, new ByteWriter().i32(2).toByteArray(), false);
            assertArrayEquals(new byte[]{0, 0}, decode(first.readBinary()).body);

            // second client logs in as 10002 (Login(1) with uint profile id) -> active session goes first
            second.sendCommand(Command.LOGIN, login10002, true);
            decode(second.readBinary()); // EnterAccount for 10002
            first.sendCommand(Command.CONNECT, connectBody, true);
            ByteReader cr2 = new ByteReader(FrameCodec.stripSignature(decode(first.readBinary()).body));
            assertEquals(2, cr2.u16());
            assertFriendStructure(cr2, 10002, 700, 0);
            assertFriendStructure(cr2, 10003, 900, 0);
            assertEquals(2, cr2.u16(), "onlineFriends = 2 (LAN friends available); 10002 has a live session and is first");
            assertEquals(2, cr2.u16());
            assertEquals(0, cr2.u8());
            first.sendCommand(Command.GET_FRIEND_LIST_PAGE, new ByteWriter().i32(1).toByteArray(), false);
            ByteReader pr2 = new ByteReader(decode(first.readBinary()).body);
            assertEquals(2, pr2.u16());
            assertFriendStructure(pr2, 10002, 700, 0);
            assertFriendStructure(pr2, 10003, 900, 0);

            // second client disconnects -> channelInactive drops the session; order falls back to rating desc
            second.close();
            boolean reordered = false;
            for (int attempt = 0; attempt < 40 && !reordered; attempt++) {
                first.sendCommand(Command.CONNECT, connectBody, true);
                ByteReader cr3 = new ByteReader(FrameCodec.stripSignature(decode(first.readBinary()).body));
                assertEquals(2, cr3.u16());
                cr3.u16(); // structure length prefix
                int firstId = cr3.i32();
                reordered = firstId == 10003;
                if (!reordered) {
                    Thread.sleep(50);
                }
            }
            assertTrue(reordered, "after the 10002 session closes, 10003 (higher rating) is first again");
        }
    }

    /** Reads one length-prefixed UserProfileStructure and returns the owner's worm name; skips the rest. */
    private static String readStructureName(ByteReader r) {
        int len = r.u16();
        assertTrue(len > 0);
        int before = r.remaining();
        r.i32(); // id
        r.i32(); // money
        r.i32(); // realMoney
        r.i32(); // rating
        assertEquals(1, r.u16()); // wormsGroup: owner's worm only
        assertTrue(r.u16() > 0);  // worm length prefix
        r.i32(); // ownerId
        r.u8(); r.u8(); r.u8(); // armor, attack, level
        r.i32(); // experience
        r.u16(); // hatId
        r.u8(); r.u8(); // raceId, skin
        r.u16(); // artifactId
        r.utf(); // socialOwnerIds
        String name = r.utf();
        int consumed = before - r.remaining();
        r.skip(len - consumed);
        return name;
    }

    /** Checks one UserProfileStructure from ConnectResult/GetFriendListPage: id, money, realMoney, rating, then skips. */
    private static void assertFriendStructure(ByteReader r, int expectedId, int expectedRating, int ignored) {
        int len = r.u16();
        assertTrue(len > 0);
        int before = r.remaining();
        assertEquals(expectedId, r.i32()); // id
        r.i32(); // money
        r.i32(); // realMoney
        assertEquals(expectedRating, r.i32()); // rating
        int consumed = before - r.remaining();
        r.skip(len - consumed);
    }

    @Test
    void teamMemberHireToggleReorderAndRemoveFlow() throws Exception {
        PlayerProfile beta = new PlayerProfile(10002);
        beta.worm.name = "Beta";
        beta.worm.level = 12;
        beta.worm.raceId = 5;
        beta.worm.hatId = 1006;
        beta.worm.artifactId = 2003;
        seedSave(beta);
        PlayerProfile gamma = new PlayerProfile(10003);
        gamma.worm.name = "Gamma";
        seedSave(gamma);
        PlayerProfile me = new PlayerProfile(10001);
        me.money = 5000;
        me.realMoney = 100;
        seedSave(me);
        ProfileStore store = new ProfileStore(serverConfig.playersDir());
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount

            // AddToGroup(12): hire friend 10002 for foozles (moneyType=1, teamMemberType=1, prev=0, active=true)
            client.sendCommand(Command.ADD_TO_GROUP,
                    new ByteWriter().u32(10002).u16(1).u16(1).u32(0).u8(1).toByteArray(), false);
            Decoded added = decode(client.readBinary());
            assertEquals(Command.ADD_TO_GROUP_RESULT, added.id);
            assertEquals(0, new ByteReader(added.body).u16(), "SUCCESS");
            PlayerProfile hired = store.load(10001);
            assertEquals(3400, hired.money, "1600 foozles charged for a friend");
            assertEquals(100, hired.realMoney);
            assertEquals(1, hired.team.size());
            assertEquals(10002L, hired.team.get(0).profileId);
            assertEquals("Beta", hired.team.get(0).name);
            assertEquals(1, hired.team.get(0).teamMemberType);
            assertEquals(0, hired.team.get(0).hatId, "friend mercenaries come without gear");
            assertEquals(0, hired.team.get(0).artifactId);
            assertEquals(12, hired.team.get(0).level);

            // relogin: wormsGroup = owner's worm + hired friend (ownerId 10002, teamMemberType 1, isActive 1)
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ByteReader r = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            int len1 = r.u16();
            int before = r.remaining();
            assertEquals(10001, r.u32());
            r.i32(); r.i32(); r.i32(); // money, realMoney, rating
            assertEquals(2, r.u16(), "wormsGroup: owner + one hired team member");
            int wormLen = r.u16();
            assertEquals(10001, r.u32()); // ownerId of the first worm
            r.skip(wormLen - 4);
            r.u16(); // second worm length prefix
            assertEquals(10002, r.u32(), "ownerId of the hired friend's worm");
            r.skip(1 + 1 + 1 + 4 + 2 + 1 + 1 + 2); // armor..artifactId
            assertEquals("12#10002", r.utf()); // socialOwnerIds
            assertEquals("Beta", r.utf());
            assertEquals(1, r.u16(), "teamMemberType = FRIEND");
            assertEquals(1, r.u8(), "isActive");
            r.skip(len1 - (before - r.remaining())); // rest of the profile structure
            assertEquals(1, r.u16()); // userProfileStructures count
            r.skip(r.u16());          // second copy of the profile structure

            // duplicate hire -> ERROR (1), no charge
            client.sendCommand(Command.ADD_TO_GROUP,
                    new ByteWriter().u32(10002).u16(1).u16(1).u32(0).u8(1).toByteArray(), false);
            assertEquals(1, new ByteReader(decode(client.readBinary()).body).u16());
            // rubies (moneyType=0): hire clanmate 10003 for 30 rubies
            client.sendCommand(Command.ADD_TO_GROUP,
                    new ByteWriter().u32(10003).u16(0).u16(2).u32(0).u8(1).toByteArray(), false);
            assertEquals(0, new ByteReader(decode(client.readBinary()).body).u16());
            assertEquals(70, store.load(10001).realMoney, "30 rubies = ceil(3000 / 100)");
            assertEquals(2, store.load(10001).team.size());

            // ToggleTeamMember(106): pause 10002 -> ToggleTeamMemberResult (10106) result 0 + teamMemberId
            client.sendCommand(Command.TOGGLE_TEAM_MEMBER, new ByteWriter().u32(10002).u8(0).toByteArray(), false);
            Decoded toggled = decode(client.readBinary());
            assertEquals(Command.TOGGLE_TEAM_MEMBER_RESULT, toggled.id);
            ByteReader tr = new ByteReader(toggled.body);
            assertEquals(0, tr.u16());
            assertEquals(10002, tr.i32());
            assertTrue(!store.load(10001).team.stream().filter(m -> m.profileId == 10002).findFirst().orElseThrow().isActive);

            // ReorderGroup(22): put 10003 before 10002 -> ReorderGroupResult (1022) result 0
            client.sendCommand(Command.REORDER_GROUP,
                    new ByteWriter().u16(3).i32(10001).i32(10003).i32(10002).toByteArray(), false);
            Decoded reordered = decode(client.readBinary());
            assertEquals(Command.REORDER_GROUP_RESULT, reordered.id);
            assertEquals(0, new ByteReader(reordered.body).u16());
            assertEquals(10003L, store.load(10001).team.get(0).profileId);
            assertEquals(10002L, store.load(10001).team.get(1).profileId);

            // unknown bot id (teamMemberType=4, 777 is not in BotCatalog) -> ERROR (1)
            client.sendCommand(Command.ADD_TO_GROUP,
                    new ByteWriter().u32(777).u16(1).u16(4).u32(0).u8(1).toByteArray(), false);
            assertEquals(1, new ByteReader(decode(client.readBinary()).body).u16());

            // RemoveFromGroup(13): 10002 -> RemoveFromGroupResult (10014) result 0, team keeps only 10003
            client.sendCommand(Command.REMOVE_FROM_GROUP, new ByteWriter().u32(10002).toByteArray(), false);
            Decoded removed = decode(client.readBinary());
            assertEquals(Command.REMOVE_FROM_GROUP_RESULT, removed.id);
            assertEquals(0, new ByteReader(removed.body).u16());
            assertEquals(1, store.load(10001).team.size());
            assertEquals(10003L, store.load(10001).team.get(0).profileId);
            // removing again -> ERROR (1)
            client.sendCommand(Command.REMOVE_FROM_GROUP, new ByteWriter().u32(10002).toByteArray(), false);
            assertEquals(1, new ByteReader(decode(client.readBinary()).body).u16());
        }
        // NOT_ENOUGH_MONEY (3): draft profile with 100 foozles cannot hire a friend for 1600
        PlayerProfile poor = new PlayerProfile(10004);
        poor.money = 100;
        seedSave(poor);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN, new ByteWriter().u32(10004).u32(0).utf("auth-key").u16(0).u8(12).toByteArray(), true);
            decode(client.readBinary());
            client.sendCommand(Command.ADD_TO_GROUP,
                    new ByteWriter().u32(10002).u16(1).u16(1).u32(0).u8(1).toByteArray(), false);
            assertEquals(3, new ByteReader(decode(client.readBinary()).body).u16(), "NOT_ENOUGH_MONEY");
            assertEquals(100, store.load(10004).money);
            assertEquals(0, store.load(10004).team.size());
        }
    }

    @Test
    void hireBotsWithFoozlesAndRubiesToggleReorderRemovePersistAndBattle() throws Exception {
        PlayerProfile me = new PlayerProfile(10001);
        me.money = 20000;
        me.realMoney = 200;
        me.worm.name = "Tester";
        me.worm.level = 30;
        seedSave(me);
        ProfileStore store = new ProfileStore(serverConfig.playersDir());
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            decode(client.readBinary()); // EnterAccount

            // hire bot -1 "Черпак" (level 5, race 2, armor 0, attack 60) for 500 foozles
            client.sendCommand(Command.ADD_TO_GROUP,
                    new ByteWriter().i32(-1).u16(1).u16(4).i32(0).u8(1).toByteArray(), false);
            Decoded r1 = decode(client.readBinary());
            assertEquals(Command.ADD_TO_GROUP_RESULT, r1.id);
            assertEquals(0, new ByteReader(r1.body).u16(), "bot hired for foozles");
            PlayerProfile hired = store.load(10001);
            assertEquals(19500, hired.money, "500 foozles charged for bot -1");
            assertEquals(200, hired.realMoney);
            assertEquals(1, hired.team.size());
            PlayerProfile.TeamMember bot1 = hired.team.get(0);
            assertEquals(-1L, bot1.profileId, "bot keeps its negative catalog id");
            assertEquals("Черпак", bot1.name);
            assertEquals(4, bot1.teamMemberType, "BOT / MERC");
            assertEquals(2, bot1.raceId);
            assertEquals(5, bot1.level);
            assertEquals(0, bot1.armor);
            assertEquals(60, bot1.attack);
            assertEquals(0, bot1.hatId);
            assertEquals(0, bot1.artifactId);
            assertEquals(0, bot1.experience);
            assertTrue(bot1.isActive);

            // hire bot -41 "Туз" (level 30, race 3, armor 38, attack 22, hat 1057) for 50 rubies
            client.sendCommand(Command.ADD_TO_GROUP,
                    new ByteWriter().i32(-41).u16(0).u16(4).i32(0).u8(1).toByteArray(), false);
            assertEquals(0, new ByteReader(decode(client.readBinary()).body).u16(), "bot hired for rubies");
            hired = store.load(10001);
            assertEquals(19500, hired.money, "ruby purchase does not touch foozles");
            assertEquals(150, hired.realMoney, "50 rubies charged for bot -41");
            assertEquals(2, hired.team.size());
            PlayerProfile.TeamMember ace = hired.team.get(1);
            assertEquals(-41L, ace.profileId);
            assertEquals("Туз", ace.name);
            assertEquals(4, ace.teamMemberType);
            assertEquals(3, ace.raceId);
            assertEquals(38, ace.armor);
            assertEquals(22, ace.attack);
            assertEquals(30, ace.level);
            assertEquals(1057, ace.hatId);
            assertEquals(0, ace.artifactId);

            // relogin: wormsGroup includes the owner + both bots (ownerId = negative bot id, type 4, stats/race/gear)
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ByteReader r = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            int len1 = r.u16();
            int before = r.remaining();
            assertEquals(10001, r.u32());
            r.i32(); r.i32(); r.i32(); // money, realMoney, rating
            assertEquals(3, r.u16(), "wormsGroup: owner + two hired bots");
            int ownerLen = r.u16();
            assertEquals(10001, r.i32());
            r.skip(ownerLen - 4);
            int botLen1 = r.u16();
            int botStart = r.remaining();
            assertEquals(-1, r.i32(), "bot worm ownerId = negative bot id");
            assertEquals(0, r.u8());   // armor
            assertEquals(60, r.u8());  // attack
            assertEquals(5, r.u8());   // level
            assertEquals(0, r.i32());  // experience
            assertEquals(0, r.u16());  // hatId
            assertEquals(2, r.u8());   // raceId
            assertEquals(0, r.u8());   // skin
            assertEquals(0, r.u16());  // artifactId
            assertEquals("12#-1", r.utf());
            assertEquals("Черпак", r.utf());
            assertEquals(4, r.u16(), "teamMemberType = BOT");
            assertEquals(1, r.u8(), "isActive");
            r.skip(botLen1 - (botStart - r.remaining()));
            int botLen2 = r.u16();
            int botStart2 = r.remaining();
            assertEquals(-41, r.i32());
            assertEquals(38, r.u8());
            assertEquals(22, r.u8());
            assertEquals(30, r.u8());
            assertEquals(0, r.i32());
            assertEquals(1057, r.u16());
            assertEquals(3, r.u8());
            assertEquals(0, r.u8());
            assertEquals(0, r.u16());
            assertEquals("12#-41", r.utf());
            assertEquals("Туз", r.utf());
            assertEquals(4, r.u16());
            assertEquals(1, r.u8());
            r.skip(botLen2 - (botStart2 - r.remaining()));
            r.skip(len1 - (before - r.remaining()));
            assertEquals(1, r.u16()); // userProfileStructures count
            r.skip(r.u16());          // second copy of the profile structure

            // duplicate and unknown bot -> ERROR (1), no charge
            client.sendCommand(Command.ADD_TO_GROUP,
                    new ByteWriter().i32(-41).u16(1).u16(4).i32(0).u8(1).toByteArray(), false);
            assertEquals(1, new ByteReader(decode(client.readBinary()).body).u16());
            client.sendCommand(Command.ADD_TO_GROUP,
                    new ByteWriter().i32(-999).u16(1).u16(4).i32(0).u8(1).toByteArray(), false);
            assertEquals(1, new ByteReader(decode(client.readBinary()).body).u16());
            assertEquals(150, store.load(10001).realMoney);
            assertEquals(19500, store.load(10001).money);

            // limit 4 total (owner + 3 bots): third bot -2 for 1400 foozles fills the squad
            client.sendCommand(Command.ADD_TO_GROUP,
                    new ByteWriter().i32(-2).u16(1).u16(4).i32(0).u8(1).toByteArray(), false);
            assertEquals(0, new ByteReader(decode(client.readBinary()).body).u16());
            hired = store.load(10001);
            assertEquals(3, hired.team.size(), "owner + 3 bots = TEAM_MAX 4");
            assertEquals(18100, hired.money);
            assertEquals(150, hired.realMoney);
            // fourth bot -3 (14 rubies) rejected while full, nothing charged
            client.sendCommand(Command.ADD_TO_GROUP,
                    new ByteWriter().i32(-3).u16(0).u16(4).i32(0).u8(1).toByteArray(), false);
            assertEquals(1, new ByteReader(decode(client.readBinary()).body).u16(), "team full (4 incl. owner)");
            assertEquals(150, store.load(10001).realMoney);
            assertEquals(3, store.load(10001).team.size());

            // replace -2 with -4 (12 rubies) at full size: team keeps 3 bots, order shifts to [-1, -41, -4]
            client.sendCommand(Command.ADD_TO_GROUP,
                    new ByteWriter().i32(-4).u16(0).u16(4).i32(-2).u8(1).toByteArray(), false);
            assertEquals(0, new ByteReader(decode(client.readBinary()).body).u16(), "replacing a bot");
            hired = store.load(10001);
            assertEquals(3, hired.team.size());
            assertEquals(138, hired.realMoney, "12 rubies for bot -4");
            assertEquals(List.of(-1L, -41L, -4L),
                    hired.team.stream().map(m -> m.profileId).toList(), "replacement removes -2, appends -4");

            // ToggleTeamMember(106): pause bot -41 (client writes signed int; negative id)
            client.sendCommand(Command.TOGGLE_TEAM_MEMBER, new ByteWriter().i32(-41).u8(0).toByteArray(), false);
            Decoded toggled = decode(client.readBinary());
            assertEquals(Command.TOGGLE_TEAM_MEMBER_RESULT, toggled.id);
            ByteReader tr = new ByteReader(toggled.body);
            assertEquals(0, tr.u16());
            assertEquals(-41, tr.i32(), "teamMemberId echoed signed");
            assertTrue(!store.load(10001).team.stream().filter(m -> m.profileId == -41).findFirst().orElseThrow().isActive);

            // ReorderGroup(22): owner, -4, -41, -1 -> [-4, -41, -1]
            client.sendCommand(Command.REORDER_GROUP, new ByteWriter().u16(4)
                    .i32(10001).i32(-4).i32(-41).i32(-1).toByteArray(), false);
            Decoded reordered = decode(client.readBinary());
            assertEquals(Command.REORDER_GROUP_RESULT, reordered.id);
            assertEquals(0, new ByteReader(reordered.body).u16());
            assertEquals(List.of(-4L, -41L, -1L),
                    store.load(10001).team.stream().map(m -> m.profileId).toList());
            assertTrue(!store.load(10001).team.get(1).isActive, "-41 stays paused after reorder");

            // RemoveFromGroup(13): client writes uint bits of -41 (0xFFFFFFD7)
            client.sendCommand(Command.REMOVE_FROM_GROUP, new ByteWriter().u32(0xFFFFFFD7L).toByteArray(), false);
            Decoded removed = decode(client.readBinary());
            assertEquals(Command.REMOVE_FROM_GROUP_RESULT, removed.id);
            assertEquals(0, new ByteReader(removed.body).u16());
            assertEquals(List.of(-4L, -1L),
                    store.load(10001).team.stream().map(m -> m.profileId).toList());
            client.sendCommand(Command.REMOVE_FROM_GROUP, new ByteWriter().u32(0xFFFFFFD7L).toByteArray(), false);
            assertEquals(1, new ByteReader(decode(client.readBinary()).body).u16(), "already removed");

            // StartBattle(6) / EndBattle(84) with bots in the team: win mission 1 (+30 foozles, +8 exp), team persists
            long battleId = startBattle(client, 1);
            byte[] endBody = new ByteWriter().u32(battleId + 1).u16(0).i32(0).i32((int) battleId).u16(1)
                    .u16(0).u16(0).utf("").u16(0).u16(12).u16(1).i32(0).i32(0).u16(0).utf("session-bot").toByteArray();
            client.sendCommand(Command.END_BATTLE, endBody, true);
            Decoded end = decode(client.readBinary());
            assertEquals(Command.END_BATTLE_RESULT, end.id);
            PlayerProfile afterBattle = store.load(10001);
            assertEquals(List.of(-4L, -1L), afterBattle.team.stream().map(m -> m.profileId).toList(),
                    "bots survive the battle save");
            assertEquals(18130, afterBattle.money, "+30 foozles for mission 1");
            assertEquals(138, afterBattle.realMoney);
            assertEquals(1, afterBattle.battlesPlayed);
            assertEquals(1, afterBattle.battlesWon);
            assertTrue(afterBattle.completedMissions.contains(1));
            assertEquals(8, afterBattle.worm.experience, "+8 exp for mission 1");
        }

        // restart: a fresh ProfileStore + new session read the same bots (order, stats, gear) from players/10001.json
        ProfileStore restarted = new ProfileStore(serverConfig.playersDir());
        PlayerProfile reloaded = restarted.load(10001);
        assertEquals(List.of(-4L, -1L), reloaded.team.stream().map(m -> m.profileId).toList());
        PlayerProfile.TeamMember kirzach = reloaded.team.get(0);
        assertEquals("Кирзач", kirzach.name);
        assertEquals(4, kirzach.teamMemberType);
        assertEquals(2, kirzach.raceId);
        assertEquals(18, kirzach.armor);
        assertEquals(42, kirzach.attack);
        assertEquals(7, kirzach.level);
        assertEquals(1004, kirzach.hatId);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN_BY_PROFILE_STRING_ID, loginByProfileBody("76561198000000001"), true);
            ByteReader r = new ByteReader(FrameCodec.stripSignature(decode(client.readBinary()).body));
            int len1 = r.u16();
            int before = r.remaining();
            assertEquals(10001, r.u32());
            r.i32(); r.i32(); r.i32();
            assertEquals(3, r.u16(), "after restart wormsGroup still has owner + 2 bots");
            for (int i = 0; i < 3; i++) {
                int wormLen = r.u16();
                r.skip(wormLen);
            }
            r.skip(len1 - (before - r.remaining()));
            assertEquals(1, r.u16());
            r.skip(r.u16());
        }

        // NOT_ENOUGH_MONEY (3): bot -41 costs 5000 foozles / 50 rubies; poor profile has 100 / 1
        PlayerProfile poor = new PlayerProfile(10004);
        poor.money = 100;
        poor.realMoney = 1;
        seedSave(poor);
        try (TestWsClient client = connect()) {
            client.sendCommand(Command.LOGIN, new ByteWriter().u32(10004).u32(0).utf("auth-key").u16(0).u8(12).toByteArray(), true);
            decode(client.readBinary());
            client.sendCommand(Command.ADD_TO_GROUP,
                    new ByteWriter().i32(-41).u16(1).u16(4).i32(0).u8(1).toByteArray(), false);
            assertEquals(3, new ByteReader(decode(client.readBinary()).body).u16(), "NOT_ENOUGH_MONEY (foozles)");
            client.sendCommand(Command.ADD_TO_GROUP,
                    new ByteWriter().i32(-41).u16(0).u16(4).i32(0).u8(1).toByteArray(), false);
            assertEquals(3, new ByteReader(decode(client.readBinary()).body).u16(), "NOT_ENOUGH_MONEY (rubies)");
            assertEquals(100, store.load(10004).money);
            assertEquals(1, store.load(10004).realMoney);
            assertEquals(0, store.load(10004).team.size());
        }
    }

    /** Parses EnterAccount and returns the mutable profile fields (lenient: any money/weapons). */
    private static ProfileSnapshot parseEnterAccountSnapshot(byte[] body) {
        ByteReader r = new ByteReader(body);
        ProfileSnapshot first = readProfileSnapshot(r);
        assertEquals(1, r.u16());
        ProfileSnapshot second = readProfileSnapshot(r);
        assertEquals(first.id, second.id);
        assertEquals(0, r.u16()); // loginAwards
        r.u16(); // onlineFriends (LAN friends = other local saves)
        r.u16(); // friends
        assertEquals(32, r.utf().length()); // sessionKey
        r.u8();  // availableSearchKeys
        int reagentCount = r.u16(); // reagents (int vector indexed by reagent id)
        for (int i = 0; i < reagentCount; i++) {
            r.i32();
        }
        r.u16(); r.u16(); // solo, coop mission ids
        assertEquals(0, r.u16()); // invites
        r.u8();  // renameAct
        r.u32(); // serverTime
        r.u16(); r.u16(); r.u16(); // backpackConfig 1..3
        r.u8();  // activeBackpackConfig
        r.u16(); // hotkeys
        r.u8();  // loginSequence
        r.u16(); // races
        r.u32(); // selectRaceTime
        r.u16(); // deposits
        r.u16(); // skins
        r.u32(); // lastPaymentTime
        r.u16(); // restrictions
        r.u16(); // cookies
        r.u32(); // vipSubscriptionId
        assertEquals(0, r.u16()); // reconnect
        assertEquals(0, r.remaining(), "EnterAccount body must be consumed completely");
        return first;
    }

    /** EnterAccount.reagents: dense int vector indexed by reagent id (count = u16, then ints). */
    private static int[] parseEnterAccountReagents(byte[] body) {
        ByteReader r = new ByteReader(body);
        readProfileSnapshot(r);
        assertEquals(1, r.u16());
        readProfileSnapshot(r);
        assertEquals(0, r.u16()); // loginAwards
        r.u16(); // onlineFriends (LAN friends = other local saves)
        r.u16(); // friends
        assertEquals(32, r.utf().length()); // sessionKey
        r.u8(); // availableSearchKeys
        int count = r.u16();
        int[] counts = new int[count];
        for (int i = 0; i < count; i++) {
            counts[i] = r.i32();
        }
        return counts;
    }

    /** Mirrors UserProfileStructureBinarySerializer for the fields asserted by persistence tests. */
    private static ProfileSnapshot readProfileSnapshot(ByteReader r) {
        assertTrue(r.u16() > 0); // structure length prefix
        long id = r.u32();
        int money = r.i32();
        int realMoney = r.i32();
        int rating = r.i32();
        assertEquals(1, r.u16()); // wormsGroup
        assertTrue(r.u16() > 0);  // worm length prefix
        assertEquals(id, r.i32()); // ownerId
        int armor = r.u8();
        int attack = r.u8();
        int level = r.u8();
        int experience = r.i32();
        int hatId = r.u16();
        int raceId = r.u8();
        r.u8();  // skin
        int artifactId = r.u16();
        assertEquals("12#" + id, r.utf()); // socialOwnerIds
        r.utf(); // name
        r.u16(); // teamMemberType
        r.u8();  // isActive
        List<int[]> weapons = new ArrayList<>();
        int weaponCount = r.u16();
        for (int i = 0; i < weaponCount; i++) {
            weapons.add(new int[]{r.u16(), (short) r.u16()});
        }
        List<Integer> stuff = new ArrayList<>();
        int stuffCount = r.u16();
        for (int i = 0; i < stuffCount; i++) {
            stuff.add(r.u16());
        }
        // temporalStuff: byte length (6 per item), then short stuffId + int expireDate per item.
        int temporalBytes = r.u16();
        assertEquals(0, temporalBytes % 6, "temporalStuff is a byte length of 6-byte records");
        List<TemporalSnapshot> temporal = new ArrayList<>();
        for (int i = 0; i < temporalBytes / 6; i++) {
            temporal.add(new TemporalSnapshot(r.u16(), r.i32()));
        }
        int reactionRate = r.i32();
        assertEquals("12#" + id, r.utf()); // socialIds
        int recipes = r.u16();
        for (int i = 0; i < recipes; i++) {
            r.u16();
        }
        assertTrue(r.u16() > 0); // clanMember: ClanMemberStructure flag (always non-null)
        int clanRank = r.u16();
        int clanId = r.i32();
        String clanName = r.utf();
        int emblemBytes = r.u16();
        r.skip(emblemBytes); // emblem uint vector
        r.i32(); r.i32(); // clanRating, clanSeasonRating
        r.u16(); // reviewState
        r.i32(); // prevSeasonTopPlace
        r.u8(); // extraGroupSlotsCount
        int rentedLength = r.u16();
        assertTrue(rentedLength >= 8);
        r.skip(rentedLength); // rentedItems: activeUntil + weapons[] + stuff[]
        r.i32(); // rankPoints
        r.u8();  // bestRank
        return new ProfileSnapshot(id, money, realMoney, rating, reactionRate, level, experience, hatId, artifactId,
                raceId, weapons, stuff, temporal, armor, attack, clanId, clanRank, clanName);
    }

    /** Minimal raw TLS WebSocket client: masked client frames, unmasked server frames. */
    static final class TestWsClient implements AutoCloseable {
        record Frame(boolean fin, int opcode, byte[] payload) {
        }

        private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

        private final SSLSocket socket;
        private final BufferedInputStream in;
        private final OutputStream out;
        private final SecureRandom random = new SecureRandom();
        private final String key;
        private final String responseHeaders;

        TestWsClient(int port, String path, String subprotocol) throws Exception {
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, TRUST_ALL, new SecureRandom());

            socket = (SSLSocket) sslContext.getSocketFactory().createSocket("127.0.0.1", port);
            socket.setSoTimeout(5000);
            socket.startHandshake();
            in = new BufferedInputStream(socket.getInputStream());
            out = socket.getOutputStream();

            byte[] nonce = new byte[16];
            random.nextBytes(nonce);
            key = Base64.getEncoder().encodeToString(nonce);
            String request = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + port + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + key + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "Sec-WebSocket-Protocol: " + subprotocol + "\r\n"
                    + "\r\n";
            out.write(request.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            responseHeaders = readHttpHeaders();
        }

        String responseHeaders() {
            return responseHeaders;
        }

        String expectedAccept() throws Exception {
            byte[] sha1 = MessageDigest.getInstance("SHA-1")
                    .digest((key + WS_GUID).getBytes(StandardCharsets.ISO_8859_1));
            return Base64.getEncoder().encodeToString(sha1);
        }

        void sendCommand(int commandId, byte[] body, boolean sign) throws IOException {
            byte[] wireBody = sign ? FrameCodec.withSignature(body, SECRET) : body;
            ByteBuf encoded = FrameCodec.encode(commandId, wireBody);
            try {
                byte[] bytes = new byte[encoded.readableBytes()];
                encoded.readBytes(bytes);
                sendFrame(0x2, bytes, true);
            } finally {
                encoded.release();
            }
        }

        /** Sends one masked client frame (RFC 6455 requires client-to-server masking). */
        void sendFrame(int opcode, byte[] payload, boolean fin) throws IOException {
            ByteArrayOutputStream frame = new ByteArrayOutputStream(14 + payload.length);
            frame.write((fin ? 0x80 : 0x00) | (opcode & 0x0F));
            int length = payload.length;
            if (length < 126) {
                frame.write(0x80 | length);
            } else if (length <= 0xFFFF) {
                frame.write(0x80 | 126);
                frame.write((length >>> 8) & 0xFF);
                frame.write(length & 0xFF);
            } else {
                frame.write(0x80 | 127);
                for (int i = 7; i >= 0; i--) {
                    frame.write((int) ((long) length >>> (8 * i)) & 0xFF);
                }
            }
            byte[] mask = new byte[4];
            random.nextBytes(mask);
            frame.write(mask, 0, 4);
            for (int i = 0; i < payload.length; i++) {
                frame.write(payload[i] ^ mask[i & 3]);
            }
            out.write(frame.toByteArray());
            out.flush();
        }

        /** Reads one raw WebSocket frame (server-to-client frames are unmasked); null on EOF. */
        Frame readFrame() throws IOException {
            int b0 = in.read();
            if (b0 < 0) {
                return null;
            }
            int b1 = in.read();
            if (b1 < 0) {
                return null;
            }
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long length = b1 & 0x7F;
            if (length == 126) {
                length = ((long) readByte() << 8) | readByte();
            } else if (length == 127) {
                length = 0;
                for (int i = 0; i < 8; i++) {
                    length = (length << 8) | readByte();
                }
            }
            if (length > 16L * 1024 * 1024) {
                throw new IOException("Frame too large: " + length);
            }
            byte[] mask = masked ? readFully(4) : null;
            byte[] payload = readFully((int) length);
            if (masked) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] ^= mask[i & 3];
                }
            }
            return new Frame(fin, opcode, payload);
        }

        /** Reads the next binary command frame; null if the server closed the connection. */
        Frame readBinary() throws IOException {
            while (true) {
                Frame frame = readFrame();
                if (frame == null || frame.opcode() == 0x8) {
                    return null;
                }
                if (frame.opcode() == 0x2) {
                    return frame;
                }
                if (frame.opcode() == 0xA) {
                    continue;
                }
                fail("Unexpected WebSocket opcode " + frame.opcode());
            }
        }

        /** True if the server closed the connection (EOF or WebSocket close frame) within the timeout. */
        boolean awaitClose() throws IOException {
            while (true) {
                Frame frame = readFrame();
                if (frame == null || frame.opcode() == 0x8) {
                    return true;
                }
            }
        }

        private String readHttpHeaders() throws IOException {
            byte[] expected = {'\r', '\n', '\r', '\n'};
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int matched = 0;
            while (matched < expected.length) {
                int b = in.read();
                if (b < 0) {
                    throw new EOFException("Connection closed during WebSocket handshake");
                }
                buf.write(b);
                if (b == expected[matched]) {
                    matched++;
                } else {
                    matched = (b == '\r') ? 1 : 0;
                }
                if (buf.size() > 16 * 1024) {
                    throw new IOException("HTTP headers too large");
                }
            }
            return buf.toString(StandardCharsets.ISO_8859_1);
        }

        private int readByte() throws IOException {
            int b = in.read();
            if (b < 0) {
                throw new EOFException("Unexpected EOF in WebSocket frame");
            }
            return b;
        }

        private byte[] readFully(int length) throws IOException {
            byte[] bytes = new byte[length];
            int offset = 0;
            while (offset < length) {
                int read = in.read(bytes, offset, length - offset);
                if (read < 0) {
                    throw new EOFException("Unexpected EOF in WebSocket frame");
                }
                offset += read;
            }
            return bytes;
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}

