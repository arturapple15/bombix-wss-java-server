package ru.wormix.bombix.server;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.ssl.SslHandshakeCompletionEvent;
import io.netty.handler.ssl.SslHandler;
import ru.wormix.bombix.server.protocol.ByteReader;
import ru.wormix.bombix.server.protocol.ClanPayloads;
import ru.wormix.bombix.server.protocol.Command;
import ru.wormix.bombix.server.protocol.FrameCodec;
import ru.wormix.bombix.server.protocol.IncomingCommand;
import ru.wormix.bombix.server.protocol.ProtocolException;
import ru.wormix.bombix.server.protocol.StubPayloads;
import ru.wormix.bombix.server.store.BonusItems;
import ru.wormix.bombix.server.store.BotCatalog;
import ru.wormix.bombix.server.store.Clan;
import ru.wormix.bombix.server.store.ClanStore;
import ru.wormix.bombix.server.store.CoopBosses;
import ru.wormix.bombix.server.store.CraftCatalog;
import ru.wormix.bombix.server.store.PlayerProfile;
import ru.wormix.bombix.server.store.ProfileStore;
import ru.wormix.bombix.server.store.ShopCatalog;
import ru.wormix.bombix.server.store.SteamProducts;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Stage-1 command handler.
 *
 * <ul>
 *   <li>Connect(27) -&gt; ConnectResult(1027) stub, signed</li>
 *   <li>Login(1) -&gt; EnterAccount(10001) stub, signed</li>
 *   <li>LoginByProfileStringId(20) -&gt; EnterAccount(10001) stub, signed</li>
 *   <li>Ping(16) -&gt; Pong(10017), unsigned</li>
 *   <li>Disconnect(60) -&gt; close connection</li>
 *   <li>JoinToChat(301) -&gt; JoinToChatResult(10301) stub, unsigned</li>
 *   <li>PostToChat(302) -&gt; ChatMessageEvent(10302) echo, unsigned; LeaveFromChat(303) -&gt; no reply</li>
 *   <li>SteamProductsInfoRequest(6005) -&gt; SteamProductsInfoResponse(6006) stub, unsigned</li>
 *   <li>SteamTransactionInitRequest(6001) -&gt; InitResponse(6002); CommitRequest(6003, signed) -&gt; CommitResponse(6004, signed)</li>
 *   <li>GetAchievements(3002) -&gt; GetAchievementsResult(13003) with saved achievements, signed</li>
 *   <li>IncreaseAchievements(3003) -&gt; IncreaseAchievementResult(13004) with updated values, signed</li>
 *   <li>GetFriendListPage(18) -&gt; GetFriendListPageResult(10018) stub, unsigned; GetRating(19) -&gt; GetRatingResult(10019)</li>
 *   <li>GetWhoPumpedReaction(46)/BuyReactionRate(49)/PumpReactionRate(83)/PumpReactionRates(82)/SearchTheHouse(81):
 *       reactionRate, pumpedFriends/pumpedBy are persisted in the profile</li>
 *   <li>GetArena(708) -&gt; ArenaResult(10004) stub, unsigned; StartBattle(6) -&gt; StartBattleResult(10006), signed</li>
 *   <li>EndBattle(84, signed) -&gt; EndBattleResult(10121) with mission rewards, signed</li>
 *   <li>BuyShopItems(3) -&gt; ShopResult(10003): foozles/rubies charged via ShopCatalog, weapons/hats/artifacts granted</li>
 *   <li>BuyRace(36) -&gt; BuyRaceResult(10028) and SelectStuff(25) -&gt; SelectStuffResult(10022), both signed</li>
 *   <li>Profile is loaded from and saved to players/&lt;profileId&gt;.json (ProfileStore) on login/buy/race/achievements/battle/reactions</li>
 *   <li>CrashLog(138) -&gt; logged, no reply</li>
 *   <li>anything else -&gt; LoginError(10002)</li>
 * </ul>
 */
public final class SessionHandler extends SimpleChannelInboundHandler<IncomingCommand> {
    private static final Logger LOG = Logger.getLogger(SessionHandler.class.getName());
    private static final long DEFAULT_PROFILE_ID = 10001L;
    /** ShopResult / BuyRaceResult result codes (client В§_-1LВ§ / ShopResult constants). */
    private static final int RESULT_SUCCESS = 0;
    private static final int RESULT_ERROR = 1;
    private static final int RESULT_NOT_ENOUGH_MONEY = 3;
    /** SetNameResult result codes: 0 = success, 1 = invalid name, 2 = name already used by another local profile. */
    private static final int SET_NAME_SUCCESS = 0;
    private static final int SET_NAME_INVALID = 1;
    private static final int SET_NAME_TAKEN = 2;
    private static final int SET_NAME_MAX_LEN = 20;
    /** Seconds in a day: pumpedBy entries store day = Unix seconds / 86400. */
    private static final long DAY_SECONDS = 86_400L;

    private static final java.util.concurrent.atomic.AtomicLong nextBattleId = new java.util.concurrent.atomic.AtomicLong(100);
    private static final java.util.concurrent.atomic.AtomicInteger nextOrderId = new java.util.concurrent.atomic.AtomicInteger(5000);

    private final String secretKey;
    private final ProfileStore store;
    private final ClanStore clans;
    /** All open sessions (for clan chat broadcast IncomingClanMessage(7209) to online clan members). */
    private static final java.util.Set<SessionHandler> SESSIONS = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** This connection's context (only valid while the channel is active); used by the clan chat broadcast. */
    private volatile ChannelHandlerContext ctx;
    /** Profile bound by Login/LoginByProfileStringId on this connection (players/&lt;id&gt;.json); volatile: read by other sessions' friend list. */
    private volatile PlayerProfile profile;
    /** Offline Steam orders started by SteamTransactionInitRequest: orderId -> productCode (awaiting commit). */
    private final Map<Integer, String> pendingOrders = new LinkedHashMap<>();
    /** Highest turnNum acknowledged per battleId (EndTurn(120) -> EndTurnResponse(10120).lastTurnNum). */
    private static final Map<Long, Integer> LAST_TURN_BY_BATTLE = new java.util.concurrent.ConcurrentHashMap<>();

    public SessionHandler(String secretKey, ProfileStore store, ClanStore clans) {
        this.secretKey = secretKey;
        this.store = store;
        this.clans = clans;
    }

    /** True when the profile has a live WSS session bound by Login/LoginByProfileStringId (LAN friend online). */
    public static boolean isProfileOnline(long profileId) {
        for (SessionHandler session : SESSIONS) {
            ChannelHandlerContext c = session.ctx;
            PlayerProfile p = session.profile;
            if (c != null && c.channel().isActive() && p != null && p.id == profileId) {
                return true;
            }
        }
        return false;
    }

    /** Pushes an unsigned server command (e.g. PvpCallToBattle 2002) to the profile's live WSS session. */
    public static boolean pushToProfile(long profileId, int commandId, byte[] body) {
        for (SessionHandler session : SESSIONS) {
            ChannelHandlerContext c = session.ctx;
            PlayerProfile p = session.profile;
            if (c != null && c.channel().isActive() && p != null && p.id == profileId) {
                session.send(c, commandId, body);
                return true;
            }
        }
        return false;
    }

    /** Current profile; lazily loads the default profile for connections that skipped login (tests/tools). */
    private PlayerProfile profile() {
        if (profile == null) {
            profile = store.load(DEFAULT_PROFILE_ID);
        }
        return profile;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        LOG.info("channelActive: remoteAddress=" + ctx.channel().remoteAddress()
                + ", localAddress=" + ctx.channel().localAddress());
        this.ctx = ctx;
        SESSIONS.add(this);
        super.channelActive(ctx);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof SslHandshakeCompletionEvent sslEvent) {
            if (sslEvent.isSuccess()) {
                SslHandler sslHandler = ctx.pipeline().get(SslHandler.class);
                String protocol = sslHandler != null ? sslHandler.engine().getSession().getProtocol() : "?";
                String cipher = sslHandler != null ? sslHandler.engine().getSession().getCipherSuite() : "?";
                LOG.info("SSL handshake SUCCESS: remoteAddress=" + ctx.channel().remoteAddress()
                        + ", protocol=" + protocol + ", cipher=" + cipher);
            } else {
                LOG.log(Level.WARNING, "SSL handshake FAILED: remoteAddress=" + ctx.channel().remoteAddress(),
                        sslEvent.cause());
            }
        }
        if (evt instanceof WebSocketServerProtocolHandler.HandshakeComplete handshake) {
            LOG.info("WSS handshake complete: path=" + handshake.requestUri()
                    + ", subprotocol=" + handshake.selectedSubprotocol()
                    + ", remoteAddress=" + ctx.channel().remoteAddress());
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, IncomingCommand command) {
        String signature = !command.signed() ? "unsigned" : (command.signatureValid() ? "OK" : "FAILED");
        LOG.info("<- command " + Command.name(command.id()) + " (" + command.id() + "), payload="
                + command.payload().length + " bytes, signature=" + signature);

        if (command.signed() && !command.signatureValid()) {
            LOG.warning("MD5 signature mismatch for " + Command.name(command.id()) + ", closing connection");
            sendLoginError(ctx, Command.ERR_INCORRECT_KEY, true);
            return;
        }

        try {
            switch (command.id()) {
                case Command.CONNECT -> handleConnect(ctx, command.payload());
                case Command.SELECT_STUFF -> handleSelectStuff(ctx, command.payload());
                case Command.BUY_RACE -> handleBuyRace(ctx, command.payload());
                case Command.DISTRIBUTE_POINTS -> handleDistributePoints(ctx, command.payload());
                case Command.RESET_PARAMETERS -> handleResetParameters(ctx, command.payload());
                case Command.SET_NAME -> handleSetName(ctx, command.payload());
                case Command.SYNC_INVESTED_AWARD_POINTS -> handleSyncInvestedAwardPoints(ctx, command.payload());
                case Command.BUY_UNLOCK_MISSION -> handleBuyUnlockMission(ctx, command.payload());
                case Command.CHOOSE_BONUS_ITEM -> handleChooseBonusItem(ctx, command.payload());
                case Command.BUY_RESET_BONUS_ITEMS -> handleBuyResetBonusItems(ctx, command.payload());
                case Command.LOGIN -> handleLogin(ctx, command.payload());
                case Command.LOGIN_BY_PROFILE_STRING_ID -> handleLoginByProfile(ctx, command.payload());
                case Command.PING -> send(ctx, Command.PONG, StubPayloads.pong());
                case Command.DISCONNECT -> {
                    int socialNetId = new ByteReader(command.payload()).u16();
                    LOG.info("<- Disconnect: socialNetId=" + socialNetId + "; -> closing connection (no response)");
                    ctx.close();
                }
                case Command.JOIN_TO_CHAT -> send(ctx, Command.JOIN_TO_CHAT_RESULT, StubPayloads.joinToChatResult());
                case Command.CRASH_LOG -> handleCrashLog(command.payload());
                case Command.STEAM_PRODUCTS_INFO_REQUEST -> handleSteamProductsInfoRequest(ctx);
                case Command.STEAM_TRANSACTION_INIT_REQUEST -> handleSteamTransactionInit(ctx, command.payload());
                case Command.STEAM_TRANSACTION_COMMIT_REQUEST -> handleSteamTransactionCommit(ctx, command.payload());
                case Command.GET_RATING -> handleGetRating(ctx, command.payload());
                case Command.GET_PROFILES -> handleGetProfiles(ctx, command.payload());
                case Command.GET_WHO_PUMPED_REACTION -> handleWhoPumpedReaction(ctx, command.payload());
                case Command.BUY_REACTION_RATE -> handleBuyReactionRate(ctx, command.payload());
                case Command.GET_FRIENDS_FOR_BOSS -> handleGetFriendsForBoss(ctx, command.payload());
                case Command.PUMP_REACTION_RATE -> handlePumpReactionRate(ctx, command.payload());
                case Command.PUMP_REACTION_RATES -> handlePumpReactionRates(ctx, command.payload());
                case Command.SEARCH_THE_HOUSE -> handleSearchTheHouse(ctx, command.payload());
                case Command.GET_ACHIEVEMENTS -> handleGetAchievements(ctx, command.payload());
                case Command.GET_FRIEND_LIST_PAGE -> handleGetFriendListPage(ctx, command.payload());
                case Command.ADD_TO_GROUP -> handleAddToGroup(ctx, command.payload());
                case Command.REMOVE_FROM_GROUP -> handleRemoveFromGroup(ctx, command.payload());
                case Command.REORDER_GROUP -> handleReorderGroup(ctx, command.payload());
                case Command.TOGGLE_TEAM_MEMBER -> handleToggleTeamMember(ctx, command.payload());
                case Command.GET_ARENA -> handleGetArena(ctx);
                case Command.START_BATTLE -> handleStartBattle(ctx, command.payload());
                case Command.BUY_SHOP_ITEMS -> handleBuyShopItems(ctx, command.payload());
                case Command.POST_TO_CHAT -> handlePostToChat(ctx, command.payload());
                case Command.LEAVE_FROM_CHAT -> LOG.info("LeaveFromChat: empty body (no response)");
                case Command.INCREASE_ACHIEVEMENTS -> handleIncreaseAchievements(ctx, command.payload());
                case Command.END_BATTLE -> handleEndBattle(ctx, command.payload());
                case Command.GET_REAGENTS_FOR_PROFILE -> handleGetReagents(ctx, command.payload());
                case Command.UPGRADE_WEAPON -> handleUpgradeWeapon(ctx, command.payload());
                case Command.DOWNGRADE_WEAPON -> handleDowngradeWeapon(ctx, command.payload());
                case Command.ASSEMBLE_EQUIP -> handleAssembleEquip(ctx, command.payload());
                case Command.END_TURN -> handleEndTurn(ctx, command.payload());
                case Command.CLAN_TOP -> handleClanTop(ctx, command.payload());
                case Command.CLAN_LIST -> handleClanList(ctx, command.payload());
                case Command.GET_JOIN_CLANS_MAIN -> handleGetJoinClansMain(ctx, command.payload());
                case Command.CLAN_SUMMARY -> handleClanSummary(ctx, command.payload());
                case Command.CLAN_LOGIN -> handleClanLogin(ctx, command.payload());
                case Command.CLAN_LOGIN_CREATE -> handleClanCreate(ctx, command.payload());
                case Command.CLAN_LOGIN_JOIN -> handleClanJoin(ctx, command.payload());
                case Command.CLAN_DELETE -> handleClanDelete(ctx, command.payload());
                case Command.CLAN_QUIT -> handleClanQuit(ctx, command.payload());
                case Command.CLAN_POST_TO_CHAT -> handleClanChat(ctx, command.payload());
                case Command.CLAN_POST_NEWS -> handleClanNews(ctx, command.payload());
                case Command.CLAN_DONATE -> handleClanDonate(ctx, command.payload());
                case Command.CLAN_CASH_MEDALS -> handleClanCashMedals(ctx, command.payload());
                case Command.CLAN_CHANGE_MEDAL_PRICE -> handleClanMedalPrice(ctx, command.payload());
                case Command.CLAN_RENAME -> handleClanRename(ctx, command.payload());
                case Command.CLAN_CHANGE_EMBLEM -> handleClanChangeEmblem(ctx, command.payload());
                case Command.CLAN_CHANGE_DESCRIPTION -> handleClanChangeDescription(ctx, command.payload());
                case Command.CLAN_CLOSE_EXIT -> handleClanCloseExit(ctx, command.payload());
                case Command.CLAN_CHANGE_JOIN_RATING -> handleClanChangeJoinRating(ctx, command.payload());
                case Command.CLAN_INCREASE_LEVEL -> handleClanIncreaseLevel(ctx, command.payload());
                case Command.CLAN_PROMOTE_RANK -> handleClanPromote(ctx, command.payload());
                case Command.CLAN_LOWER_RANK -> handleClanLowerRank(ctx, command.payload());
                case Command.CLAN_EXPEL -> handleClanExpel(ctx, command.payload());
                case Command.CLAN_SET_EXPEL_PERMIT -> handleClanSetExpelPermit(ctx, command.payload());
                case Command.CLAN_SET_MUTE_MODE -> handleClanSetMuteMode(ctx, command.payload());
                case Command.CLAN_INVITE -> handleClanInvite(ctx, command.payload());
                case Command.CLAN_AUDIT_ACTIONS -> handleClanAudit(ctx, command.payload());
                case Command.CLAN_LOGOUT -> handleClanLogout(ctx, command.payload());
                default -> {
                    LOG.warning("Unsupported command " + command.id() + ", replying LoginError");
                    sendLoginError(ctx, Command.ERR_INTERNAL, false);
                }
            }
        } catch (ProtocolException e) {
            LOG.warning("Malformed body for " + Command.name(command.id()) + ": " + e.getMessage());
            sendLoginError(ctx, Command.ERR_INTERNAL, false);
        }
    }

    private void handleConnect(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        String socialProfileId = in.utf();
        String authKey = in.utf();
        int idsCount = in.u16();
        for (int i = 0; i < idsCount; i++) {
            in.utf();
        }
        int socialNetId = in.u16();
        PlayerProfile me = profile();
        List<PlayerProfile> friends = friendsOf(me);
        int activeSessions = sessionOnlineCount(friends);
        // The client only has ConnectResult.onlineFriends (number of leading "online" entries, §_-62T§.§_-K2i§) and the
        // coop partner dialog is empty when it is 0, so every LAN friend (local save, GetFriendsForBoss state 0) is
        // reported as available; friends with a live session go first (friendsOf).
        int onlineFriends = friends.size();
        List<byte[]> structures = new ArrayList<>();
        for (PlayerProfile friend : friends) {
            structures.add(StubPayloads.userProfileStructure(friend, clanOf(friend)));
        }
        LOG.info("Connect: socialProfileId=" + socialProfileId + ", authKeyLen=" + authKey.length()
                + ", ids=" + idsCount + ", socialNetId=" + socialNetId + ", profile=" + me.id + " -> friends="
                + friends.size() + " (onlineFriends=" + onlineFriends + ", activeSessions=" + activeSessions + "): "
                + friendIds(friends, activeSessions) + " -> ConnectResult userProfileStructures="
                + structures.size() + ", signature=OK (signed on send)");
        send(ctx, Command.CONNECT_RESULT, StubPayloads.connectResult(structures, onlineFriends, friends.size()));
    }

    /**
     * LAN friends of the profile: every other local save in players/*.json. Online sessions (SESSIONS registry, profile
     * bound by login) go first, so the client can mark the first {@code onlineCount} ConnectResult entries as online
     * (§_-62T§.§_-l2d§). Order inside each group: rating desc, id asc (stable across ConnectResult/GetFriendListPage).
     */
    private List<PlayerProfile> friendsOf(PlayerProfile me) {
        java.util.Set<Long> onlineIds = onlineProfileIds();
        List<PlayerProfile> online = new ArrayList<>();
        List<PlayerProfile> offline = new ArrayList<>();
        for (long id : store.ids()) {
            if (id == me.id) {
                continue;
            }
            PlayerProfile friend = store.load(id);
            (onlineIds.contains(id) ? online : offline).add(friend);
        }
        java.util.Comparator<PlayerProfile> order = java.util.Comparator
                .comparingInt((PlayerProfile p) -> -p.rating).thenComparingLong(p -> p.id);
        online.sort(order);
        offline.sort(order);
        online.addAll(offline);
        return online;
    }

    /** Profiles with an active logged-in session (the registry is updated on login and channelInactive). */
    private static java.util.Set<Long> onlineProfileIds() {
        java.util.Set<Long> ids = new java.util.HashSet<>();
        for (SessionHandler session : SESSIONS) {
            PlayerProfile p = session.profile;
            if (p != null) {
                ids.add(p.id);
            }
        }
        return ids;
    }

