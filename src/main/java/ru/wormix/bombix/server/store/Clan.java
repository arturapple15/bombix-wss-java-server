package ru.wormix.bombix.server.store;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Persistent clan record (clans/&lt;clanId&gt;.json). Mirrors the client clan protocol structures:
 * {@code ClanTO} (header fields, treasury, medal price, cashed medals, members), {@code ClanMemberTO},
 * {@code ClanChatMessageTO}, {@code ClanNewsTO} and {@code ClanAuditActionTO}. Contains no secrets.
 */
public final class Clan {
    /** Clan member ranks (client §_-Q23§): 1 = leader, 2 = officer, 3 = soldier. */
    public static final int RANK_LEADER = 1;
    public static final int RANK_OFFICER = 2;
    public static final int RANK_SOLDIER = 3;
    /** Chat history kept per clan (ClanChatMessageTO records). */
    public static final int MAX_CHAT_MESSAGES = 50;
    /** News board entries kept per clan. */
    public static final int MAX_NEWS = 30;

    /** ClanMemberTO: one member with his clan stats, donation and permissions. */
    public static final class Member {
        public int profileId;
        public String socialProfileId = "";
        public int rank = RANK_SOLDIER;
        public String name = "Player";
        public boolean online;
        public int rating;
        public int seasonRating;
        public int oldPlace;
        public int lastLoginTime;
        public int donation;
        public int donationCurrSeason;
        public int donationPrevSeason;
        public int cashedMedals;
        public boolean expelPermit;
        public boolean muteMode;
        public long joinDate;
        public int hostProfileId;
        public int weeklyRating;
        public int yesterdayRating;

        public Member() {
        }

        public Member(int profileId, String name, int rank) {
            this.profileId = profileId;
            this.socialProfileId = String.valueOf(profileId);
            this.name = name;
            this.rank = rank;
        }
    }

    /** ClanChatMessageTO: chat line (also used for the IncomingClanMessage(7209) event). */
    public static final class ChatMessage {
        public int actionCode;
        public int logDate;
        public int publisherProfileId;
        public String publisherName = "";
        public int memberProfileId;
        public String memberName = "";
        public String params = "";
    }

    /** ClanNewsTO: one news board entry. */
    public static final class News {
        public int logDate;
        public int publisherProfileId;
        public String publisherName = "";
        public String text = "";
    }

    /** ClanAuditActionTO: audit log entry. */
    public static final class AuditAction {
        public int date;
        public int action;
        public int publisherId;
        public int memberId;
        public int param;
    }

    public int id;
    public String name = "";
    public int level = 1;
    public int rating;
    public int seasonRating;
    public int joinRating;
    public int createDate;
    /** ClanTO.emblem: uint vector written as short byte length + short count + uint32 values. */
    public final List<Integer> emblem = new ArrayList<>();
    public String description = "";
    public int reviewState;
    public int topPlace;
    public int prevSeasonTopPlace;
    public final List<Member> members = new ArrayList<>();
    public boolean isExitClosed;
    /** Clan treasury in rubies (ClanTO.treasury): grows with DonateClan, shrinks with CashMedalsClan. */
    public int treasury;
    /** Rubies paid for one medal when cashing (ClanTO.medalPrice, a byte on the wire). */
    public int medalPrice = 1;
    public int cashedMedals;
    public final List<ChatMessage> chat = new ArrayList<>();
    public final List<News> news = new ArrayList<>();
    public final List<AuditAction> audit = new ArrayList<>();

    public Clan(int id) {
        this.id = id;
    }

    public Member member(int profileId) {
        for (Member m : members) {
            if (m.profileId == profileId) {
                return m;
            }
        }
        return null;
    }

    public Member leader() {
        for (Member m : members) {
            if (m.rank == RANK_LEADER) {
                return m;
            }
        }
        return null;
    }

    /** Adds a chat message, keeping only the newest {@link #MAX_CHAT_MESSAGES}. */
    public void addChat(ChatMessage message) {
        chat.add(message);
        while (chat.size() > MAX_CHAT_MESSAGES) {
            chat.remove(0);
        }
    }

