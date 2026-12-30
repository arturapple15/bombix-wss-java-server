package ru.wormix.bombix.server.protocol;

/** Bombix command ids and LoginError codes (protocol 2.6.21.0). */
public final class Command {
    // Client -> server
    public static final int LOGIN = 1;
    public static final int BUY_SHOP_ITEMS = 3;
    public static final int GET_PROFILES = 5;
    public static final int START_BATTLE = 6;
    public static final int DISTRIBUTE_POINTS = 14;
    /** ResetParameters (15, unsigned): int moneyType (0 = rubies / 3 rubies, 1 = foozles / 300) resets armor/attack. */
    public static final int RESET_PARAMETERS = 15;
    /** SetName (104, unsigned): UTF name -> SetNameResult (10103): short result (0 ok, 1 invalid, 2 taken), byte renameAct, UTF name. */
    public static final int SET_NAME = 104;
    // Team (squad) management: hiring a local friend/clanmate into the team (AddToGroup), removing, toggling, reorder.
    public static final int ADD_TO_GROUP = 12;
    public static final int REMOVE_FROM_GROUP = 13;
    public static final int REORDER_GROUP = 22;
    public static final int TOGGLE_TEAM_MEMBER = 106;
    public static final int ADD_TO_GROUP_RESULT = 10013;
    public static final int REMOVE_FROM_GROUP_RESULT = 10014;
    public static final int REORDER_GROUP_RESULT = 1022;
    public static final int TOGGLE_TEAM_MEMBER_RESULT = 10106;
    public static final int PING = 16;
    public static final int GET_FRIEND_LIST_PAGE = 18;
    public static final int GET_RATING = 19;
    public static final int LOGIN_BY_PROFILE_STRING_ID = 20;
    public static final int SELECT_STUFF = 25;
    public static final int CONNECT = 27;
    public static final int BUY_RACE = 36;
    public static final int GET_WHO_PUMPED_REACTION = 46;
    public static final int BUY_REACTION_RATE = 49;
    public static final int SYNC_INVESTED_AWARD_POINTS = 57;
    public static final int BUY_UNLOCK_MISSION = 58;
    public static final int GET_FRIENDS_FOR_BOSS = 93;
    public static final int DISCONNECT = 60;
    public static final int SEARCH_THE_HOUSE = 81;
    public static final int PUMP_REACTION_RATES = 82;
    public static final int PUMP_REACTION_RATE = 83;
    public static final int END_BATTLE = 84;
    public static final int GET_REAGENTS_FOR_PROFILE = 85;
    public static final int UPGRADE_WEAPON = 86;
    public static final int DOWNGRADE_WEAPON = 88;
    public static final int ASSEMBLE_EQUIP = 99;
    public static final int END_TURN = 120;
    public static final int CRASH_LOG = 138;
    public static final int JOIN_TO_CHAT = 301;
    public static final int POST_TO_CHAT = 302;
    public static final int LEAVE_FROM_CHAT = 303;
    public static final int GET_ARENA = 708;
    public static final int GET_ACHIEVEMENTS = 3002;
    public static final int INCREASE_ACHIEVEMENTS = 3003;
    /** ChooseBonusItem (3005, signed): int itemId -> signed ChooseBonusItemResult (13006) short result + int itemId. */
    public static final int CHOOSE_BONUS_ITEM = 3005;
    /** BuyResetBonusItems (3010, signed): int requestNum -> signed BuyResetBonusItemsResult (13010). */
    public static final int BUY_RESET_BONUS_ITEMS = 3010;
    // PvP battle server (plain TCP 60802, same frames/MD5 as WSS): super-boss ("heroic") fights start here.
    public static final int PVP_CREATE_BATTLE_REQUEST = 1001;
    public static final int PVP_JOIN_TO_BATTLE = 1002;
    public static final int PVP_REJECT_BATTLE_OFFER = 1003;
    public static final int PVP_CANCEL_BATTLE = 1004;
    public static final int PVP_DROP_PLAYER = 1006;
    public static final int PVP_ACTION_EX = 1007;
    public static final int PVP_WIDEN_SEARCH = 1008;
    public static final int PVP_END_TURN = 1014;
    public static final int PVP_RECONNECT_TO_BATTLE = 1015;
    public static final int PVP_END_TURN_RESPONSE = 1017;
    public static final int PVP_RETRY_COMMAND_REQUEST_CLIENT = 1018;
    public static final int PVP_START_TURN = 1019;
    public static final int PVP_END_BATTLE = 1021;
    public static final int PVP_READY_FOR_BATTLE = 1023;
    public static final int PVP_START_BATTLE = 2001;
    public static final int PVP_CALL_TO_BATTLE = 2002;
    public static final int PVP_BATTLE_CREATION_FAILURE = 2003;
    public static final int PVP_BATTLE_LOGIN_ERROR = 2004;
    public static final int PVP_BATTLE_CREATED = 2006;
    public static final int PVP_SYSTEM_MESSAGE = 2021;
    public static final int STEAM_TRANSACTION_INIT_REQUEST = 6001;
    public static final int STEAM_TRANSACTION_COMMIT_REQUEST = 6003;
    public static final int STEAM_PRODUCTS_INFO_REQUEST = 6005;

