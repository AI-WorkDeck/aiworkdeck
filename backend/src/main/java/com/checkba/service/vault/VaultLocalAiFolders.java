// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.SystemSettingService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.util.LogSafe;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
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
 * lost, damaged or shortened, so each computer also remembers the folders it has seen on the list: one that disappears
 * from the list while the folder is still there stays closed until the lawyer confirms. When it cannot be told which
 * folders are meant, the whole vault counts as listed.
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
    private static final long FRESH_NANOS = 2_000_000_000L;
    private static final long ABOVE_NANOS = 30_000_000_000L;
    private static final int ABOVE_MAX = 5_000;

    /** What is closed to cloud AI in one vault. Equal for as long as nothing changes, so caches can compare it. */
    public record Folders(boolean all, Set<String> keys) {

        public static final Folders NONE = new Folders(false, Set.of());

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
     * @param missing    on the list and seen here before, now gone: the whole vault is closed until confirmed
     * @param unreadable the list itself cannot be read: the whole vault is closed until it is written anew
     */
    public record State(List<String> folders, List<String> unlisted, List<String> missing, boolean unreadable) {}

    /** ever: this computer has had a folder on the list here, so the trash may hold notes from one. */
    private record Vault(State state, Folders folders, boolean ever, long at) {}

    private record Above(List<Path> roots, long at) {}

    private final VaultService vault;
    private final SystemSettingService settings;
    private final ProjectStorageResolver storage;
    private final boolean localMode;
    private final ObjectMapper mapper = new ObjectMapper();

    @Autowired(required = false)
    private ProjectFileRepository files;

    private final Map<Path, Vault> vaults = new ConcurrentHashMap<>();
    private volatile Map<Path, Map<String, Boolean>> remembered;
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
        Path root = openRoot();
        return root == null ? Folders.NONE : of(root).folders();
    }

    public State state() {
        Path root = openRoot();
        return root == null ? new State(List.of(), List.of(), List.of(), false) : of(root).state();
    }

    /** Whether a place on the disk is in a listed folder of any vault: the open one, one used before, or one nobody opened here. */
    @Override
    public boolean covers(Path path) {
        if (path == null) return false;
        Path real = ProjectFileAccessService.real(path);
        Set<Path> roots = new LinkedHashSet<>(known().keySet());
        Path open = openRoot();
        if (open != null) roots.add(open);
        roots.addAll(rootsAbove(real));
        Path asGiven = path.toAbsolutePath().normalize();
        for (Path root : roots) {
            if (coveredIn(root, real) || !asGiven.equals(real) && coveredIn(root, asGiven)) return true;
        }
        return false;
    }

    @Override
    public boolean covers(ProjectFile file) {
        String outside = file.getExternalPath();
        try {
            if (outside != null && !outside.isBlank()) return covers(Path.of(outside));
            if (file.getFilePath() != null && !file.getFilePath().isBlank()) return covers(storage.resolve(file.getFilePath()));
            return Boolean.TRUE.equals(file.getIsFolder()) && file.getName() != null && concerns(file.getProjectId()) && covers(folderPlace(file));
        } catch (RuntimeException unresolved) {
            return false; // nothing at that place on this computer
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
        if (projectId == null) return false;
        if (!known().isEmpty() || !current().isEmpty()) return true;
        try {
            return !rootsAbove(ProjectFileAccessService.real(storage.projectRoot(projectId)).resolve(FILE)).isEmpty();
        } catch (RuntimeException unresolved) {
            return false;
        }
    }

    @Override
    public boolean overlaps(Long projectId) {
        if (projectId == null) return false;
        try {
            Path project = ProjectFileAccessService.real(storage.projectRoot(projectId));
            Set<Path> roots = new LinkedHashSet<>(known().keySet());
            Path open = openRoot();
            if (open != null) roots.add(open);
            roots.addAll(rootsAbove(project.resolve(FILE)));
            for (Path root : roots) {
                if (!root.startsWith(project) && !project.startsWith(root)) continue;
                Vault v = of(root);
                if (v.ever() || !v.folders().isEmpty()) return true;
            }
            return false;
        } catch (RuntimeException unresolved) {
            return false;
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

    private Path openRoot() {
        if (!localMode) return null;
        try {
            return vault.rootIfPresent();
        } catch (IOException | RuntimeException unavailable) {
            return null; // then no note can be read from it either
        }
    }

    /** Vaults that this place lies in, told by the list file at their root. */
    private List<Path> rootsAbove(Path real) {
        Path dir = real.getParent();
        if (dir == null) return List.of();
        Above hit = above.get(dir);
        if (hit != null && System.nanoTime() - hit.at() < ABOVE_NANOS) return hit.roots();
        List<Path> roots = new ArrayList<>();
        for (Path p = dir; p != null; p = p.getParent()) {
            if (Files.exists(p.resolve(FILE), LinkOption.NOFOLLOW_LINKS)) roots.add(p);
        }
        if (above.size() >= ABOVE_MAX) above.clear();
        above.put(dir, new Above(List.copyOf(roots), System.nanoTime()));
        return roots;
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
        Map<String, String> listed = readList(root);
        Map<Path, Map<String, Boolean>> known = known();
        Map<String, Boolean> before = known.get(root);
        Map<String, Boolean> seen = before == null ? new TreeMap<>() : new TreeMap<>(before);
        Set<String> keys = new HashSet<>();
        List<String> folders = new ArrayList<>();
        List<String> unlisted = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        if (listed != null) {
            for (Map.Entry<String, String> e : listed.entrySet()) {
                boolean here = isFolder(root, e.getValue());
                boolean seenBefore = seen.entrySet().stream().anyMatch(s -> s.getValue() && key(s.getKey()).equals(e.getKey()));
                keys.add(e.getKey());
                if (here || seenBefore) folders.add(e.getValue());
                if (!here && seenBefore) missing.add(e.getValue());
                seen.keySet().removeIf(s -> key(s).equals(e.getKey()));
                seen.put(e.getValue(), here || seenBefore);
            }
            for (String path : List.copyOf(seen.keySet())) {
                if (listed.containsKey(key(path))) continue;
                if (isFolder(root, path)) {
                    keys.add(key(path));
                    unlisted.add(path);
                } else {
                    seen.remove(path); // off the list and gone: a colleague moved or deleted it
                }
            }
        }
        boolean ever = before != null || !seen.isEmpty();
        if (ever && !seen.equals(before)) {
            known.put(root, seen);
            remember(known);
        }
        boolean all = listed == null || !missing.isEmpty();
        return new Vault(new State(List.copyOf(folders), List.copyOf(unlisted), List.copyOf(missing), listed == null),
                all ? new Folders(true, Set.of()) : new Folders(false, Set.copyOf(keys)), ever || listed == null, System.nanoTime());
    }

    /** The listed folders by key; null when a list is there but cannot be read. A sync conflict leaves a second list: both count. */
    private Map<String, String> readList(Path root) {
        Map<String, String> found = new LinkedHashMap<>();
        try {
            for (Path file : lists(root)) {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
                JsonNode folders = mapper.readTree(Files.readAllBytes(file)).path("folders");
                if (!folders.isArray()) return null;
                for (JsonNode folder : folders) {
                    String path = folder.isTextual() ? clean(folder.asText()) : "";
                    if (path.isEmpty()) return null;
                    found.putIfAbsent(key(path), path);
                }
            }
            return found;
        } catch (IOException | RuntimeException unreadable) {
            log.warn("The list of folders for AI on this computer only cannot be read", LogSafe.trace(unreadable));
            return null;
        }
    }

    private static List<Path> lists(Path root) throws IOException {
        List<Path> found = new ArrayList<>();
        try (DirectoryStream<Path> all = Files.newDirectoryStream(root, p -> isList(key(p.getFileName().toString())))) {
            all.forEach(found::add);
        }
        return found;
    }

    /** Also the copy a sync conflict leaves, and the stand-in iCloud leaves for a file it has not downloaded. */
    private static boolean isList(String name) {
        return name.startsWith(FILE_STEM) && name.endsWith(".json") || name.equals("." + FILE + ".icloud");
    }

    private static boolean isFolder(Path root, String rel) {
        try {
            return Files.isDirectory(VaultPaths.resolve(root, rel, false), LinkOption.NOFOLLOW_LINKS);
        } catch (RuntimeException notInVault) {
            return false;
        }
    }

    // ---------------------------------------------------------------- the lawyer's changes

    /** Closes a folder to cloud AI, or opens it again. Who may do so is the caller's to check. */
    public State set(String folder, boolean on) throws IOException {
        String path = clean(folder);
        Path root = vault.root();
        if (path.isEmpty() || on && !isFolder(root, path)) throw new VaultService.VaultException("not_found", "no such folder");
        if (on) refuseTeamMemory(path);
        synchronized (this) {
            Map<String, String> listed = readList(root);
            if (listed == null) throw new VaultService.VaultException("local_ai_list_unreadable", "list unreadable");
            if (on) {
                listed.putIfAbsent(key(path), path);
            } else {
                listed.remove(key(path));
                forget(root, path);
            }
            writeList(root, listed);
            return of(root).state();
        }
    }

    /** Writes the list anew from what this computer remembers, when the file itself cannot be read. */
    public State rewrite() throws IOException {
        Path root = vault.root();
        synchronized (this) {
            if (readList(root) != null) return of(root).state();
            Map<String, String> listed = new LinkedHashMap<>();
            for (String path : known().getOrDefault(root, Map.of()).keySet()) listed.put(key(path), path);
            writeList(root, listed);
            return of(root).state();
        }
    }

    /**
     * The vault is about to move or delete something. The new place is closed before anything lies there; the returned
     * step opens the old one and runs once the move is done.
     *
     * @param to null when it goes to the trash
     */
    Runnable moving(String from, String to) {
        Path root = openRoot();
        if (root == null) return () -> { };
        synchronized (this) {
            Map<String, String> listed = readList(root);
            if (listed == null) return () -> { };
            of(root); // a folder that has just come onto the list is remembered first
            Map<String, String> moved = new LinkedHashMap<>();
            Set<String> all = new LinkedHashSet<>(listed.values());
            all.addAll(known().getOrDefault(root, Map.of()).keySet());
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
                listed.putIfAbsent(key(target), target);
            }
            writeQuietly(root, listed);
            return () -> {
                synchronized (this) {
                    Map<String, String> now = readList(root);
                    if (now == null) return;
                    moved.forEach((old, target) -> {
                        if (target != null && key(target).equals(key(old))) {
                            now.put(key(old), target); // only the letter case changed
                        } else {
                            now.remove(key(old));
                            forget(root, old);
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

    private void writeQuietly(Path root, Map<String, String> listed) {
        try {
            writeList(root, listed);
        } catch (IOException | RuntimeException e) {
            // The old name stays on the list without its folder, which closes the whole vault until the lawyer looks
            log.warn("The list of folders for AI on this computer only was not updated", LogSafe.trace(e));
        }
    }

    private void writeList(Path root, Map<String, String> listed) throws IOException {
        List<Path> old = lists(root);
        Path main = root.resolve(FILE);
        if (!listed.isEmpty() || !old.isEmpty()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("version", 1);
            body.put("folders", listed.values().stream().sorted().toList());
            VaultService.atomicWrite(main, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(body));
        }
        for (Path other : old) if (!other.getFileName().toString().equals(FILE)) Files.deleteIfExists(other); // merged into the main one
        vaults.clear();
        above.clear();
    }

    // ---------------------------------------------------------------- what this computer remembers

    /** A copy, free to change; {@link #remember} makes the change last. */
    private Map<Path, Map<String, Boolean>> known() {
        Map<Path, Map<String, Boolean>> hit = remembered;
        if (hit == null) remembered = hit = load();
        Map<Path, Map<String, Boolean>> copy = new LinkedHashMap<>();
        hit.forEach((root, folders) -> copy.put(root, new TreeMap<>(folders)));
        return copy;
    }

    private Map<Path, Map<String, Boolean>> load() {
        Map<Path, Map<String, Boolean>> found = new LinkedHashMap<>();
        String saved = localMode ? settings.get(SEEN_KEY, "") : "";
        if (saved == null || saved.isBlank()) return found;
        try {
            mapper.readTree(saved).fields().forEachRemaining(root -> {
                Map<String, Boolean> folders = new TreeMap<>();
                root.getValue().fields().forEachRemaining(f -> folders.put(f.getKey(), f.getValue().asBoolean()));
                found.put(Path.of(root.getKey()), folders);
            });
        } catch (IOException e) {
            throw new IllegalStateException("remembered folders unreadable", e);
        }
        return found;
    }

    private void remember(Map<Path, Map<String, Boolean>> known) {
        Map<String, Object> body = new LinkedHashMap<>();
        known.forEach((root, folders) -> body.put(root.toString(), folders));
        try {
            settings.set(SEEN_KEY, mapper.writeValueAsString(body));
            remembered = known;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private void forget(Path root, String path) {
        Map<Path, Map<String, Boolean>> known = known();
        Map<String, Boolean> folders = known.get(root);
        if (folders != null && folders.keySet().removeIf(p -> key(p).equals(key(path)))) remember(known);
    }

    /** One spelling per folder: neither letter case nor the Unicode form may open a second way in. */
    static String key(String path) {
        return VaultPaths.nfc(clean(path)).toLowerCase(Locale.ROOT);
    }

    private static String clean(String path) {
        return path == null ? "" : VaultPaths.nfc(path.trim()).replaceAll("^/+|/+$", "");
    }
}