    /** Adds a news entry to the top of the board, keeping only the newest {@link #MAX_NEWS}. */
    public void addNews(News item) {
        news.add(0, item);
        while (news.size() > MAX_NEWS) {
            news.remove(news.size() - 1);
        }
    }

    public void addAudit(int action, int publisherId, int memberId, int param, int date) {
        AuditAction a = new AuditAction();
        a.date = date;
        a.action = action;
        a.publisherId = publisherId;
        a.memberId = memberId;
        a.param = param;
        audit.add(a);
        while (audit.size() > 200) {
            audit.remove(0);
        }
    }

    public Map<String, Object> toJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("id", id);
        root.put("name", name);
        root.put("level", level);
        root.put("rating", rating);
        root.put("seasonRating", seasonRating);
        root.put("joinRating", joinRating);
        root.put("createDate", createDate);
        root.put("emblem", emblem);
        root.put("description", description);
        root.put("reviewState", reviewState);
        root.put("topPlace", topPlace);
        root.put("prevSeasonTopPlace", prevSeasonTopPlace);
        root.put("isExitClosed", isExitClosed);
        root.put("treasury", treasury);
        root.put("medalPrice", medalPrice);
        root.put("cashedMedals", cashedMedals);

        List<Object> memberList = new ArrayList<>();
        for (Member m : members) {
            Map<String, Object> j = new LinkedHashMap<>();
            j.put("profileId", m.profileId);
            j.put("socialProfileId", m.socialProfileId);
            j.put("rank", m.rank);
            j.put("name", m.name);
            j.put("online", m.online);
            j.put("rating", m.rating);
            j.put("seasonRating", m.seasonRating);
            j.put("oldPlace", m.oldPlace);
            j.put("lastLoginTime", m.lastLoginTime);
            j.put("donation", m.donation);
            j.put("donationCurrSeason", m.donationCurrSeason);
            j.put("donationPrevSeason", m.donationPrevSeason);
            j.put("cashedMedals", m.cashedMedals);
            j.put("expelPermit", m.expelPermit);
            j.put("muteMode", m.muteMode);
            j.put("joinDate", m.joinDate);
            j.put("hostProfileId", m.hostProfileId);
            j.put("weeklyRating", m.weeklyRating);
            j.put("yesterdayRating", m.yesterdayRating);
            memberList.add(j);
        }
        root.put("members", memberList);

        List<Object> chatList = new ArrayList<>();
        for (ChatMessage c : chat) {
            Map<String, Object> j = new LinkedHashMap<>();
            j.put("actionCode", c.actionCode);
            j.put("logDate", c.logDate);
            j.put("publisherProfileId", c.publisherProfileId);
            j.put("publisherName", c.publisherName);
            j.put("memberProfileId", c.memberProfileId);
            j.put("memberName", c.memberName);
            j.put("params", c.params);
            chatList.add(j);
        }
        root.put("chat", chatList);

        List<Object> newsList = new ArrayList<>();
        for (News n : news) {
            Map<String, Object> j = new LinkedHashMap<>();
            j.put("logDate", n.logDate);
            j.put("publisherProfileId", n.publisherProfileId);
            j.put("publisherName", n.publisherName);
            j.put("text", n.text);
            newsList.add(j);
        }
        root.put("news", newsList);

