// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Which generation the number in a marked file belongs to (dev-board#3049). It says which conversation a file came
 * from, so it stays on this computer: one file in the data folder of the brand ({@code aigc-labels/labels.jsonl}),
 * outside the project folders, the database, the version records and the logs, which are what sync, backup, sharing and
 * feedback read. Desktop local mode only. The lines of a deleted conversation, case or account are removed.
 */
@Component
public class AigcLabelLedger {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AigcLabelLedger.class);
    private static final boolean POSIX = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * {@code conversationId} is null for a generation outside a conversation; {@code source} says what made the file.
     * {@code visible}: an exported or copied answer, or a new Word, PowerPoint or Excel file, has the visible label
     * (dev-board#3062); null for the rest.
     */
    public record Entry(String id, String at, Long userId, String conversationId, String source, Boolean visible) {}

    private final Path file;

    @Autowired
    public AigcLabelLedger(@Value("${security.local-mode:false}") boolean localMode) {
        this(localMode ? defaultDir() : null);
    }

    /** {@code dir} null = keeps nothing. */
    public AigcLabelLedger(Path dir) {
        this.file = dir == null ? null : dir.resolve("labels.jsonl");
    }

    /** {@code aigc-labels} in the data folder of the brand, or {@code -Dawd.aigcLabels.dir}. */
    static Path defaultDir() {
        String override = System.getProperty("awd.aigcLabels.dir");
        if (override != null && !override.isBlank()) return Path.of(override);
        return com.checkba.brand.BrandConfig.get().dataDir().resolve("aigc-labels");
    }

    public void add(String id, Long userId, String conversationId, String source) throws IOException {
        add(id, userId, conversationId, source, null);
    }

    public synchronized void add(String id, Long userId, String conversationId, String source, Boolean visible) throws IOException {
        if (file == null) return;
        ObjectNode line = JSON.createObjectNode().put("id", id).put("at", Instant.now().toString());
        if (userId != null) line.put("userId", userId);
        if (conversationId != null) line.put("conversationId", conversationId);
        line.put("source", source);
        if (visible != null) line.put("visible", visible);
        createPrivately();
        // A line cut short by a crash must not swallow the next one: start on a new line, blank ones are skipped.
        Files.writeString(file, "\n" + line + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
    }

    /** null when this computer did not make the file, or its conversation was deleted. */
    public synchronized Entry find(String id) {
        if (file == null || id == null || !Files.isRegularFile(file)) return null;
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                Entry e = parse(line);
                if (e != null && id.equals(e.id())) return e;
            }
        } catch (IOException e) {
            log.warn("[AIGC] label records could not be read: {}", e.getClass().getSimpleName());
        }
        return null;
    }

    /**
     * The files with the visible label the AI made last for this user since {@code since}: all of one conversation, or of
     * one job outside a conversation. A job in the background may not have noted whose it was; it counts for everyone.
     */
    public synchronized List<Entry> lastLabelledFiles(Long userId, Instant since) {
        List<Entry> files = new ArrayList<>();
        if (file == null || !Files.isRegularFile(file)) return files;
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                Entry e = parse(line);
                if (e != null && Boolean.TRUE.equals(e.visible()) && (e.userId() == null || e.userId().equals(userId))
                        && !AigcFileLabels.EXPORTED.equals(e.source()) && !AigcFileLabels.COPIED.equals(e.source())
                        && madeAt(e).isAfter(since)) files.add(e);
            }
        } catch (IOException e) {
            log.warn("[AIGC] label records could not be read: {}", e.getClass().getSimpleName());
        }
        if (files.isEmpty()) return files;
        String last = job(files.get(files.size() - 1));
        files.removeIf(e -> !last.equals(job(e)));
        return files;
    }

    static Instant madeAt(Entry e) {
        try {
            return Instant.parse(e.at());
        } catch (RuntimeException broken) {
            return Instant.EPOCH;
        }
    }

    private static String job(Entry e) {
        return e.conversationId() != null ? "c:" + e.conversationId() : "s:" + e.source();
    }

    public void deleteConversation(String conversationId) {
        try {
            deleteConversationOrFail(conversationId);
        } catch (IOException e) {
            notDeleted(e);
        }
    }

    /** Same, for the deletion of a case, which tries again when something is left. */
    public void deleteConversationOrFail(String conversationId) throws IOException {
        if (conversationId != null) remove(e -> conversationId.equals(e.conversationId()));
    }

    public void deleteUser(Long userId) {
        if (userId == null) return;
        try {
            remove(e -> userId.equals(e.userId()));
        } catch (IOException e) {
            notDeleted(e);
        }
    }

    private static void notDeleted(IOException e) {
        log.warn("[AIGC] could not delete label records: {}", e.getClass().getSimpleName());
    }

    private synchronized void remove(Predicate<Entry> gone) throws IOException {
        if (file == null || !Files.isRegularFile(file)) return;
        List<String> kept = new ArrayList<>();
        boolean changed = false;
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            Entry e = parse(line);
            if (e != null && gone.test(e)) changed = true;
            else if (!line.isBlank()) kept.add(line);
        }
        if (!changed) return;
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        createPrivate(tmp);
        Files.write(tmp, kept, StandardCharsets.UTF_8);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static Entry parse(String line) {
        if (line.isBlank()) return null;
        try {
            JsonNode n = JSON.readTree(line);
            return new Entry(n.path("id").asText(null), n.path("at").asText(null),
                    n.hasNonNull("userId") ? n.get("userId").asLong() : null,
                    n.path("conversationId").asText(null), n.path("source").asText(null),
                    n.hasNonNull("visible") ? n.get("visible").asBoolean() : null);
        } catch (IOException e) {
            return null;
        }
    }

    private void createPrivately() throws IOException {
        if (Files.isRegularFile(file)) return;
        Path dir = file.getParent();
        if (!Files.isDirectory(dir)) {
            Files.createDirectories(dir.getParent());
            if (POSIX) Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            else Files.createDirectory(dir);
        }
        createPrivate(file);
    }

    private static void createPrivate(Path target) throws IOException {
        if (POSIX) Files.createFile(target, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        else Files.createFile(target);
    }
}
