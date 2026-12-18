// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.storage;

import com.checkba.service.messagecenter.MessageCenterSource;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * dev-board#2207: tells the user, in the message centre, that a new project's leftovers from an earlier database were
 * moved to {@code {globalRoot}/orphaned}, or that none of them could be moved. The entries are the move records themselves ({@code <time>-project-<id>.json});
 * marking one read writes {@code readAt} into it. Local only: nothing is stored in the database.
 */
@Component
public class LocalStorageMessageCenterSource implements MessageCenterSource {
    static final String ID = "local-storage";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ProjectStorageResolver storage;

    public LocalStorageMessageCenterSource(ProjectStorageResolver storage) { this.storage = storage; }

    @Override public String id() { return ID; }
    @Override public boolean localOnly() { return true; }

    private Path parking() { return storage.globalRoot().resolve("orphaned"); }

    private List<Path> records() {
        Path dir = parking();
        if (!Files.isDirectory(dir)) return List.of();
        try (var s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().matches("\\d{8}-\\d{6}-project-\\d+(-\\d+)?\\.json"))
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed()).toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    @Override
    public Snapshot list(Long userId, int limit) {
        List<Entry> items = new ArrayList<>();
        long unread = 0;
        for (Path record : records()) {
            ObjectNode r = read(record);
            if (r == null) continue;
            // Announce a move, and also a record where nothing moved and every move failed: those leftovers are
            // still in place. A record with only "kept" entries (same case folder re-opened) says nothing.
            boolean movedAny = !r.path("moved").isEmpty();
            if (!movedAny && r.path("notMoved").isEmpty()) continue;
            Instant at = parse(r.path("at").asText(null));
            Instant readAt = parse(r.path("readAt").asText(null));
            if (readAt == null) unread++;
            if (items.size() < limit) {
                long projectId = r.path("projectId").asLong();
                items.add(new Entry(ID + ":" + record.getFileName(), ID, StorageText.get("noticeSource"), "info",
                        StorageText.get(movedAny ? "orphanedTitle" : "notMovedTitle"),
                        StorageText.get(movedAny ? "orphanedBody" : "notMovedBody").replace("{path}", parking().toString()),
                        projectId, String.valueOf(projectId), r.path("projectName").asText(null), at, readAt, "none", Map.of()));
            }
        }
        return new Snapshot(items, unread, 0, List.of(), records().size() > limit);
    }

    @Override
    public void markRead(Long userId, String itemId) {
        Path record = resolve(itemId);
        ObjectNode r = record == null ? null : read(record);
        if (r == null || r.hasNonNull("readAt")) return;
        r.put("readAt", Instant.now().toString());
        try {
            Files.writeString(record, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(r), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // read state is best effort
        }
    }

    @Override
    public Map<String, Object> target(Long userId, String itemId) { return Map.of(); }

    private Path resolve(String itemId) {
        if (itemId == null) return null;
        String name = itemId.startsWith(ID + ":") ? itemId.substring(ID.length() + 1) : itemId;
        if (!name.matches("\\d{8}-\\d{6}-project-\\d+(-\\d+)?\\.json")) return null;
        Path p = parking().resolve(name).normalize();
        return p.startsWith(parking()) && Files.isRegularFile(p) ? p : null;
    }

    private static ObjectNode read(Path record) {
        try {
            return JSON.readTree(record.toFile()) instanceof ObjectNode o ? o : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static Instant parse(String s) {
        try { return s == null ? null : Instant.parse(s); } catch (RuntimeException e) { return null; }
    }
}