    // Clans (ClanMessages: requests 7000+, responses 17000+, event 7100+); all unsigned
    public static final int GET_JOIN_CLANS_MAIN = 98;
    public static final int CLAN_LOGIN = 7001;
    public static final int CLAN_LOGIN_CREATE = 7002;
    public static final int CLAN_LOGIN_JOIN = 7003;
    public static final int CLAN_LOGOUT = 7007;
    public static final int CLAN_DELETE = 7011;
    public static final int CLAN_INVITE = 7102;
    public static final int CLAN_EXPEL = 7104;
    public static final int CLAN_QUIT = 7105;
    public static final int CLAN_PROMOTE_RANK = 7106;
    public static final int CLAN_LOWER_RANK = 7107;
    public static final int CLAN_INCREASE_LEVEL = 7108;
    public static final int CLAN_POST_TO_CHAT = 7109;
    public static final int CLAN_POST_NEWS = 7110;
    public static final int CLAN_SUMMARY = 7112;
    public static final int CLAN_LIST = 7113;
    public static final int CLAN_RENAME = 7114;
    public static final int CLAN_CHANGE_EMBLEM = 7115;
    public static final int CLAN_CHANGE_DESCRIPTION = 7116;
    public static final int CLAN_TOP = 7117;
    public static final int CLAN_CHANGE_REVIEW_STATE = 7118;
    public static final int CLAN_UPDATE = 7119;
    public static final int CLAN_CHANGE_JOIN_RATING = 7120;
    public static final int CLAN_DONATE = 7121;
    public static final int CLAN_CLOSE_EXIT = 7122;
    public static final int CLAN_CHANGE_MEDAL_PRICE = 7123;
    public static final int CLAN_CASH_MEDALS = 7124;
    public static final int CLAN_AUDIT_ACTIONS = 7125;
    public static final int CLAN_SET_EXPEL_PERMIT = 7127;
    public static final int CLAN_SET_MUTE_MODE = 7128;

