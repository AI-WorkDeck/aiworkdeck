// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.objects;

import org.eclipse.jgit.attributes.FilterCommand;
import org.eclipse.jgit.attributes.FilterCommandRegistry;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.util.TemporaryBuffer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** JGit adapters: status only fingerprints; staging persists; checkout decodes declared paths only. */
public final class VersionObjectFilters {
    private static final String CLEAN = "jgit://awd/clean";
    private static final String MEDIA = "jgit://awd/media";
    private static final Set<String> MEDIA_EXTENSIONS = Set.of("mp3", "mp4", "m4a", "m4v", "wav", "webm",
            "mov", "avi", "mkv", "ogg", "oga", "ogv", "flac", "aac", "wma", "wmv", "aiff", "aif",
            "opus", "amr", "3gp", "mpeg", "mpg", "flv", "qta", "caf");
    /** The only files that are always plain git blobs. Everything else below .awd/ follows the normal rules. */
    private static final Set<String> METADATA = Set.of(".awd/tree.json", ".awd/profile.json");
    private static final ThreadLocal<Boolean> STAGING = ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<Map<String, Set<LocalVersionObjectStore.ObjectRef>>> MATERIALIZING =
            ThreadLocal.withInitial(Map::of);
    private static final Map<Path, Context> CONTEXTS = new ConcurrentHashMap<>();
    private record Context(LocalVersionObjectStore store, long projectId, long threshold,
                           Map<ObjectId, LocalVersionObjectStore.ObjectRef> legacyHashes) {}

    static {
        FilterCommandRegistry.register(CLEAN, (repo, in, out) -> clean(repo, in, out, false, null, false));
        FilterCommandRegistry.register(MEDIA, (repo, in, out) -> clean(repo, in, out, true, null, false));
    }

    private VersionObjectFilters() {}

    public static void install(Repository repo, LocalVersionObjectStore store, long projectId, long threshold)
            throws IOException {
        install(repo, store, projectId, threshold, Set.of());
    }

    /**
     * A filter learns its path only from a rule for that path, and a file that is not in the index has none.
     * Called before staging, so that new large files can be cloned from the project folder too (dev-board#2792).
     * Every new file gets a rule, whatever its size now: it can grow before git reads it (dev-board#2913).
     */
    public static void addNewFiles(Repository repo, java.util.Collection<String> newPaths) throws IOException {
        Context context = context(repo);
        Set<String> files = new java.util.TreeSet<>();
        for (String path : newPaths) {
            var file = repo.getWorkTree().toPath().resolve(path);
            if (java.nio.file.Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) files.add(path);
        }
        if (!files.isEmpty()) install(repo, context.store(), context.projectId(), context.threshold(), files);
    }

    private static void install(Repository repo, LocalVersionObjectStore store, long projectId, long threshold,
                                Set<String> newPaths) throws IOException {
        Path key = repo.getDirectory().toPath().toAbsolutePath().normalize();
        Context previous = CONTEXTS.get(key);
        CONTEXTS.put(key, new Context(store, projectId, threshold,
                previous == null ? new ConcurrentHashMap<>() : previous.legacyHashes()));
        var config = repo.getConfig();
        // Commands are registered in-process, never executed by a shell.
        // 过滤器配置一次性以文本装入（fromText）：逐条 setString 每次都整表扫描，
        // 2000 个文件 × 3 条 = O(n²)，单次 open 要 1 秒多，而 /version/status 每 15 秒就要 open 一次。
        StringBuilder filters = new StringBuilder();
        appendFilter(filters, "awd-content", CLEAN, null);
        appendFilter(filters, "awd-media", MEDIA, null);
        var rules = new java.util.ArrayList<org.eclipse.jgit.attributes.AttributesRule>();
        rules.add(new org.eclipse.jgit.attributes.AttributesRule("*", "filter=awd-content -text"));
        for (String extension : MEDIA_EXTENSIONS.stream().sorted().toList()) {
            StringBuilder pattern = new StringBuilder("*.");
            for (char c : extension.toCharArray()) {
                if (Character.isLetter(c)) pattern.append('[').append(c).append(Character.toUpperCase(c)).append(']');
                else pattern.append(c);
            }
            rules.add(new org.eclipse.jgit.attributes.AttributesRule(pattern.toString(), "filter=awd-media -text"));
        }
        Set<String> paths = new java.util.TreeSet<>(MATERIALIZING.get().keySet());
        paths.addAll(newPaths);
        var index = repo.readDirCache();
        for (int i = 0; i < index.getEntryCount(); i++) paths.add(index.getEntry(i).getPathString());
        for (String path : paths) {
            if (METADATA.contains(path)) continue;
            String name = "awd-path-" + ObjectId.fromRaw(sha1((key + "\n" + path).getBytes(StandardCharsets.UTF_8))).name();
            String clean = "jgit://awd/" + name + "/clean";
            String smudge = "jgit://awd/" + name + "/smudge";
            FilterCommandRegistry.register(clean, (r, in, out) -> clean(r, in, out, isMedia(path), path, false));
            FilterCommandRegistry.register(smudge, (r, in, out) -> smudge(r, in, out, path));
            appendFilter(filters, name, clean, smudge);
            rules.add(new PathRule(path, "filter=" + name + " -text"));
        }
        try {
            config.fromText(withoutAwdFilters(config.toText()) + filters);
        } catch (org.eclipse.jgit.errors.ConfigInvalidException e) {
            throw new IOException("Version filter configuration is invalid", e);
        }
        for (String path : METADATA) rules.add(new org.eclipse.jgit.attributes.AttributesRule("/" + path, "-filter"));
        if (!(repo instanceof VersionObjectRepository versionRepo)) {
            throw new IOException("Version repository adapter is required");
        }
        versionRepo.setVersionRules(rules);
    }

