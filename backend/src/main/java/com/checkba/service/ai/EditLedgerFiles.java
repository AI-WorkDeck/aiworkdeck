// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

/**
 * Where {@link EditStateLedger} records survive a backend restart or app relaunch (dev-board#2604).
 *
 * <p>A record holds document text as the AI left it, so it is written to disk <b>only in desktop local mode</b>,
 * on the user's own machine ({@code edit-ledger} in the data folder of the brand). On a team server, the official cloud backend or
 * the web workbench nothing is written: the ledger stays in memory and a restart falls back to the "may have
 * changed" note. Layout: {@code <dir>/<hash(user)>/<hash(conversation)>/<hash(file)>.json}, directories 0700 and
 * files 0600; at most {@link EditStateLedger#MAX_ENTRIES} files. Deleting a conversation or an account deletes its
 * records ({@link #deleteConversation}, {@link #deleteUser}).
 */
@Component
public class EditLedgerFiles {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(EditLedgerFiles.class);
    private static final boolean POSIX = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

    private final Path dir;
    /** Told when records go away: (user, conversation); null means "all". */
    private final List<BiConsumer<Long, String>> deletions = new CopyOnWriteArrayList<>();

    @Autowired
    public EditLedgerFiles(@Value("${security.local-mode:false}") boolean localMode) {
        this(localMode ? defaultDir() : null);
    }

    /** {@code dir} null = memory only (non-local modes, and tests that do not opt in). */
    EditLedgerFiles(Path dir) {
        this.dir = dir;
    }

    /** {@code edit-ledger} in the data folder of the brand, or {@code -Dawd.editLedger.dir}. */
    static Path defaultDir() {
        String override = System.getProperty("awd.editLedger.dir");
        if (override != null && !override.isBlank()) return Path.of(override);
        return com.checkba.brand.BrandConfig.get().dataDir().resolve("edit-ledger");
    }

    boolean persistent() {
        return dir != null;
    }

    void onDeletion(BiConsumer<Long, String> listener) {
        deletions.add(listener);
    }

    Path fileOf(Long userId, String conversationId, Long fileId) {
        return dir.resolve(hash(String.valueOf(userId))).resolve(hash(conversationId)).resolve(hash(String.valueOf(fileId)) + ".json");
    }

    byte[] read(Long userId, String conversationId, Long fileId) throws IOException {
        if (dir == null) return null;
        Path file = fileOf(userId, conversationId, fileId);
        return Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
    }

    void write(Long userId, String conversationId, Long fileId, byte[] json) throws IOException {
        if (dir == null) return;
        Path file = fileOf(userId, conversationId, fileId);
        createPrivateDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        if (POSIX) {
            Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        }
        Files.write(tmp, json);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        prune();
    }

    /** The conversation was deleted: drop its records for every user. */
    public void deleteConversation(String conversationId) {
        try {
            deleteConversationOrFail(conversationId);
        } catch (IOException e) {
            log.warn("[EditLedger] could not delete records of a deleted conversation: {}", e.getClass().getSimpleName());
        }
    }

    /** Same, for a caller that tries again when something is left (dev-board#3020). */
    public void deleteConversationOrFail(String conversationId) throws IOException {
        if (conversationId == null) return;
        deletions.forEach(l -> l.accept(null, conversationId));
        if (dir == null || !Files.isDirectory(dir)) return;
        try (Stream<Path> users = Files.list(dir)) {
            for (Path user : users.toList()) deleteTree(user.resolve(hash(conversationId)));
        }
    }

    /** The account was deleted: drop all of its records. */
    public void deleteUser(Long userId) {
        if (userId == null) return;
        deletions.forEach(l -> l.accept(userId, null));
        if (dir == null) return;
        try {
            deleteTree(dir.resolve(hash(String.valueOf(userId))));
        } catch (IOException e) {
            log.warn("[EditLedger] could not delete records of a deleted account: {}", e.getClass().getSimpleName());
        }
    }

    private void createPrivateDirectories(Path target) throws IOException {
        if (Files.isDirectory(target)) return;
        createPrivateDirectories(target.getParent());
        if (POSIX) {
            Files.createDirectory(target, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } else {
            Files.createDirectory(target);
        }
    }

    /** Keep at most {@link EditStateLedger#MAX_ENTRIES} records: drop the least recently written. */
    private void prune() throws IOException {
        try (Stream<Path> files = Files.walk(dir)) {
            List<Path> all = files.filter(f -> f.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparingLong(f -> f.toFile().lastModified())).toList();
            for (int i = 0; i < all.size() - EditStateLedger.MAX_ENTRIES; i++) Files.deleteIfExists(all.get(i));
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    private static String hash(String s) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