        List<Object> auditList = new ArrayList<>();
        for (AuditAction a : audit) {
            Map<String, Object> j = new LinkedHashMap<>();
            j.put("date", a.date);
            j.put("action", a.action);
            j.put("publisherId", a.publisherId);
            j.put("memberId", a.memberId);
            j.put("param", a.param);
            auditList.add(j);
        }
        root.put("audit", auditList);
        return root;
    }

    public static Clan fromJson(Object parsed) {
        if (!(parsed instanceof Map<?, ?> raw)) {
            throw new IllegalArgumentException("Clan JSON root must be an object");
        }
        Map<String, Object> json = (Map<String, Object>) raw;
        Clan c = new Clan(num(json, "id", 0));
        c.name = str(json, "name", "");
        c.level = Math.max(1, num(json, "level", 1));
        c.rating = num(json, "rating", 0);
        c.seasonRating = num(json, "seasonRating", 0);
        c.joinRating = num(json, "joinRating", 0);
        c.createDate = num(json, "createDate", 0);
        addInts(c.emblem, json.get("emblem"));
        c.description = str(json, "description", "");
        c.reviewState = num(json, "reviewState", 0);
        c.topPlace = num(json, "topPlace", 0);
        c.prevSeasonTopPlace = num(json, "prevSeasonTopPlace", 0);
        c.isExitClosed = Boolean.TRUE.equals(json.get("isExitClosed"));
        c.treasury = num(json, "treasury", 0);
        c.medalPrice = num(json, "medalPrice", 1);
        c.cashedMedals = num(json, "cashedMedals", 0);
        if (json.get("members") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> j) {
                    Member m = new Member();
                    m.profileId = num(j, "profileId", 0);
                    m.socialProfileId = str(j, "socialProfileId", String.valueOf(m.profileId));
                    m.rank = num(j, "rank", RANK_SOLDIER);
                    m.name = str(j, "name", "Player");
                    m.online = Boolean.TRUE.equals(j.get("online"));
                    m.rating = num(j, "rating", 0);
                    m.seasonRating = num(j, "seasonRating", 0);
                    m.oldPlace = num(j, "oldPlace", 0);
                    m.lastLoginTime = num(j, "lastLoginTime", 0);
                    m.donation = num(j, "donation", 0);
                    m.donationCurrSeason = num(j, "donationCurrSeason", 0);
                    m.donationPrevSeason = num(j, "donationPrevSeason", 0);
                    m.cashedMedals = num(j, "cashedMedals", 0);
                    m.expelPermit = Boolean.TRUE.equals(j.get("expelPermit"));
                    m.muteMode = Boolean.TRUE.equals(j.get("muteMode"));
                    m.joinDate = num(j, "joinDate", 0);
                    m.hostProfileId = num(j, "hostProfileId", 0);
                    m.weeklyRating = num(j, "weeklyRating", 0);
                    m.yesterdayRating = num(j, "yesterdayRating", 0);
                    c.members.add(m);
                }
            }
        }
        if (json.get("chat") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> j) {
                    ChatMessage m = new ChatMessage();
                    m.actionCode = num(j, "actionCode", 0);
                    m.logDate = num(j, "logDate", 0);
                    m.publisherProfileId = num(j, "publisherProfileId", 0);
                    m.publisherName = str(j, "publisherName", "");
                    m.memberProfileId = num(j, "memberProfileId", 0);
                    m.memberName = str(j, "memberName", "");
                    m.params = str(j, "params", "");
                    c.chat.add(m);
                }
            }
        }
        if (json.get("news") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> j) {
                    News n = new News();
                    n.logDate = num(j, "logDate", 0);
                    n.publisherProfileId = num(j, "publisherProfileId", 0);
                    n.publisherName = str(j, "publisherName", "");
                    n.text = str(j, "text", "");
                    c.news.add(n);
                }
            }
        }
        if (json.get("audit") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> j) {
                    AuditAction a = new AuditAction();
                    a.date = num(j, "date", 0);
                    a.action = num(j, "action", 0);
                    a.publisherId = num(j, "publisherId", 0);
                    a.memberId = num(j, "memberId", 0);
                    a.param = num(j, "param", 0);
                    c.audit.add(a);
                }
            }
        }
        return c;
    }

    private static int num(Map<?, ?> map, String key, int def) {
        Object v = map.get(key);
        return v instanceof Number n ? n.intValue() : def;
    }

    private static String str(Map<?, ?> map, String key, String def) {
        Object v = map.get(key);
        return v instanceof String s ? s : def;
    }

    private static void addInts(List<Integer> target, Object value) {
        if (value instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Number n) {
                    target.add(n.intValue());
                }
            }
        }
    }
}