    /** 一个 filter 段的配置文本（名称与命令都由本类生成：十六进制名 + jgit:// 地址，无需转义）。 */
    static void appendFilter(StringBuilder out, String name, String clean, String smudge) {
        out.append("[filter \"").append(name).append("\"]\n\tclean = ").append(clean).append('\n');
        if (smudge != null) out.append("\tsmudge = ").append(smudge).append('\n');
        out.append("\trequired = true\n");
    }

    /** 去掉上一次 install 留在内存配置里的 awd 过滤器段（同一 Repository 可能 install 多次），其余配置原样保留。 */
    static String withoutAwdFilters(String text) {
        StringBuilder kept = new StringBuilder();
        boolean skip = false;
        for (String line : text.split("\n", -1)) {
            String t = line.trim();
            if (t.startsWith("[")) skip = t.startsWith("[filter \"awd-");
            if (!skip) kept.append(line).append('\n');
        }
        return kept.toString();
    }

    private static byte[] sha1(byte[] input) {
        try { return java.security.MessageDigest.getInstance("SHA-1").digest(input); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /**
     * The rule for exactly one path. JGit asks every rule about every file, so with thousands of new files a pattern
     * match is too slow (dev-board#2913); it also needs no quoting this way.
     */
    private static final class PathRule extends org.eclipse.jgit.attributes.AttributesRule {
        private final String path;
        PathRule(String path, String attributes) { super("*", attributes); this.path = path; }
        @Override public boolean isMatch(String target, boolean isDirectory) { return !isDirectory && path.equals(target); }
        @Override public String getPattern() { return path; }
    }

    private static boolean isMedia(String path) {
        int dot = path.lastIndexOf('.');
        return dot >= 0 && MEDIA_EXTENSIONS.contains(path.substring(dot + 1).toLowerCase(java.util.Locale.ROOT));
    }

    public interface Action<T> { T run() throws Exception; }

    public static <T> T staging(Action<T> action) throws Exception {
        boolean previous = STAGING.get();
        STAGING.set(true);
        try { return action.run(); }
        finally { STAGING.set(previous); }
    }

    /** Insert verified historical bytes using the new-snapshot rules, never the working file or old index. */
    public static ObjectId insertSnapshot(Repository repo, String relativePath, InputStream source) throws IOException {
        TemporaryBuffer.LocalFile encoded = new TemporaryBuffer.LocalFile(null);
        boolean previous = STAGING.get();
        STAGING.set(true);
        try (source) {
            // null deliberately bypasses legacy-index preservation. The caller is creating a new
            // baseline, while the current index may already contain the edited working bytes.
            if (METADATA.contains(relativePath)) {
                source.transferTo(encoded);
                encoded.close();
            } else clean(repo, source, encoded, isMedia(relativePath), null, true).run();
            try (InputStream input = encoded.openInputStream(); var inserter = repo.newObjectInserter()) {
                ObjectId blob = inserter.insert(Constants.OBJ_BLOB, encoded.length(), input);
                inserter.flush();
                return blob;
            }
        } finally { STAGING.set(previous); encoded.destroy(); }
    }

    public static <T> T materializing(Repository repo, Map<String, Set<LocalVersionObjectStore.ObjectRef>> paths,
                                     Action<T> action) throws Exception {
        Map<String, Set<LocalVersionObjectStore.ObjectRef>> previous = MATERIALIZING.get();
        MATERIALIZING.set(paths);
        Context context = context(repo);
        try {
            install(repo, context.store(), context.projectId(), context.threshold());
            return action.run();
        } finally {
            MATERIALIZING.set(previous);
            install(repo, context.store(), context.projectId(), context.threshold());
        }
    }

    private static Context context(Repository repo) throws IOException {
        Context context = CONTEXTS.get(repo.getDirectory().toPath().toAbsolutePath().normalize());
        if (context == null) throw new IOException("Version object storage is not initialized");
        return context;
    }

    /** @param trusted the input is a verified historical version, not a file that another program may be writing */
    private static FilterCommand clean(Repository repo, InputStream in, OutputStream out, boolean media, String path,
                                       boolean trusted) {
        return new FilterCommand(in, out) {
            @Override public int run() throws IOException {
                Context context = context(repo);
                TemporaryBuffer.LocalFile buffer = new TemporaryBuffer.LocalFile(null);
                try {
                    if (media) {
                        writePointer(repo, context, path, trusted, in, out);
                        return -1;
                    }
                    byte[] chunk = new byte[64 * 1024];
                    int n;
                    while (buffer.length() <= context.threshold() && (n = in.read(chunk)) != -1) buffer.write(chunk, 0, n);
                    buffer.close();
                    boolean external = buffer.length() > context.threshold();
                    if (!external && buffer.length() <= VersionObjectPointer.MAX_BYTES) {
                        external = VersionObjectPointer.parse(buffer.toByteArray()) != null;
                    }
                    if (external) {
                        try (InputStream source = new java.io.SequenceInputStream(buffer.openInputStream(), in)) {
                            writePointer(repo, context, path, trusted, source, out);
                        }
                    } else buffer.writeTo(out, null);
                    return -1;
                } finally { buffer.destroy(); in.close(); out.close(); }
            }
        };
    }

    private static void writePointer(Repository repo, Context context, String path, boolean trusted,
                                     InputStream input, OutputStream output) throws IOException {
        LocalVersionObjectStore.ObjectRef object;
        if (!STAGING.get()) object = LocalVersionObjectStore.fingerprint(input);
        else if (trusted) object = context.store().put(context.projectId(), input);
        // A project file is never stored from git's stream: it may be changing, and part of it has been read already.
        else if (path != null) object = context.store().putFile(context.projectId(), repo.getWorkTree().toPath().resolve(path));
        // It appeared after addNewFiles looked. Its name is unknown here, so it cannot be copied safely this time.
        else throw com.checkba.version.VersionException.fileAppeared();
        // A historical raw blob must remain clean after checkout, even if today's routing would externalize it.
        var entry = path == null ? null : repo.readDirCache().getEntry(path);
        if (entry != null && entry.getStage() == 0) {
            ObjectLoader old = repo.open(entry.getObjectId());
            boolean pointerShaped = old.getSize() <= VersionObjectPointer.MAX_BYTES
                    && VersionObjectPointer.parse(old.getBytes()) != null;
            boolean oldPointer = pointerShaped && headHasObjectFormat(repo);
            if (!oldPointer && (!pointerShaped || !STAGING.get()) && old.getSize() == object.size()) {
                var oldHash = context.legacyHashes().get(entry.getObjectId());
                if (oldHash == null) {
                    try (InputStream source = old.openStream()) { oldHash = LocalVersionObjectStore.fingerprint(source); }
                    context.legacyHashes().put(entry.getObjectId().copy(), oldHash);
                }
                if (oldHash.equals(object)) { old.copyTo(output); return; }
            }
        }
        output.write(VersionObjectPointer.encode(object));
    }

    private static boolean headHasObjectFormat(Repository repo) throws IOException {
        ObjectId head = repo.resolve(Constants.HEAD);
        if (head == null) return false;
        try (var walk = new org.eclipse.jgit.revwalk.RevWalk(repo)) {
            return walk.parseCommit(head).getFullMessage().lines().anyMatch("X-AWD-Object-Format: 1"::equals);
        }
    }

    private static FilterCommand smudge(Repository repo, InputStream in, OutputStream out, String path) {
        return new FilterCommand(in, out) {
            @Override public int run() throws IOException {
                try {
                    byte[] prefix = in.readNBytes(VersionObjectPointer.MAX_BYTES + 1);
                    var pointer = VersionObjectPointer.parse(prefix);
                    if (pointer == null || !MATERIALIZING.get().getOrDefault(path, Set.of()).contains(pointer)) {
                        out.write(prefix);
                        in.transferTo(out);
                    } else {
                        Context context = context(repo);
                        context.store().verify(context.projectId(), pointer);
                        try (InputStream source = context.store().open(context.projectId(), pointer.sha256())) {
                            source.transferTo(out);
                        }
                    }
                    return -1;
                } finally { in.close(); out.close(); }
            }
        };
    }
}
