// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.storage;

import com.checkba.service.office.OfficePackageLoss;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;

/** Durable full exports awaiting a decision, sharing the retained originals' lock and budget. */
public final class PendingOfficeDraftStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final RetainedOriginalStore originals;

    public record Context(long actorId, String fileUid, String documentSession) {
        public Context {
            if (actorId <= 0 || fileUid == null || fileUid.isBlank() || fileUid.length() > 512
                    || documentSession == null || documentSession.isBlank() || documentSession.length() > 512)
                throw new IllegalArgumentException("A draft identity is required");
        }
    }
    public record Draft(String id, Context context, long revision, long size, String sha256,
                        String sourceSha256, String savedAt, List<OfficePackageLoss.Finding> findings, boolean retained) {
        public Draft(String id, Context context, long revision, long size, String sha256,
                     String sourceSha256, String savedAt, List<OfficePackageLoss.Finding> findings) {
            this(id, context, revision, size, sha256, sourceSha256, savedAt, findings, true);
        }
    }

    public PendingOfficeDraftStore(RetainedOriginalStore originals) { this.originals = originals; }

    public Draft write(Context context, Path candidate, String sourceSha256,
                       List<OfficePackageLoss.Finding> findings, long revision) throws IOException {
        if (revision < 0 || sourceSha256 == null || !sourceSha256.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("A source digest and revision are required");
        return originals.locked(() -> {
            Draft previous = readLatest(context);
            if (previous != null && previous.revision() >= revision) {
                if (previous.revision() == revision && previous.sourceSha256().equals(sourceSha256)
                        && previous.sha256().equals(RetainedOriginalStore.digest(candidate))) return previous;
                throw new IOException("OFFICE_DRAFT_STALE");
            }
            if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) throw new IOException("OFFICE_DRAFT_UNAVAILABLE");
            long size = Files.size(candidate);
            originals.requireCapacity(size, previous == null ? 0 : previous.size());
            Path session = session(context);
            Files.createDirectories(session);
            // Persist each newly created directory entry before acknowledging the draft.
            for (Path dir = session; !dir.equals(originals.root()); dir = dir.getParent())
                RetainedOriginalStore.forceDirectory(dir.getParent());
            String id = UUID.randomUUID().toString();
            Path entry = Files.createDirectory(session.resolve(id));
            Path pointer = session.resolve(".latest-" + id);
            boolean published = false;
            try {
                Path payload = entry.resolve("original.bin");
                try (var input = Files.newInputStream(candidate, LinkOption.NOFOLLOW_LINKS);
                     var output = FileChannel.open(payload, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    input.transferTo(Channels.newOutputStream(output));
                    output.force(true);
                }
                Draft draft = new Draft(id, context, revision, Files.size(payload), RetainedOriginalStore.digest(payload),
                        sourceSha256, Instant.now().toString(), List.copyOf(findings));
                if (draft.size() != size || !draft.sha256().equals(RetainedOriginalStore.digest(candidate)))
                    throw new IOException("OFFICE_DRAFT_CHANGED");
                writeForced(entry.resolve("manifest.json"), JSON.writeValueAsBytes(draft));
                RetainedOriginalStore.forceDirectory(entry);
                RetainedOriginalStore.forceDirectory(session);
                writeForced(pointer, id.getBytes(StandardCharsets.UTF_8));
                Files.move(pointer, session.resolve("latest"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                published = true;
                RetainedOriginalStore.forceDirectory(session);
                // The latest full snapshot is durable; only its superseded draft may be removed.
                if (previous != null) deleteEntry(session.resolve(previous.id()));
                return draft;
            } finally {
                Files.deleteIfExists(pointer);
                if (!published) deleteEntry(entry);
            }
        });
    }

    public Draft latest(Context context) throws IOException { return originals.locked(() -> readLatest(context)); }

    public InputStream open(Context context, String id) throws IOException {
        return originals.locked(() -> {
            Draft draft = readLatest(context);
            if (draft == null || !draft.id().equals(id)) throw new IOException("OFFICE_DRAFT_NOT_FOUND");
            return Files.newInputStream(session(context).resolve(id).resolve("original.bin"), LinkOption.NOFOLLOW_LINKS);
        });
    }

    /** Call only after the matching bytes have been durably published to the destination. */
    public boolean complete(Context context, String id, String sha256) throws IOException {
        return originals.locked(() -> {
            Draft draft = readLatest(context);
            if (draft == null || !draft.id().equals(id) || !draft.sha256().equals(sha256)) return false;
            Path session = session(context);
            Files.delete(session.resolve("latest"));
            RetainedOriginalStore.forceDirectory(session);
            deleteEntry(session.resolve(id));
            return true;
        });
    }

    /** A newer successfully published export supersedes this document session's earlier drafts. */
    public boolean completeThrough(Context context, long revision) throws IOException {
        if (!Files.exists(originals.root(), LinkOption.NOFOLLOW_LINKS)) return false;
        return originals.locked(() -> {
            Draft draft = readLatest(context);
            if (draft == null || draft.revision() > revision) return false;
            Path session = session(context);
            Files.delete(session.resolve("latest"));
            RetainedOriginalStore.forceDirectory(session);
            deleteEntry(session.resolve(draft.id()));
            return true;
        });
    }

    public List<Draft> list(long actorId, String fileUid) throws IOException {
        Context identity = new Context(actorId, fileUid, "list");
        if (!Files.exists(originals.root(), LinkOption.NOFOLLOW_LINKS)) return List.of();
        return originals.locked(() -> {
            Path file = session(identity).getParent();
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return List.of();
            var result = new ArrayList<Draft>();
            try (var sessions = Files.list(file)) {
                for (Path session : sessions.toList()) {
                    if (!Files.isDirectory(session, LinkOption.NOFOLLOW_LINKS)) throw new IOException("OFFICE_DRAFT_DAMAGED");
                    Draft draft = readLatestAt(session);
                    if (draft == null) continue;
                    if (draft.context().actorId() != actorId || !draft.context().fileUid().equals(fileUid)
                            || !session(draft.context()).equals(session)) throw new IOException("OFFICE_DRAFT_DAMAGED");
                    result.add(draft);
                }
            }
            result.sort(Comparator.comparing(Draft::savedAt).reversed());
            return List.copyOf(result);
        });
    }

    private Draft readLatest(Context context) throws IOException {
        Draft draft = readLatestAt(session(context));
        if (draft != null && !draft.context().equals(context)) throw new IOException("OFFICE_DRAFT_DAMAGED");
        return draft;
    }

    private Draft readLatestAt(Path session) throws IOException {
        Path pointer = session.resolve("latest");
        if (!Files.exists(pointer, LinkOption.NOFOLLOW_LINKS)) return null;
        String id;
        try (var input = Files.newInputStream(pointer, LinkOption.NOFOLLOW_LINKS)) {
            id = new String(input.readNBytes(64), StandardCharsets.UTF_8);
        }
        if (!id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
            throw new IOException("OFFICE_DRAFT_DAMAGED");
        Path entry = session.resolve(id);
        Draft draft;
        try (var input = Files.newInputStream(entry.resolve("manifest.json"), LinkOption.NOFOLLOW_LINKS)) {
            draft = JSON.readValue(input, Draft.class);
        }
        Path payload = entry.resolve("original.bin");
        if (!id.equals(draft.id()) || draft.revision() < 0 || draft.size() != Files.size(payload)
                || !RetainedOriginalStore.digest(payload).equals(draft.sha256())) throw new IOException("OFFICE_DRAFT_DAMAGED");
        return new Draft(draft.id(), draft.context(), draft.revision(), draft.size(), draft.sha256(), draft.sourceSha256(), draft.savedAt(), draft.findings());
    }

    private Path session(Context context) {
        return originals.root().resolve("drafts").resolve(Long.toString(context.actorId()))
                .resolve(hash(context.fileUid())).resolve(hash(context.documentSession()));
    }

    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static void writeForced(Path path, byte[] bytes) throws IOException {
        try (var output = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            Channels.newOutputStream(output).write(bytes);
            output.force(true);
        }
    }

    private static void deleteEntry(Path entry) throws IOException {
        Files.deleteIfExists(entry.resolve("manifest.json"));
        Files.deleteIfExists(entry.resolve("original.bin"));
        Files.deleteIfExists(entry);
    }
}
