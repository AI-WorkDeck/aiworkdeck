// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.SystemSettingService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.util.LogSafe;
import com.checkba.storage.StorageException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Vault folders whose notes only an AI running on this computer may read (dev-board#3009).
 *
 * <p>The list is an ordinary file at the vault root, so a team vault carries it to every colleague. A synced file can be
 * lost, damaged or shortened, so each computer also remembers the folders it has seen on the list. One leaves that memory
 * only by something a lawyer did in the program, which the list records for the other computers: a move, a deletion, or
 * lifting the setting. Without such a record it stays closed, and if the folder is nowhere to be found, so does the whole
 * vault, until the lawyer confirms. A check that fails counts as closed, never as "nothing listed".
 *
 * <p>Never call the vault while holding this object's lock: the vault calls {@link #moving} under its own.
 */
@Service
public class VaultLocalAiFolders implements ProjectFileAccessService.LocalAiPlaces {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(VaultLocalAiFolders.class);

    /** Not hidden (no leading dot): sync skips hidden files, and colleagues need this one. */
    static final String FILE = "awd-local-ai-folders.json";
    private static final String FILE_STEM = "awd-local-ai-folders";
    static final String SEEN_KEY = "vault.local_ai_seen";
    /** The team's shared rules. Colleagues without a synced copy are served them by the website, where this list has no say. */
    private static final String TEAM_MEMORY = "ai memory";
    /** Thousands of folders fit; more is no list of ours, and is not read. */
    static final int LIST_MAX_BYTES = 1_000_000;
    private static final long FRESH_NANOS = 2_000_000_000L;
    private static final long ABOVE_NANOS = 30_000_000_000L;
    private static final int ABOVE_MAX = 5_000;
    /** Older records are dropped; a computer that missed one keeps the folder closed and asks. */
    private static final int RECORDS_MAX = 200;
    private static final long REVISION_MAX = 1_000_000_000L;

    /** What is closed to cloud AI in one vault. Equal for as long as nothing changes, so caches can compare it. */
    public record Folders(boolean all, Set<String> keys) {

        public static final Folders NONE = new Folders(false, Set.of());
        static final Folders ALL = new Folders(true, Set.of());

        /** @param rel path inside the vault, a folder or a file */
        public boolean covers(String rel) {
            if (all) return true;
            if (keys.isEmpty() || rel == null) return false;
            String key = key(rel);
            for (int end = key.length(); end > 0; end = key.lastIndexOf('/', end - 1)) {
                if (keys.contains(key.substring(0, end))) return true;
            }
            return false;
        }

        public boolean isEmpty() {
            return !all && keys.isEmpty();
        }
    }

    /**
     * For the lawyer's page.
     *
     * @param folders    on the list
     * @param unlisted   no longer on the list, but the folder is still here: closed until confirmed
     * @param missing    seen here before, now nowhere to be found, on the list or not: the whole vault is closed until confirmed
     * @param unreadable the list, or what this computer remembers, cannot be read: the whole vault is closed until written anew
     * @param listDamaged it is the list, which is the team's, and not only this computer's memory
     */
    public record State(List<String> folders, List<String> unlisted, List<String> missing, boolean unreadable, boolean listDamaged) {}

    /** ever: a folder has been on the list here, so the trash may hold notes from one. */
    private record Vault(State state, Folders folders, boolean ever, long at) {}

    /** How this computer knows a folder: it has lain here, it was only on the list so far, or it was moved away or deleted. */
    private enum Known { HERE, LISTED, GONE }

    /** revision: the highest one seen, so that an older list coming back cannot lift anything. */
    private record Memory(long revision, Map<String, Known> folders) {}

    /**
     * What the list files say together.
     *
     * @param folders  by key
     * @param released the lawyer lifted the setting while the folder was here
     * @param gone     moved or deleted in the program, or confirmed as gone: should one lie here again, it is closed
     * @param expired  records of an older list: they lift nothing
     */
    private record Listed(Map<String, String> folders, Map<String, String> released, Map<String, String> gone,
                          Map<String, String> expired, long revision, boolean any) {}

    private enum Place { HERE, ABSENT, UNKNOWN }

    private static final class MemoryUnreadable extends RuntimeException {
        MemoryUnreadable(Throwable cause) { super("remembered folders unreadable", cause); }
    }

    private record Above(boolean list, long at) {}

    private final VaultService vault;
    private final SystemSettingService settings;
    private final ProjectStorageResolver storage;
    private final boolean localMode;
    private final ObjectMapper mapper = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    @Autowired(required = false)
    private ProjectFileRepository files;

    private final Map<Path, Vault> vaults = new ConcurrentHashMap<>();
    private volatile Map<Path, Memory> remembered;
    private final Map<Path, Above> above = new ConcurrentHashMap<>();

    public VaultLocalAiFolders(VaultService vault, SystemSettingService settings, ProjectStorageResolver storage,
                               @Value("${security.local-mode:false}") boolean localMode) {
        this.vault = vault;
        this.settings = settings;
        this.storage = storage;
        this.localMode = localMode;
    }

    @PostConstruct
    void connect() {
        if (!localMode) return; // no vault on a server
        vault.setFolderMoves(this::moving);
        ProjectFileAccessService.setLocalAiPlaces(this);
    }

    @PreDestroy
    void disconnect() {
        ProjectFileAccessService.clearLocalAiPlaces(this);
    }

    // ---------------------------------------------------------------- reading

    /** Of the open vault. */
    public Folders current() {
        try {
            Path root = openRoot();
            return root == null ? Folders.NONE : of(root).folders();
        } catch (IOException | RuntimeException failed) {
            return failed("open vault", failed) ? Folders.ALL : Folders.NONE;
        }
    }

    public State state() {
        try {
            Path root = openRoot();
            return root == null ? new State(List.of(), List.of(), List.of(), false, false) : of(root).state();
        } catch (IOException | RuntimeException failed) {
            failed("state", failed);
            return new State(List.of(), List.of(), List.of(), true, true);
        }
    }

    /** Always true: nobody can tell, so it counts as closed. */
    private static boolean failed(String what, Exception e) {
        log.warn("Could not check for folders for AI on this computer only ({}); treated as closed", what, LogSafe.trace(e));
        return true;
    }

    /** Whether a place on the disk is in a listed folder of any vault: the open one, one used before, or one nobody opened here. */
    @Override
    public boolean covers(Path path) {
        if (path == null || !localMode) return false;
        try {
            Path real = realOf(path);
            Path asGiven = path.toAbsolutePath().normalize();
            Set<Path> places = new LinkedHashSet<>(List.of(real));
            if (!asGiven.equals(real)) {
                // A link inside a listed folder leads out of it: also ask about every place passed on the way
                for (Path p = asGiven; p != null; p = p.getParent()) places.add(realOf(p).resolve(p.relativize(asGiven)));
            }
            for (Path place : places) {
                for (Path root : roots(place)) if (coveredIn(root, place)) return true;
            }
            return false;
        } catch (IOException | RuntimeException e) {
            return failed("place", e);
        }
    }

    /** Every vault that may have a say about this place. */
    private Set<Path> roots(Path real) {
        Set<Path> roots = new LinkedHashSet<>(known().keySet());
        try {
            Path open = openRoot();
            if (open != null) roots.add(open);
        } catch (IOException | RuntimeException closedVault) {
            // One with listed folders is remembered or has its list at its root, so the others below find it
        }
        roots.addAll(rootsAbove(real));
        return roots;
    }

    /** Where it really lies. Nothing there is an answer; any other failure is not. */
    private static Path realOf(Path path) throws IOException {
        try {
            return path.toRealPath();
        } catch (NoSuchFileException absent) {
            return path.toAbsolutePath().normalize();
        }
    }

    @Override
    public boolean covers(ProjectFile file) {
        if (!localMode) return false;
        String outside = file.getExternalPath();
        try {
            if (outside != null && !outside.isBlank()) return covers(Path.of(outside));
            if (file.getProjectId() != null) storage.hasLocalRootForVersionLock(file.getProjectId()); // a failed lookup must not pass for "no folder of its own"
            if (file.getFilePath() != null && !file.getFilePath().isBlank()) return covers(storage.resolve(file.getFilePath()));
            return Boolean.TRUE.equals(file.getIsFolder()) && file.getName() != null && concerns(file.getProjectId()) && covers(folderPlace(file));
        } catch (StorageException | InvalidPathException nowhere) {
            // It has no place on this computer that could be read; a lookup that broke off is something else
            return nowhere.getCause() != null ? failed("file", nowhere) : anywhere();
        } catch (RuntimeException e) {
            return failed("file", e);
        }
    }

    /** Whether this computer knows of any listed folder. */
    private boolean anywhere() {
        try {
            return !known().isEmpty() || !current().isEmpty();
        } catch (RuntimeException e) {
            return failed("memory", e);
        }
    }

    /** A folder's row does not say where it lies; its parents do. */
    private Path folderPlace(ProjectFile folder) {
        Deque<String> names = new ArrayDeque<>(List.of(folder.getName()));
        Long parent = folder.getParentId();
        while (parent != null && parent > 0 && files != null && names.size() < 64) {
            ProjectFile row = files.findById(parent).orElse(null);
            if (row == null) break;
            names.addFirst(row.getName());
            parent = row.getParentId();
        }
        Path place = storage.projectRoot(folder.getProjectId());
        for (String name : names) place = place.resolve(name);
        return place;
    }

    @Override
    public boolean concerns(Long projectId) {
        if (projectId == null || !localMode) return false;
        if (anywhere()) return true;
        try {
            storage.hasLocalRootForVersionLock(projectId);
            return !rootsAbove(realOf(storage.projectRoot(projectId)).resolve(FILE)).isEmpty();
        } catch (StorageException | InvalidPathException nowhere) {
            return false; // no such project, and no listed folder anywhere
        } catch (IOException | RuntimeException e) {
            return failed("project", e);
        }
    }

    @Override
    public boolean overlaps(Long projectId) {
        if (projectId == null || !localMode) return false;
        try {
            storage.hasLocalRootForVersionLock(projectId);
            Path project = realOf(storage.projectRoot(projectId));
            for (Path root : roots(project.resolve(FILE))) {
                if (!root.startsWith(project) && !project.startsWith(root)) continue;
                Vault v = of(root);
                if (v.ever() || !v.folders().isEmpty()) return true;
            }
            return false;
        } catch (StorageException | InvalidPathException nowhere) {
            return anywhere();
        } catch (IOException | RuntimeException e) {
            return failed("project", e);
        }
    }

    @Override
    public boolean coversProject(Long projectId) {
        // Asked for something new at the top of the folder: a vault's own root never counts as covered
        return coversIn(projectId, "dictation.wav");
    }

    @Override
    public boolean coversIn(Long projectId, String relative) {
        if (projectId == null || !localMode) return false;
        try {
            storage.hasLocalRootForVersionLock(projectId); // a failed lookup must not pass for "no folder of its own"
            return covers(storage.projectRoot(projectId).resolve(relative));
        } catch (StorageException | InvalidPathException nowhere) {
            return nowhere.getCause() != null ? failed("project", nowhere) : anywhere();
        } catch (RuntimeException e) {
            return failed("project", e);
        }
    }

    private boolean coveredIn(Path root, Path path) {
        if (!path.startsWith(root) || path.equals(root)) return false;
        Vault v = of(root);
        if (v.folders().all()) return true;
        if (!v.ever() && v.folders().isEmpty()) return false;
        Path rel = root.relativize(path);
        String first = key(rel.getName(0).toString());
        // Deleted notes, Obsidian's list of recent files, and the list itself name what is closed
        if (first.equals(VaultService.TRASH) || first.equals(".obsidian") || rel.getNameCount() == 1 && isList(first)) return true;
        return v.folders().covers(rel.toString().replace('\\', '/'));
    }

    /** Null when there is no vault on this computer; a vault that cannot be looked at is a failure. */
    private Path openRoot() throws IOException {
        return localMode ? vault.rootIfPresent() : null;
    }

    /**
     * Vaults that this place lies in, told by the list file at their root.
     *
     * <p>CodeQL reports the look-ups here and the read in {@link #readList} as java/path-injection. The place does come
     * from outside (a file the lawyer opened or imported), but it only chooses which parent folders are looked at:
     * only names of the list count ({@link #isList}), nothing is written there, links are not followed, and whoever asks
     * about a place gets yes or no, never what a file says. Keeping the search inside the open vault or the project folders would let
     * a listed folder through when it is reached another way: a vault used before or never opened here, a link, a single
     * file opened from the disk. So every parent is looked at, and what cannot be looked at counts as closed.
     */
    private List<Path> rootsAbove(Path real) {
        List<Path> roots = new ArrayList<>();
        for (Path p = real.getParent(); p != null; p = p.getParent()) {
            Above hit = above.get(p);
            if (hit == null || System.nanoTime() - hit.at() >= ABOVE_NANOS) {
                hit = new Above(mayHoldList(p), System.nanoTime());
                if (above.size() >= ABOVE_MAX) above.clear();
                above.put(p, hit);
            }
            if (hit.list()) roots.add(p);
        }
        return roots;
    }

    /** Whether a list lies in this folder in any form {@link #readList} knows, or this cannot be told. */
    public static boolean mayHoldList(Path dir) {
        try {
            return !lists(dir).isEmpty();
        } catch (NoSuchFileException | NotDirectoryException none) {
            return false;
        } catch (IOException e) {
            for (String name : List.of(FILE, "." + FILE + ".icloud")) {
                if (Files.exists(dir.resolve(name), LinkOption.NOFOLLOW_LINKS)) return true;
            }
            // A folder the system keeps from this program altogether, such as a parent of iCloud Drive, is no vault of it
            return !(e instanceof AccessDeniedException) && !String.valueOf(e.getMessage()).contains("Operation not permitted");
        }
    }

    private Vault of(Path root) {
        Vault hit = vaults.get(root);
        if (hit != null && System.nanoTime() - hit.at() < FRESH_NANOS) return hit;
        synchronized (this) {
            Vault made = compute(root);
            vaults.put(root, made);
            return made;
        }
    }

    private Vault compute(Path root) {
        Map<Path, Memory> known;
        try {
            known = known();
        } catch (MemoryUnreadable e) {
            failed("memory", e);
            return new Vault(new State(List.of(), List.of(), List.of(), true, readList(root, 0) == null), Folders.ALL, true, System.nanoTime());
        }
        Memory before = known.get(root);
        Map<String, Known> seen = before == null ? new TreeMap<>() : new TreeMap<>(before.folders());
        Listed listed = readList(root, before == null ? 0 : before.revision());
        if (listed == null) {
            return new Vault(new State(List.of(), List.of(), List.of(), true, true), Folders.ALL, true, System.nanoTime());
        }
        Set<String> keys = new HashSet<>();
        List<String> folders = new ArrayList<>();
        List<String> unlisted = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, String> e : listed.folders().entrySet()) {
            boolean here = place(root, e.getValue()) == Place.HERE;
            boolean seenBefore = seen.entrySet().stream().anyMatch(s -> s.getValue() == Known.HERE && key(s.getKey()).equals(e.getKey()));
            keys.add(e.getKey());
            if (here || seenBefore) folders.add(e.getValue());
            if (!here && seenBefore) missing.add(e.getValue());
            seen.keySet().removeIf(s -> key(s).equals(e.getKey()));
            seen.put(e.getValue(), here || seenBefore ? Known.HERE : Known.LISTED);
        }
        Map<String, String> others = new LinkedHashMap<>(); // no longer on the list
        seen.keySet().forEach(path -> others.putIfAbsent(key(path), path));
        listed.gone().forEach(others::putIfAbsent);
        listed.expired().forEach(others::putIfAbsent);
        listed.folders().keySet().forEach(others::remove);
        others.forEach((key, path) -> {
            if (listed.released().containsKey(key)) {
                seen.remove(path);
            } else if (place(root, path) != Place.ABSENT) {
                keys.add(key);
                unlisted.add(path);
                seen.put(path, Known.HERE);
            } else if (listed.gone().containsKey(key) || seen.get(path) == Known.GONE) {
                seen.put(path, Known.GONE);
            } else if (seen.containsKey(path)) {
                missing.add(path); // gone, and nobody here or on the list says how
            }
        });
        boolean ever = before != null || listed.any() || !seen.isEmpty();
        Memory now = new Memory(Math.max(listed.revision(), before == null ? 0 : before.revision()), seen);
        if (ever && !now.equals(before)) {
            Map<Path, Memory> next = new LinkedHashMap<>(known);
            next.put(root, now);
            try {
                remember(next);
            } catch (RuntimeException e) {
                failed("remember", e); // the result below holds; the next look tries again
            }
        }
        return new Vault(new State(List.copyOf(folders), List.copyOf(unlisted), List.copyOf(missing), false, false),
                missing.isEmpty() ? new Folders(false, Set.copyOf(keys)) : Folders.ALL, ever, System.nanoTime());
    }

    /**
     * Null when a list is there but cannot be read, or is not one. A sync conflict leaves a second list: both count.
     * Opens nothing but files named like the list ({@link #isList}) directly in {@code root}, and no links; see {@link #rootsAbove}.
     *
     * @param seen the highest revision this computer knows
     */
    private Listed readList(Path root, long seen) {
        Listed all = new Listed(new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>(), 0, false);
        try {
            for (Path file : lists(root)) {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
                JsonNode body;
                try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                    byte[] text = in.readNBytes(LIST_MAX_BYTES + 1);
                    if (text.length > LIST_MAX_BYTES) return null;
                    body = mapper.readTree(text);
                }
                JsonNode version = body.path("version"), revision = body.path("revision");
                if (!body.isObject() || !body.path("folders").isArray()
                        || !version.isMissingNode() && !(version.isInt() && version.asInt() == 1)
                        || !revision.isMissingNode() && !isRevision(revision)) return null;
                long at = revision.asLong(0);
                Map<String, String> folders = paths(body.path("folders")), released = paths(body.path("released")), gone = paths(body.path("gone"));
                if (folders == null || released == null || gone == null) return null;
                folders.forEach(all.folders()::putIfAbsent);
                if (at >= seen) {
                    all.released().putAll(released);
                    all.gone().putAll(gone);
                } else {
                    all.expired().putAll(gone);
                }
                all = new Listed(all.folders(), all.released(), all.gone(), all.expired(), Math.max(all.revision(), at), true);
            }
            return all;
        } catch (IOException | RuntimeException unreadable) {
            log.warn("The list of folders for AI on this computer only cannot be read", LogSafe.trace(unreadable));
            return null;
        }
    }

    private static boolean isRevision(JsonNode n) {
        return n.isIntegralNumber() && n.canConvertToLong() && n.asLong() >= 0 && n.asLong() <= REVISION_MAX;
    }

    /** By key; null when this is not a list of folders. */
    private static Map<String, String> paths(JsonNode list) {
        Map<String, String> found = new LinkedHashMap<>();
        if (list.isMissingNode()) return found;
        if (!list.isArray()) return null;
        for (JsonNode folder : list) {
            String path = folder.isTextual() ? clean(folder.asText()) : "";
            if (!wellFormed(path)) return null;
            found.putIfAbsent(key(path), path);
        }
        return found;
    }

    /** Could be a folder of a vault, by its spelling alone. */
    private static boolean wellFormed(String path) {
        if (path.isEmpty() || path.indexOf('\0') >= 0 || path.indexOf('\\') >= 0) return false;
        for (String part : path.split("/", -1)) if (part.isEmpty() || part.startsWith(".")) return false;
        return true;
    }

    private static List<Path> lists(Path root) throws IOException {
        List<Path> found = new ArrayList<>();
        try (DirectoryStream<Path> all = Files.newDirectoryStream(root, p -> isList(key(p.getFileName().toString())))) {
            all.forEach(found::add);
        } catch (DirectoryIteratorException brokeOff) {
            throw brokeOff.getCause();
        }
        return found;
    }

    /** Also the copy a sync conflict leaves, and the stand-in iCloud leaves for either while it is not downloaded. By {@link #key}. */
    private static boolean isList(String name) {
        String standsFor = name.startsWith("." + FILE_STEM) && name.endsWith(".icloud") ? name.substring(1, name.length() - ".icloud".length()) : name;
        return standsFor.startsWith(FILE_STEM) && standsFor.endsWith(".json");
    }

    private static Place place(Path root, String rel) {
        try {
            return Files.readAttributes(VaultPaths.resolve(root, rel, false), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                    .isDirectory() ? Place.HERE : Place.UNKNOWN;
        } catch (NoSuchFileException absent) {
            return Place.ABSENT;
        } catch (IOException | RuntimeException cannotTell) {
            return Place.UNKNOWN;
        }
    }

    // ---------------------------------------------------------------- the lawyer's changes

    /** Closes a folder to cloud AI, or opens it again. Who may do so is the caller's to check. */
    public State set(String folder, boolean on) throws IOException {
        String path = clean(folder);
        Path root = vault.root();
        if (on) refuseTeamMemory(path); // first: where letter case counts, "ai memory" is not found on the disk
        if (path.isEmpty() || on && place(root, path) != Place.HERE) throw new VaultService.VaultException("not_found", "no such folder");
        synchronized (this) {
            Listed listed = readList(root, revision(root));
            if (listed == null) throw new VaultService.VaultException("local_ai_list_unreadable", "list unreadable");
            if (on) {
                listed.folders().putIfAbsent(key(path), path);
            } else {
                State now = of(root).state();
                if (!listed.folders().containsKey(key(path)) && !now.unlisted().contains(path) && !now.missing().contains(path)) return now;
                takeOff(listed, path, place(root, path) == Place.ABSENT);
            }
            writeList(root, listed);
            return of(root).state();
        }
    }

    /** @param gone the folder is not here, so what may turn up in its place later is asked about again */
    private static void takeOff(Listed listed, String path, boolean gone) {
        String key = key(path);
        listed.folders().remove(key);
        listed.released().remove(key);
        listed.gone().remove(key);
        (gone ? listed.gone() : listed.released()).put(key, path);
    }

    /**
     * Writes anew what cannot be read: the list, from what this computer remembers, or this computer's memory, from the list.
     *
     * @param mayChangeList whether the caller may change the team's list; this computer's memory is always theirs
     */
    public State rewrite(boolean mayChangeList) throws IOException {
        Path root = vault.root();
        synchronized (this) {
            Map<Path, Memory> known = null;
            try {
                known = known();
            } catch (MemoryUnreadable e) {
                failed("memory", e);
            }
            Memory memory = known == null ? null : known.get(root);
            if (readList(root, 0) == null) {
                if (!mayChangeList) throw new VaultService.VaultException("forbidden", "team list");
                Listed anew = new Listed(new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>(), 0, true);
                if (memory != null) memory.folders().forEach((path, how) -> (how == Known.GONE ? anew.gone() : anew.folders()).put(key(path), path));
                writeList(root, anew);
            }
            if (known == null) {
                remember(Map.of());
                vaults.clear();
            }
            return of(root).state();
        }
    }

    private long revision(Path root) {
        try {
            Memory memory = known().get(root);
            return memory == null ? 0 : memory.revision();
        } catch (MemoryUnreadable e) {
            return 0;
        }
    }

    /**
     * The vault is about to move or delete something. The new place is closed before anything lies there; the returned
     * step takes the old one off the list and runs once the move is done.
     *
     * @param to null when it goes to the trash
     */
    Runnable moving(String from, String to) {
        Path root;
        try {
            root = openRoot();
        } catch (IOException | RuntimeException e) {
            failed("move", e);
            return () -> { };
        }
        if (root == null) return () -> { };
        synchronized (this) {
            Listed listed = readList(root, revision(root));
            if (listed == null) return () -> { };
            State state = of(root).state(); // a folder that has just come onto the list is remembered first
            Set<String> all = new LinkedHashSet<>(listed.folders().values());
            all.addAll(state.unlisted());
            all.removeAll(state.missing()); // not moved along: nobody knows where it is
            Map<String, String> moved = new LinkedHashMap<>();
            String prefix = key(from);
            for (String path : all) {
                if (key(path).equals(prefix) || key(path).startsWith(prefix + "/")) {
                    moved.put(path, to == null ? null : to + path.substring(Math.min(path.length(), from.length())));
                }
            }
            if (moved.isEmpty()) return () -> { };
            for (String target : moved.values()) {
                if (target == null) continue;
                refuseTeamMemory(target); // nothing has moved yet
                listed.folders().putIfAbsent(key(target), target);
            }
            writeQuietly(root, listed);
            return () -> {
                synchronized (this) {
                    Listed now = readList(root, revision(root));
                    if (now == null) return;
                    moved.forEach((old, target) -> {
                        if (target != null && key(target).equals(key(old))) {
                            now.folders().put(key(old), target); // only the letter case changed
                        } else {
                            takeOff(now, old, true);
                        }
                    });
                    writeQuietly(root, now);
                }
            };
        }
    }

    private static void refuseTeamMemory(String folder) {
        String key = key(folder);
        if (key.equals(TEAM_MEMORY) || key.startsWith(TEAM_MEMORY + "/")) {
            throw new VaultService.VaultException("local_ai_memory_folder", folder);
        }
    }

    private void writeQuietly(Path root, Listed listed) {
        try {
            writeList(root, listed);
        } catch (IOException | RuntimeException e) {
            // The old name stays on the list without its folder, which closes the whole vault until the lawyer looks
            log.warn("The list of folders for AI on this computer only was not updated", LogSafe.trace(e));
        }
    }

    private void writeList(Path root, Listed listed) throws IOException {
        List<Path> old = lists(root);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", 1);
        body.put("revision", Math.min(REVISION_MAX, Math.max(listed.revision(), revision(root)) + 1));
        body.put("folders", listed.folders().values().stream().sorted().toList());
        Map<String, String> gone = new LinkedHashMap<>(listed.expired());
        gone.keySet().removeAll(listed.released().keySet());
        gone.putAll(listed.gone());
        body.put("released", records(listed, listed.released()));
        body.put("gone", records(listed, gone));
        byte[] text = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(body);
        if (text.length > LIST_MAX_BYTES) throw new IOException("too many folders for the list");
        Path main = root.resolve(FILE);
        VaultService.atomicWrite(main, text);
        for (Path other : old) { // merged into the main one, which another spelling may be, where letter case does not count
            if (!key(other.getFileName().toString()).equals(FILE) || !Files.isSameFile(other, main)) Files.deleteIfExists(other);
        }
        vaults.clear();
        above.clear();
    }

    private static List<String> records(Listed listed, Map<String, String> records) {
        List<String> kept = records.entrySet().stream().filter(e -> !listed.folders().containsKey(e.getKey())).map(Map.Entry::getValue).toList();
        return kept.subList(Math.max(0, kept.size() - RECORDS_MAX), kept.size());
    }

    // ---------------------------------------------------------------- what this computer remembers

    /** Not to be changed; {@link #remember} takes the next one. Fails rather than answer "nothing" when it cannot be read. */
    private Map<Path, Memory> known() {
        Map<Path, Memory> hit = remembered;
        if (hit == null) remembered = hit = load();
        return hit;
    }

    private Map<Path, Memory> load() {
        if (!localMode) return Map.of();
        try {
            String saved = settings.get(SEEN_KEY, "");
            if (saved == null || saved.isEmpty()) return Map.of();
            JsonNode body = mapper.readTree(saved);
            if (!body.isObject()) throw new IOException("not a memory");
            Map<Path, Memory> found = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> root : body.properties()) {
                JsonNode revision = root.getValue().path("revision"), folders = root.getValue().path("folders");
                if (!isRevision(revision) || !folders.isObject()) throw new IOException("not a memory");
                Map<String, Known> seen = new TreeMap<>();
                for (Map.Entry<String, JsonNode> f : folders.properties()) {
                    if (!wellFormed(f.getKey()) || !f.getValue().isTextual()) throw new IOException("not a memory");
                    seen.put(f.getKey(), Known.valueOf(f.getValue().asText()));
                }
                found.put(Path.of(root.getKey()), new Memory(revision.asLong(), seen));
            }
            return found;
        } catch (IOException | RuntimeException e) {
            throw new MemoryUnreadable(e);
        }
    }

    private void remember(Map<Path, Memory> known) {
        Map<String, Memory> body = new LinkedHashMap<>();
        known.forEach((root, memory) -> body.put(root.toString(), memory));
        try {
            settings.set(SEEN_KEY, mapper.writeValueAsString(body));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        remembered = known;
    }

    /** One spelling per folder: neither letter case nor the Unicode form may open a second way in. */
    static String key(String path) {
        return VaultPaths.nfc(clean(path)).toLowerCase(Locale.ROOT);
    }

    private static String clean(String path) {
        if (path == null) return "";
        String text = VaultPaths.nfc(path.trim());
        int from = 0, to = text.length();
        while (from < to && text.charAt(from) == '/') from++;
        while (to > from && text.charAt(to - 1) == '/') to--;
        return text.substring(from, to);
    }
}
