package ru.wormix.bombix.server.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Loads and saves PlayerProfile as JSON files under players/&lt;profileId&gt;.json. */
public final class ProfileStore {
    private static final Logger LOG = Logger.getLogger(ProfileStore.class.getName());

    private final Path dir;

    public ProfileStore(Path dir) {
        this.dir = dir.toAbsolutePath().normalize();
    }

    public Path dir() {
        return dir;
    }

    public Path file(long profileId) {
        return dir.resolve(profileId + ".json");
    }

    /** Loads the profile or returns a fresh starter profile when the file does not exist / is unreadable. */
    public synchronized PlayerProfile load(long profileId) {
        Path file = file(profileId);
        if (Files.isRegularFile(file)) {
            try {
                PlayerProfile profile = PlayerProfile.fromJson(Json.parse(Files.readString(file, StandardCharsets.UTF_8)));
                LOG.info("profile loaded: " + file + " (" + summary(profile) + ")");
                return profile;
            } catch (Exception e) {
                LOG.log(Level.WARNING, "profile load FAILED: " + file + " (backup kept as .bad, starting fresh): "
                        + e.getMessage(), e);
                try {
                    Files.move(file, file.resolveSibling(file.getFileName() + ".bad"),
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException ignored) {
                    // keep going with a fresh profile even if the backup failed
                }
            }
        }
        PlayerProfile fresh = new PlayerProfile(profileId);
        LOG.info("profile new: id=" + profileId + " -> " + file);
        return fresh;
    }

    /** Writes the profile atomically (tmp file + rename). Never throws: a failed save is logged. */
    public synchronized boolean save(PlayerProfile profile) {
        Path file = file(profile.id);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(dir);
            Files.writeString(tmp, Json.stringify(profile.toJson()), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            LOG.info("profile saved: " + file + " (" + summary(profile) + ")");
            return true;
        } catch (IOException e) {
            LOG.log(Level.WARNING, "profile save FAILED: " + file, e);
            return false;
        }
    }

    /**
     * Atomically loads, mutates and saves another local player's profile (for example PumpReactionRate targeting
     * a friend). Does nothing and returns false when that player has no save file on disk.
     */
    public synchronized boolean update(long profileId, java.util.function.Consumer<PlayerProfile> mutator) {
        if (!Files.isRegularFile(file(profileId))) {
            return false;
        }
        PlayerProfile profile = load(profileId);
        mutator.accept(profile);
        return save(profile);
    }

    /** True when players/&lt;profileId&gt;.json exists (another local player can be pumped/searched). */
    public boolean exists(long profileId) {
        return Files.isRegularFile(file(profileId));
    }

    /**
     * 1-based rating place of the profile among the local saves in players/: one plus the number of other saves
     * with a strictly higher rating (ties broken by the lower profile id). Used by GetRatingResult.place.
     */
    public synchronized int placeOf(long profileId, int rating) {
        int better = 0;
        if (!Files.isDirectory(dir)) {
            return 1;
        }
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                if (!name.endsWith(".json")) {
                    continue;
                }
                long id;
                try {
                    id = Long.parseLong(name.substring(0, name.length() - ".json".length()));
                } catch (NumberFormatException e) {
                    continue; // not a profile save (for example 10001.json.bad or *.tmp)
                }
                if (id == profileId) {
                    continue;
                }
                try {
                    PlayerProfile other = PlayerProfile.fromJson(
                            Json.parse(Files.readString(file, StandardCharsets.UTF_8)));
                    if (other.rating > rating || (other.rating == rating && id < profileId)) {
                        better++;
                    }
                } catch (Exception ignored) {
                    // skip an unreadable save of another player
                }
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "placeOf: cannot list " + dir, e);
        }
        return better + 1;
    }

    /** Numeric profile ids of all local saves players/*.json (ascending); used for ratings and co-op friends. */
    public synchronized java.util.List<Long> ids() {
        java.util.List<Long> ids = new java.util.ArrayList<>();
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
                    ids.add(Long.parseLong(name.substring(0, name.length() - ".json".length())));
                } catch (NumberFormatException ignored) {
                    // not a profile save
                }
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "ids: cannot list " + dir, e);
        }
        ids.sort(Long::compareTo);
        return ids;
    }

    /** Number of local player saves players/*.json (logged with GetRating). */
    public synchronized int countProfiles() {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
            return (int) files.filter(p -> {
                String name = p.getFileName().toString();
                if (!name.endsWith(".json")) {
                    return false;
                }
                String id = name.substring(0, name.length() - ".json".length());
                return !id.isEmpty() && id.chars().allMatch(c -> c >= '0' && c <= '9');
            }).count();
        } catch (IOException e) {
            return 0;
        }
    }

    /** One-line profile state for load/save logs (no secrets are stored in profiles). */
    private static String summary(PlayerProfile profile) {
        return "money=" + profile.money + ", realMoney=" + profile.realMoney + ", rating=" + profile.rating
                + ", league=" + leagueForSummary(profile) + ", place=" + profile.lastPlace
                + ", reactionRate=" + profile.reactionRate + ", level=" + profile.worm.level
                + ", exp=" + profile.worm.experience + ", raceId=" + profile.worm.raceId
                + ", hatId=" + profile.worm.hatId + ", artifactId=" + profile.worm.artifactId
                + ", weapons=" + profile.weapons.size() + ", stuff=" + profile.stuff.size()
                + ", temporal=" + profile.temporalItems.size() + ", reagents=" + profile.reagents.size()
                + ", recipes=" + profile.recipes.size() + ", statPoints=" + profile.statPoints
                + ", armor=" + profile.worm.armor + ", attack=" + profile.worm.attack
                + ", achievements=" + profile.achievements.size()
                + ", purchases=" + profile.purchases.size() + ", payments=" + profile.payments.size()
                + ", pumpedFriends=" + profile.pumpedFriends.size()
                + ", completedMissions=" + profile.completedMissions
                + ", completedLearning=" + profile.completedLearning;
    }

    private static String leagueForSummary(PlayerProfile profile) {
        int league = PlayerProfile.leagueForRating(profile.rating);
        return league < 0 ? "none" : league + ":" + PlayerProfile.leagueKey(league);
    }
}