    // Server -> client
    public static final int CONNECT_RESULT = 1027;
    public static final int STEAM_TRANSACTION_INIT_RESPONSE = 6002;
    public static final int STEAM_TRANSACTION_COMMIT_RESPONSE = 6004;
    public static final int STEAM_PRODUCTS_INFO_RESPONSE = 6006;
    public static final int GET_RATING_RESULT = 10019;
    public static final int SEARCH_THE_HOUSE_RESULT = 10021;
    public static final int SELECT_STUFF_RESULT = 10022;
    public static final int BUY_RACE_RESULT = 10028;
    public static final int PUMP_REACTION_RATE_RESULT = 10032;
    public static final int PUMP_REACTION_RATES_RESULT = 10033;
    public static final int WHO_PUMPED_REACTION_RESULT = 10034;
    public static final int BUY_REACTION_RATE_RESULT = 10037;
    public static final int ENTER_ACCOUNT = 10001;
    public static final int SHOP_RESULT = 10003;
    public static final int PROFILES_RESULT = 10005;
    public static final int REAGENTS_FOR_PROFILE = 10085;
    public static final int UPGRADE_WEAPON_RESULT = 10086;
    public static final int DOWNGRADE_WEAPON_RESULT = 10088;
    public static final int ASSEMBLE_EQUIP_RESULT = 10099;
    public static final int END_TURN_RESPONSE = 10120;
    public static final int ARENA_RESULT = 10004;
    public static final int SET_NAME_RESULT = 10103;
    public static final int DISTRIBUTE_POINTS_RESULT = 10015;
    public static final int RESET_PARAMETERS_RESULT = 10016;
    public static final int SYNC_INVESTED_AWARD_POINTS_RESULT = 10041;
    public static final int BUY_UNLOCK_MISSION_RESULT = 10042;
    public static final int START_BATTLE_RESULT = 10006;
    public static final int GET_FRIEND_LIST_PAGE_RESULT = 10018;
    public static final int GET_ACHIEVEMENTS_RESULT = 13003;
    public static final int INCREASE_ACHIEVEMENT_RESULT = 13004;
    public static final int CHOOSE_BONUS_ITEM_RESULT = 13006;
    public static final int BUY_RESET_BONUS_ITEMS_RESULT = 13010;
    public static final int LOGIN_ERROR = 10002;
    public static final int PONG = 10017;
    public static final int USER_IS_BANNED = 10023;
    public static final int JOIN_TO_CHAT_RESULT = 10301;
    public static final int END_BATTLE_RESULT = 10121;
    public static final int CHAT_MESSAGE_EVENT = 10302;
    public static final int GET_FRIENDS_FOR_BOSS_RESULT = 1093;
    public static final int GET_JOIN_CLANS_MAIN_RESULT = 1098;
    public static final int CLAN_LOGIN_RESULT = 17001;
    public static final int CLAN_LOGIN_ERROR = 17003;
    public static final int CLAN_DELETE_RESULT = 17011;
    public static final int CLAN_INVITE_RESULT = 17102;
    public static final int CLAN_EXPEL_RESULT = 17104;
    public static final int CLAN_QUIT_RESULT = 17105;
    public static final int CLAN_PROMOTE_RESULT = 17106;
    public static final int CLAN_LOWER_RESULT = 17107;
    public static final int CLAN_INCREASE_LEVEL_RESULT = 17108;
    public static final int CLAN_POST_TO_CHAT_RESULT = 17109;
    public static final int CLAN_POST_NEWS_RESULT = 17110;
    public static final int CLAN_SUMMARY_RESULT = 17112;
    public static final int CLAN_LIST_RESULT = 17113;
    public static final int CLAN_RENAME_RESULT = 17114;
    public static final int CLAN_CHANGE_EMBLEM_RESULT = 17115;
    public static final int CLAN_CHANGE_DESCRIPTION_RESULT = 17116;
    public static final int CLAN_TOP_RESULT = 17117;
    public static final int CLAN_CHANGE_JOIN_RATING_RESULT = 17120;
    public static final int CLAN_DONATE_RESULT = 17121;
    public static final int CLAN_CLOSE_EXIT_RESULT = 17122;
    public static final int CLAN_CHANGE_MEDAL_PRICE_RESULT = 17123;
    public static final int CLAN_CASH_MEDALS_RESULT = 17124;
    public static final int CLAN_AUDIT_RESULT = 17125;
    public static final int CLAN_SET_EXPEL_PERMIT_RESULT = 17127;
    public static final int CLAN_SET_MUTE_MODE_RESULT = 17128;
    public static final int CLAN_CHAT_MESSAGE_EVENT = 7209;
    /** Server -> client: clan invite push (InviteFriendToClanBinarySerializer, short 1 + ClanInviteStructure). */
    public static final int INVITE_FRIEND_TO_CLAN = 94;

