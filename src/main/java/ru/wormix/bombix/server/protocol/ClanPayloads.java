package ru.wormix.bombix.server.protocol;

import ru.wormix.bombix.server.store.Clan;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Hand-built bodies for the clan protocol (all clan responses are unsigned). Field order follows the client
 * deserializers in serialization/clans: ClanTO, ClanMemberTO, ClanChatMessageTO, ClanNewsTO, ClanAuditActionTO,
 * TopClansResponse, ListClansResponse, ClanSummaryResponse, LoginClanEnterAccount, IncomingClanMessage, ...
 */
public final class ClanPayloads {
    /** ClanServiceResult codes. */
    public static final int OK = 0;
    public static final int ERR_ACCESS_DENIED = 102;
    public static final int ERR_INVALID_CLAN_NAME = 103;
    public static final int ERR_INVALID_ARGUMENT = 104;
    public static final int ERR_NOT_ENOUGH_MONEY = 105;
    public static final int ERR_REQUIREMENTS_FAILURE = 106;
    public static final int ERR_NOT_FOUND = 109;
    public static final int ERR_INVALID_STATE = 111;
    public static final int ERR_NOT_ENOUGH_TREAS = 112;
    public static final int ERR_NOT_ENOUGH_RATING = 114;
    public static final int ERR_ALREADY_IN_CLAN = 201;
    public static final int ERR_NOT_IN_CLAN = 202;
    public static final int ERR_CLAN_SIZE_LIMIT = 203;
    public static final int ERR_REPEATED_INVITE = 206;
    public static final int ERR_CLAN_NAME_EXISTS = 207;
    public static final int ERR_CLAN_LOCKED = 208;

    private ClanPayloads() {
    }

    private static byte[] fields(Function<ByteWriter, ByteWriter> writer) {
        return writer.apply(new ByteWriter()).toByteArray();
    }

    /** Length-prefixed structure (SerializationUtils.readStructure): short length + fields. */
    private static void structure(ByteWriter out, byte[] fields) {
        out.u16(fields.length).bytes(fields);
    }

    /** Structure vector (SerializationUtils.readStructureVector): short count + (short length + fields) each. */
    private static <T> void structureVector(ByteWriter out, List<T> items, Function<T, byte[]> toFields) {
        out.u16(items.size());
        for (T item : items) {
            byte[] f = toFields.apply(item);
            out.u16(f.length).bytes(f);
        }
    }

    /** Emblem vector: short byte length + uint vector (short count + uint32 per value). */
    private static void emblem(ByteWriter out, List<Integer> values) {
        out.u16(2 + values.size() * 4).u16(values.size());
        for (int v : values) {
            out.u32(v);
        }
    }

    /** ClanMemberTO: 20 fields in ClanMemberTOBinarySerializer order. */
    public static byte[] memberTO(Clan clan, Clan.Member m) {
        return fields(w -> w
                .i32(m.profileId)
                .utf(m.socialProfileId)
                .i32(clan.id)
                .u16(m.rank)
                .utf(m.name)
                .bool(m.online)
                .i32(m.rating)
                .i32(m.seasonRating)
                .i32(m.oldPlace)
                .i32(m.lastLoginTime)
                .i32(m.donation)
                .i32(m.donationCurrSeason)
                .i32(m.donationPrevSeason)
                .i32(m.cashedMedals)
                .bool(m.expelPermit)
                .bool(m.muteMode)
                .u32(m.joinDate)
                .i32(m.hostProfileId)
                .i32(m.weeklyRating)
                .i32(m.yesterdayRating));
    }

    /**
     * ClanTO fields (ClanTOBinarySerializer): id, name, level, size, rating, seasonRating, joinRating, createDate,
     * emblem (short byte length + uint vector), description, reviewState, topPlace, prevSeasonTopPlace, members
     * (structure vector), isExitClosed, treasury, medalPrice (byte), cashedMedals.
     */
    public static byte[] clanTO(Clan clan, boolean withMembers) {
        ByteWriter out = new ByteWriter()
                .i32(clan.id)
                .utf(clan.name)
                .i32(clan.level)
                .i32(clan.members.size())
                .i32(clan.rating)
                .i32(clan.seasonRating)
                .i32(clan.joinRating)
                .i32(clan.createDate);
        emblem(out, clan.emblem);
        out.utf(clan.description)
                .u16(clan.reviewState)
                .i32(clan.topPlace)
                .i32(clan.prevSeasonTopPlace);
        structureVector(out, withMembers ? clan.members : List.of(), m -> memberTO(clan, m));
        return out.bool(clan.isExitClosed)
                .i32(clan.treasury)
                .u8(clan.medalPrice)
                .i32(clan.cashedMedals)
                .toByteArray();
    }