    private static int sessionOnlineCount(List<PlayerProfile> friends) {
        java.util.Set<Long> onlineIds = onlineProfileIds();
        int count = 0;
        for (PlayerProfile friend : friends) {
            if (onlineIds.contains(friend.id)) {
                count++;
            }
        }
        return count;
    }

    private static String friendIds(List<PlayerProfile> friends, int online) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < friends.size(); i++) {
            PlayerProfile friend = friends.get(i);
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(friend.id).append(friend.worm.name == null ? "" : " " + friend.worm.name)
                    .append(i < online ? "(online)" : "(offline)");
        }
        return sb.append(']').toString();
    }

    private void handleLogin(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        long id = in.u32();
        long referrerId = in.u32();
        String authKey = in.utf();
        int idsCount = in.u16();
        for (int i = 0; i < idsCount; i++) {
            in.u32();
        }
        int socialCode = in.u8();
        LOG.info("Login: id=" + id + ", referrerId=" + referrerId + ", authKeyLen=" + authKey.length()
                + ", ids=" + idsCount + ", socialCode=" + socialCode);
        enterAccount(ctx, id != 0 ? id : DEFAULT_PROFILE_ID);
    }

    /** LoginByProfileStringId (20): the command the real AIR/Steam client sends first. Layout: LoginByProfileStringIdBinarySerializer. */
    private void handleLoginByProfile(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        String id = in.utf();
        String referrerId = in.utf();
        String authKey = in.utf();
        int version = in.i32();
        String[] ids = readUtfArray(in, in.u16());
        int socialCode = in.u8();
        String[] params = readUtfArray(in, in.u16());
        int offlineBattles = in.u16();
        for (int i = 0; i < offlineBattles; i++) {
            in.skip(in.u16());
        }
        LOG.info("LoginByProfileStringId: id=" + id + ", referrerId=" + referrerId
                + ", authKeyLen=" + authKey.length() + ", version=" + version + ", socialCode=" + socialCode
                + ", ids=" + Arrays.toString(ids) + ", params=" + Arrays.toString(params)
                + ", offlineBattles=" + offlineBattles);
        // id is the platform (SteamID64) string; EnterAccount.id is a 32-bit profile id, so use the local stub profile.
        enterAccount(ctx, DEFAULT_PROFILE_ID);
    }

    private static String[] readUtfArray(ByteReader in, int count) {
        String[] values = new String[count];
        for (int i = 0; i < count; i++) {
            values[i] = in.utf();
        }
        return values;
    }

    private void enterAccount(ChannelHandlerContext ctx, long profileId) {
        String sessionKey = UUID.randomUUID().toString().replace("-", "");
        profile = store.load(profileId);
        store.save(profile); // persist on login (creates players/<id>.json for a fresh profile)
        Clan clan = clanOf(profile);
        List<PlayerProfile> friends = friendsOf(profile);
        int activeSessions = sessionOnlineCount(friends);
        LOG.info("EnterAccount: profileId=" + profile.id + " is ONLINE, clanId=" + profile.clanId + ", clan="
                + (clan == null ? "none" : clan.id + " (" + clan.name + ")") + ", friends=" + friends.size()
                + " (onlineFriends=" + friends.size() + ", activeSessions=" + activeSessions + "): "
                + friendIds(friends, activeSessions));
        send(ctx, Command.ENTER_ACCOUNT,
                StubPayloads.enterAccount(profile, sessionKey, clan, friends.size(), friends.size()));
    }

    /** CrashLog (138): UTF platform, UTF userId, UTF log; diagnostic only, no response. */
    private void handleCrashLog(byte[] payload) {
        ByteReader in = new ByteReader(payload);
        String platform = in.utf();
        String userId = in.utf();
        String log = in.utf();
        LOG.warning("CrashLog: platform=" + platform + ", userId=" + userId + ", logLen=" + log.length());
        for (String line : log.split("\\r?\\n")) {
            if (!line.isBlank()) {
                LOG.warning("CrashLog| " + line);
            }
        }
    }

    /** SteamProductsInfoRequest (6005): empty body -> SteamProductsInfoResponse (6006), unsigned. */
    private void handleSteamProductsInfoRequest(ChannelHandlerContext ctx) {
        LOG.info("SteamProductsInfoRequest: empty body");
        send(ctx, Command.STEAM_PRODUCTS_INFO_RESPONSE, StubPayloads.steamProductsInfoResponse());
    }

    /** SteamTransactionInitRequest (6001): UTF productCode -> SteamTransactionInitResponse (6002) with a new offline order. */
    private void handleSteamTransactionInit(ChannelHandlerContext ctx, byte[] payload) {
        String productCode = new ByteReader(payload).utf();
        int orderId = nextOrderId.incrementAndGet();
        String transactionId = "offline-" + orderId + "-" + UUID.randomUUID().toString().substring(0, 8);
        pendingOrders.put(orderId, productCode);
        LOG.info("SteamTransactionInitRequest: productCode=" + productCode + ", orderId=" + orderId
                + ", transactionId=" + transactionId + ", grant=" + SteamProducts.grantFor(productCode));
        send(ctx, Command.STEAM_TRANSACTION_INIT_RESPONSE,
                StubPayloads.steamTransactionInitResponse(orderId, transactionId));
    }

    /**
     * SteamTransactionCommitRequest (6003, signed): int purchaseOrderId, UTF purchaseTransactionId, UTF sessionId.
     * Offline donation: acknowledges the order and credits rubies/foozles to the profile (saved to players/&lt;id&gt;.json).
     */
    private void handleSteamTransactionCommit(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        int orderId = in.i32();
        String transactionId = in.utf();
        String sessionId = in.utf();
        String productCode = pendingOrders.remove(orderId);
        LOG.info("SteamTransactionCommitRequest: purchaseOrderId=" + orderId + ", purchaseTransactionId=" + transactionId
                + ", sessionIdLen=" + sessionId.length() + ", productCode=" + productCode);
        PlayerProfile p = profile();
        List<StubPayloads.Award> awards = new ArrayList<>();
        int moneyType = 0;
        int count = 0;
        Clan clanDonationClan = null;
        Clan.ChatMessage clanDonationEvent = null;
        if (productCode == null) {
            LOG.warning("SteamTransactionCommitRequest: unknown/expired purchaseOrderId=" + orderId
                    + " - acknowledged with count=0, nothing credited");
        } else {
            SteamProducts.Grant grant = SteamProducts.grantFor(productCode);
            int clanDonation = SteamProducts.clanDonationFor(productCode);
            if (grant == null && clanDonation > 0) {
                // Bank "Казна клана" products (clan_donate_1..4 = 40/85/185/490 rubies): offline commit credits the
                // buyer's clan treasury, member donation and posts the DONATE_REQUEST (7121) chat event.
                Clan clan = clanOf(p);
                if (clan == null) {
                    LOG.warning("SteamTransactionCommitRequest: productCode=" + productCode + " is a clan donation but "
                            + "profile " + p.id + " is not in a clan - acknowledged, nothing credited");
                } else {
                    Clan.Member member = clan.member((int) p.id);
                    clan.treasury += clanDonation;
                    if (member != null) {
                        member.donation += clanDonation;
                        member.donationCurrSeason += clanDonation;
                        Clan.ChatMessage event = clanChat(Command.CLAN_DONATE, member, null, String.valueOf(clanDonation));
                        clan.addChat(event);
                        clan.addAudit(Command.CLAN_DONATE, member.profileId, 0, clanDonation, event.logDate);
                        clanDonationClan = clan;
                        clanDonationEvent = event;
                    }
                    clans.save(clan);
                    Map<String, Object> payment = new LinkedHashMap<>();
                    payment.put("productCode", productCode);
                    payment.put("orderId", orderId);
                    payment.put("transactionId", transactionId);
                    payment.put("moneyType", -1); // clan treasury (not a player currency)
                    payment.put("count", clanDonation);
                    payment.put("clanId", clan.id);
                    p.payments.add(payment);
                    LOG.info("SteamTransactionCommitRequest: credited " + clanDonation + " rubies to clan " + clan.id
                            + " (" + clan.name + ") treasury=" + clan.treasury
                            + (member == null ? "" : ", member.donation=" + member.donation));
                }
            } else if (grant == null) {
                LOG.warning("SteamTransactionCommitRequest: productCode=" + productCode
                        + " has no offline grant mapping - acknowledged, nothing credited");
            } else {
                moneyType = grant.moneyType();
                count = grant.count();
                if (moneyType == 1) {
                    p.money += count;
                } else {
                    p.realMoney += count;
                }
                awards.add(new StubPayloads.Award(moneyType == 1 ? StubPayloads.AWARD_MONEY : StubPayloads.AWARD_REAL_MONEY,
                        count, 0));
                Map<String, Object> payment = new LinkedHashMap<>();
                payment.put("productCode", productCode);
                payment.put("orderId", orderId);
                payment.put("transactionId", transactionId);
                payment.put("moneyType", moneyType);
                payment.put("count", count);
                p.payments.add(payment);
                LOG.info("SteamTransactionCommitRequest: credited " + count + " " + grant.kind()
                        + " -> money=" + p.money + ", realMoney=" + p.realMoney);
            }
        }
        store.save(p);
        send(ctx, Command.STEAM_TRANSACTION_COMMIT_RESPONSE, StubPayloads.steamTransactionCommitResponse(
                moneyType, productCode == null ? "" : productCode, count, awards, sessionId, 0, orderId, transactionId));
        if (clanDonationEvent != null && clanDonationClan != null) {
            broadcastClanChat(clanDonationClan.id, clanDonationEvent);
        }
    }

    /**
     * GetRating (19): short ratingType, short battleWager -> GetRatingResult (10019), unsigned. The client has no
     * separate league command: the league is derived from rating (client §_-t4§.§_-E1§ thresholds 10/50/200/500/
     * 2000/10000) and stored in profile.league; place is the rank among local saves in players/ (0 while rating 0),
     * oldPlace is the previously reported place.
     */
    private void handleGetRating(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        int ratingType = (short) in.u16();
        int battleWager = (short) in.u16();
        PlayerProfile p = profile();
        int place = p.rating > 0 ? store.placeOf(p.id, p.rating) : 0;
        int oldPlace = p.lastPlace > 0 ? p.lastPlace : place;
        if (p.lastPlace != place) {
            p.lastPlace = place;
            store.save(p);
        }
        int league = PlayerProfile.leagueForRating(p.rating);
        LOG.info("GetRating: ratingType=" + ratingType + ", battleWager=" + battleWager + ", profileRating=" + p.rating
                + ", place=" + place + ", oldPlace=" + oldPlace + ", league=" + league + " ("
                + PlayerProfile.leagueKey(league) + "), localPlayers=" + store.countProfiles());
        send(ctx, Command.GET_RATING_RESULT, StubPayloads.getRatingResult(p.rating, oldPlace, place, ratingType, battleWager));
    }

    /**
     * GetWhoPumpedReaction (46): bool todayOnly -> WhoPumpedReactionResult (10034), unsigned.
     * Returns the profiles that pumped this player today / yesterday / two days ago (from profile.pumpedBy).
     */
    private void handleWhoPumpedReaction(ChannelHandlerContext ctx, byte[] payload) {
        boolean todayOnly = new ByteReader(payload).u8() != 0;
        PlayerProfile p = profile();
        long today = epochDay();
        List<Long> todayList = new ArrayList<>();
        List<Long> yesterdayList = new ArrayList<>();
        List<Long> twoDaysAgoList = new ArrayList<>();
        for (Map<String, Object> entry : p.pumpedBy) {
            long day = entryLong(entry, "day");
            long friendId = entryLong(entry, "friendId");
            if (day == today) {
                todayList.add(friendId);
            } else if (day == today - 1) {
                yesterdayList.add(friendId);
            } else if (day == today - 2) {
                twoDaysAgoList.add(friendId);
            }
        }
        LOG.info("GetWhoPumpedReaction: todayOnly=" + todayOnly + " -> today=" + todayList + ", yesterday="
                + yesterdayList + ", twoDaysAgo=" + twoDaysAgoList + " (stored pumpedBy=" + p.pumpedBy + ")");
        send(ctx, Command.WHO_PUMPED_REACTION_RESULT,
                StubPayloads.whoPumpedReactionResult(todayList, yesterdayList, twoDaysAgoList));
    }

    /**
     * BuyReactionRate (49): int reactionRateCount -> BuyReactionRateResult (10037), unsigned.
     * Client price is В§_-SNВ§.REACTION (0 foozles, 1 ruby) * count / 3 -> count / 3 rubies (integer division).
     */
    private void handleBuyReactionRate(ChannelHandlerContext ctx, byte[] payload) {
        int count = new ByteReader(payload).i32();
        PlayerProfile p = profile();
        int cost = count > 0 ? count / 3 : 0;
        int result;
        if (count <= 0) {
            result = RESULT_ERROR;
        } else if (p.realMoney < cost) {
            result = RESULT_NOT_ENOUGH_MONEY;
        } else {
            result = RESULT_SUCCESS;
            p.realMoney -= cost;
            p.reactionRate += count;
            store.save(p);
        }
        LOG.info("BuyReactionRate: reactionRateCount=" + count + ", costRealMoney=" + cost + ", result=" + result
                + " -> reactionRate=" + p.reactionRate + ", realMoney=" + p.realMoney);
        send(ctx, Command.BUY_REACTION_RATE_RESULT, StubPayloads.buyReactionRateResult(result, count, p.reactionRate));
    }

    /**
     * PumpReactionRate (83, signed): uint friendId, UTF myName -> PumpReactionRateResult (10032) OK(0), unsigned.
     * Raises the friend's reactionRate (own profile or another local save) and remembers the pump in this profile.
     */
    private void handlePumpReactionRate(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        long friendId = in.u32();
        String myName = in.utf();
        PlayerProfile p = profile();
        long targetRate = pumpFriend(p, friendId);
        p.pumpedFriends.merge(friendId, 1, Integer::sum);
        store.save(p);
        LOG.info("PumpReactionRate: friendId=" + friendId + ", myName=" + myName + " -> targetReactionRate="
                + targetRate + (targetRate < 0 ? " (no local save for that profile)" : "")
                + ", pumpedFriends=" + p.pumpedFriends);
        send(ctx, Command.PUMP_REACTION_RATE_RESULT, StubPayloads.pumpReactionRateResult(0));
    }

    /** PumpReactionRates (82, signed): short count + uint friendIds[] -> PumpReactionRatesResult (10033), OK for each. */
    private void handlePumpReactionRates(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        int count = in.u16();
        PlayerProfile p = profile();
        List<long[]> friends = new ArrayList<>();
        List<String> pumped = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            long friendId = in.u32();
            long targetRate = pumpFriend(p, friendId);
            p.pumpedFriends.merge(friendId, 1, Integer::sum);
            friends.add(new long[]{friendId, 0}); // 0 = OK
            pumped.add(friendId + "->" + targetRate);
        }
        store.save(p);
        LOG.info("PumpReactionRates: friendIds=[" + String.join(", ", pumped) + "] (friendId->targetReactionRate, "
                + "-1 = no local save), pumpedFriends=" + p.pumpedFriends);
        send(ctx, Command.PUMP_REACTION_RATES_RESULT, StubPayloads.pumpReactionRatesResult(friends));
    }

    /**
     * Pumps a friend's reaction: own profile in memory, or another local player's save via ProfileStore.update.
     * Returns the friend's new reactionRate, or -1 when that friend has no local save (still acknowledged as OK).
     */
    private long pumpFriend(PlayerProfile p, long friendId) {
        if (friendId == p.id) {
            p.reactionRate++;
            return p.reactionRate;
        }
        long[] newRate = {-1};
        boolean updated = store.update(friendId, target -> {
            target.reactionRate++;
            addPumpedBy(target, p.id, epochDay());
            newRate[0] = target.reactionRate;
        });
        return updated ? newRate[0] : -1;
    }

    /** Records that byProfileId pumped this profile today; keeps only the last 3 days and one entry per pumper/day. */
    private static void addPumpedBy(PlayerProfile target, long byProfileId, long day) {
        target.pumpedBy.removeIf(e -> entryLong(e, "day") < day - 2);
        for (Map<String, Object> e : target.pumpedBy) {
            if (entryLong(e, "day") == day && entryLong(e, "friendId") == byProfileId) {
                return;
            }
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("friendId", byProfileId);
        entry.put("day", day);
        target.pumpedBy.add(entry);
    }

    private static long epochDay() {
        return System.currentTimeMillis() / 1000L / DAY_SECONDS;
    }

    private static long entryLong(Map<String, Object> entry, String key) {
        Object v = entry.get(key);
        return v instanceof Number n ? n.longValue() : 0L;
    }

    /** SearchTheHouse (81, signed): UTF sessionKey, uint friendId, byte keyNum -> signed SearchTheHouseResult (10021) EMPTY. */
    private void handleSearchTheHouse(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        String sessionKey = in.utf();
        long friendId = in.u32();
        int keyNum = in.u8();
        LOG.info("SearchTheHouse: sessionKeyLen=" + sessionKey.length() + ", friendId=" + friendId + ", keyNum=" + keyNum);
        send(ctx, Command.SEARCH_THE_HOUSE_RESULT, StubPayloads.searchTheHouseResult(0, 0, 0, friendId));
    }

    /** GetAchievements (3002, signed): UTF profileId + byte investedAwardPoints -> signed GetAchievementsResult (13003). */
    private void handleGetAchievements(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        String profileId = in.utf();
        int investedAwardPoints = in.u8();
        LOG.info("GetAchievements: profileId=" + profileId + ", investedAwardPoints=" + investedAwardPoints);
        PlayerProfile p = profile();
        LOG.info("GetAchievements: stored achievements=" + p.achievements + ", computedStatistics="
                + p.computedStatistics() + ", boolAchievements=" + p.boolAchievements + ", timeSequence=" + p.timeSequence
                + ", investedAwardPoints=" + p.investedAwardPoints);
        send(ctx, Command.GET_ACHIEVEMENTS_RESULT, StubPayloads.getAchievementsResult(p, profileId, investedAwardPoints));
    }

    /** GetFriendListPage (18): int pageIndex -> GetFriendListPageResult (10018) with an empty profile list, unsigned. */
    private void handleGetFriendListPage(ChannelHandlerContext ctx, byte[] payload) {
        int pageIndex = new ByteReader(payload).i32();
        PlayerProfile me = profile();
        List<PlayerProfile> friends = friendsOf(me);
        int activeSessions = sessionOnlineCount(friends);
        // Client §_-62T§ paging: page 1 = first 9 entries (§_-h1y§), page p>=2 = 27 entries (§_-9u§) from 9+(p-2)*27.
        int offset = pageIndex <= 1 ? 0 : 9 + (pageIndex - 2) * 27;
        int limit = pageIndex <= 1 ? 9 : 27;
        List<byte[]> structures = new ArrayList<>();
        for (int i = Math.max(0, offset); i < friends.size() && i < offset + limit; i++) {
            PlayerProfile friend = friends.get(i);
            structures.add(StubPayloads.userProfileStructure(friend, clanOf(friend)));
        }
        LOG.info("GetFriendListPage: pageIndex=" + pageIndex + ", profile=" + me.id + " -> offset=" + offset
                + ", limit=" + limit + ", friends=" + friends.size() + " (activeSessions=" + activeSessions + "): "
                + friendIds(friends, activeSessions) + " -> GetFriendListPageResult " + structures.size()
                + " profile(s), signature=unsigned");
        send(ctx, Command.GET_FRIEND_LIST_PAGE_RESULT, StubPayloads.profilesResult(structures));
    }

    /** Squad size limit (owner + 3 team capsules in the UI), hire prices from client §_-SN§.§_-B1q§. */
    private static final int TEAM_MAX = 4;
    private static final int TEAM_PRICE_FRIEND_FOOZLES = 1600;   // 100 + 1500, rubies = ceil(price / 100) = 16
    private static final int TEAM_PRICE_CLANMATE_FOOZLES = 3000; // 600 + 2400, rubies = 30
    private static final int FOOZLES_PER_RUBY = 100;

    private static String teamIds(PlayerProfile p) {
        StringBuilder sb = new StringBuilder("[").append(p.id).append("(owner)");
        for (PlayerProfile.TeamMember m : p.team) {
            sb.append(", ").append(m.profileId).append(' ').append(m.name).append("(type=").append(m.teamMemberType)
                    .append(", active=").append(m.isActive).append(')');
        }
        return sb.append(']').toString();
    }

    /**
     * AddToGroup (12, unsigned): int teamMemberId (local friend/clanmate profile id, or negative bot id from
     * BotCatalog for teamMemberType 4), short moneyType (1 = foozles, 0 = rubies), short teamMemberType
     * (1 = friend, 2/3 = clanmate, 4 = bot/mercenary), int prevTeamMemberId (0 = empty slot or replaced member),
     * bool active -> AddToGroupResult (10013) short result (0 SUCCESS, 1 ERROR, 3 NOT_ENOUGH_MONEY). Charges the
     * hire price, appends the member to profile.team, saves. Bots keep their catalog id (negative), name, race,
     * stats and gear so wormsGroup shows them in the team and in battle.
     */
    private void handleAddToGroup(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        int teamMemberId = in.i32();
        int moneyType = (short) in.u16();
        int teamMemberType = (short) in.u16();
        int prevTeamMemberId = in.i32();
        boolean active = in.u8() != 0;
        PlayerProfile p = profile();
        int result = RESULT_ERROR;
        PlayerProfile friend = null;
        BotCatalog.Bot bot = null;
        int price = 0;
        int rubyPrice = 0;
        String reason;
        if (teamMemberId == p.id) {
            reason = "cannot hire self";
        } else if (teamMemberType == 4) {
            bot = BotCatalog.find(teamMemberId);
            if (bot == null) {
                reason = "unknown bot id " + teamMemberId + " (not in BotCatalog)";
            } else {
                price = bot.foozlePrice();
                rubyPrice = bot.rubyPrice();
                reason = null;
            }
        } else if (teamMemberType != 1 && teamMemberType != 2 && teamMemberType != 3) {
            reason = "unknown teamMemberType";
        } else if (!store.exists(teamMemberId)) {
            reason = "profile " + teamMemberId + " not found in players/";
        } else {
            friend = store.load(teamMemberId);
            price = teamMemberType == 1 ? TEAM_PRICE_FRIEND_FOOZLES : TEAM_PRICE_CLANMATE_FOOZLES;
            rubyPrice = (price + FOOZLES_PER_RUBY - 1) / FOOZLES_PER_RUBY;
            reason = null;
        }
        if (reason == null && p.team.stream().anyMatch(m -> m.profileId == teamMemberId)) {
            reason = "already in team";
        }
        boolean replacing = reason == null && prevTeamMemberId != 0
                && p.team.stream().anyMatch(m -> m.profileId == prevTeamMemberId);
        if (reason == null) {
            if (!replacing && p.team.size() + 1 >= TEAM_MAX) {
                reason = "team is full (max " + TEAM_MAX + " members incl. owner)";
            } else if (moneyType == 1 && p.money < price) {
                result = RESULT_NOT_ENOUGH_MONEY;
                reason = "not enough foozles: need " + price + ", have " + p.money;
            } else if (moneyType != 1 && p.realMoney < rubyPrice) {
                result = RESULT_NOT_ENOUGH_MONEY;
                reason = "not enough rubies: need " + rubyPrice + ", have " + p.realMoney;
            }
        }
        if (reason == null) {
            int moneyBefore = p.money;
            int realMoneyBefore = p.realMoney;
            if (moneyType == 1) {
                p.money -= price;
            } else {
                p.realMoney -= rubyPrice;
            }
            if (replacing) {
                p.team.removeIf(m -> m.profileId == prevTeamMemberId);
            }
            PlayerProfile.TeamMember m = new PlayerProfile.TeamMember();
            m.profileId = teamMemberId;
            m.teamMemberType = teamMemberType;
            if (bot != null) {
                m.name = bot.name();
                m.raceId = bot.raceId();
                m.hatId = bot.hatId();
                m.artifactId = bot.artifactId();
                m.level = bot.level();
                m.armor = bot.armor();
                m.attack = bot.attack();
                m.experience = 0;
            } else {
                m.name = friend.worm.name == null || friend.worm.name.isBlank() ? "Player" : friend.worm.name;
                m.raceId = friend.worm.raceId;
                m.hatId = teamMemberType == 1 ? 0 : friend.worm.hatId;           // friend mercenaries come without gear
                m.artifactId = teamMemberType == 1 ? 0 : friend.worm.artifactId;
                m.level = friend.worm.level;
                m.armor = friend.worm.armor;
                m.attack = friend.worm.attack;
                m.experience = friend.worm.experience;
            }
            m.isActive = active;
            p.team.add(m);
            store.save(p);
            result = RESULT_SUCCESS;
            reason = "ok, cost=" + (moneyType == 1 ? price + " foozles" : rubyPrice + " rubies")
                    + (moneyType == 1 ? ", money " + moneyBefore + "->" + p.money
                            : ", realMoney " + realMoneyBefore + "->" + p.realMoney)
                    + (replacing ? ", replaced " + prevTeamMemberId : "")
                    + (bot != null ? ", bot=" + bot.name() + " race=" + bot.raceId() + " armor=" + bot.armor()
                            + " attack=" + bot.attack() + " hat=" + bot.hatId() + " artifact=" + bot.artifactId() : "");
        }
        LOG.info("AddToGroup: teamMemberId=" + teamMemberId + (bot != null ? " (" + bot.name() + ")" : "")
                + ", moneyType=" + moneyType + ", teamMemberType=" + teamMemberType + ", prevTeamMemberId="
                + prevTeamMemberId + ", active=" + active + ", profile=" + p.id + " -> result=" + result + " ("
                + reason + "), team=" + teamIds(p) + ", money=" + p.money + ", realMoney=" + p.realMoney
                + ", profile saved=" + (result == RESULT_SUCCESS));
        send(ctx, Command.ADD_TO_GROUP_RESULT, StubPayloads.shortResult(result));
    }

    /** RemoveFromGroup (13, unsigned): uint profileId (signed int bits: bot id is negative) -> short result (0 removed, 1 absent). */
    private void handleRemoveFromGroup(ChannelHandlerContext ctx, byte[] payload) {
        int profileId = new ByteReader(payload).i32();
        PlayerProfile p = profile();
        boolean removed = p.team.removeIf(m -> m.profileId == profileId);
        if (removed) {
            store.save(p);
        }
        LOG.info("RemoveFromGroup: profileId=" + profileId + ", profile=" + p.id + " -> removed=" + removed
                + ", team=" + teamIds(p) + ", profile saved=" + removed);
        send(ctx, Command.REMOVE_FROM_GROUP_RESULT, StubPayloads.shortResult(removed ? RESULT_SUCCESS : RESULT_ERROR));
    }

    /** ReorderGroup (22, unsigned): int[] reorderedWormGroup -> ReorderGroupResult (1022) short result. */
    private void handleReorderGroup(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        int count = in.u16();
        List<Long> order = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            order.add((long) in.i32());
        }
        PlayerProfile p = profile();
        List<PlayerProfile.TeamMember> reordered = new ArrayList<>();
        for (long id : order) {
            for (PlayerProfile.TeamMember m : p.team) {
                if (m.profileId == id && !reordered.contains(m)) {
                    reordered.add(m);
                }
            }
        }
        for (PlayerProfile.TeamMember m : p.team) {
            if (!reordered.contains(m)) {
                reordered.add(m);
            }
        }
        boolean changed = !reordered.equals(p.team);
        p.team.clear();
        p.team.addAll(reordered);
        if (changed) {
            store.save(p);
        }
        LOG.info("ReorderGroup: order=" + order + ", profile=" + p.id + " -> team=" + teamIds(p)
                + ", profile saved=" + changed);
        send(ctx, Command.REORDER_GROUP_RESULT, StubPayloads.shortResult(RESULT_SUCCESS));
    }

    /** ToggleTeamMember (106, unsigned): int teamMemberId (negative for bots), bool active -> ToggleTeamMemberResult (10106) short result, int id. */
    private void handleToggleTeamMember(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        int teamMemberId = in.i32();
        boolean active = in.u8() != 0;
        PlayerProfile p = profile();
        boolean found = false;
        if (teamMemberId == p.id) {
            p.worm.isActive = active;
            found = true;
        }
        for (PlayerProfile.TeamMember m : p.team) {
            if (m.profileId == teamMemberId) {
                m.isActive = active;
                found = true;
            }
        }
        if (found) {
            store.save(p);
        }
        LOG.info("ToggleTeamMember: teamMemberId=" + teamMemberId + ", active=" + active + ", profile=" + p.id
                + " -> found=" + found + ", team=" + teamIds(p) + ", profile saved=" + found);
        send(ctx, Command.TOGGLE_TEAM_MEMBER_RESULT,
                StubPayloads.toggleTeamMemberResult(found ? RESULT_SUCCESS : RESULT_ERROR, teamMemberId));
    }

    /**
     * GetArena (708): empty body (unsigned) -> ArenaResult (10004), unsigned. curSoloMissionId tells the client which
     * learning mission to offer next (last completed one, 0 if none; {@code §_-623§.§_-Z15§}).
     */
    private void handleGetArena(ChannelHandlerContext ctx) {
        PlayerProfile p = profile();
        int curSoloMissionId = p.curSoloMissionId();
        int curCooperativeMissionId = p.curBossMissionId(); // solo boss progress (client §_-x1k§.§_-32J§)
        int bossWinAwardToken = BOSS_WIN_AWARD_TOKEN;       // > 0: no "completed today" boss cooldown
        long utcDay = epochDay();
        int[][] heroic = StubPayloads.heroicMissionsForDay(utcDay); // daily rotation (UTC day)
        StringBuilder combos = new StringBuilder();
        for (int[] m : heroic) {
            if (combos.length() > 0) {
                combos.append(", ");
            }
            combos.append('[').append(m[0]).append('+').append(m[1]).append(" map=").append(m[2]).append(']');
        }
        LOG.info("GetArena: empty body, curSoloMissionId=" + curSoloMissionId + ", curCooperativeMissionId="
                + curCooperativeMissionId + ", bossWinAwardToken=" + bossWinAwardToken + ", utcDay=" + utcDay
                + ", heroicStructures=[" + combos + "], completedLearning=" + p.completedLearning
                + ", completedMissions=" + p.completedMissions);
        send(ctx, Command.ARENA_RESULT,
                StubPayloads.arenaResult(curSoloMissionId, curCooperativeMissionId, bossWinAwardToken, heroic));
    }

    /** ArenaResult.bossWinAwardToken: positive value keeps the next solo boss available regardless of the day. */
    private static final int BOSS_WIN_AWARD_TOKEN = 1;

    /**
     * StartBattle (6): short missionId (negative = learning mission -1..-5) -> signed StartBattleResult (10006).
     * The battle itself runs locally on the client; the server only assigns battleId and logs the mission.
     */
    private void handleStartBattle(ChannelHandlerContext ctx, byte[] payload) {
        int missionId = (short) new ByteReader(payload).u16();
        long battleId = nextBattleId.incrementAndGet();
        // No cooldown or "already completed" check: bosses (101..106) and missions can be started again at will;
        // the battle runs locally on the client and EndBattle only records completedMissions.
        String kind = missionId < 0 ? " (learning)" : (missionId >= 101 && missionId <= 106 ? " (boss)" : "");
        PlayerProfile p = profile();
        boolean replay = p.completedMissions.contains(missionId) || p.completedLearning.contains(missionId);
        LOG.info("StartBattle: missionId=" + missionId + kind + ", assigned battleId=" + battleId
                + ", alreadyCompleted=" + replay + ", completedMissions=" + p.completedMissions);
        send(ctx, Command.START_BATTLE_RESULT, StubPayloads.startBattleResult(battleId));
    }

    /** Mission rewards (money, exp) granted on a win; learning missions -1..-5 give 40 foozles + 12 exp. */
    private record MissionReward(int money, int exp) {
    }

    private static MissionReward rewardFor(int missionId) {
        return missionId < 0 ? new MissionReward(40, 12) : new MissionReward(30, 8);
    }

    /** EndBattle (84, signed): battle result report -> signed EndBattleResult (10121) with awards; saves profile. */
    private void handleEndBattle(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        long result = in.u32();
        int type = in.u16();
        int expBonus = in.i32();
        int battleId = in.i32();
        int missionId = (short) in.u16(); // negative = learning mission
        List<int[]> items = readWeaponArray(in); // used weapons of this player: WeaponStructure {id, count}
        int banType = in.u16();
        String banNote = in.utf();
        int collectedReagents = in.u16();
        List<Integer> collectedReagentIds = new ArrayList<>();
        for (int i = 0; i < collectedReagents; i++) {
            collectedReagentIds.add(in.u8());
        }
        int elapsed = in.u16();
        int totalTurns = in.u16();
        int damageToPlayer = in.i32();
        int damageToBoss = in.i32();
        List<int[]> usedItems = readWeaponArray(in); // totalUsedItems (statistics/damage aggregator), not consumed again
        String sessionKey = in.utf();
        int outcome = (int) (result - battleId); // EndBattle: result = RESULT_WINNER(1)/NOT_WINNER(-1)/DRAW(0) + battleId
        PlayerProfile p = profile();
        p.battlesPlayed++;
        p.lastLevelRewardWeapons.clear();
        List<StubPayloads.Award> awards = new ArrayList<>();
        if (outcome == 1) {
            boolean coop = CoopBosses.isCoopBoss(missionId);
            int coopProgress = coop ? p.curBossMissionId() : 0;
            p.battlesWon++;
            if (missionId < 0) {
                if (!p.completedLearning.contains(missionId)) {
                    p.completedLearning.add(missionId);
                }
            } else if (!p.completedMissions.contains(missionId)) {
                p.completedMissions.add(missionId);
            }
            if (coop) {
                CoopBosses.Reward reward = CoopBosses.rewardFor(missionId, coopProgress);
                boolean premium = CoopBosses.isNext(missionId, coopProgress);
                p.missionsEarned += reward.money();
                if (reward.realMoney() > 0) {
                    p.realMoney += reward.realMoney();
                }
                boolean levelUp = p.award(reward.money(), reward.exp());
                if (reward.money() > 0) {
                    awards.add(new StubPayloads.Award(StubPayloads.AWARD_MONEY, reward.money(), 0));
                }
                if (reward.realMoney() > 0) {
                    awards.add(new StubPayloads.Award(StubPayloads.AWARD_REAL_MONEY, reward.realMoney(), 0));
                }
                awards.add(new StubPayloads.Award(StubPayloads.AWARD_EXPERIENCE, reward.exp(), 0));
                for (int i = 0; i < reward.weaponIds().length; i++) {
                    int count = reward.weaponCounts()[i];
                    p.weapons.merge(reward.weaponIds()[i], count, Integer::sum);
                    awards.add(new StubPayloads.Award(5, count, reward.weaponIds()[i]));
                }
                for (int stuffId : reward.stuffIds()) {
                    if (!p.stuff.contains(stuffId)) {
                        p.stuff.add(stuffId);
                    }
                    awards.add(new StubPayloads.Award(8, 1, stuffId));
                }
                LOG.info("EndBattle: WIN coop boss missionId=" + missionId + " (" + reward.name() + ", "
                        + (premium ? "next/premium" : "base") + ", progress=" + coopProgress + "), reward money="
                        + reward.money() + ", realMoney=" + reward.realMoney() + ", exp=" + reward.exp()
                        + ", weapons=" + Arrays.toString(reward.weaponIds()) + "x"
                        + Arrays.toString(reward.weaponCounts()) + ", stuff=" + Arrays.toString(reward.stuffIds())
                        + ", levelUp=" + levelUp);
            } else {
                MissionReward reward = rewardFor(missionId);
                p.missionsEarned += reward.money();
                boolean levelUp = p.award(reward.money(), reward.exp());
                awards.add(new StubPayloads.Award(StubPayloads.AWARD_MONEY, reward.money(), 0));
                awards.add(new StubPayloads.Award(StubPayloads.AWARD_EXPERIENCE, reward.exp(), 0));
                LOG.info("EndBattle: WIN missionId=" + missionId + ", reward money=" + reward.money() + ", exp=" + reward.exp()
                        + ", levelUp=" + levelUp);
            }
        }
        if (!collectedReagentIds.isEmpty()) {
            // Reagents picked up from craft crates during the battle (EndBattle.collectedReagents, byte ids) go to the
            // profile inventory, so they can be spent by UpgradeWeapon/AssembleEquip after the fight.
            for (int reagentId : collectedReagentIds) {
                p.reagents.merge(reagentId, 1, Integer::sum);
            }
            LOG.info("EndBattle: collected reagents " + collectedReagentIds + " -> inventory "
                    + new TreeMap<>(p.reagents));
        }
        // Consumable weapons used in the battle (EndBattle.items = client gameMaster.§_-s1u§(): WeaponStructure {id,count}).
        // Only positive weaponRecordList counts are consumable; infinite (-1) and complex (-10-level) weapons stay intact.
        // The count never goes below zero: over-use clamps to 0 and removes the entry (client also deletes empty items).
        Map<Integer, Integer> consumedWeapons = new TreeMap<>();
        for (int[] used : items) {
            int id = used[0];
            int uses = used[1];
            if (uses <= 0) {
                continue;
            }
            Integer owned = p.weapons.get(id);
            if (owned == null || owned <= 0) {
                continue;
            }
            int left = Math.max(0, owned - uses);
            consumedWeapons.merge(id, owned - left, Integer::sum);
            if (left == 0) {
                p.weapons.remove(id);
            } else {
                p.weapons.put(id, left);
            }
        }
        if (!consumedWeapons.isEmpty()) {
            LOG.info("EndBattle: consumed weapons " + consumedWeapons + " -> weaponRecordList=" + p.weapons);
        }
        LOG.info("EndBattle: result=" + result + ", outcome=" + outcome + ", type=" + type + ", expBonus=" + expBonus
                + ", battleId=" + battleId + ", missionId=" + missionId + ", items=" + formatWeapons(items)
                + ", consumedWeapons=" + consumedWeapons + ", banType=" + banType
                + ", banNote=" + banNote + ", collectedReagents=" + collectedReagents + ", elapsed=" + elapsed
                + ", totalTurns=" + totalTurns + ", damageToPlayer=" + damageToPlayer + ", damageToBoss=" + damageToBoss
                + ", usedItems=" + formatWeapons(usedItems) + ", sessionKeyLen=" + sessionKey.length());
        store.save(p);
        LOG.info("EndBattle: profile now money=" + p.money + ", level=" + p.worm.level + ", exp=" + p.worm.experience
                + ", levelUpWeapons=" + p.lastLevelRewardWeapons
                + ", completedMissions=" + p.completedMissions + ", completedLearning=" + p.completedLearning);
        send(ctx, Command.END_BATTLE_RESULT,
                StubPayloads.endBattleResult((int) result, battleId, missionId, sessionKey, awards));
    }

    /** Client §_-V1W§.§_-W20§: rubies charged for one DowngradeWeapon; 80% of reagents are returned (§_-lm§ = 0.8). */
    private static final int DOWNGRADE_COST_RUBIES = 5;
    private static final double DOWNGRADE_REAGENT_REFUND = 0.8;

    /** GetReagentsForProfile (85): uint profileId -> ReagentsForProfile (10085), dense int vector indexed by reagent id. */
    private void handleGetReagents(ChannelHandlerContext ctx, byte[] payload) {
        long profileId = new ByteReader(payload).u32();
        PlayerProfile p = profile();
        LOG.info("GetReagentsForProfile: profileId=" + profileId + ", reagents=" + p.reagents);
        send(ctx, Command.REAGENTS_FOR_PROFILE, StubPayloads.reagentsForProfile(p));
    }

    /**
     * UpgradeWeapon (86): short recipeId -> signed UpgradeWeaponResult (10086) short recipeId, short result.
     * Needs the previous weapon, recipe not yet upgraded, required level; consumes the recipe reagents, missing ones
     * are bought for round-up(sum missing * price / 100) rubies (client §_-V1W§.§_-ja§; the client shows the same
     * price on the "Собрать за N" button); swaps the weapon and records the recipe id in profile.recipes. Missing
     * reagents without a ruby price (boss drops, price 0) cannot be bought and reject the craft. Saves the profile.
     */
    private void handleUpgradeWeapon(ChannelHandlerContext ctx, byte[] payload) {
        int recipeId = (short) new ByteReader(payload).u16();
        PlayerProfile p = profile();
        CraftCatalog.Recipe recipe = CraftCatalog.findRecipe(recipeId);
        int result = RESULT_ERROR;
        int missingRubies = 0;
        String reason;
        Map<Integer, Integer> reagentsBefore = new TreeMap<>(p.reagents);
        int realMoneyBefore = p.realMoney;
        Map<Integer, Integer> consumed = new TreeMap<>();
        Map<Integer, Integer> boughtMissing = new TreeMap<>();
        boolean saved = false;
        if (recipe == null) {
            reason = "unknown recipe";
        } else if (p.recipes.contains(recipeId)) {
            reason = "recipe is already upgraded";
        } else if (p.worm.level < recipe.requiredLevel()) {
            reason = "required level " + recipe.requiredLevel() + " > " + p.worm.level;
        } else if (p.weapons.getOrDefault(recipe.prevUpgradeId(), 0) == 0) {
            reason = "previous weapon " + recipe.prevUpgradeId() + " is not owned";
        } else {
            boolean unbuyable = false;
            for (int i = 0; i < recipe.reagentIds().length; i++) {
                int id = recipe.reagentIds()[i];
                int have = p.reagents.getOrDefault(id, 0);
                if (have < recipe.reagentAmounts()[i]) {
                    boughtMissing.put(id, recipe.reagentAmounts()[i] - have);
                    if (CraftCatalog.reagentPrice(id) <= 0) {
                        unbuyable = true;
                    }
                }
            }
            missingRubies = recipe.missingRubies(p.reagents);
            if (unbuyable) {
                reason = "missing reagent has no ruby price: " + boughtMissing;
            } else if (missingRubies > p.realMoney) {
                result = RESULT_NOT_ENOUGH_MONEY;
                reason = "not enough rubies for missing reagents: need " + missingRubies + ", have " + p.realMoney;
            } else {
                result = RESULT_SUCCESS;
                reason = "ok";
                p.realMoney -= missingRubies;
                for (int i = 0; i < recipe.reagentIds().length; i++) {
                    int id = recipe.reagentIds()[i];
                    int have = p.reagents.getOrDefault(id, 0);
                    int need = recipe.reagentAmounts()[i];
                    if (have > 0) {
                        consumed.put(id, Math.min(have, need));
                    }
                    int left = have - need;
                    if (left > 0) {
                        p.reagents.put(id, left);
                    } else {
                        p.reagents.remove(id); // present reagents are consumed, the missing part is covered by rubies
                    }
                }
                p.weapons.remove(recipe.prevUpgradeId());
                p.weapons.put(recipe.upgradeId(), -1); // upgraded weapons are infinite (CraftUtil.addUpgradedWeaponInBackpack)
                if (!p.recipes.contains(recipeId)) {
                    p.recipes.add(recipeId);
                }
                saved = store.save(p);
            }
        }
        LOG.info("UpgradeWeapon: recipeId=" + recipeId + ", result=" + result + " (" + reason + "), reagentsBefore="
                + reagentsBefore + ", consumed=" + consumed + ", boughtMissing=" + boughtMissing + ", rubiesSpent="
                + (result == RESULT_SUCCESS ? missingRubies : 0) + ", realMoney " + realMoneyBefore + "->" + p.realMoney
                + ", saved=" + saved + " -> weapons=" + p.weapons + ", recipes=" + p.recipes + ", reagents=" + p.reagents);
        send(ctx, Command.UPGRADE_WEAPON_RESULT, StubPayloads.craftResult(recipeId, result));
    }

    /**
     * DowngradeWeapon (88): short recipeId -> signed DowngradeWeaponResult (10088) short recipeId, short result.
     * Reverses an upgrade: costs 5 rubies, swaps the upgraded weapon back to the previous one, returns 80% of the
     * recipe reagents and drops the recipe from profile.recipes. Saves the profile.
     */
    private void handleDowngradeWeapon(ChannelHandlerContext ctx, byte[] payload) {
        int recipeId = (short) new ByteReader(payload).u16();
        PlayerProfile p = profile();
        CraftCatalog.Recipe recipe = CraftCatalog.findRecipe(recipeId);
        int result = RESULT_ERROR;
        String reason;
        int realMoneyBefore = p.realMoney;
        Map<Integer, Integer> reagentsBefore = new TreeMap<>(p.reagents);
        Map<Integer, Integer> returned = new TreeMap<>();
        boolean saved = false;
        if (recipe == null) {
            reason = "unknown recipe";
        } else if (!p.recipes.contains(recipeId)) {
            reason = "recipe is not upgraded";
        } else if (p.weapons.getOrDefault(recipe.upgradeId(), 0) == 0) {
            reason = "upgraded weapon " + recipe.upgradeId() + " is not owned";
        } else if (p.realMoney < DOWNGRADE_COST_RUBIES) {
            result = RESULT_NOT_ENOUGH_MONEY;
            reason = "downgrade costs " + DOWNGRADE_COST_RUBIES + " rubies, have " + p.realMoney;
        } else {
            result = RESULT_SUCCESS;
            reason = "ok";
            p.realMoney -= DOWNGRADE_COST_RUBIES;
            p.recipes.remove(Integer.valueOf(recipeId));
            p.weapons.remove(recipe.upgradeId());
            p.weapons.put(recipe.prevUpgradeId(), -1);
            for (int i = 0; i < recipe.reagentIds().length; i++) {
                int back = (int) (recipe.reagentAmounts()[i] * DOWNGRADE_REAGENT_REFUND); // client §_-O1r§.§_-A2D§
                if (back > 0) {
                    p.reagents.merge(recipe.reagentIds()[i], back, Integer::sum);
                    returned.put(recipe.reagentIds()[i], back);
                }
            }
            saved = store.save(p);
        }
        LOG.info("DowngradeWeapon: recipeId=" + recipeId + ", result=" + result + " (" + reason + "), rubiesSpent="
                + (result == RESULT_SUCCESS ? DOWNGRADE_COST_RUBIES : 0) + ", reagentsBefore=" + reagentsBefore
                + ", returnedReagents=" + returned + ", realMoney " + realMoneyBefore + "->" + p.realMoney + ", saved="
                + saved + " -> weapons=" + p.weapons + ", recipes=" + p.recipes + ", reagents=" + p.reagents);
        send(ctx, Command.DOWNGRADE_WEAPON_RESULT, StubPayloads.craftResult(recipeId, result));
    }

    /**
     * AssembleEquip (99): short familyId, short moneyType -> signed AssembleEquipResult (10099) short equipId,
     * short familyId, short result, UTF "" + signature. Crafted hats/artifacts (CraftCatalog craft-equip.tsv):
     * a new craft (craftCost) or a remake when any family item (familyId+1..+5) is already owned (remakeCost).
     * Equip ingredients (hats 1000..1999, artifacts 2000..2999) must be in profile.stuff; reagents come from
     * profile.reagents — missing reagents with a ruby price are allowed on the rubies path for
     * round(sum missing * price / 100) extra rubies (client EquipTopPanel.§_-AU§), the foozles path and reagents
     * without a ruby price (boss drops 5001..5008) need every requirement in stock. Produces familyId+1 (NORMAL
     * prefix), wears it and saves the profile.
     */
    private void handleAssembleEquip(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        int familyId = (short) in.u16();
        int moneyType = (short) in.u16();
        PlayerProfile p = profile();
        CraftCatalog.Equip equip = CraftCatalog.findEquip(familyId);
        int result = RESULT_ERROR;
        int equipId = 0;
        String reason;
        boolean remake = false;
        long missingValue = 0;
        long cost = 0;
        int moneyBefore = p.money;
        int realMoneyBefore = p.realMoney;
        Map<Integer, Integer> reagentsBefore = new TreeMap<>(p.reagents);
        List<Integer> stuffBefore = new ArrayList<>(p.stuff);
        boolean saved = false;
        if (equip == null) {
            reason = "unknown family";
        } else {
            for (int id : p.stuff) {
                if (equip.isFamilyItem(id)) {
                    remake = true;
                    break;
                }
            }
            List<CraftCatalog.Requirement> requirements = remake ? equip.remakeReagents() : equip.reagents();
            int price = remake ? equip.remakePrice() : equip.price();
            int realPrice = remake ? equip.remakeRealPrice() : equip.realPrice();
            boolean missingRequired = false;
            StringBuilder missing = new StringBuilder();
            for (CraftCatalog.Requirement req : requirements) {
                if (req.equipItem()) {
                    if (!p.stuff.contains(req.id())) {
                        missingRequired = true;
                        missing.append(" item:").append(req.id());
                    }
                } else {
                    int have = p.reagents.getOrDefault(req.id(), 0);
                    if (have < req.amount()) {
                        missing.append(" reagent:").append(req.id()).append('(').append(have).append('/')
                                .append(req.amount()).append(')');
                        int reagentPrice = CraftCatalog.reagentPrice(req.id());
                        if (moneyType == 0 && reagentPrice > 0) {
                            missingValue += (long) (req.amount() - have) * reagentPrice;
                        } else {
                            // Foozles path, or a reagent without ruby price (boss drops 5001..5008): must be in stock.
                            missingRequired = true;
                        }
                    }
                }
            }
            // Client EquipTopPanel.§_-AU§: uint(Math.round(missingValue / 100)) extra rubies on the rubies path.
            cost = moneyType == 0 ? realPrice + Math.round(missingValue / 100.0) : price;
            if (moneyType != 0 && moneyType != 1) {
                reason = "unsupported moneyType " + moneyType;
            } else if (price <= 0) {
                reason = "family is not craftable";
            } else if (missingRequired) {
                reason = "missing requirements:" + missing;
            } else if (moneyType == 1 && p.money < cost) {
                result = RESULT_NOT_ENOUGH_MONEY;
                reason = "need " + cost + " foozles, have " + p.money;
            } else if (moneyType == 0 && p.realMoney < cost) {
                result = RESULT_NOT_ENOUGH_MONEY;
                reason = "need " + cost + " rubies, have " + p.realMoney;
            } else {
                result = RESULT_SUCCESS;
                reason = "ok" + (remake ? " (remake)" : "") + ", cost=" + cost
                        + (moneyType == 0 ? " rubies, missingValue=" + missingValue : " foozles");
                if (moneyType == 1) {
                    p.money -= (int) cost;
                } else {
                    p.realMoney -= (int) cost;
                }
                for (CraftCatalog.Requirement req : requirements) {
                    if (req.equipItem()) {
                        p.stuff.remove(Integer.valueOf(req.id()));
                        if (p.worm.hatId == req.id()) {
                            p.worm.hatId = 0;
                        }
                        if (p.worm.artifactId == req.id()) {
                            p.worm.artifactId = 0;
                        }
                    } else {
                        int left = p.reagents.getOrDefault(req.id(), 0) - req.amount();
                        if (left > 0) {
                            p.reagents.put(req.id(), left);
                        } else {
                            p.reagents.remove(req.id());
                        }
                    }
                }
                p.stuff.removeIf(equip::isFamilyItem);
                equipId = equip.equipId();
                p.stuff.add(equipId);
                if (equip.kind() == CraftCatalog.Kind.HAT) {
                    p.worm.hatId = equipId;
                } else {
                    p.worm.artifactId = equipId;
                }
                saved = store.save(p);
            }
        }
        LOG.info("AssembleEquip: familyId=" + familyId + ", moneyType=" + moneyType + ", remake=" + remake
                + ", result=" + result + " (" + reason + "), missingValue=" + missingValue + ", cost=" + cost
                + ", saved=" + saved + " -> equipId=" + equipId + ", stuff " + stuffBefore + "->" + p.stuff
                + ", reagents " + reagentsBefore + "->" + p.reagents + ", money " + moneyBefore + "->" + p.money
                + ", realMoney " + realMoneyBefore + "->" + p.realMoney);
        send(ctx, Command.ASSEMBLE_EQUIP_RESULT, StubPayloads.assembleEquipResult(equipId, familyId, result));
    }

    /**
     * EndTurn (120, signed): end of a battle turn reported by the client (boss/simple battles; the battle itself
     * still runs on the client). Layout: short missionId, uint battleId, short random token, short turnLength,
     * TurnStructure (starts with short turnNum), ... -> unsigned EndTurnResponse (10120): short result=0,
     * uint battleId, short turnNum, short lastTurnNum (highest turn accepted for this battle).
     */
    private void handleEndTurn(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        int missionId = (short) in.u16();
        long battleId = in.u32();
        int token = (short) in.u16(); // §_-Cg§ random token, ignored by the client deserializer as well
        int turnLength = in.u16();    // writeShort(_loc8_.length): byte length of the serialized TurnStructure
        int turnNum = (short) in.u16(); // TurnStructure.turnNum (first field of TurnStructureBinarySerializer)
        int lastTurnNum = LAST_TURN_BY_BATTLE.merge(battleId, turnNum, Math::max);
        LOG.info("EndTurn: missionId=" + missionId + ", battleId=" + battleId + ", token=" + token + ", turnLength="
                + turnLength + ", turnNum=" + turnNum + ", lastTurnNum=" + lastTurnNum + ", payload=" + payload.length
                + " bytes");
        send(ctx, Command.END_TURN_RESPONSE, StubPayloads.endTurnResponse(0, battleId, turnNum, lastTurnNum));
    }

    /** WeaponStructure array (writeStructureArray): short count, then per element short marker + int id + int count. */
    private static List<int[]> readWeaponArray(ByteReader in) {
        int count = in.u16();
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            in.u16(); // structure marker (client writes short 1)
            out.add(new int[]{in.i32(), in.i32()}); // WeaponStructure: int id, int count
        }
        return out;
    }

    /** IncreaseAchievements (3003, signed): UTF sessionId, 3 int arrays, uint timeScale -> signed IncreaseAchievementResult (13004). */
    private void handleIncreaseAchievements(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        String sessionId = in.utf();
        int[] achievementsIndex = readIntArray(in);
        int[] achievementsRise = readIntArray(in);
        int[] boolAchievements = readIntArray(in);
        long timeScale = in.u32();
        LOG.info("IncreaseAchievements: sessionIdLen=" + sessionId.length() + ", achievementsIndex="
                + Arrays.toString(achievementsIndex) + ", achievementsRise=" + Arrays.toString(achievementsRise)
                + ", boolAchievements=" + Arrays.toString(boolAchievements) + ", timeScale=" + timeScale);
        PlayerProfile p = profile();
        int[] values = new int[achievementsIndex.length];
        for (int i = 0; i < achievementsIndex.length; i++) {
            int rise = i < achievementsRise.length ? achievementsRise[i] : 0;
            p.achievements.merge(achievementsIndex[i], rise, Integer::sum);
            values[i] = p.achievements.get(achievementsIndex[i]);
        }
        for (int index : boolAchievements) {
            if (!p.boolAchievements.contains(index)) {
                p.boolAchievements.add(index);
            }
        }
        p.timeSequence = (int) Math.max(p.timeSequence, timeScale);
        store.save(p);
        LOG.info("IncreaseAchievements: stored=" + p.achievements + ", timeSequence=" + p.timeSequence);
        send(ctx, Command.INCREASE_ACHIEVEMENT_RESULT, StubPayloads.increaseAchievementResult(
                achievementsIndex, values, boolAchievements, timeScale, p.investedAwardPoints));
    }

    private static int[] readIntArray(ByteReader in) {
        int[] values = new int[in.u16()];
        for (int i = 0; i < values.length; i++) {
            values[i] = in.i32();
        }
        return values;
    }

    /**
     * BuyShopItems (3): short count + length-prefixed {uint id, int count, int moneyType}[] -> signed ShopResult (10003).
     * moneyType 0 = REAL_MONEY (rubies), 1 = MONEY (foozles). Known items (ShopCatalog) are charged and granted:
     * weapons go to weaponRecordList, hats/artifacts to stuff (+ worm.hatId/artifactId, worn immediately),
     * rented hats/artifacts also to temporalStuff with an expireDate. The profile is saved.
     */
    private void handleBuyShopItems(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        int count = in.u16();
        List<long[]> items = new ArrayList<>(); // {id, count, moneyType}
        for (int i = 0; i < count; i++) {
            in.u16(); // ShopItemStructure length prefix (ignored, fields follow)
            items.add(new long[]{in.u32(), in.i32(), in.i32()});
        }
        LOG.info("BuyShopItems: items=" + count + " " + formatShopItems(items));
        PlayerProfile p = profile();
        long totalMoney = 0;
        long totalRealMoney = 0;
        for (long[] item : items) {
            ShopCatalog.Item catalogItem = ShopCatalog.find(item[0]);
            if (catalogItem == null) {
                LOG.warning("BuyShopItems: item id=" + item[0]
                        + " is not in ShopCatalog (price/kind unknown) - saved as purchase history only");
                continue;
            }
            int unitPrice = catalogItem.priceFor((int) item[2]);
            if (unitPrice <= 0) {
                LOG.warning("BuyShopItems: item id=" + item[0] + " (" + catalogItem.kind() + ", " + catalogItem.name()
                        + ") is not sold for moneyType=" + item[2] + " - saved as purchase history only");
                continue;
            }
            long cost = (long) unitPrice * Math.max(1, item[1]);
            if (item[2] == 0) {
                totalRealMoney += cost;
            } else {
                totalMoney += cost;
            }
        }
        int result = RESULT_SUCCESS;
        if (totalMoney > p.money || totalRealMoney > p.realMoney) {
            result = RESULT_NOT_ENOUGH_MONEY;
            LOG.warning("BuyShopItems: not enough money (need " + totalMoney + " money, " + totalRealMoney
                    + " realMoney; have " + p.money + ", " + p.realMoney + ")");
        }
        List<int[]> addedWeapons = new ArrayList<>();
        List<Integer> addedStuff = new ArrayList<>();
        List<Integer> addedTemporal = new ArrayList<>();
        if (result == RESULT_SUCCESS) {
            p.money -= (int) totalMoney;
            p.realMoney -= (int) totalRealMoney;
            long now = System.currentTimeMillis() / 1000L;
            for (long[] item : items) {
                Map<String, Object> record = new LinkedHashMap<>();
                record.put("id", item[0]);
                record.put("count", item[1]);
                record.put("moneyType", item[2]);
                p.purchases.add(record);
                ShopCatalog.Item catalogItem = ShopCatalog.find(item[0]);
                if (catalogItem == null || catalogItem.priceFor((int) item[2]) <= 0) {
                    continue;
                }
                int id = (int) item[0];
                int itemCount = (int) item[1];
                switch (catalogItem.kind()) {
                    case WEAPON -> {
                        int delta;
                        int stored;
                        if (catalogItem.complex()) {
                            // Complex weapon: the request count is the number of levels bought (positive delta);
                            // the profile keeps the client's wire encoding count = -10 - level so a relogin
                            // restores the upgrade level (level 1 -> -11, level 2 -> -12, ...).
                            delta = Math.max(1, itemCount);
                            int maxLevel = Math.max(1, catalogItem.maxLevel());
                            int oldLevel = p.weapons.containsKey(id)
                                    ? PlayerProfile.decodeWeaponLevel(p.weapons.get(id), maxLevel) : 0;
                            int newLevel = Math.min(maxLevel, oldLevel + delta);
                            stored = PlayerProfile.encodeWeaponLevel(newLevel);
                            LOG.info("BuyShopItems: complex weapon id=" + id + " level " + oldLevel + " + " + delta
                                    + " -> " + newLevel + "/" + maxLevel + ", stored count=" + stored);
                        } else if (catalogItem.infinite()) {
                            delta = -1; // infinite weapon: count -1 is what the client sends and stores
                            stored = -1;
                        } else {
                            // Consumable weapon: positive count accumulates; invalid counts are clamped to 1 use
                            // (the cart cost above also uses Math.max(1, count)). A legacy infinite -1 stays infinite.
                            int add = Math.max(1, itemCount);
                            int old = p.weapons.getOrDefault(id, 0);
                            delta = add;
                            stored = old == -1 ? -1 : Math.max(0, old) + add;
                            LOG.info("BuyShopItems: consumable weapon id=" + id + " count " + old + " + " + add
                                    + " -> " + stored);
                        }
                        p.weapons.put(id, stored);
                        addedWeapons.add(new int[]{id, delta});
                    }
                    case HAT, ARTIFACT -> {
                        if (!p.stuff.contains(id)) {
                            p.stuff.add(id);
                        }
                        if (catalogItem.temporal()) {
                            int expireDate = (int) (now + catalogItem.temporalMinutes() * 60L);
                            p.temporalItems.removeIf(t -> t.stuffId == id);
                            p.temporalItems.add(new PlayerProfile.TemporalItem(id, expireDate));
                            addedTemporal.add(id);
                        }
                        if (catalogItem.kind() == ShopCatalog.Kind.HAT) {
                            p.worm.hatId = id; // the client wears a bought hat/artifact immediately
                        } else {
                            p.worm.artifactId = id;
                        }
                        addedStuff.add(id);
                    }
                }
            }
        }
        store.save(p);
        LOG.info("BuyShopItems: result=" + result + ", charged money=" + (result == RESULT_SUCCESS ? totalMoney : 0)
                + ", realMoney=" + (result == RESULT_SUCCESS ? totalRealMoney : 0)
                + ", addedWeapons=" + formatWeapons(addedWeapons) + ", addedStuff=" + addedStuff
                + ", addedTemporal=" + addedTemporal + " -> money=" + p.money + ", realMoney=" + p.realMoney
                + ", weaponRecordList=" + p.weapons + ", stuff=" + p.stuff + ", hatId=" + p.worm.hatId
                + ", artifactId=" + p.worm.artifactId + ", temporalItems=" + p.temporalItems.size());
        send(ctx, Command.SHOP_RESULT, StubPayloads.shopResult(result, addedWeapons, addedStuff, addedTemporal));
    }

    /**
     * BuyRace (36): short raceId, short moneyType -> signed BuyRaceResult (10028). Charges the race price from the
     * client char config (races 2/3/4/6/7), sets worm.raceId and saves the profile.
     */
    private void handleBuyRace(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        int raceId = (short) in.u16();
        int moneyType = (short) in.u16();
        PlayerProfile p = profile();
        ShopCatalog.Race race = ShopCatalog.findRace(raceId);
        int price = race == null ? 0 : race.priceFor(moneyType);
        int result;
        if (race == null || price <= 0) {
            result = RESULT_ERROR;
        } else if ((moneyType == 0 ? p.realMoney : p.money) < price) {
            result = RESULT_NOT_ENOUGH_MONEY;
        } else {
            result = RESULT_SUCCESS;
            if (moneyType == 0) {
                p.realMoney -= price;
            } else {
                p.money -= price;
            }
            p.worm.raceId = raceId;
            store.save(p);
        }
        LOG.info("BuyRace: raceId=" + raceId + ", moneyType=" + moneyType + ", price=" + price + ", result=" + result
                + " -> raceId=" + p.worm.raceId + ", money=" + p.money + ", realMoney=" + p.realMoney);
        send(ctx, Command.BUY_RACE_RESULT, StubPayloads.buyRaceResult(result, "", raceId, result == RESULT_SUCCESS ? 1 : 0));
    }

    /**
     * DistributePoints (14): int armor, int attack (deltas from DistributePointsBinarySerializer) -> DistributePointsResult
     * (10015, short result: 0 SUCCESS, 1 ERROR, 2 NOT_ENOUGH_POINTS). Spends profile.statPoints into worm.armor /
     * worm.attack (each is a byte in WormStructure, so the sum must stay <= 127) and saves the profile.
     */
    private void handleDistributePoints(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        int armor = in.i32();  // serializeCommand: writeInt(armor)
        int attack = in.i32(); // serializeCommand: writeInt(attack)
        PlayerProfile p = profile();
        int result;
        if (armor < 0 || attack < 0 || p.worm.armor + armor > 127 || p.worm.attack + attack > 127) {
            result = RESULT_ERROR;
        } else if ((long) armor + attack > p.statPoints) {
            result = 2; // DistributePointsResult.NOT_ENOUGH_POINTS
        } else {
            result = RESULT_SUCCESS;
            p.worm.armor += armor;
            p.worm.attack += attack;
            p.statPoints -= armor + attack;
            store.save(p);
        }
        LOG.info("DistributePoints: armor=" + armor + ", attack=" + attack + ", result=" + result
                + " -> armor=" + p.worm.armor + ", attack=" + p.worm.attack + ", statPoints=" + p.statPoints);
        send(ctx, Command.DISTRIBUTE_POINTS_RESULT, StubPayloads.distributePointsResult(result));
    }

    /**
     * SelectStuff (25): length-prefixed {int profileId, short hatId, short artifactId}[] -> signed SelectStuffResult
     * (10022). Only the own profile is stored: a hat/artifact id is accepted when it is 0 or owned by the profile;
     * other profile ids (team mercs/clanmates) are answered with ERROR (1) per field in offline mode.
     */
    private void handleSelectStuff(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        int count = in.u16();
        List<long[]> requests = new ArrayList<>(); // {profileId, hatId, artifactId}
        for (int i = 0; i < count; i++) {
            in.u16(); // SelectStuffStructure length prefix (12)
            requests.add(new long[]{in.i32(), (short) in.u16(), (short) in.u16()});
        }
        PlayerProfile p = profile();
        List<StubPayloads.SelectResult> results = new ArrayList<>();
        boolean changed = false;
        for (long[] req : requests) {
            int profileId = (int) req[0];
            int hatId = (int) req[1];
            int artifactId = (int) req[2];
            int resultHat = RESULT_ERROR;
            int resultArtifact = RESULT_ERROR;
            if (profileId == p.id) {
                if (hatId == 0 || owns(p, hatId, ShopCatalog.Kind.HAT)) {
                    resultHat = RESULT_SUCCESS;
                    if (p.worm.hatId != hatId) {
                        p.worm.hatId = hatId;
                        changed = true;
                    }
                }
                if (artifactId == 0 || owns(p, artifactId, ShopCatalog.Kind.ARTIFACT)) {
                    resultArtifact = RESULT_SUCCESS;
                    if (p.worm.artifactId != artifactId) {
                        p.worm.artifactId = artifactId;
                        changed = true;
                    }
                }
            }
            results.add(new StubPayloads.SelectResult(profileId, resultHat, hatId, resultArtifact, artifactId));
        }
        if (changed) {
            store.save(p);
        }
        StringBuilder outcomes = new StringBuilder();
        for (StubPayloads.SelectResult r : results) {
            if (outcomes.length() > 0) {
                outcomes.append(", ");
            }
            outcomes.append("{profileId=").append(r.profileId()).append(", resultHat=").append(r.resultHat())
                    .append(", hatId=").append(r.hatId()).append(", resultArtifact=").append(r.resultArtifact())
                    .append(", artifactId=").append(r.artifactId()).append('}');
        }
        LOG.info("SelectStuff: requests=" + formatSelectStuff(requests) + " -> " + outcomes + " -> hatId="
                + p.worm.hatId + ", artifactId=" + p.worm.artifactId + ", saved=" + changed);
        send(ctx, Command.SELECT_STUFF_RESULT, StubPayloads.selectStuffResult(results));
    }

    /**
     * True when id is a hat (1000..1999) or artifact (2000..2999) owned by the profile (in stuff) or currently worn.
     * The profile inventory is authoritative: crafted hats (1500+, not in ShopCatalog) and bonus items are valid too.
     */
    private static boolean owns(PlayerProfile p, int id, ShopCatalog.Kind kind) {
        boolean hat = kind == ShopCatalog.Kind.HAT;
        if (hat ? (id < 1000 || id > 1999) : (id < 2000 || id > 2999)) {
            return false;
        }
        return p.stuff.contains(id) || (hat ? p.worm.hatId : p.worm.artifactId) == id;
    }

    private static String formatShopItems(List<long[]> items) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            long[] item = items.get(i);
            if (i > 0) {
                sb.append(", ");
            }
            sb.append("{id=").append(item[0]).append(", count=").append(item[1])
                    .append(", moneyType=").append(item[2]).append('}');
        }
        return sb.append(']').toString();
    }

    private static String formatWeapons(List<int[]> weapons) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < weapons.size(); i++) {
            int[] w = weapons.get(i);
            if (i > 0) {
                sb.append(", ");
            }
            sb.append("{id=").append(w[0]).append(", count=").append(w[1]).append('}');
        }
        return sb.append(']').toString();
    }

    private static String formatSelectStuff(List<long[]> requests) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < requests.size(); i++) {
            long[] r = requests.get(i);
            if (i > 0) {
                sb.append(", ");
            }
            sb.append("{profileId=").append(r[0]).append(", hatId=").append(r[1])
                    .append(", artifactId=").append(r[2]).append('}');
        }
        return sb.append(']').toString();
    }

    /** PostToChat (302): short action, UTF profileName, UTF message -> ChatMessageEvent (10302) echo, unsigned. */
    private void handlePostToChat(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        int action = in.u16();
        String profileName = in.utf();
        String message = in.utf();
        LOG.info("PostToChat: action=" + action + ", profileName=" + profileName + ", message=" + message);
        String name = profileName.isEmpty() ? "Player" : profileName;
        send(ctx, Command.CHAT_MESSAGE_EVENT, StubPayloads.chatMessageEvent(DEFAULT_PROFILE_ID, action, name, message));
    }

    // ===================== Clans (all clan requests/responses are unsigned) =====================

    /** Clan season length used for TopClansResponse/LoginClanEnterAccount dates (30 days). */
    private static final long CLAN_SEASON_SECONDS = 30L * 86_400L;
    private static final int CLAN_NAME_MIN_LEN = 2;
    private static final int CLAN_NAME_MAX_LEN = 24;
    private static final int CLAN_DESCRIPTION_MAX_LEN = 200;
    private static final int CLAN_CHAT_MAX_LEN = 200;
    private static final int CLAN_NEWS_MAX_LEN = 500;
    private static final int CLAN_MAX_MEMBERS = 50;
    private static final int CLAN_LEVEL_MAX = 10;

    private static int nowSeconds() {
        return (int) (System.currentTimeMillis() / 1000L);
    }

    private static int seasonStart() {
        long now = System.currentTimeMillis() / 1000L;
        return (int) (now - now % CLAN_SEASON_SECONDS);
    }

    private static int seasonFinish() {
        return seasonStart() + (int) CLAN_SEASON_SECONDS;
    }

    private static int seasonId() {
        java.time.LocalDate now = java.time.LocalDate.now();
        return (now.getYear() - 2020) * 12 + now.getMonthValue(); // e.g. December 2026 -> season 83
    }

    /**
     * GetFriendsForBoss (93): short n + short[n] bossIds -> GetFriendsForBossResult (1093), unsigned. Offline/LAN
     * "friends" are the other local saves in players/*.json: every other profile is returned as a
     * SimpleProfileStructure with state 0 (STATE_SUCCESS), so a co-op boss (101..106) can be started with it.
     */
    private void handleGetFriendsForBoss(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        int count = in.u16();
        List<Integer> bossIds = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            bossIds.add((int) (short) in.u16());
        }
        PlayerProfile p = profile();
        List<byte[]> profiles = new ArrayList<>();
        List<Integer> friendIds = new ArrayList<>();
        for (long id : store.ids()) {
            if (id == p.id) {
                continue;
            }
            PlayerProfile friend = store.load(id);
            profiles.add(StubPayloads.simpleProfile(friend, clanOf(friend)));
            friendIds.add((int) id);
        }
        int[] states = new int[profiles.size()]; // 0 = STATE_SUCCESS for every local friend
        LOG.info("GetFriendsForBoss: bossIds=" + bossIds + ", profile=" + p.id + " -> friends=" + friendIds
                + ", states=" + Arrays.toString(states));
        send(ctx, Command.GET_FRIENDS_FOR_BOSS_RESULT, StubPayloads.getFriendsForBossResult(profiles, states));
    }

    /**
     * GetProfiles (5, signed): UTF sessionKey, short n + UTF[n] profile ids -> ProfilesResult (10005), unsigned:
     * UserProfileStructure[] built from the local saves players/&lt;id&gt;.json (ids are numeric profile ids or
     * "12#id" social ids). Unknown ids are skipped.
     */
    private void handleGetProfiles(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        String sessionKey = in.utf();
        int count = in.u16();
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ids.add(in.utf());
        }
        List<byte[]> structures = new ArrayList<>();
        for (String raw : ids) {
            long id = profileIdFromString(raw);
            if (id <= 0 || !store.exists(id)) {
                continue;
            }
            PlayerProfile other = store.load(id);
            structures.add(StubPayloads.userProfileStructure(other, clanOf(other)));
        }
        LOG.info("GetProfiles: sessionKeyLen=" + sessionKey.length() + ", ids=" + ids + " -> found=" + structures.size());
        send(ctx, Command.PROFILES_RESULT, StubPayloads.profilesResult(structures));
    }

    /** Parses a profile id from "10002" or "12#10002" (social id string); returns -1 when there are no digits. */
    private static long profileIdFromString(String raw) {
        String digits = raw == null ? "" : raw.replaceAll("^.*#", "");
        try {
            return Long.parseLong(digits.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Clan of the profile (clans/&lt;clanId&gt;.json) or null when the profile is not in a clan. */
    private Clan clanOf(PlayerProfile p) {
        if (p == null || p.clanId <= 0) {
            return null;
        }
        Clan clan = clans.load(p.clanId);
        return clan == null || clan.member((int) p.id) == null ? null : clan;
    }

    private static String clamp(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static Clan.ChatMessage clanChat(int actionCode, Clan.Member publisher, Clan.Member target, String params) {
        Clan.ChatMessage m = new Clan.ChatMessage();
        m.actionCode = actionCode;
        m.logDate = nowSeconds();
        m.publisherProfileId = publisher == null ? 0 : publisher.profileId;
        m.publisherName = publisher == null ? "" : clamp(publisher.name, 40);
        m.memberProfileId = target == null ? 0 : target.profileId;
        m.memberName = target == null ? "" : clamp(target.name, 40);
        m.params = params == null ? "" : params;
        return m;
    }

    /** Appends a clan event (actionCode = the request id, like the client's §_-W2k§ formats) to chat + audit. */
    private static void addClanEvent(Clan clan, int actionCode, Clan.Member publisher, Clan.Member target, String params) {
        Clan.ChatMessage m = clanChat(actionCode, publisher, target, params);
        clan.addChat(m);
        clan.addAudit(actionCode, m.publisherProfileId, m.memberProfileId, parseIntSafe(m.params), m.logDate);
    }

    /** Sends IncomingClanMessage (7209) to every online session whose profile is in the clan. */
    private void broadcastClanChat(int clanId, Clan.ChatMessage message) {
        if (message == null) {
            return;
        }
        byte[] payload = ClanPayloads.incomingClanMessage(message);
        for (SessionHandler session : SESSIONS) {
            ChannelHandlerContext target = session.ctx;
            PlayerProfile online = session.profile;
            if (target != null && online != null && online.clanId == clanId) {
                session.send(target, Command.CLAN_CHAT_MESSAGE_EVENT, payload);
            }
        }
    }

    private static List<Clan> sortedClans(List<Clan> all, boolean bySeason) {
        List<Clan> sorted = new ArrayList<>(all);
        sorted.sort((a, b) -> {
            int first = Integer.compare(bySeason ? b.seasonRating : b.rating, bySeason ? a.seasonRating : a.rating);
            if (first != 0) {
                return first;
            }
            int second = Integer.compare(b.rating, a.rating);
            return second != 0 ? second : Integer.compare(a.id, b.id);
        });
        return sorted;
    }

    /**
     * TopClans (7117): bool season -> TopClansResponse (17117), unsigned. Lists local clans (clans/*.json) with
     * oldPlaces = each clan's stored topPlace, own clan rating/place and season dates (30-day seasons).
     */
    private void handleClanTop(ChannelHandlerContext ctx, byte[] payload) {
        boolean season = new ByteReader(payload).u8() != 0;
        PlayerProfile p = profile();
        Clan own = clanOf(p);
        List<Clan> sorted = sortedClans(clans.all(), season);
        List<Clan> top = new ArrayList<>(sorted.subList(0, Math.min(50, sorted.size())));
        List<Integer> oldPlaces = new ArrayList<>();
        for (Clan clan : top) {
            oldPlaces.add(clan.topPlace);
        }
        int position = 0;
        for (int i = 0; i < sorted.size(); i++) {
            if (own != null && sorted.get(i).id == own.id) {
                position = i + 1;
                break;
            }
        }
        int rating = own != null ? (season ? own.seasonRating : own.rating) : p.rating;
        int oldPlace = own != null ? own.topPlace : 0;
        LOG.info("TopClans: season=" + season + ", clans=" + sorted.size() + ", ownClan="
                + (own == null ? "none" : own.id + " (" + own.name + ")") + ", position=" + position + ", rating="
                + rating + ", oldPlace=" + oldPlace + ", top=" + ClanPayloads.ids(top));
        send(ctx, Command.CLAN_TOP_RESULT, ClanPayloads.topClansResponse(ClanPayloads.OK, top, oldPlaces, rating,
                oldPlace, position, seasonStart(), seasonFinish(), seasonId()));
    }

    /** ListClans (7113): UTF searchPhrase, short[] reviewStates, int offset, int limit -> ListClansResponse (17113). */
    private void handleClanList(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        String search = in.utf();
        int stateCount = in.u16();
        List<Integer> states = new ArrayList<>();
        for (int i = 0; i < stateCount; i++) {
            states.add(in.u16());
        }
        int offset = Math.max(0, in.i32());
        int limit = in.i32();
        if (limit <= 0) {
            limit = 20;
        }
        limit = Math.min(limit, 50);
        List<Clan> matched = new ArrayList<>();
        for (Clan clan : clans.all()) {
            if (!search.isBlank() && !clan.name.toLowerCase(java.util.Locale.ROOT)
                    .contains(search.toLowerCase(java.util.Locale.ROOT))) {
                continue;
            }
            if (!states.isEmpty() && !states.contains(clan.reviewState)) {
                continue;
            }
            matched.add(clan);
        }
        int from = Math.min(offset, matched.size());
        List<Clan> page = new ArrayList<>(matched.subList(from, Math.min(from + limit, matched.size())));
        LOG.info("ListClans: search=\"" + search + "\", reviewStates=" + states + ", offset=" + offset + ", limit="
                + limit + ", total=" + clans.ids().size() + ", matched=" + matched.size() + ", page="
                + ClanPayloads.ids(page));
        send(ctx, Command.CLAN_LIST_RESULT, ClanPayloads.listClansResponse(ClanPayloads.OK, page));
    }

    /** GetJoinClansMainRequest (98): empty body -> GetJoinClansMainResponse (1098) with the clans to join. */
    private void handleGetJoinClansMain(ChannelHandlerContext ctx, byte[] payload) {
        List<Clan> all = sortedClans(clans.all(), false);
        LOG.info("GetJoinClansMain: empty body, clans=" + ClanPayloads.ids(all));
        send(ctx, Command.GET_JOIN_CLANS_MAIN_RESULT, ClanPayloads.getJoinClansMainResponse(all));
    }

    /** ClanSummary (7112): int clanId, int scope -> ClanSummaryResponse (17112) with the ClanTO (members included). */
    private void handleClanSummary(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        int clanId = in.i32();
        int scope = in.i32();
        Clan clan = clans.load(clanId);
        int result = clan == null ? ClanPayloads.ERR_NOT_FOUND : ClanPayloads.OK;
        LOG.info("ClanSummary: clanId=" + clanId + ", scope=" + scope + ", result=" + result + " ("
                + (clan == null ? "not found" : "members=" + clan.members.size() + ", treasury=" + clan.treasury) + ")");
        send(ctx, Command.CLAN_SUMMARY_RESULT, ClanPayloads.clanSummaryResponse(result, clan));
    }

    /** Marks the profile's member record as online and refreshes name/rating from the profile. */
    private static Clan.Member touchMember(Clan clan, PlayerProfile p) {
        Clan.Member m = clan.member((int) p.id);
        if (m != null) {
            m.online = true;
            m.lastLoginTime = nowSeconds();
            m.name = p.worm.name == null || p.worm.name.isBlank() ? m.name : p.worm.name;
            m.rating = p.rating;
            m.weeklyRating = p.rating;
            // Client treasury view (§_-Hk§.ClanTreasuryView) derives medals from member.seasonRating - cashedMedals*1000,
            // so the member's season rating mirrors the profile rating (1000 rating = 1 medal).
            m.seasonRating = p.rating;
        }
        return m;
    }

    /**
     * LoginClan (7001): empty body (LoginClanRequestBinarySerializer overrides the body writer with an empty array)
     * -> LoginClanEnterAccount (17001) with ClanTO + chat + newsBoard + season dates, or LoginClanErrorResponse
     * (17003) ERR_NOT_IN_CLAN (202). Marks the member online and updates the clan save.
     */
    private void handleClanLogin(ChannelHandlerContext ctx, byte[] payload) {
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        LOG.info("LoginClan: payload=" + payload.length + " bytes -> profile=" + p.id + ", clanId="
                + (clan == null ? 0 : clan.id));
        if (clan == null) {
            send(ctx, Command.CLAN_LOGIN_ERROR, ClanPayloads.loginClanError(ClanPayloads.ERR_NOT_IN_CLAN));
            return;
        }
        Clan.Member member = touchMember(clan, p);
        clans.save(clan);
        LOG.info("LoginClan: enter clan id=" + clan.id + " (" + clan.name + "), rank=" + member.rank + ", members="
                + clan.members.size() + ", chat=" + clan.chat.size() + ", news=" + clan.news.size() + ", treasury="
                + clan.treasury + ", medalPrice=" + clan.medalPrice);
        send(ctx, Command.CLAN_LOGIN_RESULT, ClanPayloads.loginClanEnterAccount(ClanPayloads.OK, clan, seasonStart(),
                seasonFinish()));
    }

    /** LoginCreateClan (7002): UTF clanName, short byteLen + uint[] emblem, UTF clanDescription (no LoginClanBase). */
    private void handleClanCreate(ChannelHandlerContext ctx, byte[] payload) {
        Clan.ChatMessage pendingEvent = null;
        ByteReader in = new ByteReader(payload);
        String name = in.utf().trim();
        int emblemBytes = in.u16();
        int emblemStart = in.remaining();
        List<Integer> emblem = new ArrayList<>();
        int emblemCount = in.u16();
        for (int i = 0; i < emblemCount && in.remaining() >= 4; i++) {
            emblem.add((int) in.u32());
        }
        int padding = emblemBytes - (emblemStart - in.remaining());
        if (padding > 0) {
            in.skip(padding); // trailing bytes of the emblem block, if any
        }
        String description = clamp(in.utf(), CLAN_DESCRIPTION_MAX_LEN);
        PlayerProfile p = profile();
        int result;
        String reason;
        Clan clan = null;
        if (clanOf(p) != null) {
            result = ClanPayloads.ERR_ALREADY_IN_CLAN;
            reason = "profile is already in a clan";
        } else if (name.length() < CLAN_NAME_MIN_LEN || name.length() > CLAN_NAME_MAX_LEN) {
            result = ClanPayloads.ERR_INVALID_CLAN_NAME;
            reason = "clan name length " + name.length() + " out of " + CLAN_NAME_MIN_LEN + ".." + CLAN_NAME_MAX_LEN;
        } else if (clanNameExists(name)) {
            result = ClanPayloads.ERR_CLAN_NAME_EXISTS;
            reason = "clan name already exists";
        } else {
            result = ClanPayloads.OK;
            reason = "created";
            clan = new Clan(clans.nextId());
            clan.name = name;
            clan.emblem.addAll(emblem);
            clan.description = description;
            clan.createDate = nowSeconds();
            clan.joinRating = 0;
            Clan.Member leader = new Clan.Member((int) p.id, memberName(p), Clan.RANK_LEADER);
            leader.joinDate = nowSeconds();
            leader.rating = p.rating;
            leader.seasonRating = p.rating;
            leader.weeklyRating = p.rating;
            leader.lastLoginTime = nowSeconds();
            leader.online = true;
            clan.members.add(leader);
            clans.save(clan);
            p.clanId = clan.id;
            store.save(p);
            Clan.ChatMessage join = clanChat(Command.CLAN_LOGIN_CREATE, leader, null, name);
            clan.addChat(join);
            clan.addAudit(Command.CLAN_LOGIN_CREATE, leader.profileId, 0, 0, join.logDate);
            clans.save(clan);
        }
        LOG.info("LoginCreateClan: name=" + name + ", emblem=" + emblem + ", descriptionLen=" + description.length()
                + ", result=" + result + " (" + reason + ")" + (clan == null ? "" : " -> clanId=" + clan.id));
        if (result == ClanPayloads.OK) {
            send(ctx, Command.CLAN_LOGIN_RESULT, ClanPayloads.loginClanEnterAccount(ClanPayloads.OK, clan,
                    seasonStart(), seasonFinish()));
            pendingEvent = clan.chat.get(clan.chat.size() - 1);
        } else {
            send(ctx, Command.CLAN_LOGIN_ERROR, ClanPayloads.loginClanError(result));
        }
        if (pendingEvent != null && clan != null) {
            broadcastClanChat(clan.id, pendingEvent);
        }
    }

    private static String memberName(PlayerProfile p) {
        return p.worm.name == null || p.worm.name.isBlank() ? "Player" : clamp(p.worm.name, 40);
    }

    private boolean clanNameExists(String name) {
        for (Clan clan : clans.all()) {
            if (clan.name.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * LoginJoinClan (7003): int clanId, int hostProfileId (LoginJoinClanRequestBinarySerializer overrides the body
     * writer, so the LoginClanBase fields are not sent) -> LoginClanEnterAccount (17001) or LoginClanErrorResponse
     * (17003). Adds the profile as SOLDIER (rank 3) unless the clan is closed / full / joinRating is too high /
     * the profile is already in a clan; posts a LOGIN_JOIN_REQUEST chat event.
     */
    private void handleClanJoin(ChannelHandlerContext ctx, byte[] payload) {
        Clan.ChatMessage pendingEvent = null;
        ByteReader in = new ByteReader(payload);
        int clanId = in.i32();
        int hostProfileId = in.i32();
        PlayerProfile p = profile();
        Clan clan = clans.load(clanId);
        int result;
        String reason;
        if (clanOf(p) != null) {
            result = ClanPayloads.ERR_ALREADY_IN_CLAN;
            reason = "profile is already in a clan";
        } else if (clan == null) {
            result = ClanPayloads.ERR_NOT_FOUND;
            reason = "clan not found";
        } else if (clan.isExitClosed) {
            result = ClanPayloads.ERR_CLAN_LOCKED;
            reason = "clan entry is closed";
        } else if (p.rating < clan.joinRating) {
            result = ClanPayloads.ERR_NOT_ENOUGH_RATING;
            reason = "rating " + p.rating + " < joinRating " + clan.joinRating;
        } else if (clan.members.size() >= CLAN_MAX_MEMBERS) {
            result = ClanPayloads.ERR_CLAN_SIZE_LIMIT;
            reason = "clan is full";
        } else {
            result = ClanPayloads.OK;
            reason = "joined";
            Clan.Member member = new Clan.Member((int) p.id, memberName(p), Clan.RANK_SOLDIER);
            member.joinDate = nowSeconds();
            member.lastLoginTime = nowSeconds();
            member.online = true;
            member.rating = p.rating;
            member.seasonRating = p.rating;
            member.weeklyRating = p.rating;
            member.hostProfileId = hostProfileId;
            clan.members.add(member);
            p.clanId = clan.id;
            p.invites.removeIf(inv -> inv.clanId == clan.id); // the invite is consumed by joining
            store.save(p);
            Clan.ChatMessage event = clanChat(Command.CLAN_LOGIN_JOIN, member, null, "");
            clan.addChat(event);
            clan.addAudit(Command.CLAN_LOGIN_JOIN, member.profileId, 0, 0, event.logDate);
            clans.save(clan);
            pendingEvent = event;
        }
        LOG.info("LoginJoinClan: clanId=" + clanId + ", hostProfileId=" + hostProfileId + " -> profile=" + p.id
                + ", result=" + result + " (" + reason + ")");
        if (result == ClanPayloads.OK) {
            send(ctx, Command.CLAN_LOGIN_RESULT, ClanPayloads.loginClanEnterAccount(ClanPayloads.OK, clan,
                    seasonStart(), seasonFinish()));
        } else {
            send(ctx, Command.CLAN_LOGIN_ERROR, ClanPayloads.loginClanError(result));
        }
        if (pendingEvent != null && clan != null) {
            broadcastClanChat(clan.id, pendingEvent);
        }
    }

    /** LogoutClan (7007): marks the member offline, no response (no response serializer in the client). */
    private void handleClanLogout(ChannelHandlerContext ctx, byte[] payload) {
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        LOG.info("LogoutClan: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", no response");
        if (clan != null) {
            Clan.Member member = clan.member((int) p.id);
            if (member != null) {
                member.online = false;
                clans.save(clan);
            }
        }
    }

    /** DeleteClan (7011, empty body): the leader deletes the clan; the treasury comes back as rubies (comeback). */
    private void handleClanDelete(ChannelHandlerContext ctx, byte[] payload) {
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result;
        int comeback = 0;
        String reason;
        if (clan == null) {
            result = ClanPayloads.ERR_NOT_IN_CLAN;
            reason = "not in a clan";
        } else if (clan.member((int) p.id).rank != Clan.RANK_LEADER) {
            result = ClanPayloads.ERR_ACCESS_DENIED;
            reason = "only the leader can delete the clan";
        } else {
            result = ClanPayloads.OK;
            reason = "deleted";
            comeback = Math.max(0, clan.treasury);
            p.realMoney += comeback;
            p.clanId = 0;
            store.save(p);
            for (Clan.Member m : new ArrayList<>(clan.members)) {
                if (m.profileId != p.id) {
                    store.update(m.profileId, other -> other.clanId = 0);
                }
            }
            clans.delete(clan.id);
        }
        LOG.info("DeleteClan: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", result=" + result
                + " (" + reason + "), comeback=" + comeback + " -> realMoney=" + p.realMoney);
        send(ctx, Command.CLAN_DELETE_RESULT, ClanPayloads.deleteClanResponse(result, comeback));
    }

    /** QuitClan (7105, empty body): a member leaves; the leader may quit only when alone (client then deletes). */
    private void handleClanQuit(ChannelHandlerContext ctx, byte[] payload) {
        Clan.ChatMessage pendingEvent = null;
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result;
        String reason;
        if (clan == null) {
            result = ClanPayloads.ERR_NOT_IN_CLAN;
            reason = "not in a clan";
        } else {
            Clan.Member member = clan.member((int) p.id);
            if (member.rank == Clan.RANK_LEADER && clan.members.size() > 1) {
                result = ClanPayloads.ERR_ACCESS_DENIED;
                reason = "leader cannot quit while the clan has other members";
            } else {
                result = ClanPayloads.OK;
                reason = "left";
                clan.members.remove(member);
                p.clanId = 0;
                store.save(p);
                if (clan.members.isEmpty()) {
                    clans.delete(clan.id);
                } else {
                    Clan.ChatMessage event = clanChat(Command.CLAN_QUIT, member, null, "");
                    clan.addChat(event);
                    clan.addAudit(Command.CLAN_QUIT, member.profileId, 0, 0, event.logDate);
                    clans.save(clan);
                    pendingEvent = event;
                }
            }
        }
        LOG.info("QuitClan: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", result=" + result + " ("
                + reason + ") -> clanId=" + p.clanId);
        send(ctx, Command.CLAN_QUIT_RESULT, ClanPayloads.clanResult(result));
        if (pendingEvent != null && clan != null) {
            broadcastClanChat(clan.id, pendingEvent);
        }
    }

    /**
     * PostToClanChat (7109): UTF text -> PostToClanChatResponse (17109) short result; the message (actionCode 7109)
     * is appended to clan.chat (clans/&lt;id&gt;.json) and broadcast as IncomingClanMessage (7209) to online members.
     */
    private void handleClanChat(ChannelHandlerContext ctx, byte[] payload) {
        Clan.ChatMessage pendingEvent = null;
        String text = new ByteReader(payload).utf();
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result;
        String reason;
        Clan.Member member = clan == null ? null : clan.member((int) p.id);
        if (clan == null) {
            result = ClanPayloads.ERR_NOT_IN_CLAN;
            reason = "not in a clan";
        } else if (member.muteMode) {
            result = ClanPayloads.ERR_ACCESS_DENIED;
            reason = "member is muted";
        } else if (text.isBlank()) {
            result = ClanPayloads.ERR_INVALID_ARGUMENT;
            reason = "empty message";
        } else {
            result = ClanPayloads.OK;
            reason = "ok";
            Clan.ChatMessage message = clanChat(Command.CLAN_POST_TO_CHAT, member, null, clamp(text, CLAN_CHAT_MAX_LEN));
            clan.addChat(message);
            clans.save(clan);
            pendingEvent = message;
        }
        LOG.info("PostToClanChat: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", text=\"" + text
                + "\", result=" + result + " (" + reason + "), chatSize=" + (clan == null ? 0 : clan.chat.size()));
        send(ctx, Command.CLAN_POST_TO_CHAT_RESULT, ClanPayloads.clanResult(result));
        if (pendingEvent != null && clan != null) {
            broadcastClanChat(clan.id, pendingEvent);
        }
    }

    /** PostClanNews (7110): UTF text -> PostClanNewsResponse (17110) short result; saved to clan.news (top of board). */
    private void handleClanNews(ChannelHandlerContext ctx, byte[] payload) {
        String text = new ByteReader(payload).utf();
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result;
        String reason;
        if (clan == null) {
            result = ClanPayloads.ERR_NOT_IN_CLAN;
            reason = "not in a clan";
        } else if (text.isBlank()) {
            result = ClanPayloads.ERR_INVALID_ARGUMENT;
            reason = "empty news";
        } else {
            result = ClanPayloads.OK;
            reason = "ok";
            Clan.Member member = clan.member((int) p.id);
            Clan.News item = new Clan.News();
            item.logDate = nowSeconds();
            item.publisherProfileId = member.profileId;
            item.publisherName = member.name;
            item.text = clamp(text, CLAN_NEWS_MAX_LEN);
            clan.addNews(item);
            clans.save(clan);
        }
        LOG.info("PostClanNews: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", text=\"" + text
                + "\", result=" + result + " (" + reason + "), newsSize=" + (clan == null ? 0 : clan.news.size()));
        send(ctx, Command.CLAN_POST_NEWS_RESULT, ClanPayloads.clanResult(result));
    }

    /**
     * DonateClan (7121): int donation (rubies) -> DonateClanResponse (17121) short result. Deducts realMoney, adds
     * to clan.treasury and to the member's donation / donationCurrSeason; chat event DONATE_REQUEST with params=sum.
     */
    private void handleClanDonate(ChannelHandlerContext ctx, byte[] payload) {
        Clan.ChatMessage pendingEvent = null;
        int donation = new ByteReader(payload).i32();
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result;
        String reason;
        if (clan == null) {
            result = ClanPayloads.ERR_NOT_IN_CLAN;
            reason = "not in a clan";
        } else if (donation <= 0) {
            result = ClanPayloads.ERR_INVALID_ARGUMENT;
            reason = "donation must be positive";
        } else if (p.realMoney < donation) {
            result = ClanPayloads.ERR_NOT_ENOUGH_MONEY;
            reason = "need " + donation + " rubies, have " + p.realMoney;
        } else {
            result = ClanPayloads.OK;
            reason = "ok";
            Clan.Member member = clan.member((int) p.id);
            p.realMoney -= donation;
            clan.treasury += donation;
            member.donation += donation;
            member.donationCurrSeason += donation;
            Clan.ChatMessage event = clanChat(Command.CLAN_DONATE, member, null, String.valueOf(donation));
            clan.addChat(event);
            clan.addAudit(Command.CLAN_DONATE, member.profileId, 0, donation, event.logDate);
            clans.save(clan);
            store.save(p);
            pendingEvent = event;
        }
        LOG.info("DonateClan: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", donation=" + donation
                + ", result=" + result + " (" + reason + ") -> treasury=" + (clan == null ? 0 : clan.treasury)
                + ", realMoney=" + p.realMoney);
        send(ctx, Command.CLAN_DONATE_RESULT, ClanPayloads.clanResult(result));
        if (pendingEvent != null && clan != null) {
            broadcastClanChat(clan.id, pendingEvent);
        }
    }

    /**
     * CashMedalsClan (7124): int medals -> CashMedalsClanResponse (17124) short result. Costs medals * medalPrice
     * from clan.treasury, pays that many rubies to the member (realMoney), adds to clan.cashedMedals and to the
     * member's cashedMedals; chat event CASH_MEDALS_REQUEST with params=medals.
     */
    private void handleClanCashMedals(ChannelHandlerContext ctx, byte[] payload) {
        Clan.ChatMessage pendingEvent = null;
        int medals = new ByteReader(payload).i32();
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result;
        String reason;
        if (clan == null) {
            result = ClanPayloads.ERR_NOT_IN_CLAN;
            reason = "not in a clan";
        } else if (medals <= 0) {
            result = ClanPayloads.ERR_INVALID_ARGUMENT;
            reason = "medals must be positive";
        } else if ((long) medals * clan.medalPrice > clan.treasury) {
            result = ClanPayloads.ERR_NOT_ENOUGH_TREAS;
            reason = "need " + ((long) medals * clan.medalPrice) + " treasury, have " + clan.treasury;
        } else {
            result = ClanPayloads.OK;
            reason = "ok";
            Clan.Member member = clan.member((int) p.id);
            int payout = medals * clan.medalPrice;
            clan.treasury -= payout;
            clan.cashedMedals += medals;
            member.cashedMedals += medals;
            p.realMoney += payout;
            Clan.ChatMessage event = clanChat(Command.CLAN_CASH_MEDALS, member, null, String.valueOf(medals));
            clan.addChat(event);
            clan.addAudit(Command.CLAN_CASH_MEDALS, member.profileId, 0, medals, event.logDate);
            clans.save(clan);
            store.save(p);
            pendingEvent = event;
        }
        LOG.info("CashMedalsClan: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", medals=" + medals
                + ", medalPrice=" + (clan == null ? 0 : clan.medalPrice) + ", result=" + result + " (" + reason
                + ") -> treasury=" + (clan == null ? 0 : clan.treasury) + ", cashedMedals="
                + (clan == null ? 0 : clan.cashedMedals) + ", realMoney=" + p.realMoney);
        send(ctx, Command.CLAN_CASH_MEDALS_RESULT, ClanPayloads.clanResult(result));
        if (pendingEvent != null && clan != null) {
            broadcastClanChat(clan.id, pendingEvent);
        }
    }

    /** Client §_-Ly§.§_-S26§.medalPriceMax: allowed medal price range is 1..10 rubies. */
    private static final int CLAN_MEDAL_PRICE_MAX = 10;
    /**
     * Client §_-Ly§.§_-S26§.medalDetermination: raising the medal price to P requires at least P*20 rubies in the
     * treasury ("В казне должно быть не меньше {count} рубинов", not a deduction) and P > current price.
     */
    private static final int CLAN_MEDAL_DETERMINATION = 20;

    /** ChangeClanMedalPrice (7123): byte medalPrice -> ChangeClanMedalPriceResponse (17123); leader only. */
    private void handleClanMedalPrice(ChannelHandlerContext ctx, byte[] payload) {
        Clan.ChatMessage pendingEvent = null;
        int price = new ByteReader(payload).u8();
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result;
        String reason;
        if (clan == null) {
            result = ClanPayloads.ERR_NOT_IN_CLAN;
            reason = "not in a clan";
        } else if (clan.member((int) p.id).rank != Clan.RANK_LEADER) {
            result = ClanPayloads.ERR_ACCESS_DENIED;
            reason = "only the leader can change the medal price";
        } else if (price < 1 || price > CLAN_MEDAL_PRICE_MAX) {
            result = ClanPayloads.ERR_INVALID_ARGUMENT;
            reason = "medal price must be in 1.." + CLAN_MEDAL_PRICE_MAX;
        } else if (price <= clan.medalPrice) {
            result = ClanPayloads.ERR_INVALID_ARGUMENT;
            reason = "new price " + price + " must be higher than the current " + clan.medalPrice;
        } else if ((long) price * CLAN_MEDAL_DETERMINATION > clan.treasury) {
            result = ClanPayloads.ERR_NOT_ENOUGH_TREAS;
            reason = "treasury must hold at least " + ((long) price * CLAN_MEDAL_DETERMINATION) + " rubies, have "
                    + clan.treasury;
        } else {
            result = ClanPayloads.OK;
            reason = "ok";
            clan.medalPrice = price;
            Clan.ChatMessage event = clanChat(Command.CLAN_CHANGE_MEDAL_PRICE, clan.member((int) p.id), null,
                    String.valueOf(price));
            clan.addChat(event);
            clan.addAudit(Command.CLAN_CHANGE_MEDAL_PRICE, (int) p.id, 0, price, event.logDate);
            clans.save(clan);
            pendingEvent = event;
        }
        LOG.info("ChangeClanMedalPrice: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", price="
                + price + ", result=" + result + " (" + reason + ")");
        send(ctx, Command.CLAN_CHANGE_MEDAL_PRICE_RESULT, ClanPayloads.clanResult(result));
        if (pendingEvent != null && clan != null) {
            broadcastClanChat(clan.id, pendingEvent);
        }
    }

    /** Common leader-only guard for clan edit commands; returns 0 when the profile is the clan leader. */
    private int leaderOnly(Clan clan, PlayerProfile p, int resultWhenNoClan) {
        if (clan == null) {
            return resultWhenNoClan;
        }
        return clan.member((int) p.id).rank == Clan.RANK_LEADER ? ClanPayloads.OK : ClanPayloads.ERR_ACCESS_DENIED;
    }

    /** RenameClan (7114): UTF name, bool fromTreas -> RenameClanResponse (17114) short result. */
    private void handleClanRename(ChannelHandlerContext ctx, byte[] payload) {
        Clan.ChatMessage pendingEvent = null;
        ByteReader in = new ByteReader(payload);
        String name = in.utf().trim();
        boolean fromTreas = in.u8() != 0;
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result = leaderOnly(clan, p, ClanPayloads.ERR_NOT_IN_CLAN);
        String reason = result == ClanPayloads.OK ? "ok" : "leader only / not in a clan";
        if (result == ClanPayloads.OK) {
            if (name.length() < CLAN_NAME_MIN_LEN || name.length() > CLAN_NAME_MAX_LEN) {
                result = ClanPayloads.ERR_INVALID_CLAN_NAME;
                reason = "bad clan name length " + name.length();
            } else if (!name.equalsIgnoreCase(clan.name) && clanNameExists(name)) {
                result = ClanPayloads.ERR_CLAN_NAME_EXISTS;
                reason = "clan name already exists";
            } else {
                clan.name = name;
                Clan.ChatMessage event = clanChat(Command.CLAN_RENAME, clan.member((int) p.id), null, name);
                clan.addChat(event);
                clan.addAudit(Command.CLAN_RENAME, (int) p.id, 0, 0, event.logDate);
                clans.save(clan);
                pendingEvent = event;
            }
        }
        LOG.info("RenameClan: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", name=" + name
                + ", fromTreas=" + fromTreas + ", result=" + result + " (" + reason + ")");
        send(ctx, Command.CLAN_RENAME_RESULT, ClanPayloads.clanResult(result));
        if (pendingEvent != null && clan != null) {
            broadcastClanChat(clan.id, pendingEvent);
        }
    }

    /** ChangeClanEmblem (7115): short byteLen + uint[] emblem, bool fromTreas -> 17115 short result. */
    private void handleClanChangeEmblem(ChannelHandlerContext ctx, byte[] payload) {
        Clan.ChatMessage pendingEvent = null;
        ByteReader in = new ByteReader(payload);
        int emblemBytes = in.u16();
        int start = in.remaining();
        List<Integer> emblem = new ArrayList<>();
        int count = in.u16();
        for (int i = 0; i < count && in.remaining() >= 4; i++) {
            emblem.add((int) in.u32());
        }
        int padding = emblemBytes - (start - in.remaining());
        if (padding > 0) {
            in.skip(padding);
        }
        boolean fromTreas = in.u8() != 0;
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result = leaderOnly(clan, p, ClanPayloads.ERR_NOT_IN_CLAN);
        if (result == ClanPayloads.OK) {
            if (emblem.isEmpty()) {
                result = ClanPayloads.ERR_INVALID_ARGUMENT;
            } else {
                clan.emblem.clear();
                clan.emblem.addAll(emblem);
                Clan.ChatMessage event = clanChat(Command.CLAN_CHANGE_EMBLEM, clan.member((int) p.id), null, "");
                clan.addChat(event);
                clan.addAudit(Command.CLAN_CHANGE_EMBLEM, (int) p.id, 0, 0, event.logDate);
                clans.save(clan);
                pendingEvent = event;
            }
        }
        LOG.info("ChangeClanEmblem: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", emblem=" + emblem
                + ", fromTreas=" + fromTreas + ", result=" + result);
        send(ctx, Command.CLAN_CHANGE_EMBLEM_RESULT, ClanPayloads.clanResult(result));
        if (pendingEvent != null && clan != null) {
            broadcastClanChat(clan.id, pendingEvent);
        }
    }

    /** ChangeClanDescription (7116): UTF description, bool fromTreas -> 17116 short result. */
    private void handleClanChangeDescription(ChannelHandlerContext ctx, byte[] payload) {
        Clan.ChatMessage pendingEvent = null;
        ByteReader in = new ByteReader(payload);
        String description = clamp(in.utf(), CLAN_DESCRIPTION_MAX_LEN);
        boolean fromTreas = in.u8() != 0;
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result = leaderOnly(clan, p, ClanPayloads.ERR_NOT_IN_CLAN);
        if (result == ClanPayloads.OK) {
            clan.description = description;
            Clan.ChatMessage event = clanChat(Command.CLAN_CHANGE_DESCRIPTION, clan.member((int) p.id), null, "");
            clan.addChat(event);
            clan.addAudit(Command.CLAN_CHANGE_DESCRIPTION, (int) p.id, 0, 0, event.logDate);
            clans.save(clan);
            pendingEvent = event;
        }
        LOG.info("ChangeClanDescription: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id)
                + ", description=\"" + description + "\", fromTreas=" + fromTreas + ", result=" + result);
        send(ctx, Command.CLAN_CHANGE_DESCRIPTION_RESULT, ClanPayloads.clanResult(result));
        if (pendingEvent != null && clan != null) {
            broadcastClanChat(clan.id, pendingEvent);
        }
    }

    /** CloseExitClan (7122): bool closed -> 17122 short result; when closed nobody can join the clan. */
    private void handleClanCloseExit(ChannelHandlerContext ctx, byte[] payload) {
        Clan.ChatMessage pendingEvent = null;
        boolean closed = new ByteReader(payload).u8() != 0;
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result = leaderOnly(clan, p, ClanPayloads.ERR_NOT_IN_CLAN);
        if (result == ClanPayloads.OK) {
            clan.isExitClosed = closed;
            Clan.ChatMessage event = clanChat(Command.CLAN_CLOSE_EXIT, clan.member((int) p.id), null,
                    String.valueOf(closed));
            clan.addChat(event);
            clan.addAudit(Command.CLAN_CLOSE_EXIT, (int) p.id, 0, closed ? 1 : 0, event.logDate);
            clans.save(clan);
            pendingEvent = event;
        }
        LOG.info("CloseExitClan: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", closed=" + closed
                + ", result=" + result);
        send(ctx, Command.CLAN_CLOSE_EXIT_RESULT, ClanPayloads.clanResult(result));
        if (pendingEvent != null && clan != null) {
            broadcastClanChat(clan.id, pendingEvent);
        }
    }

    /** ChangeClanJoinRating (7120): int joinRating -> 17120 short result. */
    private void handleClanChangeJoinRating(ChannelHandlerContext ctx, byte[] payload) {
        int joinRating = new ByteReader(payload).i32();
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result = leaderOnly(clan, p, ClanPayloads.ERR_NOT_IN_CLAN);
        if (result == ClanPayloads.OK) {
            clan.joinRating = Math.max(0, joinRating);
            clans.save(clan);
        }
        LOG.info("ChangeClanJoinRating: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", joinRating="
                + joinRating + ", result=" + result);
        send(ctx, Command.CLAN_CHANGE_JOIN_RATING_RESULT, ClanPayloads.clanResult(result));
    }

    /** IncreaseLevelClan (7108): int level, bool fromTreas -> IncreaseLevelClanResponse (17108) short result + level. */
    private void handleClanIncreaseLevel(ChannelHandlerContext ctx, byte[] payload) {
        Clan.ChatMessage pendingEvent = null;
        ByteReader in = new ByteReader(payload);
        int level = in.i32();
        boolean fromTreas = in.u8() != 0;
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result = leaderOnly(clan, p, ClanPayloads.ERR_NOT_IN_CLAN);
        if (result == ClanPayloads.OK) {
            if (level <= clan.level || level > CLAN_LEVEL_MAX) {
                result = ClanPayloads.ERR_INVALID_ARGUMENT;
            } else {
                clan.level = level;
                Clan.ChatMessage event = clanChat(Command.CLAN_INCREASE_LEVEL, clan.member((int) p.id), null,
                        String.valueOf(level));
                clan.addChat(event);
                clan.addAudit(Command.CLAN_INCREASE_LEVEL, (int) p.id, 0, level, event.logDate);
                clans.save(clan);
                pendingEvent = event;
            }
        }
        LOG.info("IncreaseLevelClan: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", level=" + level
                + ", fromTreas=" + fromTreas + ", result=" + result + " -> level=" + (clan == null ? 0 : clan.level));
        send(ctx, Command.CLAN_INCREASE_LEVEL_RESULT, ClanPayloads.increaseLevelResponse(result,
                clan == null ? 0 : clan.level));
        if (pendingEvent != null && clan != null) {
            broadcastClanChat(clan.id, pendingEvent);
        }
    }

    /**
     * PromoteRankInClan (7106): int profileId, short targetRank -> PromoteRankInClanResponse (17106).
     * Leader only: promotes a member to OFFICER (2) or transfers leadership (targetRank 1: the old leader becomes
     * OFFICER); the current leader cannot be demoted this way.
     */
    private void handleClanPromote(ChannelHandlerContext ctx, byte[] payload) {
        Clan.ChatMessage pendingEvent = null;
        ByteReader in = new ByteReader(payload);
        int profileId = in.i32();
        int targetRank = (short) in.u16();
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result = leaderOnly(clan, p, ClanPayloads.ERR_NOT_IN_CLAN);
        Clan.Member target = clan == null ? null : clan.member(profileId);
        Clan.Member actor = clan == null ? null : clan.member((int) p.id);
        if (result == ClanPayloads.OK) {
            if (target == null || profileId == p.id || targetRank < Clan.RANK_LEADER || targetRank > Clan.RANK_SOLDIER
                    || target.rank == Clan.RANK_LEADER) {
                result = ClanPayloads.ERR_INVALID_ARGUMENT;
            } else {
                if (targetRank == Clan.RANK_LEADER) {
                    actor.rank = Clan.RANK_OFFICER;
                }
                target.rank = targetRank;
                Clan.ChatMessage event = clanChat(Command.CLAN_PROMOTE_RANK, actor, target, String.valueOf(targetRank));
                clan.addChat(event);
                clan.addAudit(Command.CLAN_PROMOTE_RANK, (int) p.id, profileId, targetRank, event.logDate);
                clans.save(clan);
                pendingEvent = event;
            }
        }
        LOG.info("PromoteRankInClan: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", target="
                + profileId + ", targetRank=" + targetRank + ", result=" + result);
        send(ctx, Command.CLAN_PROMOTE_RESULT, ClanPayloads.rankResponse(result, profileId,
                target == null ? targetRank : target.rank));
        if (pendingEvent != null && clan != null) {
            broadcastClanChat(clan.id, pendingEvent);
        }
    }

    /** LowerRankInClan (7107): int profileId, short targetRank -> LowerRankInClanResponse (17107); leader only. */
    private void handleClanLowerRank(ChannelHandlerContext ctx, byte[] payload) {
        Clan.ChatMessage pendingEvent = null;
        ByteReader in = new ByteReader(payload);
        int profileId = in.i32();
        int targetRank = (short) in.u16();
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result = leaderOnly(clan, p, ClanPayloads.ERR_NOT_IN_CLAN);
        Clan.Member target = clan == null ? null : clan.member(profileId);
        Clan.Member actor = clan == null ? null : clan.member((int) p.id);
        if (result == ClanPayloads.OK) {
            if (target == null || profileId == p.id || target.rank == Clan.RANK_LEADER
                    || targetRank < Clan.RANK_OFFICER || targetRank > Clan.RANK_SOLDIER
                    || targetRank <= target.rank) {
                result = ClanPayloads.ERR_INVALID_ARGUMENT;
            } else {
                target.rank = targetRank;
                Clan.ChatMessage event = clanChat(Command.CLAN_LOWER_RANK, actor, target, String.valueOf(targetRank));
                clan.addChat(event);
                clan.addAudit(Command.CLAN_LOWER_RANK, (int) p.id, profileId, targetRank, event.logDate);
                clans.save(clan);
                pendingEvent = event;
            }
        }
        LOG.info("LowerRankInClan: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", target="
                + profileId + ", targetRank=" + targetRank + ", result=" + result);
        send(ctx, Command.CLAN_LOWER_RESULT, ClanPayloads.rankResponse(result, profileId,
                target == null ? targetRank : target.rank));
        if (pendingEvent != null && clan != null) {
            broadcastClanChat(clan.id, pendingEvent);
        }
    }

    /** ExpelFromClan (7104): int profileId -> ExpelFromClanResponse (17104) short result + profileId. */
    private void handleClanExpel(ChannelHandlerContext ctx, byte[] payload) {
        Clan.ChatMessage pendingEvent = null;
        int profileId = new ByteReader(payload).i32();
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result;
        String reason;
        Clan.Member actor = clan == null ? null : clan.member((int) p.id);
        Clan.Member target = clan == null ? null : clan.member(profileId);
        if (clan == null) {
            result = ClanPayloads.ERR_NOT_IN_CLAN;
            reason = "not in a clan";
        } else if (profileId == p.id || target == null) {
            result = ClanPayloads.ERR_INVALID_ARGUMENT;
            reason = "no such member";
        } else if (target.rank == Clan.RANK_LEADER || (actor.rank != Clan.RANK_LEADER
                && !(actor.rank == Clan.RANK_OFFICER && actor.expelPermit))) {
            result = ClanPayloads.ERR_ACCESS_DENIED;
            reason = "not allowed to expel this member";
        } else {
            result = ClanPayloads.OK;
            reason = "expelled";
            clan.members.remove(target);
            if (profileId == p.id) {
                p.clanId = 0;
                store.save(p);
            } else {
                store.update(profileId, other -> other.clanId = 0);
            }
            Clan.ChatMessage event = clanChat(Command.CLAN_EXPEL, actor, target, "");
            clan.addChat(event);
            clan.addAudit(Command.CLAN_EXPEL, (int) p.id, profileId, 0, event.logDate);
            clans.save(clan);
            pendingEvent = event;
        }
        LOG.info("ExpelFromClan: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", target=" + profileId
                + ", result=" + result + " (" + reason + ")");
        send(ctx, Command.CLAN_EXPEL_RESULT, ClanPayloads.expelResponse(result, profileId));
        if (pendingEvent != null && clan != null) {
            broadcastClanChat(clan.id, pendingEvent);
        }
    }

    /** SetExpelPermit (7127): int profileId, bool value -> 17127 short result; leader gives/removes an officer's permit. */
    private void handleClanSetExpelPermit(ChannelHandlerContext ctx, byte[] payload) {
        Clan.ChatMessage pendingEvent = null;
        ByteReader in = new ByteReader(payload);
        int profileId = in.i32();
        boolean value = in.u8() != 0;
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result = leaderOnly(clan, p, ClanPayloads.ERR_NOT_IN_CLAN);
        Clan.Member target = clan == null ? null : clan.member(profileId);
        if (result == ClanPayloads.OK) {
            if (target == null || target.rank == Clan.RANK_LEADER) {
                result = ClanPayloads.ERR_INVALID_ARGUMENT;
            } else {
                target.expelPermit = value;
                Clan.ChatMessage event = clanChat(Command.CLAN_SET_EXPEL_PERMIT, clan.member((int) p.id), target,
                        String.valueOf(value));
                clan.addChat(event);
                clan.addAudit(Command.CLAN_SET_EXPEL_PERMIT, (int) p.id, profileId, value ? 1 : 0, event.logDate);
                clans.save(clan);
                pendingEvent = event;
            }
        }
        LOG.info("SetExpelPermit: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", target=" + profileId
                + ", value=" + value + ", result=" + result);
        send(ctx, Command.CLAN_SET_EXPEL_PERMIT_RESULT, ClanPayloads.clanResult(result));
        if (pendingEvent != null && clan != null) {
            broadcastClanChat(clan.id, pendingEvent);
        }
    }

    /** SetMuteMode (7128): int profileId, bool value -> 17128 short result; a muted member cannot write to clan chat. */
    private void handleClanSetMuteMode(ChannelHandlerContext ctx, byte[] payload) {
        Clan.ChatMessage pendingEvent = null;
        ByteReader in = new ByteReader(payload);
        int profileId = in.i32();
        boolean value = in.u8() != 0;
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result = leaderOnly(clan, p, ClanPayloads.ERR_NOT_IN_CLAN);
        Clan.Member target = clan == null ? null : clan.member(profileId);
        if (result == ClanPayloads.OK) {
            if (target == null || target.rank == Clan.RANK_LEADER) {
                result = ClanPayloads.ERR_INVALID_ARGUMENT;
            } else {
                target.muteMode = value;
                Clan.ChatMessage event = clanChat(Command.CLAN_SET_MUTE_MODE, clan.member((int) p.id), target,
                        String.valueOf(value));
                clan.addChat(event);
                clan.addAudit(Command.CLAN_SET_MUTE_MODE, (int) p.id, profileId, value ? 1 : 0, event.logDate);
                clans.save(clan);
                pendingEvent = event;
            }
        }
        LOG.info("SetMuteMode: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", target=" + profileId
                + ", value=" + value + ", result=" + result);
        send(ctx, Command.CLAN_SET_MUTE_MODE_RESULT, ClanPayloads.clanResult(result));
        if (pendingEvent != null && clan != null) {
            broadcastClanChat(clan.id, pendingEvent);
        }
    }

    /** InviteToClan (7102): int clanId, int profileId -> InviteToClanResponse (17102) short result, interopCode, invites[]. */
    private void handleClanInvite(ChannelHandlerContext ctx, byte[] payload) {
        ByteReader in = new ByteReader(payload);
        int clanId = in.i32();
        int profileId = in.i32();
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result;
        String reason;
        if (clan == null || clan.id != clanId) {
            result = ClanPayloads.ERR_NOT_IN_CLAN;
            reason = "not in that clan";
        } else if (clan.member((int) p.id).rank == Clan.RANK_SOLDIER) {
            result = ClanPayloads.ERR_ACCESS_DENIED;
            reason = "soldiers cannot invite";
        } else if (clan.member(profileId) != null) {
            result = ClanPayloads.ERR_ALREADY_IN_CLAN;
            reason = "profile is already a member";
        } else if (clan.members.size() >= CLAN_MAX_MEMBERS) {
            result = ClanPayloads.ERR_CLAN_SIZE_LIMIT;
            reason = "clan is full";
        } else {
            result = ClanPayloads.OK;
            reason = "invited";
        }
        long now = nowSeconds();
        List<int[]> invites = result == ClanPayloads.OK
                ? List.of(new int[]{clanId, profileId, (int) now}) : List.<int[]>of();
        boolean stored = false;
        boolean pushed = false;
        if (result == ClanPayloads.OK) {
            PlayerProfile.ClanInvite invite = new PlayerProfile.ClanInvite();
            invite.clanId = clan.id;
            invite.clanName = clan.name;
            invite.clanEmblem.addAll(clan.emblem);
            invite.inviterId = p.id;
            invite.inviterSocialId = StubPayloads.STEAM_SOCIAL_SERVER_CODE + "#" + p.id;
            invite.inviterRank = clan.member((int) p.id).rank;
            invite.inviterName = memberName(p);
            invite.inviteDate = (int) now;
            stored = store.update(profileId, target -> {
                target.invites.removeIf(inv -> inv.clanId == invite.clanId);
                target.invites.add(invite);
            });
            // Push InviteFriendToClan(94) to the invited player if they have a live session.
            byte[] push = StubPayloads.inviteFriendToClan(invite);
            for (SessionHandler session : SESSIONS) {
                ChannelHandlerContext targetCtx = session.ctx;
                PlayerProfile online = session.profile;
                if (targetCtx != null && online != null && online.id == profileId) {
                    session.send(targetCtx, Command.INVITE_FRIEND_TO_CLAN, push);
                    pushed = true;
                }
            }
        }
        LOG.info("InviteToClan: profile=" + p.id + ", clanId=" + clanId + ", target=" + profileId + ", result=" + result
                + " (" + reason + "), inviteStored=" + stored + ", pushedToOnline=" + pushed);
        send(ctx, Command.CLAN_INVITE_RESULT, ClanPayloads.inviteResponse(result, 0, invites));
    }

    /** AuditActions (7125, empty body) -> AuditActionsResponse (17125) short result + ClanAuditActionTO[]. */
    private void handleClanAudit(ChannelHandlerContext ctx, byte[] payload) {
        PlayerProfile p = profile();
        Clan clan = clanOf(p);
        int result = clan == null ? ClanPayloads.ERR_NOT_IN_CLAN : ClanPayloads.OK;
        List<Clan.AuditAction> actions = clan == null ? List.of() : clan.audit;
        LOG.info("AuditActions: profile=" + p.id + ", clanId=" + (clan == null ? 0 : clan.id) + ", result=" + result
                + ", actions=" + actions.size());
        send(ctx, Command.CLAN_AUDIT_RESULT, ClanPayloads.auditActionsResponse(result, actions));
    }

    /** ResetParameters (15, unsigned): int moneyType (0 = rubies, 3 rubies; 1 = foozles, 300) -> ResetParametersResult (10016). */
    private static final int RESET_PARAMETERS_FOOZLES = 300;
    private static final int RESET_PARAMETERS_RUBIES = 3;

    /**
     * ResetParameters (15, unsigned): int moneyType (0 = REAL_MONEY / 3 rubies, 1 = MONEY / 300 foozles) ->
     * ResetParametersResult (10016) short result (0 SUCCESS, 1 ERROR, 3 NOT_ENOUGH_MONEY). Resets worm.armor and
     * worm.attack to 0, returns the spent points to statPoints and charges the price.
     */
    private void handleResetParameters(ChannelHandlerContext ctx, byte[] payload) {
        int moneyType = new ByteReader(payload).i32();
        PlayerProfile p = profile();
        int spent = p.worm.armor + p.worm.attack;
        int price = moneyType == 0 ? RESET_PARAMETERS_RUBIES : RESET_PARAMETERS_FOOZLES;
        int result;
        String reason;
        if (moneyType != 0 && moneyType != 1) {
            result = RESULT_ERROR;
            reason = "unknown moneyType";
        } else if (spent <= 0) {
            result = RESULT_ERROR;
            reason = "armor and attack are already 0";
        } else if (moneyType == 0 && p.realMoney < price) {
            result = RESULT_NOT_ENOUGH_MONEY;
            reason = "not enough rubies: need " + price + ", have " + p.realMoney;
        } else if (moneyType == 1 && p.money < price) {
            result = RESULT_NOT_ENOUGH_MONEY;
            reason = "not enough foozles: need " + price + ", have " + p.money;
        } else {
            result = RESULT_SUCCESS;
            if (moneyType == 0) {
                p.realMoney -= price;
            } else {
                p.money -= price;
            }
            p.statPoints += spent;
            p.worm.armor = 0;
            p.worm.attack = 0;
            store.save(p);
            reason = "ok, refunded " + spent + " stat points";
        }
        LOG.info("ResetParameters: moneyType=" + moneyType + " (price " + price
                + (moneyType == 0 ? " rubies" : " foozles") + "), result=" + result + " (" + reason + ") -> armor="
                + p.worm.armor + ", attack=" + p.worm.attack + ", statPoints=" + p.statPoints + ", money=" + p.money
                + ", realMoney=" + p.realMoney + ", saved=" + (result == RESULT_SUCCESS));
        send(ctx, Command.RESET_PARAMETERS_RESULT, StubPayloads.shortResult(result));
    }

    /** SyncInvestedAwardPoints (57, signed): UTF sessionKey -> SyncInvestedAwardPointsResult (10041) byte points. */
    private void handleSyncInvestedAwardPoints(ChannelHandlerContext ctx, byte[] payload) {
        String sessionKey = new ByteReader(payload).utf();
        PlayerProfile p = profile();
        int owned = BonusItems.ownedCount(p);
        boolean changed = p.investedAwardPoints != owned;
        p.investedAwardPoints = owned;
        if (changed) {
            store.save(p);
        }
        LOG.info("SyncInvestedAwardPoints: sessionKeyLen=" + sessionKey.length() + ", profile=" + p.id
                + ", ownedBonusItems=" + owned + ", investedAwardPoints=" + p.investedAwardPoints + ", saved=" + changed);
        send(ctx, Command.SYNC_INVESTED_AWARD_POINTS_RESULT, StubPayloads.syncInvestedAwardPointsResult(owned));
    }

    /**
     * ChooseBonusItem (3005, signed): int itemId -> signed ChooseBonusItemResult (13006) short result + int itemId.
     * Validates the client bonus list (BonusItems), ownership and selection order (level &lt;= owned + 1), grants the
     * item (infinite weapon, or hat/artifact in stuff + worn) and increments investedAwardPoints.
     */
    private void handleChooseBonusItem(ChannelHandlerContext ctx, byte[] payload) {
        int itemId = new ByteReader(payload).i32();
        PlayerProfile p = profile();
        int owned = BonusItems.ownedCount(p);
        int level = BonusItems.levelOf(itemId);
        int result;
        String reason;
        if (level < 0) {
            result = RESULT_ERROR;
            reason = "not a bonus item";
        } else if (BonusItems.owns(p, itemId)) {
            result = RESULT_ERROR;
            reason = "already owned";
        } else if (level > owned + 1) {
            result = 2; // ShopResult.MIN_REQUIREMENTS_ERROR
            reason = "level " + level + " requires " + (level - 1) + " earlier bonus items, owned=" + owned;
        } else {
            result = RESULT_SUCCESS;
            if (BonusItems.isWeapon(itemId)) {
                p.weapons.put(itemId, -1);
            } else {
                if (!p.stuff.contains(itemId)) {
                    p.stuff.add(itemId);
                }
                if (BonusItems.isHat(itemId)) {
                    p.worm.hatId = itemId;
                } else {
                    p.worm.artifactId = itemId;
                }
            }
            p.investedAwardPoints = owned + 1;
            store.save(p);
            reason = "ok";
        }
        LOG.info("ChooseBonusItem: itemId=" + itemId + " (level=" + level + "), ownedBefore=" + owned + ", result="
                + result + " (" + reason + ") -> investedAwardPoints=" + p.investedAwardPoints + ", weapons="
                + p.weapons.keySet() + ", stuff=" + p.stuff + ", hatId=" + p.worm.hatId + ", artifactId="
                + p.worm.artifactId + ", saved=" + (result == RESULT_SUCCESS));
        send(ctx, Command.CHOOSE_BONUS_ITEM_RESULT, StubPayloads.chooseBonusItemResult(result, itemId));
    }

    /** BuyResetBonusItems (3010, signed): int requestNum -> signed BuyResetBonusItemsResult (13010). Costs 10 rubies. */
    private static final int RESET_BONUS_ITEMS_RUBIES = 10;

    /**
     * Resets the award-tab choices: removes every bonus item (BonusItems: weapons and hats/artifacts, un-wearing them
     * if worn), zeroes investedAwardPoints and charges 10 rubies. Echoes requestNum; result 0 SUCCESS or
     * 3 NOT_ENOUGH_MONEY.
     */
    private void handleBuyResetBonusItems(ChannelHandlerContext ctx, byte[] payload) {
        int requestNum = new ByteReader(payload).i32();
        PlayerProfile p = profile();
        int result;
        String reason;
        if (p.realMoney < RESET_BONUS_ITEMS_RUBIES) {
            result = RESULT_NOT_ENOUGH_MONEY;
            reason = "not enough rubies: need " + RESET_BONUS_ITEMS_RUBIES + ", have " + p.realMoney;
        } else {
            result = RESULT_SUCCESS;
            List<Integer> removed = new ArrayList<>();
            for (int id : BonusItems.ITEM_IDS) {
                if (BonusItems.isWeapon(id)) {
                    if (p.weapons.remove(id) != null) {
                        removed.add(id);
                    }
                } else if (p.stuff.remove(Integer.valueOf(id))) {
                    removed.add(id);
                    if (p.worm.hatId == id) {
                        p.worm.hatId = 0;
                    }
                    if (p.worm.artifactId == id) {
                        p.worm.artifactId = 0;
                    }
                }
            }
            p.investedAwardPoints = 0;
            p.realMoney -= RESET_BONUS_ITEMS_RUBIES;
            store.save(p);
            reason = "ok, removed " + removed;
        }
        LOG.info("BuyResetBonusItems: requestNum=" + requestNum + ", result=" + result + " (" + reason
                + ") -> investedAwardPoints=" + p.investedAwardPoints + ", hatId=" + p.worm.hatId + ", artifactId="
                + p.worm.artifactId + ", realMoney=" + p.realMoney + ", saved=" + (result == RESULT_SUCCESS));
        send(ctx, Command.BUY_RESET_BONUS_ITEMS_RESULT, StubPayloads.buyResetBonusItemsResult(result, requestNum));
    }

    /** Client §_-Sp§.§_-o1W§: 10 rubies per skipped boss in the solo (1..27) and big boss (101..106) lists. */
    private static final int BOSS_UNLOCK_RUBIES_PER_STEP = 10;

    /**
     * BuyUnlockMission (58, unsigned): short missionId (solo 1..27 / big boss 101..106) -> BuyUnlockMissionResult
     * (10042) unsigned short result (0 SUCCESS, 1 ERROR, 3 NOT_ENOUGH_MONEY). Price = 10 rubies per skipped boss
     * between the current progress and missionId - 1; pays from realMoney and stores the bought progress in
     * unlockedSoloMissionId / unlockedCoopMissionId so ArenaResult opens the boss (no cooldown).
     */
    private void handleBuyUnlockMission(ChannelHandlerContext ctx, byte[] payload) {
        int missionId = (short) new ByteReader(payload).u16();
        PlayerProfile p = profile();
        boolean solo = missionId >= 1 && missionId <= 27;
        boolean coop = missionId >= 101 && missionId <= 106;
        int progress = solo ? Math.max(0, p.curSoloMissionId()) : coop ? Math.max(100, p.curBossMissionId()) : 0;
        int price = (solo || coop) ? BOSS_UNLOCK_RUBIES_PER_STEP * (missionId - progress - 1) : 0;
        int result;
        String reason;
        if (!solo && !coop) {
            result = RESULT_ERROR;
            reason = "unknown boss missionId";
        } else if (price <= 0) {
            result = RESULT_ERROR;
            reason = "boss is already available (progress=" + progress + ")";
        } else if (p.realMoney < price) {
            result = RESULT_NOT_ENOUGH_MONEY;
            reason = "not enough rubies: need " + price + ", have " + p.realMoney;
        } else {
            result = RESULT_SUCCESS;
            p.realMoney -= price;
            if (solo) {
                p.unlockedSoloMissionId = Math.max(p.unlockedSoloMissionId, missionId - 1);
            } else {
                p.unlockedCoopMissionId = Math.max(p.unlockedCoopMissionId, missionId - 1);
            }
            store.save(p);
            reason = "ok, progress " + progress + " -> " + (missionId - 1);
        }
        LOG.info("BuyUnlockMission: missionId=" + missionId + " (" + (solo ? "solo" : coop ? "boss" : "?") + "), progress="
                + progress + ", price=" + price + " rubies, result=" + result + " (" + reason + ") -> realMoney="
                + p.realMoney + ", unlockedSoloMissionId=" + p.unlockedSoloMissionId + ", unlockedCoopMissionId="
                + p.unlockedCoopMissionId + ", curSoloMissionId=" + p.curSoloMissionId() + ", saved="
                + (result == RESULT_SUCCESS));
        send(ctx, Command.BUY_UNLOCK_MISSION_RESULT, StubPayloads.shortResult(result));
    }

    /**
     * SetName (104, unsigned): UTF name -> SetNameResult (10103, unsigned): short result (0 = success, 1 = invalid
     * name, 2 = name is already used by another local profile), byte renameAct (remaining free renames, 0 = paid UI),
     * UTF name (normalized new name on success, current name on failure — the client always applies result.name).
     * Rules mirror ChangeNameDialog/§_-tU§ and the old server: trim, length 1..20, no control/line-break characters.
     * The new name is stored in PlayerProfile.worm.name (UserProfileStructure/wormsGroup, friend lists, ConnectResult,
     * GetProfiles, SimpleProfile), the clan member record is updated and saved together with players/&lt;id&gt;.json.
     */
    private void handleSetName(ChannelHandlerContext ctx, byte[] payload) {
        String requested = new ByteReader(payload).utf();
        PlayerProfile p = profile();
        String current = p.worm.name == null || p.worm.name.isBlank() ? "Player" : p.worm.name;
        String name = requested == null ? "" : requested.strip();
        int result = SET_NAME_SUCCESS;
        String reason;
        boolean saved = false;
        if (name.isEmpty()) {
            result = SET_NAME_INVALID;
            reason = "empty";
            name = current;
        } else if (name.length() > SET_NAME_MAX_LEN) {
            result = SET_NAME_INVALID;
            reason = "too long: " + name.length() + " > " + SET_NAME_MAX_LEN;
            name = current;
        } else if (hasForbiddenNameChars(name)) {
            result = SET_NAME_INVALID;
            reason = "control character";
            name = current;
        } else if (name.equals(current)) {
            reason = "unchanged";
        } else if (nameUsedByAnotherProfile(p.id, name)) {
            result = SET_NAME_TAKEN;
            reason = "already used by another local profile";
            name = current;
        } else {
            String old = current;
            p.worm.name = name;
            Clan clan = clanOf(p);
            if (clan != null) {
                Clan.Member member = clan.member((int) p.id);
                if (member != null) {
                    member.name = name;
                    clans.save(clan);
                }
            }
            saved = store.save(p);
            reason = "renamed from \"" + old + "\"";
        }
        LOG.info("SetName: profile=" + p.id + ", requested=\"" + requested + "\", result=" + result + " (" + reason
                + "), name=\"" + name + "\", renameAct=0, saved=" + saved + " -> SetNameResult");
        send(ctx, Command.SET_NAME_RESULT, StubPayloads.setNameResult(result, 0, name));
    }

    private static boolean hasForbiddenNameChars(String name) {
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') {
                return true;
            }
        }
        return false;
    }

    /** True when another local save players/*.json already uses this name (case-insensitive, trimmed). */
    private boolean nameUsedByAnotherProfile(long selfId, String name) {
        for (long id : store.ids()) {
            if (id == selfId) {
                continue;
            }
            PlayerProfile other = store.load(id);
            String otherName = other.worm.name == null ? "" : other.worm.name.strip();
            if (otherName.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    /** ConnectResult, EnterAccount, GetAchievementsResult and ShopResult are signed automatically; Pong, JoinToChatResult, LoginError are not. */
    private void send(ChannelHandlerContext ctx, int commandId, byte[] body) {
        boolean sign = Command.isSignedResponse(commandId);
        byte[] payload = sign ? FrameCodec.withSignature(body, secretKey) : body;
        ByteBuf frame = FrameCodec.encode(commandId, payload);
        LOG.info("-> " + Command.name(commandId) + " (" + commandId + "), frameLength=" + payload.length
                + ", commandId=" + commandId + ", signature=" + (sign ? "appended" : "unsigned"));
        ctx.writeAndFlush(new BinaryWebSocketFrame(frame));
    }

    private void sendLoginError(ChannelHandlerContext ctx, int code, boolean close) {
        byte[] payload = StubPayloads.loginError(code);
        ByteBuf frame = FrameCodec.encode(Command.LOGIN_ERROR, payload);
        LOG.info("-> LoginError (" + Command.LOGIN_ERROR + "), frameLength=" + payload.length
                + ", signature=unsigned, code=" + code + (close ? ", closing connection" : ""));
        if (close) {
            ctx.writeAndFlush(new BinaryWebSocketFrame(frame)).addListener(ChannelFutureListener.CLOSE);
        } else {
            ctx.writeAndFlush(new BinaryWebSocketFrame(frame));
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        LOG.log(Level.WARNING, "exceptionCaught: remoteAddress=" + ctx.channel().remoteAddress() + ", cause=" + cause,
                cause);
        ctx.close();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        PlayerProfile p = profile;
        LOG.info("channelInactive: remoteAddress=" + ctx.channel().remoteAddress()
                + (p == null ? "" : ", profileId=" + p.id + " is OFFLINE"));
        SESSIONS.remove(this);
        this.ctx = null;
        super.channelInactive(ctx);
    }
}