    // LoginError.code values
    public static final int ERR_PROFILACTIC_WORK = 0;
    public static final int ERR_INCORRECT_KEY = 1;
    public static final int ERR_ALREADY_IN_GAME = 2;
    public static final int ERR_INTERNAL = 3;
    public static final int ERR_BAN = 4;
    public static final int ERR_INCORRECT_PROTOCOL_VERSION = 6;
    public static final int ERR_SERVER_IS_STARTING = 7;
    public static final int ERR_NOT_IN_WHITE_LIST = 8;

    private Command() {
    }

    /** Signed client commands: the last 16 bytes of the body are MD5(body + secretKey). */
    public static boolean isSignedRequest(int commandId) {
        return commandId == LOGIN || commandId == LOGIN_BY_PROFILE_STRING_ID || commandId == CONNECT
                || commandId == GET_PROFILES
                || commandId == GET_ACHIEVEMENTS || commandId == INCREASE_ACHIEVEMENTS || commandId == END_BATTLE
                || commandId == SEARCH_THE_HOUSE || commandId == PUMP_REACTION_RATES || commandId == PUMP_REACTION_RATE
                || commandId == END_TURN || commandId == STEAM_TRANSACTION_COMMIT_REQUEST
                || commandId == CHOOSE_BONUS_ITEM || commandId == SYNC_INVESTED_AWARD_POINTS
                || commandId == BUY_RESET_BONUS_ITEMS
                || commandId == PVP_CREATE_BATTLE_REQUEST || commandId == PVP_JOIN_TO_BATTLE
                || commandId == PVP_REJECT_BATTLE_OFFER || commandId == PVP_CANCEL_BATTLE
                || commandId == PVP_DROP_PLAYER || commandId == PVP_ACTION_EX || commandId == PVP_WIDEN_SEARCH
                || commandId == PVP_END_TURN || commandId == PVP_RECONNECT_TO_BATTLE
                || commandId == PVP_END_TURN_RESPONSE || commandId == PVP_RETRY_COMMAND_REQUEST_CLIENT
                || commandId == PVP_READY_FOR_BATTLE;
    }

    /** Signed server responses (the client checks them with В§_-WCВ§.isSecure). */
    public static boolean isSignedResponse(int commandId) {
        return commandId == CONNECT_RESULT || commandId == ENTER_ACCOUNT || commandId == GET_ACHIEVEMENTS_RESULT
                || commandId == INCREASE_ACHIEVEMENT_RESULT || commandId == SHOP_RESULT
                || commandId == START_BATTLE_RESULT || commandId == END_BATTLE_RESULT
                || commandId == SEARCH_THE_HOUSE_RESULT || commandId == STEAM_TRANSACTION_COMMIT_RESPONSE
                || commandId == SELECT_STUFF_RESULT || commandId == BUY_RACE_RESULT
                || commandId == UPGRADE_WEAPON_RESULT || commandId == DOWNGRADE_WEAPON_RESULT
                || commandId == ASSEMBLE_EQUIP_RESULT || commandId == CHOOSE_BONUS_ITEM_RESULT
                || commandId == BUY_RESET_BONUS_ITEMS_RESULT;
    }

