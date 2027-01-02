// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.ProjectFile;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * dev-board#2775: an editor save must not overwrite a file that changed on disk since the editor opened it
 * (the Office/WPS add-in or another program replaced it). The editor sends baseSha256 = SHA-256 of the bytes
 * it loaded, or of its own last save. When the file on disk is something else, nothing is written to it:
 * the uploaded bytes become a copy next to it and {@link ContentChangedException} (409
 * CONTENT_CHANGED_ON_DISK) names the copy.
 *
 * <p>The base travels from FileController to ProjectFileContentService in a thread-local ({@link #expect},
 * {@link #take}, {@link #clear}) so the upload method signatures stay as they are.
 */
@Slf4j
public final class SaveConflictGuard {
    private static final ThreadLocal<String[]> EXPECTED = new ThreadLocal<>();
    private static final int MAX_SESSIONS_PER_FILE = 32;
    private static final int MAX_CONFLICT_COPIES = 256;

    /**
     * fileId -> (editor save session -> SHA-256 of the last complete save it published). Lets a save whose base
     * is one answer behind (the previous answer was lost) still count as the editor's own. Written under the
     * content lock.
     */
    private final Map<Long, Map<String, String>> lastSavedSha = new ConcurrentHashMap<>();
    /**
     * fileId|session|SHA of the refused bytes -> copy file id, so a retried refused save makes no second copy.
     * Bounded (least recently used goes first): refused saves are rare, and a forgotten key only costs a copy.
     */
    private final Map<String, Long> conflictCopies = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) { return size() > MAX_CONFLICT_COPIES; }
    });
    /** Striped locks: two refused saves with the same key (a duplicated request) make one copy, not two. */
    private final Object[] copyLocks = new Object[64];
    { for (int i = 0; i < copyLocks.length; i++) copyLocks[i] = new Object(); }

    /** FileController, before calling upload: the base the editor sent for this file (query baseSha256). */
    public static void expect(long fileId, String baseSha256) { expect(fileId, baseSha256, null, null); }

    /**
     * Same, plus the text baseline the editor checked when it opened the file (see {@link TextBaseline} and
     * POST /api/files/{id}/text-baseline) and baselineSha, the SHA-256 of the bytes it checked.
     */
    public static void expect(long fileId, String baseSha256, String textBaseline, String baselineSha) {
        if (baseSha256 == null) EXPECTED.remove();
        else EXPECTED.set(new String[]{String.valueOf(fileId), baseSha256, textBaseline, baselineSha});
    }

    /** FileController, in finally. */
    public static void clear() { EXPECTED.remove(); }

    /**
     * What the editor found when it opened the file: CLEAN = opening and saving it in the editor loses nothing;
     * LOSSY = it loses something, so its saves go to a copy; UNCHECKED = the check could not read the file (the
     * save is written as before); NONE = no answer (missing, unknown, or the check failed): the save is compared
     * with the file on disk and goes to a copy if anything differs.
     */
    public enum TextBaseline {
        CLEAN, LOSSY, NONE, UNCHECKED;

        static TextBaseline of(String value) {
            if (value == null) return NONE;
            return switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
                case "clean" -> CLEAN;
                case "lossy" -> LOSSY;
                case "unchecked" -> UNCHECKED;
                default -> NONE;
            };
        }
    }

    /** What the editor sent with one save: base SHA-256, text baseline, and the SHA-256 that baseline was checked on. */
    record Expected(String base, TextBaseline baseline, String baselineSha) {}

    /**
     * The upload's base, removed on read. Null (no check) when none was sent, it is not a SHA-256, it was sent
     * for another file, or this is a later chunk of a chunked upload.
     */
    static Expected take(long fileId, Long offset) {
        String[] expected = EXPECTED.get();
        EXPECTED.remove();
        if (expected == null || !String.valueOf(fileId).equals(expected[0]) || offset != null && offset != 0) return null;
        String base = hex(expected[1]);
        return base == null ? null : new Expected(base, TextBaseline.of(expected[2]), hex(expected[3]));
    }

    private static String hex(String sha) {
        return sha != null && sha.matches("[0-9a-fA-F]{64}") ? sha.toLowerCase(java.util.Locale.ROOT) : null;
    }

    public static String sha256(Path path) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(path)) {
                byte[] buffer = new byte[65536];
                for (int n; (n = input.read(buffer)) != -1;) digest.update(buffer, 0, n);
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** SHA-256 of the file's bytes on disk; null when it has none yet (a new, empty file). */
    static String currentSha256(ProjectFile file, Function<String, Path> resolve) {
        if (file == null || !StringUtils.hasText(file.getFilePath())) return null;
        Path path = resolve.apply(file.getFilePath());
        return path == null || Files.notExists(path) ? null : sha256(path);
    }

    /** The refusal, decided under the content lock; null = the save may go on. */
    ChangedOnDisk check(ProjectFile file, String base, String stagedSha, String session, Function<String, Path> resolve) {
        if (base == null) return null;
        String current = currentSha256(file, resolve);
        if (current == null || current.equals(base) || current.equals(stagedSha) || isOwnLastSave(file.getId(), session, current)) return null;
        return new ChangedOnDisk(file, current);
    }

    boolean isOwnLastSave(long fileId, String session, String current) {
        return session != null && current.equals(lastSavedSha.getOrDefault(fileId, Map.of()).get(session));
    }

    void recordLastSave(long fileId, String session, String sha) {
        if (session == null || sha == null) return;
        lastSavedSha.computeIfAbsent(fileId, id -> Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > MAX_SESSIONS_PER_FILE; }
        })).put(session, sha);
    }

    /** Outside the content lock: keeps the refused bytes as a copy next to the file (or says it could not). */
    ContentChangedException keepAsCopy(ChangedOnDisk changed, Path staged, String stagedSha, Long actor, String session,
                                       ProjectFileService projectFiles, Function<String, Path> resolve) {
        String key = changed.file().getId() + "|" + (session == null ? "" : session) + "|" + stagedSha;
        synchronized (copyLock(key)) {
            ProjectFile file = changed.file();
            ProjectFile copy = null;
            Long earlier = conflictCopies.get(key);
            if (earlier != null && projectFiles != null) {
                copy = projectFiles.findFile(earlier)
                        .filter(f -> !Boolean.TRUE.equals(f.getIsDeleted()) && StringUtils.hasText(f.getFilePath()))
                        .filter(f -> { try { return stagedSha.equals(sha256(resolve.apply(f.getFilePath()))); }
                                       catch (RuntimeException gone) { return false; } })
                        .orElse(null);
            }
            if (copy == null && projectFiles != null) {
                try {
                    String meta = "{\"origin\":\"save-conflict\",\"sourceFileId\":" + file.getId() + "}";
                    copy = projectFiles.createFileWithContent(file.getProjectId(), file.getParentId(), SaveConflictText.copyName(file.getName()),
                            file.getFileType(), actor, ProjectFileService.ConflictPolicy.RENAME, Files.readAllBytes(staged), meta);
                    if (copy != null && copy.getId() != null) conflictCopies.put(key, copy.getId());
                } catch (IOException | RuntimeException failure) {
                    log.warn("Save refused (file changed on disk); the editor's copy could not be written: fileId={}", file.getId(), failure);
                    copy = null;
                }
            }
            return new ContentChangedException(copy == null ? SaveConflictText.notKept() : SaveConflictText.keptAsCopy(),
                    changed.currentSha256(), copy, copy == null ? null : stagedSha);
        }
    }

    // ---- dev-board#2775: text the save would lose ----

    private static final int MAX_DIFFERENCES = 3;
    /**
     * The difference a LOSSY save reports: the file loses content as soon as the editor opens it (the open-time check
     * found it), not at places the save changed. The editor names the kinds it was told on open; never an empty list.
     */
    static final DocxTextGuard.Loss OPEN_LOSS = new DocxTextGuard.Loss("open", "", "", "open");
    private static final int MAX_CACHED_SNAPSHOTS = 8;
    /** path|size|mtime of a file on disk -> its words, so a save every few seconds does not re-read a large file. */
    private final Map<String, DocxTextGuard.Snapshot> diskText = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, DocxTextGuard.Snapshot> eldest) { return size() > MAX_CACHED_SNAPSHOTS; }
    });
    /** {@link #textLossKey} -> the copy that holds this opening's saves after the text check refused one. */
    private final Map<String, KeptCopy> textLossCopies = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, KeptCopy> eldest) { return size() > MAX_CONFLICT_COPIES; }
    });

    /** The words of the file on disk, or null when it is not a .docx this check can read. */
    DocxTextGuard.Snapshot diskText(ProjectFile file, Function<String, Path> resolve) {
        if (file == null || !StringUtils.hasText(file.getFilePath()) || !"docx".equalsIgnoreCase(file.getFileType())) return null;
        Path path = resolve.apply(file.getFilePath());
        try {
            if (path == null || !Files.isRegularFile(path)) return null;
            String key = path.toAbsolutePath() + "|" + Files.size(path) + "|" + Files.getLastModifiedTime(path).toMillis();
            DocxTextGuard.Snapshot cached = diskText.get(key);
            if (cached != null) return cached;
            DocxTextGuard.Snapshot read = DocxTextGuard.read(path);
            if (read != null) diskText.put(key, read);
            return read;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Under the content lock, after {@link #check} let the save go on: places the save would lose; null = it may
     * be written. Only a .docx on disk is checked. CLEAN writes without a compare while the file on disk is the one
     * the baseline was checked on or one this editor saved since (base, these bytes, its last save); otherwise it
     * is NONE. LOSSY: every save goes to a copy. NONE: the save is compared with the file on disk, and any
     * difference, in the words or the sections, sends it to a copy. UNCHECKED: written as before. saved is read
     * lazily, only for a compare; staged is the file it is read from.
     */
    TextLoss checkText(ProjectFile file, Expected expected, String stagedSha, String session,
                       java.util.function.Supplier<DocxTextGuard.Snapshot> saved, Path staged, Function<String, Path> resolve) {
        if (expected == null || expected.baseline() == TextBaseline.UNCHECKED) return null;
        if (file == null || !"docx".equalsIgnoreCase(file.getFileType())) return null;
        if (expected.baseline() == TextBaseline.LOSSY) return currentSha256(file, resolve) == null ? null : new TextLoss(file, List.of(OPEN_LOSS));
        if (expected.baseline() == TextBaseline.CLEAN && expected.baselineSha() != null) {
            String current = currentSha256(file, resolve);
            if (current == null || current.equals(expected.baselineSha()) || current.equals(expected.base())
                    || current.equals(stagedSha) || isOwnLastSave(file.getId(), session, current)) return null;
        }
        DocxTextGuard.Snapshot onDisk = diskText(file, resolve);
        if (onDisk == null) return null;
        DocxTextGuard.Snapshot savedText = saved.get();
        if (savedText == null) return null;
        List<DocxTextGuard.Loss> losses = DocxTextGuard.compare(onDisk, savedText, DocxTextGuard.SessionEdits.NONE, MAX_DIFFERENCES);
        if (losses.isEmpty()) losses = DocxFormulaGuard.compare(resolve.apply(file.getFilePath()), staged, MAX_DIFFERENCES);
        if (losses.isEmpty() && !DocxSectionGuard.changes(resolve.apply(file.getFilePath()), staged).isEmpty()) losses = List.of(OPEN_LOSS);
        // First in the list: with some of these Word may not open the copy, and the editor says so.
        List<DocxTextGuard.Loss> all = new java.util.ArrayList<>(DocxPlacementGuard.compare(resolve.apply(file.getFilePath()), staged));
        all.addAll(losses);
        return all.isEmpty() ? null : new TextLoss(file, List.copyOf(all.subList(0, Math.min(MAX_DIFFERENCES, all.size()))));
    }

    /** Result of {@link #textBaseline}: verdict clean|lossy|unchecked, the kinds lost, up to 3 examples. */
    public record Baseline(String verdict, List<String> kinds, List<DocxTextGuard.Loss> examples, String copyName) {}

    /**
     * POST /api/files/{id}/text-baseline: would opening {@code original} (the file on disk) in the editor and
     * saving it as {@code reopened} lose anything? Nothing is stored; the editor sends the verdict with its saves.
     */
    public static Baseline textBaseline(ProjectFile file, Path original, Path reopened) {
        String copyName = SaveConflictText.copyName(file.getName());
        DocxTextGuard.Snapshot before = DocxTextGuard.read(original), after = DocxTextGuard.read(reopened);
        if (before == null || after == null || before.broken() != null || after.broken() != null) {
            return new Baseline("unchecked", List.of(), List.of(), copyName);
        }
        List<DocxTextGuard.Loss> all = new java.util.ArrayList<>(DocxTextGuard.compare(before, after, DocxTextGuard.SessionEdits.NONE, 200));
        all.addAll(DocxFormulaGuard.compare(original, reopened, MAX_DIFFERENCES));
        all.addAll(DocxPlacementGuard.compare(original, reopened));
        List<String> sections = DocxSectionGuard.changes(original, reopened);
        if (!sections.isEmpty()) {
            log.info("Editor cannot keep the sections of fileId={}: {}", file.getId(), sections);
            all.add(new DocxTextGuard.Loss(DocxSectionGuard.KIND, "", "", DocxSectionGuard.KIND));
        }
        boolean titles = DocxTextGuard.wrongCoreLink(reopened);
        if (all.isEmpty() && !titles) return new Baseline("clean", List.of(), List.of(), copyName);
        java.util.Set<String> kinds = new java.util.LinkedHashSet<>();
        for (DocxTextGuard.Loss loss : all) kinds.add(loss.kind());
        if (titles) kinds.add("text");
        return new Baseline("lossy", List.copyOf(kinds), all.subList(0, Math.min(MAX_DIFFERENCES, all.size())), copyName);
    }

    /** A copy and the SHA-256 of what the editor last wrote into it. */
    record KeptCopy(long copyId, String sha256) {}

    /**
     * One copy per opening. editSession changes whenever the editor loads the file again (engine restarted, reloaded
     * from disk): what it holds then no longer has the earlier edits, so it must not overwrite the copy that does.
     */
    static String textLossKey(long fileId, String session, String editSession) {
        return fileId + "|" + (session == null ? "" : session) + "|" + (editSession == null ? "" : editSession);
    }

    KeptCopy textLossCopy(String key) { return textLossCopies.get(key); }

    void rememberTextLossCopy(String key, long copyId, String sha256) { textLossCopies.put(key, new KeptCopy(copyId, sha256)); }

    Object copyLock(String key) { return copyLocks[Math.floorMod(key.hashCode(), copyLocks.length)]; }

    /**
     * Word, WPS and LibreOffice leave a small marker file next to a document they have open. Word drops the first one
     * or two characters of a longer name. A marker left behind by a crash only costs one more copy.
     */
    static boolean openInAnotherProgram(Path document) {
        String name = document.getFileName().toString();
        List<String> markers = new java.util.ArrayList<>(List.of("~$" + name, ".~" + name, ".~lock." + name + "#"));
        for (int drop = 1; drop <= 2 && name.length() > drop; drop++) markers.add("~$" + name.substring(drop));
        return markers.stream().anyMatch(marker -> Files.exists(document.resolveSibling(marker)));
    }

    /** The save was not written over the file: it would lose text nobody edited. losses: up to 3 places. */
    record TextLoss(ProjectFile file, List<DocxTextGuard.Loss> losses) {}

    /** The text check refused a save and the copy could not be written: nothing was saved. */
    public static final class TextLossNotKeptException extends ProjectFileContentService.ContentWriteException {
        private final List<DocxTextGuard.Loss> losses;

        TextLossNotKeptException(List<DocxTextGuard.Loss> losses) {
            super(409, "TEXT_LOSS_NOT_KEPT", "TEXT_LOSS_NOT_KEPT");
            this.losses = losses;
        }

        public List<DocxTextGuard.Loss> losses() { return losses; }
    }

    record ChangedOnDisk(ProjectFile file, String currentSha256) {}

    /** The editor's save was refused because the file on disk changed; copy is null when it could not be kept. */
    public static final class ContentChangedException extends ProjectFileContentService.ContentWriteException {
        private final String currentSha256;
        private final ProjectFile copy;
        private final String copySha256;

        ContentChangedException(String message, String currentSha256, ProjectFile copy, String copySha256) {
            super(409, "CONTENT_CHANGED_ON_DISK", message);
            this.currentSha256 = currentSha256; this.copy = copy; this.copySha256 = copySha256;
        }

        public String currentSha256() { return currentSha256; }
        public ProjectFile copy() { return copy; }
        public String copySha256() { return copySha256; }
    }
}
