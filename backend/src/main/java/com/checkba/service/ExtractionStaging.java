// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageException;
import com.checkba.storage.StorageService;
import com.checkba.util.LogSafe;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 解压先写进项目里的 {@code .awd/extract-<uuid>.tmp}，登记都做完、提交之前才整个移到正式位置（dev-board#3044）。
 * 从开始解压到事务结束，暂存处和正式位置都不给 AI 看。失败时只清这次自己写的：暂存处整棵删；已经移过去的，
 * 按清单只删还是原样的文件，和因此空下来的文件夹。
 *
 * <p>被强行结束时，存储目录下 {@code .awd-extract/} 里留着这次的记录，下次启动按记录清（{@link #recover}）。
 * 没有记录的暂存目录可能属于别的电脑，不动。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ExtractionStaging {
    private static final String STAGING = "extract-[0-9a-f-]{36}\\.tmp";
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 移到正式位置被占用时，每次重试前等多久。 */
    private static final long[] MOVE_WAITS = {100, 200, 400, 800, 1500};
    private static final long[] CLEAN_WAITS = {100, 300, 600};

    private final ProjectStorageResolver resolver;
    private final ProjectFileRepository files;
    private final ProjectRepository projects;

    /** 写出来的一个文件当时的样子；对不上就是别人动过，不再算我们的。 */
    record Stamp(long size, long modified, String key) {}

    /** {@code staging}、{@code target} 相对项目目录；{@code dirs}、{@code files} 相对解压出来的那个文件夹，移动之前才填。 */
    record Entry(long projectId, String root, String staging, String target, String uid, long pid, long started,
                 List<String> dirs, Map<String, Stamp> files) {}

    // ---- 不给 AI 看 ----

    private static final class Block {
        final List<String> places;
        volatile Long ended;

        Block(List<String> places) { this.places = places; }

        boolean liveAt(long asOf) {
            Long end = ended;
            return end == null || end - asOf > 0;
        }
    }

    private static final List<Block> BLOCKS = new CopyOnWriteArrayList<>();

    /**
     * 这个位置是不是还在解压。{@code asOf} 是调用方开始查登记的时刻（{@link System#nanoTime}）：查的时候还没提交、
     * 到比对时已经结束的，调用方手里没有那些文件的标记，仍然算。
     */
    static boolean covers(Path path, long asOf) {
        List<Block> live = BLOCKS.stream().filter(b -> b.liveAt(asOf)).toList();
        if (live.isEmpty()) return false;
        String key = key(ProjectFileAccessService.real(path).toString());
        return live.stream().anyMatch(b -> b.places.stream().anyMatch(p -> inside(key, p)));
    }

    private static Block block(Path... places) {
        long now = System.nanoTime();
        BLOCKS.removeIf(b -> b.ended != null && now - b.ended > 3_600_000_000_000L); // 没有哪次查询会跑一小时
        Block block = new Block(java.util.Arrays.stream(places).map(p -> key(realOfMissing(p).toString())).toList());
        BLOCKS.add(block);
        return block;
    }

    private static boolean inside(String key, String place) {
        return key.equals(place) || key.startsWith(place + "/");
    }

    private static String key(String path) {
        return ProjectFileAccessService.pathKey(path.replace('\\', '/')).toLowerCase(Locale.ROOT);
    }

    /** 还不存在的路径，解析到最近的已存在的上级为止。 */
    private static Path realOfMissing(Path path) {
        Path parent = path.getParent();
        if (Files.exists(path) || parent == null) return ProjectFileAccessService.real(path);
        return realOfMissing(parent).resolve(path.getFileName());
    }

    // ---- 一次解压 ----

    private final Set<Path> active = ConcurrentHashMap.newKeySet();

    /** 开始一次解压。{@code targetKey} 是要建的文件夹的存储路径，{@code uid} 是它那一行的 uid。 */
    Unpack begin(long projectId, String targetKey, String uid) {
        String name = "extract-" + UUID.randomUUID() + ".tmp";
        String prefix = "projects/" + projectId + "/";
        Entry entry = new Entry(projectId, resolver.projectRoot(projectId).toAbsolutePath().normalize().toString(), ".awd/" + name,
                targetKey.substring(prefix.length()), uid, ProcessHandle.current().pid(), started(ProcessHandle.current()), null, null);
        Path record = resolver.globalRoot().resolve(".awd-extract").resolve(name.replace(".tmp", ".json"));
        active.add(record);
        try {
            write(record, entry);
            return new Unpack(record, entry, prefix, block(resolver.resolve(prefix + entry.staging()), resolver.resolve(targetKey)));
        } catch (IOException e) {
            active.remove(record);
            throw new IllegalArgumentException(LangText.of("暂时无法解压：存储目录写不进去", "Cannot extract right now: the storage folder is not writable"), e);
        }
    }

    final class Unpack {
        private final Path record;
        private final String prefix;
        private final Block block;
        private final Set<String> dirs = new LinkedHashSet<>();
        private final Set<String> written = new LinkedHashSet<>();
        private Entry entry;

        private Unpack(Path record, Entry entry, String prefix, Block block) {
            this.record = record;
            this.entry = entry;
            this.prefix = prefix;
            this.block = block;
        }

        /** 暂存处的存储路径；{@code relative} 为空是最外层文件夹。 */
        String key(String relative) {
            return prefix + entry.staging() + (relative.isEmpty() ? "" : "/" + relative);
        }

        void folder(String relative) { dirs.add(relative); }

        void file(String relative) { written.add(relative); }

        /** 核对写出来的都在，记下它们的样子，然后整个移到正式位置。不覆盖、不合并已有的文件夹。 */
        void publish(StorageService storage) {
            Path from = resolver.resolve(key(""));
            if (written.isEmpty() && !Files.exists(from)) return; // 只有空文件夹，又不需要在磁盘上建
            Map<String, Stamp> stamps = new LinkedHashMap<>();
            try {
                for (String file : written) stamps.put(file, stamp(from.resolve(file)));
                entry = new Entry(entry.projectId(), entry.root(), entry.staging(), entry.target(), entry.uid(), entry.pid(), entry.started(),
                        List.copyOf(dirs), stamps);
                write(record, entry);
            } catch (IOException e) {
                throw new IllegalArgumentException(LangText.of("解压出来的文件在放进项目文件夹之前被移走或改动了。这次没有留下任何文件，请重新解压。",
                        "The extracted files were moved or changed before they could be placed in the project folder. Nothing was left behind; please extract again."), e);
            }
            String target = prefix + entry.target();
            for (int attempt = 0; ; attempt++) {
                try {
                    storage.moveNew(key(""), target);
                    return;
                } catch (StorageException e) {
                    boolean moved = !Files.exists(from, LinkOption.NOFOLLOW_LINKS);
                    if (!moved && (e.getCause() instanceof FileAlreadyExistsException || storage.exists(target))) {
                        throw new IllegalArgumentException(LangText.of("解压期间，目标位置出现了同名文件夹或文件，没有覆盖它。这次没有留下任何文件，请重新解压。",
                                "While extracting, a folder or file with the same name appeared at the destination; it was not overwritten. Nothing was left behind; please extract again."), e);
                    }
                    if (moved || !(e.getCause() instanceof FileSystemException) || e.getCause() instanceof NoSuchFileException
                            || attempt == MOVE_WAITS.length || !pause(MOVE_WAITS[attempt])) {
                        throw new IllegalArgumentException(LangText.of("解压出来的文件暂时放不进项目文件夹，可能正被杀毒软件或其他程序占用。这次没有留下任何文件，请稍后再试。",
                                "The extracted files could not be placed in the project folder; antivirus or another program may be using them. Nothing was left behind; please try again later."), e);
                    }
                    log.info("解压出来的文件夹正被占用，稍后重试: projectId={}, attempt={}", entry.projectId(), attempt + 1);
                }
            }
        }

        /** 事务结束。{@code committed} 为 null：不知道提交成没成，按库里有没有那一行决定。 */
        void finish(Boolean committed) {
            boolean done = false;
            try {
                if (Boolean.TRUE.equals(committed)) done = true;
                else if (committed != null) done = clean(Path.of(entry.root()), entry, CLEAN_WAITS);
            } catch (RuntimeException e) {
                log.warn("清理没有完成的解压失败: projectId={}", entry.projectId(), LogSafe.trace(e));
            }
            if (done) {
                forget(record);
                block.ended = System.nanoTime();
            } else {
                log.warn("没有完成的解压还没清干净，稍后再清: projectId={}", entry.projectId());
                leftovers.put(record, new Leftover(entry, block));
            }
            active.remove(record);
        }
    }

    // ---- 没清干净的 ----

    private static final class Leftover {
        final Entry entry;
        final Block block;
        long tried = System.nanoTime();

        Leftover(Entry entry, Block block) {
            this.entry = entry;
            this.block = block;
        }
    }

    private final Map<Path, Leftover> leftovers = new ConcurrentHashMap<>();

    /** 对账用：这条路径在一次没清干净的解压里，不能登记成新文件。每隔几秒顺便再清一次。 */
    boolean leftover(Long projectId, String path) {
        if (leftovers.isEmpty()) return false;
        for (Map.Entry<Path, Leftover> each : leftovers.entrySet()) {
            Leftover left = each.getValue();
            if (left.entry.projectId() != projectId) continue;
            synchronized (left) {
                if (System.nanoTime() - left.tried > 3_000_000_000L) {
                    boolean done = settle(left.entry);
                    left.tried = System.nanoTime();
                    if (done) {
                        forget(each.getKey());
                        left.block.ended = System.nanoTime();
                        leftovers.remove(each.getKey());
                    }
                }
            }
            if (leftovers.containsKey(each.getKey()) && inside(key(path), key("projects/" + projectId + "/" + left.entry.target()))) return true;
        }
        return false;
    }

    /** 启动时、对账与接收请求之前：清掉上次被强行结束的解压。失败只记日志，不挡启动。 */
    public void recover() {
        Path dir = resolver.globalRoot().resolve(".awd-extract");
        if (!Files.isDirectory(dir)) return;
        List<Path> records = new ArrayList<>();
        try (var list = Files.newDirectoryStream(dir, "extract-*.json")) {
            list.forEach(records::add);
        } catch (IOException | java.nio.file.DirectoryIteratorException e) {
            log.warn("读不到未完成的解压记录", LogSafe.trace(e));
        }
        for (Path record : records) {
            if (active.contains(record) || leftovers.containsKey(record)) continue;
            try {
                Entry entry = JSON.readValue(record.toFile(), Entry.class);
                if (runningElsewhere(entry)) continue;
                if (settle(entry)) {
                    forget(record);
                    log.info("已处理上次没有完成的解压: projectId={}", entry.projectId());
                } else {
                    Path root = Path.of(entry.root());
                    leftovers.put(record, new Leftover(entry, block(root.resolve(entry.staging()), root.resolve(entry.target()))));
                    log.warn("上次没有完成的解压还没清干净，稍后再清: projectId={}", entry.projectId());
                }
            } catch (IOException | RuntimeException e) {
                log.warn("未完成的解压记录无法处理，保留: {}", LogSafe.chars(record.getFileName()), LogSafe.trace(e));
            }
        }
    }

    /** 已经提交的不动，没有提交的清掉。回 true：这条记录不再需要。 */
    private boolean settle(Entry entry) {
        try {
            Set<Path> roots = new LinkedHashSet<>(List.of(Path.of(entry.root())));
            boolean known = projects.existsById(entry.projectId());
            if (known) roots.add(resolver.projectRoot(entry.projectId()).toAbsolutePath().normalize());
            roots.removeIf(root -> !Files.isDirectory(root));
            if (roots.isEmpty()) return !known; // 外接盘没插上：留着记录等它回来
            boolean committed = files.existsByUid(entry.uid());
            boolean done = true;
            for (Path root : roots) {
                if (!committed) done &= clean(root, entry, new long[0]);
            }
            return done;
        } catch (RuntimeException e) {
            log.warn("清理没有完成的解压失败: projectId={}", entry.projectId(), LogSafe.trace(e));
            return false;
        }
    }

    private static boolean runningElsewhere(Entry entry) {
        if (entry.pid() == ProcessHandle.current().pid()) return false;
        return ProcessHandle.of(entry.pid()).filter(ProcessHandle::isAlive).filter(p -> started(p) == entry.started()).isPresent();
    }

    private static long started(ProcessHandle process) {
        return process.info().startInstant().map(Instant::toEpochMilli).orElse(0L);
    }

    // ---- 磁盘 ----

    /** 回 true：没有我们写的东西留下。 */
    private static boolean clean(Path root, Entry entry, long[] waits) {
        Path staging = inRoot(root, entry.staging());
        Path target = inRoot(root, entry.target());
        if (staging == null || target == null || !entry.staging().matches("\\.awd/" + STAGING)) {
            throw new IllegalStateException("Unexpected path in an extraction record");
        }
        for (int attempt = 0; ; attempt++) {
            // 暂存处还在，就是没有移过去：正式位置上的不是我们的
            boolean done = Files.exists(staging, LinkOption.NOFOLLOW_LINKS) ? deleteTree(staging) : deleteOwn(target, entry);
            if (done) return true;
            if (attempt == waits.length || !pause(waits[attempt])) return false;
        }
    }

    private static Path inRoot(Path root, String relative) {
        Path path = root.resolve(relative).normalize();
        return path.startsWith(root) && !path.equals(root) ? path : null;
    }

    private static boolean deleteTree(Path dir) {
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) { return delete(file); }
                @Override public FileVisitResult visitFileFailed(Path file, IOException e) { return FileVisitResult.CONTINUE; }
                @Override public FileVisitResult postVisitDirectory(Path d, IOException e) { return delete(d); }

                private FileVisitResult delete(Path path) {
                    try { Files.deleteIfExists(path); } catch (IOException busy) { /* 下一次再清 */ }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("清理暂存目录失败", LogSafe.trace(e));
        }
        return !Files.exists(dir, LinkOption.NOFOLLOW_LINKS);
    }

    /** 只删清单里还是原样的文件，再从里到外删空下来的文件夹。用户放进去或改过的留着。 */
    private static boolean deleteOwn(Path target, Entry entry) {
        if (entry.files() == null || !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) return true;
        boolean done = true;
        for (Map.Entry<String, Stamp> file : entry.files().entrySet()) {
            Path path = inRoot(target, file.getKey());
            if (path == null) continue;
            try {
                if (stamp(path).equals(file.getValue())) Files.delete(path);
            } catch (NoSuchFileException gone) {
                // 已经不在了
            } catch (IOException busy) {
                done = false;
            }
        }
        List<String> folders = new ArrayList<>(entry.dirs());
        java.util.Collections.reverse(folders); // 上级总是先记的
        folders.add("");
        for (String folder : folders) {
            try {
                Files.deleteIfExists(folder.isEmpty() ? target : target.resolve(folder));
            } catch (IOException notEmpty) {
                // 里面有别人的文件，或我们的还没删掉
            }
        }
        return done;
    }

    private static Stamp stamp(Path file) throws IOException {
        BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!a.isRegularFile()) throw new NoSuchFileException(file.toString());
        return new Stamp(a.size(), a.lastModifiedTime().toMillis(), a.fileKey() == null ? null : a.fileKey().toString());
    }

    private static void write(Path record, Entry entry) throws IOException {
        Files.createDirectories(record.getParent());
        Path pending = record.resolveSibling(record.getFileName() + ".tmp");
        Files.write(pending, JSON.writeValueAsBytes(entry));
        Files.move(pending, record, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void forget(Path record) {
        for (int attempt = 0; ; attempt++) {
            try {
                Files.deleteIfExists(record.resolveSibling(record.getFileName() + ".tmp"));
                Files.deleteIfExists(record);
                return;
            } catch (IOException e) {
                if (attempt < CLEAN_WAITS.length && pause(CLEAN_WAITS[attempt])) continue;
                log.warn("删不掉已处理的解压记录，下次启动再处理: {}", LogSafe.chars(record.getFileName()), LogSafe.trace(e));
                return;
            }
        }
    }

    private static boolean pause(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