    /** ClanChatMessageTO: actionCode, logDate, publisher(socialId, profileId, name), member(...), params. */
    public static byte[] chatMessageTO(Clan.ChatMessage c) {
        return fields(w -> w
                .i32(c.actionCode)
                .i32(c.logDate)
                .u16(StubPayloads.STEAM_SOCIAL_SERVER_CODE)
                .i32(c.publisherProfileId)
                .utf(c.publisherName)
                .u16(StubPayloads.STEAM_SOCIAL_SERVER_CODE)
                .i32(c.memberProfileId)
                .utf(c.memberName)
                .utf(c.params));
    }

    /** ClanNewsTO: logDate, publisherSocialId, publisherProfileId, publisherName, text. */
    public static byte[] newsTO(Clan.News n) {
        return fields(w -> w
                .i32(n.logDate)
                .u16(StubPayloads.STEAM_SOCIAL_SERVER_CODE)
                .i32(n.publisherProfileId)
                .utf(n.publisherName)
                .utf(n.text));
    }

    /** ClanAuditActionTO: date, action (short), publisherId, memberId, param. */
    public static byte[] auditTO(Clan.AuditAction a) {
        return fields(w -> w.i32(a.date).u16(a.action).i32(a.publisherId).i32(a.memberId).i32(a.param));
    }

    /**
     * ClanMemberStructure for UserProfileStructure.clanMember (sent as a length-prefixed structure in EnterAccount).
     * Never null on the wire: the client's ClanUtil.fillUserProfileByClan dereferences profile.clanMember, so a
     * profile without a clan gets a zeroed structure (clanId = 0 -> UserProfile.inClan() == false).
     */
    public static byte[] clanMemberStructure(Clan clan, Clan.Member m) {
        if (clan == null || m == null) {
            return new ByteWriter().u16(0).i32(0).utf("").u16(0).i32(0).i32(0).u16(0).i32(0).toByteArray();
        }
        // Steam build layout: rank short, clanId int, clanName UTF, emblem (short byteLen + uint vector),
        // clanRating int, clanSeasonRating int, reviewState short, prevSeasonTopPlace int. (The decompiled dump
        // has an extra short before the emblem; the real Steam client does not — with it EnterAccount hangs.)
        ByteWriter out = new ByteWriter().u16(m.rank).i32(clan.id).utf(clan.name);
        emblem(out, clan.emblem);
        return out.i32(clan.rating).i32(clan.seasonRating).u16(clan.reviewState).i32(clan.prevSeasonTopPlace)
                .toByteArray();
    }

    /** TopClansResponse (17117): result, ClanTO[] topClans, int[] oldPlaces, rating, oldPlace, playerClanPosition, dates, seasonId. */
    public static byte[] topClansResponse(int result, List<Clan> clans, List<Integer> oldPlaces, int rating,
                                          int oldPlace, int playerClanPosition, int startSeasonDate,
                                          int finishSeasonDate, int seasonId) {
        ByteWriter out = new ByteWriter().u16(result);
        structureVector(out, clans, c -> clanTO(c, false));
        out.u16(oldPlaces.size());
        for (int place : oldPlaces) {
            out.i32(place);
        }
        return out.i32(rating).i32(oldPlace).i32(playerClanPosition).u32(startSeasonDate)
                .u32(finishSeasonDate).i32(seasonId).toByteArray();
    }

    /** ListClansResponse (17113): result + ClanTO[] clans. */
    public static byte[] listClansResponse(int result, List<Clan> clans) {
        ByteWriter out = new ByteWriter().u16(result);
        structureVector(out, clans, c -> clanTO(c, false));
        return out.toByteArray();
    }

