// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

/** Local-only confirmed input. No expiry; only explicit discard or a confirmed save clears text. */
public final class OfficeInputRecoveryStore {
    private final RetainedOriginalStore originals;
    private final ObjectMapper json = new ObjectMapper();
    public record Input(String sessionId, String entryId, long revision, String text,
                        String fileName, String sheet, String cell, String at, boolean active) {
        public Input(String sessionId, String entryId, long revision, String text, String fileName, String sheet, String cell, String at) {
            this(sessionId, entryId, revision, text, fileName, sheet, cell, at, false);
        }
    }
    public record State(Map<String, Input> entries, Map<String, Long> discarded, Map<String, Long> completed, Map<String, Long> active) {
        public State { if (active == null) active = new HashMap<>(); }
        public State() { this(new HashMap<>(), new HashMap<>(), new HashMap<>(), new HashMap<>()); }
    }
    public OfficeInputRecoveryStore(RetainedOriginalStore originals) { this.originals = originals; }

    public List<Input> list(long actor, String uid) throws IOException {
        return originals.locked(() -> {
            State state = read(path(actor, uid)); long now = System.currentTimeMillis();
            return state.entries().values().stream().map(i -> new Input(i.sessionId(), i.entryId(), i.revision(), i.text(),
                    i.fileName(), i.sheet(), i.cell(), i.at(), state.active().getOrDefault(i.sessionId(), 0L) > now)).toList();
        });
    }
    public void write(long actor, String uid, Input input) throws IOException {
        validate(input.sessionId(), input.entryId(), input.revision());
        if (input.text() == null || input.text().length() > 1024 * 1024 || input.fileName() == null
                || input.fileName().length() > 1024 || (input.sheet() != null && input.sheet().length() > 1024)
                || (input.cell() != null && input.cell().length() > 128)) throw new IOException("INPUT_RECOVERY_INVALID");
        try { Instant.parse(input.at()); } catch (RuntimeException e) { throw new IOException("INPUT_RECOVERY_INVALID"); }
        change(actor, uid, state -> {
            String key = input.sessionId() + "/" + input.entryId();
            var previous = state.entries().get(key);
            if (input.revision() <= state.completed().getOrDefault(input.sessionId(), 0L)
                    || input.revision() <= state.discarded().getOrDefault(key, 0L)
                    || (previous != null && input.revision() <= previous.revision())) return;
            state.entries().put(key, input);
        });
    }
    public void discard(long actor, String uid, String session, String entry, long revision) throws IOException {
        discard(actor, uid, session, entry, revision, null);
    }
    public void discard(long actor, String uid, String session, String entry, long revision, String ownerSession) throws IOException {
        validate(session, entry, revision);
        change(actor, uid, state -> {
            if (!session.equals(ownerSession) && state.active().getOrDefault(session, 0L) > System.currentTimeMillis()) throw new IOException("INPUT_RECOVERY_ACTIVE");
            String key = session + "/" + entry;
            state.discarded().merge(key, revision, Math::max);
            var previous = state.entries().get(key);
            if (previous != null && previous.revision() <= revision) state.entries().remove(key);
        });
    }
    public void lease(long actor, String uid, String session, long until) throws IOException {
        validate(session, session, 1);
        change(actor, uid, state -> state.active().put(session, Math.max(0, Math.min(until, System.currentTimeMillis() + 30000))));
    }
    public void completeThrough(long actor, String uid, String session, long revision) throws IOException {
        validate(session, session, revision);
        change(actor, uid, state -> {
            state.completed().merge(session, revision, Math::max);
            state.entries().values().removeIf(input -> input.sessionId().equals(session) && input.revision() <= revision);
            // Keep session watermark, so an in-flight older request cannot resurrect cleared text.
            state.discarded().entrySet().removeIf(e -> e.getKey().startsWith(session + "/") && e.getValue() <= revision);
        });
    }
    private static void validate(String session, String entry, long revision) throws IOException {
        try {
            if (!UUID.fromString(session).toString().equals(session) || !UUID.fromString(entry).toString().equals(entry)
                    || revision <= 0) throw new IllegalArgumentException();
        } catch (RuntimeException e) { throw new IOException("INPUT_RECOVERY_INVALID"); }
    }
    private Path path(long actor, String uid) throws IOException {
        if (actor <= 0 || uid == null || uid.isBlank() || uid.length() > 128) throw new IOException("INPUT_RECOVERY_INVALID");
        try {
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((actor + ":" + uid).getBytes(StandardCharsets.UTF_8)));
            return originals.root().resolve("input-recovery").resolve(hash).resolve("original.bin");
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private State read(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return new State();
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 8 * 1024 * 1024)
            throw new IOException("INPUT_RECOVERY_UNAVAILABLE");
        return json.readValue(Files.readAllBytes(path), State.class);
    }
    @FunctionalInterface private interface StateUpdate { void accept(State state) throws IOException; }
    private void change(long actor, String uid, StateUpdate update) throws IOException {
        originals.locked(() -> {
            Path path = path(actor, uid);
            State state = read(path);
            update.accept(state);
            byte[] bytes = json.writeValueAsBytes(state);
            if (bytes.length > 8 * 1024 * 1024) throw new IOException("INPUT_RECOVERY_FULL");
            originals.requireCapacity(bytes.length, Files.exists(path) ? Files.size(path) : 0);
            Files.createDirectories(path.getParent());
            RetainedOriginalStore.forceDirectory(path.getParent().getParent());
            RetainedOriginalStore.forceDirectory(originals.root());
            Path staging = Files.createTempDirectory(path.getParent(), ".pending-");
            Path temporary = staging.resolve("original.bin");
            try {
                try (var channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    ByteBuffer buffer = ByteBuffer.wrap(bytes);
                    while (buffer.hasRemaining()) channel.write(buffer);
                    channel.force(true);
                }
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                RetainedOriginalStore.forceDirectory(path.getParent());
            } finally { Files.deleteIfExists(temporary); Files.deleteIfExists(staging); }
            return null;
        });
    }
}
