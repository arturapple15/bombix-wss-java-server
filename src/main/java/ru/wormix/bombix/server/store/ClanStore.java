package ru.wormix.bombix.server.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Loads and saves {@link Clan} records as JSON files under clans/&lt;clanId&gt;.json. */
public final class ClanStore {
    private static final Logger LOG = Logger.getLogger(ClanStore.class.getName());

    private final Path dir;

    public ClanStore(Path dir) {
        this.dir = dir.toAbsolutePath().normalize();
    }

    public Path dir() {
        return dir;
    }

    public Path file(int clanId) {
        return dir.resolve(clanId + ".json");
    }

    /** Loads a clan or returns null when the file does not exist / is unreadable (corrupt file kept as .bad). */
    public synchronized Clan load(int clanId) {
        Path file = file(clanId);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            Clan clan = Clan.fromJson(Json.parse(Files.readString(file, StandardCharsets.UTF_8)));
            LOG.info("clan loaded: " + file + " (" + summary(clan) + ")");
            return clan;
        } catch (Exception e) {
            LOG.log(Level.WARNING, "clan load FAILED: " + file + " (backup kept as .bad): " + e.getMessage(), e);
            try {
                Files.move(file, file.resolveSibling(file.getFileName() + ".bad"),
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
                // keep going without this clan even if the backup failed
            }
            return null;
        }
    }

    /** Writes the clan atomically (tmp file + rename). Never throws: a failed save is logged. */
    public synchronized boolean save(Clan clan) {
        Path file = file(clan.id);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(dir);
            Files.writeString(tmp, Json.stringify(clan.toJson()), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            LOG.info("clan saved: " + file + " (" + summary(clan) + ")");
            return true;
        } catch (IOException e) {
            LOG.log(Level.WARNING, "clan save FAILED: " + file, e);
            return false;
        }
    }

    /** Loads, mutates and saves an existing clan (no-op returning null when the clan does not exist). */
    public synchronized Clan update(int clanId, java.util.function.Consumer<Clan> mutator) {
        Clan clan = load(clanId);
        if (clan == null) {
            return null;
        }
        mutator.accept(clan);
        save(clan);
        return clan;
    }

    public synchronized boolean delete(int clanId) {
        try {
            boolean removed = Files.deleteIfExists(file(clanId));
            if (removed) {
                LOG.info("clan deleted: " + file(clanId));
            }
            return removed;
        } catch (IOException e) {
            LOG.log(Level.WARNING, "clan delete FAILED: " + file(clanId), e);
            return false;
        }
    }

    public boolean exists(int clanId) {
        return Files.isRegularFile(file(clanId));
    }

    /** All readable clans ordered for the rating tables: seasonRating desc, rating desc, id asc. */
    public synchronized List<Clan> all() {
        List<Clan> clans = new ArrayList<>();
        for (int id : ids()) {
            Clan clan = load(id);
            if (clan != null) {
                clans.add(clan);
            }
        }
        clans.sort(Comparator.comparingInt((Clan c) -> -c.seasonRating)
                .thenComparingInt(c -> -c.rating)
                .thenComparingInt(c -> c.id));
        return clans;
    }

    /** Numeric ids of all clans/*.json files. */
    public synchronized List<Integer> ids() {
        List<Integer> ids = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return ids;
        }
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                if (!name.endsWith(".json")) {
                    continue;
                }
                try {
                    ids.add(Integer.parseInt(name.substring(0, name.length() - ".json".length())));
                } catch (NumberFormatException ignored) {
                    // not a clan save
                }
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "ids: cannot list " + dir, e);
        }
        ids.sort(Integer::compareTo);
        return ids;
    }

    /** Next free clan id: max existing + 1 (starts with 1). */
    public synchronized int nextId() {
        int max = 0;
        for (int id : ids()) {
            max = Math.max(max, id);
        }
        return max + 1;
    }

    /** Finds the clan that lists the profile as a member, or null. */
    public synchronized Clan findByProfile(int profileId) {
        for (int id : ids()) {
            Clan clan = load(id);
            if (clan != null && clan.member(profileId) != null) {
                return clan;
            }
        }
        return null;
    }

    /** One-line clan state for load/save logs. */
    private static String summary(Clan clan) {
        return "name=" + clan.name + ", level=" + clan.level + ", rating=" + clan.rating
                + ", seasonRating=" + clan.seasonRating + ", treasury=" + clan.treasury
                + ", medalPrice=" + clan.medalPrice + ", cashedMedals=" + clan.cashedMedals
                + ", members=" + clan.members.size() + ", chat=" + clan.chat.size()
                + ", news=" + clan.news.size();
    }
}