    /** GetJoinClansMainResponse (1098): ClanTO[] clans (no result code). */
    public static byte[] getJoinClansMainResponse(List<Clan> clans) {
        ByteWriter out = new ByteWriter();
        structureVector(out, clans, c -> clanTO(c, false));
        return out.toByteArray();
    }

    /** ClanSummaryResponse (17112): result; unless ERR_NOT_FOUND (109) also the ClanTO structure with members. */
    public static byte[] clanSummaryResponse(int result, Clan clan) {
        ByteWriter out = new ByteWriter().u16(result);
        if (result != ERR_NOT_FOUND) {
            structure(out, clanTO(clan, true));
        }
        return out.toByteArray();
    }

    /**
     * LoginClanEnterAccount (17001): short result, ClanTO structure, chat ClanChatMessageTO[] (vector),
     * newsBoard ClanNewsTO[] (vector), startSeasonDate int, finishSeasonDate int.
     */
    public static byte[] loginClanEnterAccount(int result, Clan clan, int startSeasonDate, int finishSeasonDate) {
        ByteWriter out = new ByteWriter().u16(result);
        structure(out, clanTO(clan, true));
        structureVector(out, clan.chat, ClanPayloads::chatMessageTO);
        structureVector(out, clan.news, ClanPayloads::newsTO);
        return out.i32(startSeasonDate).i32(finishSeasonDate).toByteArray();
    }

    /** LoginClanErrorResponse (17003): short serviceResult. */
    public static byte[] loginClanError(int result) {
        return new ByteWriter().u16(result).toByteArray();
    }

    /** Simple clan response with only a short serviceResult (chat/news/donate/quit/...). */
    public static byte[] clanResult(int result) {
        return new ByteWriter().u16(result).toByteArray();
    }

    /** DeleteClanResponse (17011): short serviceResult, int comeback (rubies returned to the leader). */
    public static byte[] deleteClanResponse(int result, int comeback) {
        return new ByteWriter().u16(result).i32(comeback).toByteArray();
    }

    /** ExpelFromClanResponse (17104): short serviceResult, int profileId. */
    public static byte[] expelResponse(int result, int profileId) {
        return new ByteWriter().u16(result).i32(profileId).toByteArray();
    }

    /** PromoteRankInClanResponse (17106) / LowerRankInClanResponse (17107): short result, int profileId, short rank. */
    public static byte[] rankResponse(int result, int profileId, int rank) {
        return new ByteWriter().u16(result).i32(profileId).u16(rank).toByteArray();
    }

    /** IncreaseLevelClanResponse (17108): short serviceResult, int level. */
    public static byte[] increaseLevelResponse(int result, int level) {
        return new ByteWriter().u16(result).i32(level).toByteArray();
    }

    /** InviteToClanResponse (17102): short result, int interopCode, ClanInviteTO[] invites {clanId, profileId, inviteDate}. */
    public static byte[] inviteResponse(int result, int interopCode, List<int[]> invites) {
        ByteWriter out = new ByteWriter().u16(result).i32(interopCode).u16(invites.size());
        for (int[] invite : invites) {
            out.u16(12).i32(invite[0]).i32(invite[1]).i32(invite[2]); // short length + ClanInviteTOBinarySerializer fields
        }
        return out.toByteArray();
    }

    /** AuditActionsResponse (17125): short result + ClanAuditActionTO[] actions. */
    public static byte[] auditActionsResponse(int result, List<Clan.AuditAction> actions) {
        ByteWriter out = new ByteWriter().u16(result);
        structureVector(out, actions, ClanPayloads::auditTO);
        return out.toByteArray();
    }

    /**
     * IncomingClanMessage (7209): the deserializer reads an unsigned short length and then the ClanChatMessageTO
     * fields, i.e. exactly a length-prefixed ClanChatMessageTO.
     */
    public static byte[] incomingClanMessage(Clan.ChatMessage message) {
        byte[] fields = chatMessageTO(message);
        return new ByteWriter().u16(fields.length).bytes(fields).toByteArray();
    }

    /** Helper for tests/logs: copies a list of clan ids. */
    public static List<Integer> ids(List<Clan> clans) {
        List<Integer> ids = new ArrayList<>();
        for (Clan c : clans) {
            ids.add(c.id);
        }
        return ids;
    }
}
