package ru.wormix.bombix.server.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClanStoreTest {
    @TempDir
    Path tempDir;

    private static Clan sampleClan(int id, String name) {
        Clan c = new Clan(id);
        c.name = name;
        c.level = 3;
        c.rating = 400;
        c.seasonRating = 900;
        c.joinRating = 50;
        c.createDate = 1_700_000_000;
        c.emblem.addAll(List.of(1, 2, 3, 4));
        c.description = "Описание";
        c.reviewState = 1;
        c.topPlace = 2;
        c.prevSeasonTopPlace = 5;
        c.isExitClosed = true;
        c.treasury = 500;
        c.medalPrice = 10;
        c.cashedMedals = 7;

        Clan.Member leader = new Clan.Member(10002, "Alpha", Clan.RANK_LEADER);
        leader.socialProfileId = "10002";
        leader.online = true;
        leader.rating = 1500;
        leader.seasonRating = 900;
        leader.oldPlace = 1;
        leader.lastLoginTime = 1_700_000_100;
        leader.donation = 300;
        leader.donationCurrSeason = 250;
        leader.donationPrevSeason = 50;
        leader.cashedMedals = 4;
        leader.expelPermit = true;
        leader.muteMode = true;
        leader.joinDate = 1_699_000_000L;
        leader.hostProfileId = 10001;
        leader.weeklyRating = 1400;
        leader.yesterdayRating = 1300;
        c.members.add(leader);
        c.members.add(new Clan.Member(10003, "Beta", Clan.RANK_OFFICER));

        Clan.ChatMessage chat = new Clan.ChatMessage();
        chat.actionCode = 7109;
        chat.logDate = 1_700_000_200;
        chat.publisherProfileId = 10002;
        chat.publisherName = "Alpha";
        chat.memberProfileId = 10003;
        chat.memberName = "Beta";
        chat.params = "Привет";
        c.chat.add(chat);

        Clan.News news = new Clan.News();
        news.logDate = 1_700_000_300;
        news.publisherProfileId = 10002;
        news.publisherName = "Alpha";
        news.text = "Новость клана";
        c.news.add(news);

        c.addAudit(7121, 10002, 0, 300, 1_700_000_400);
        return c;
    }

    @Test
    void clanJsonRoundTripsEveryField() {
        Clan c = sampleClan(1, "Стальные волки");
        String json = Json.stringify(c.toJson());
        Clan back = Clan.fromJson(Json.parse(json));

        assertEquals(1, back.id);
        assertEquals("Стальные волки", back.name);
        assertEquals(3, back.level);
        assertEquals(400, back.rating);
        assertEquals(900, back.seasonRating);
        assertEquals(50, back.joinRating);
        assertEquals(1_700_000_000, back.createDate);
        assertEquals(List.of(1, 2, 3, 4), back.emblem);
        assertEquals("Описание", back.description);
        assertEquals(1, back.reviewState);
        assertEquals(2, back.topPlace);
        assertEquals(5, back.prevSeasonTopPlace);
        assertTrue(back.isExitClosed);
        assertEquals(500, back.treasury);
        assertEquals(10, back.medalPrice);
        assertEquals(7, back.cashedMedals);

        assertEquals(2, back.members.size());
        Clan.Member m = back.member(10002);
        assertNotNull(m);
        assertEquals(Clan.RANK_LEADER, m.rank);
        assertEquals("Alpha", m.name);
        assertEquals("10002", m.socialProfileId);
        assertTrue(m.online);
        assertEquals(1500, m.rating);
        assertEquals(900, m.seasonRating);
        assertEquals(1, m.oldPlace);
        assertEquals(1_700_000_100, m.lastLoginTime);
        assertEquals(300, m.donation);
        assertEquals(250, m.donationCurrSeason);
        assertEquals(50, m.donationPrevSeason);
        assertEquals(4, m.cashedMedals);
        assertTrue(m.expelPermit);
        assertTrue(m.muteMode);
        assertEquals(1_699_000_000L, m.joinDate);
        assertEquals(10001, m.hostProfileId);
        assertEquals(1400, m.weeklyRating);
        assertEquals(1300, m.yesterdayRating);
        assertEquals(Clan.RANK_OFFICER, back.member(10003).rank);

        assertEquals(1, back.chat.size());
        assertEquals(7109, back.chat.get(0).actionCode);
        assertEquals("Привет", back.chat.get(0).params);
        assertEquals(10002, back.chat.get(0).publisherProfileId);
        assertEquals(10003, back.chat.get(0).memberProfileId);
        assertEquals(1, back.news.size());
        assertEquals("Новость клана", back.news.get(0).text);
        assertEquals(1, back.audit.size());
        assertEquals(7121, back.audit.get(0).action);
        assertEquals(300, back.audit.get(0).param);

        for (String key : List.of("\"name\"", "\"emblem\"", "\"treasury\"", "\"medalPrice\"", "\"cashedMedals\"",
                "\"members\"", "\"donation\"", "\"cashedMedals\"", "\"chat\"", "\"news\"", "\"audit\"")) {
            assertTrue(json.contains(key), "clan JSON must contain " + key);
        }
    }

    @Test
    void storeSavesLoadsDeletesSortsAndFindsByProfile() {
        ClanStore store = new ClanStore(tempDir.resolve("clans"));
        Clan a = sampleClan(1, "A");
        a.seasonRating = 100;
        a.rating = 900;
        Clan b = sampleClan(2, "B");
        b.seasonRating = 500;
        b.rating = 100;
        assertTrue(store.save(a));
        assertTrue(store.save(b));
        assertTrue(store.exists(1));
        assertEquals(3, store.nextId(), "max existing id + 1");
        assertEquals("A", store.load(1).name);
        assertNull(store.load(99));
        assertEquals(List.of(1, 2), store.ids());

        // all(): seasonRating desc first
        List<Clan> all = store.all();
        assertEquals(2, all.size());
        assertEquals(2, all.get(0).id);
        assertEquals(1, all.get(1).id);

        // findByProfile scans members
        assertNotNull(store.findByProfile(10003));
        assertEquals(1, store.findByProfile(10003).id);
        assertNull(store.findByProfile(424242));

        // update mutates and saves
        assertNotNull(store.update(1, c -> c.treasury += 25));
        assertEquals(525, store.load(1).treasury);
        assertNull(store.update(77, c -> c.treasury += 1));
        assertFalse(store.exists(77));

        assertTrue(store.delete(1));
        assertFalse(store.exists(1));
        assertEquals(List.of(2), store.ids());
    }

    @Test
    void storeTreatsCorruptClanFileAsMissingAndKeepsBackup() throws Exception {
        ClanStore store = new ClanStore(tempDir.resolve("clans"));
        store.save(sampleClan(5, "Broken"));
        Path file = store.file(5);
        Files.writeString(file, "{ not json", StandardCharsets.UTF_8);
        assertNull(store.load(5));
        assertTrue(Files.isRegularFile(tempDir.resolve("clans").resolve("5.json.bad")));
    }

    @Test
    void chatAndNewsAreCapped() {
        Clan c = new Clan(1);
        for (int i = 0; i < Clan.MAX_CHAT_MESSAGES + 10; i++) {
            Clan.ChatMessage m = new Clan.ChatMessage();
            m.params = "m" + i;
            c.addChat(m);
        }
        assertEquals(Clan.MAX_CHAT_MESSAGES, c.chat.size());
        assertEquals("m10", c.chat.get(0).params, "oldest messages are dropped first");
        for (int i = 0; i < Clan.MAX_NEWS + 5; i++) {
            Clan.News n = new Clan.News();
            n.text = "n" + i;
            c.addNews(n);
        }
        assertEquals(Clan.MAX_NEWS, c.news.size());
        assertEquals("n" + (Clan.MAX_NEWS + 4), c.news.get(0).text, "newest news is on top");
    }
}