    public static String name(int commandId) {
        return switch (commandId) {
            case LOGIN -> "Login";
            case BUY_SHOP_ITEMS -> "BuyShopItems";
            case GET_PROFILES -> "GetProfiles";
            case START_BATTLE -> "StartBattle";
        case ADD_TO_GROUP -> "AddToGroup";
        case REMOVE_FROM_GROUP -> "RemoveFromGroup";
        case REORDER_GROUP -> "ReorderGroup";
        case TOGGLE_TEAM_MEMBER -> "ToggleTeamMember";
        case ADD_TO_GROUP_RESULT -> "AddToGroupResult";
        case REMOVE_FROM_GROUP_RESULT -> "RemoveFromGroupResult";
        case REORDER_GROUP_RESULT -> "ReorderGroupResult";
        case TOGGLE_TEAM_MEMBER_RESULT -> "ToggleTeamMemberResult";
        case PVP_CREATE_BATTLE_REQUEST -> "PvpCreateBattleRequest";
        case PVP_JOIN_TO_BATTLE -> "PvpJoinToBattle";
        case PVP_REJECT_BATTLE_OFFER -> "PvpRejectBattleOffer";
        case PVP_CANCEL_BATTLE -> "PvpCancelBattle";
        case PVP_DROP_PLAYER -> "PvpDropPlayer";
        case PVP_ACTION_EX -> "PvpActionEx";
        case PVP_WIDEN_SEARCH -> "PvpWidenSearch";
        case PVP_END_TURN -> "PvpEndTurn";
        case PVP_RECONNECT_TO_BATTLE -> "PvpReconnectToBattle";
        case PVP_END_TURN_RESPONSE -> "PvpEndTurnResponse";
        case PVP_RETRY_COMMAND_REQUEST_CLIENT -> "PvpRetryCommandRequestClient";
        case PVP_START_TURN -> "PvpStartTurn";
        case PVP_END_BATTLE -> "PvpEndBattle";
        case PVP_READY_FOR_BATTLE -> "PvpReadyForBattle";
        case PVP_START_BATTLE -> "PvpStartBattle";
        case PVP_CALL_TO_BATTLE -> "PvpCallToBattle";
        case PVP_BATTLE_CREATION_FAILURE -> "PvpBattleCreationFailure";
        case PVP_BATTLE_LOGIN_ERROR -> "PvpBattleLoginError";
        case PVP_BATTLE_CREATED -> "PvpBattleCreated";
        case PVP_SYSTEM_MESSAGE -> "PvpSystemMessage";
            case DISTRIBUTE_POINTS -> "DistributePoints";
            case RESET_PARAMETERS -> "ResetParameters";
            case SET_NAME -> "SetName";
            case SYNC_INVESTED_AWARD_POINTS -> "SyncInvestedAwardPoints";
            case BUY_UNLOCK_MISSION -> "BuyUnlockMission";
            case CHOOSE_BONUS_ITEM -> "ChooseBonusItem";
            case BUY_RESET_BONUS_ITEMS -> "BuyResetBonusItems";
            case PING -> "Ping";
            case GET_FRIEND_LIST_PAGE -> "GetFriendListPage";
            case GET_RATING -> "GetRating";
            case LOGIN_BY_PROFILE_STRING_ID -> "LoginByProfileStringId";
            case SELECT_STUFF -> "SelectStuff";
            case CONNECT -> "Connect";
            case BUY_RACE -> "BuyRace";
            case GET_WHO_PUMPED_REACTION -> "GetWhoPumpedReaction";
            case BUY_REACTION_RATE -> "BuyReactionRate";
            case GET_FRIENDS_FOR_BOSS -> "GetFriendsForBoss";
            case DISCONNECT -> "Disconnect";
            case SEARCH_THE_HOUSE -> "SearchTheHouse";
            case PUMP_REACTION_RATES -> "PumpReactionRates";
            case PUMP_REACTION_RATE -> "PumpReactionRate";
            case END_BATTLE -> "EndBattle";
            case GET_REAGENTS_FOR_PROFILE -> "GetReagentsForProfile";
            case UPGRADE_WEAPON -> "UpgradeWeapon";
            case DOWNGRADE_WEAPON -> "DowngradeWeapon";
            case ASSEMBLE_EQUIP -> "AssembleEquip";
            case END_TURN -> "EndTurn";
            case CRASH_LOG -> "CrashLog";
            case JOIN_TO_CHAT -> "JoinToChat";
            case POST_TO_CHAT -> "PostToChat";
            case LEAVE_FROM_CHAT -> "LeaveFromChat";
            case GET_ARENA -> "GetArena";
            case GET_ACHIEVEMENTS -> "GetAchievements";
            case INCREASE_ACHIEVEMENTS -> "IncreaseAchievements";
            case STEAM_TRANSACTION_INIT_REQUEST -> "SteamTransactionInitRequest";
            case STEAM_TRANSACTION_COMMIT_REQUEST -> "SteamTransactionCommitRequest";
            case STEAM_PRODUCTS_INFO_REQUEST -> "SteamProductsInfoRequest";
            case CONNECT_RESULT -> "ConnectResult";
            case STEAM_TRANSACTION_INIT_RESPONSE -> "SteamTransactionInitResponse";
            case STEAM_TRANSACTION_COMMIT_RESPONSE -> "SteamTransactionCommitResponse";
            case STEAM_PRODUCTS_INFO_RESPONSE -> "SteamProductsInfoResponse";
            case GET_RATING_RESULT -> "GetRatingResult";
            case SEARCH_THE_HOUSE_RESULT -> "SearchTheHouseResult";
            case SELECT_STUFF_RESULT -> "SelectStuffResult";
            case BUY_RACE_RESULT -> "BuyRaceResult";
            case PUMP_REACTION_RATE_RESULT -> "PumpReactionRateResult";
            case PUMP_REACTION_RATES_RESULT -> "PumpReactionRatesResult";
            case WHO_PUMPED_REACTION_RESULT -> "WhoPumpedReactionResult";
            case BUY_REACTION_RATE_RESULT -> "BuyReactionRateResult";
            case ENTER_ACCOUNT -> "EnterAccount";
            case SHOP_RESULT -> "ShopResult";
            case PROFILES_RESULT -> "ProfilesResult";
            case REAGENTS_FOR_PROFILE -> "ReagentsForProfile";
            case UPGRADE_WEAPON_RESULT -> "UpgradeWeaponResult";
            case DOWNGRADE_WEAPON_RESULT -> "DowngradeWeaponResult";
            case ASSEMBLE_EQUIP_RESULT -> "AssembleEquipResult";
            case ARENA_RESULT -> "ArenaResult";
            case SET_NAME_RESULT -> "SetNameResult";
            case DISTRIBUTE_POINTS_RESULT -> "DistributePointsResult";
            case RESET_PARAMETERS_RESULT -> "ResetParametersResult";
            case SYNC_INVESTED_AWARD_POINTS_RESULT -> "SyncInvestedAwardPointsResult";
            case BUY_UNLOCK_MISSION_RESULT -> "BuyUnlockMissionResult";
            case CHOOSE_BONUS_ITEM_RESULT -> "ChooseBonusItemResult";
            case BUY_RESET_BONUS_ITEMS_RESULT -> "BuyResetBonusItemsResult";
            case START_BATTLE_RESULT -> "StartBattleResult";
            case END_BATTLE_RESULT -> "EndBattleResult";
            case END_TURN_RESPONSE -> "EndTurnResponse";
            case CHAT_MESSAGE_EVENT -> "ChatMessageEvent";
            case GET_FRIEND_LIST_PAGE_RESULT -> "GetFriendListPageResult";
            case GET_ACHIEVEMENTS_RESULT -> "GetAchievementsResult";
            case INCREASE_ACHIEVEMENT_RESULT -> "IncreaseAchievementResult";
            case LOGIN_ERROR -> "LoginError";
            case PONG -> "Pong";
            case USER_IS_BANNED -> "UserIsBanned";
            case JOIN_TO_CHAT_RESULT -> "JoinToChatResult";
            case GET_FRIENDS_FOR_BOSS_RESULT -> "GetFriendsForBossResult";
            case GET_JOIN_CLANS_MAIN -> "GetJoinClansMainRequest";
            case CLAN_LOGIN -> "LoginClan";
            case CLAN_LOGIN_CREATE -> "LoginCreateClan";
            case CLAN_LOGIN_JOIN -> "LoginJoinClan";
            case CLAN_LOGOUT -> "LogoutClan";
            case CLAN_DELETE -> "DeleteClan";
            case CLAN_INVITE -> "InviteToClan";
            case CLAN_EXPEL -> "ExpelFromClan";
            case CLAN_QUIT -> "QuitClan";
            case CLAN_PROMOTE_RANK -> "PromoteRankInClan";
            case CLAN_LOWER_RANK -> "LowerRankInClan";
            case CLAN_INCREASE_LEVEL -> "IncreaseLevelClan";
            case CLAN_POST_TO_CHAT -> "PostToClanChat";
            case CLAN_POST_NEWS -> "PostClanNews";
            case CLAN_SUMMARY -> "ClanSummary";
            case CLAN_LIST -> "ListClans";
            case CLAN_RENAME -> "RenameClan";
            case CLAN_CHANGE_EMBLEM -> "ChangeClanEmblem";
            case CLAN_CHANGE_DESCRIPTION -> "ChangeClanDescription";
            case CLAN_TOP -> "TopClans";
            case CLAN_CHANGE_REVIEW_STATE -> "ChangeClanReviewState";
            case CLAN_UPDATE -> "UpdateClan";
            case CLAN_CHANGE_JOIN_RATING -> "ChangeClanJoinRating";
            case CLAN_DONATE -> "DonateClan";
            case CLAN_CLOSE_EXIT -> "CloseExitClan";
            case CLAN_CHANGE_MEDAL_PRICE -> "ChangeClanMedalPrice";
            case CLAN_CASH_MEDALS -> "CashMedalsClan";
            case CLAN_AUDIT_ACTIONS -> "AuditActions";
            case CLAN_SET_EXPEL_PERMIT -> "SetExpelPermit";
            case CLAN_SET_MUTE_MODE -> "SetMuteMode";
            case GET_JOIN_CLANS_MAIN_RESULT -> "GetJoinClansMainResponse";
            case CLAN_LOGIN_RESULT -> "LoginClanEnterAccount";
            case CLAN_LOGIN_ERROR -> "LoginClanErrorResponse";
            case CLAN_DELETE_RESULT -> "DeleteClanResponse";
            case CLAN_INVITE_RESULT -> "InviteToClanResponse";
            case CLAN_EXPEL_RESULT -> "ExpelFromClanResponse";
            case CLAN_QUIT_RESULT -> "QuitClanResponse";
            case CLAN_PROMOTE_RESULT -> "PromoteRankInClanResponse";
            case CLAN_LOWER_RESULT -> "LowerRankInClanResponse";
            case CLAN_INCREASE_LEVEL_RESULT -> "IncreaseLevelClanResponse";
            case CLAN_POST_TO_CHAT_RESULT -> "PostToClanChatResponse";
            case CLAN_POST_NEWS_RESULT -> "PostClanNewsResponse";
            case CLAN_SUMMARY_RESULT -> "ClanSummaryResponse";
            case CLAN_LIST_RESULT -> "ListClansResponse";
            case CLAN_RENAME_RESULT -> "RenameClanResponse";
            case CLAN_CHANGE_EMBLEM_RESULT -> "ChangeClanEmblemResponse";
            case CLAN_CHANGE_DESCRIPTION_RESULT -> "ChangeClanDescriptionResponse";
            case CLAN_TOP_RESULT -> "TopClansResponse";
            case CLAN_CHANGE_JOIN_RATING_RESULT -> "ChangeClanJoinRatingResponse";
            case CLAN_DONATE_RESULT -> "DonateClanResponse";
            case CLAN_CLOSE_EXIT_RESULT -> "CloseExitClanResponse";
            case CLAN_CHANGE_MEDAL_PRICE_RESULT -> "ChangeClanMedalPriceResponse";
            case CLAN_CASH_MEDALS_RESULT -> "CashMedalsClanResponse";
            case CLAN_AUDIT_RESULT -> "AuditActionsResponse";
            case CLAN_SET_EXPEL_PERMIT_RESULT -> "SetExpelPermitResponse";
            case CLAN_SET_MUTE_MODE_RESULT -> "SetMuteModeResponse";
            case CLAN_CHAT_MESSAGE_EVENT -> "IncomingClanMessage";
            case INVITE_FRIEND_TO_CLAN -> "InviteFriendToClan";
            default -> "Command#" + commandId;
        };
    }
}
