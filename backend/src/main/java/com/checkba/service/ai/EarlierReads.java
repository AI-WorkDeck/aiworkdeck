// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectAiMessageRepository.HistoryLine;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileAccessService;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What an old conversation read from files that have since been kept from the AI (dev-board#2801).
 * The stored conversation is not changed; only what is replayed to the model is.
 *
 * <p>A result says where it came from only through its call. Replies written after the last file was marked
 * were already guarded when they ran. In older ones a result is replayed only if its call names a file the AI
 * may still read: "read the open document" could have been the original.
 */
final class EarlierReads {

    private static final Pattern NUMBER = Pattern.compile("(?<![\\p{L}\\p{N}.])\\d{1,18}(?![\\p{L}\\p{N}.])");
    private static final Pattern FILE_ID = Pattern.compile("(?i)file_?ids?\"?\\s*[:=]\\s*[\\[\"\\s]*\\d");
    private static final Pattern DOCUMENT_READ = Pattern.compile("<tool_code\\b[^>]*>\\s*(?:doc|sheet|slide|pdf)_\\w+\\((?![^<]*file_?ids?\"?\\s*[:=])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CALL = Pattern.compile("(?s)<tool_code\\b[^>]*>(.*?)(?:</tool_code>|\\z)");

    private final Set<String> ids = new HashSet<>();
    private final List<String> names;
    private final LocalDateTime lastMarked;

    EarlierReads(List<ProjectFile> blocked) {
        for (ProjectFile file : blocked) ids.add(String.valueOf(file.getId()));
        names = blocked.stream().map(ProjectFile::getName).filter(n -> n != null && !n.isBlank()).distinct().toList();
        lastMarked = blocked.stream().map(ProjectFile::getAiBlockedAt).filter(Objects::nonNull)
                .max(LocalDateTime::compareTo).orElse(null);
    }

    static String removed() {
        return LangText.of("原件内容已移除", "Content of the original removed");
    }

    /** Whether this result must not go to the model again. */
    boolean withholds(HistoryLine reply, String call, String result) {
        if (ids.isEmpty()) return false;
        if (cites(call) || mentions(call) || mentions(result)) return true;
        return before(reply) && !FILE_ID.matcher(call == null ? "" : call).find();
    }

    /** Whether a summary written earlier may hold words of an original. */
    boolean anyBefore(List<HistoryLine> history) {
        return history.stream().anyMatch(this::before);
    }

    /** True on the first turn after the mark, if the conversation had read an original by then. */
    boolean firstTurnAfterReading(List<HistoryLine> history, java.util.function.BooleanSupplier originalAttached) {
        boolean read = false;
        for (HistoryLine line : history) {
            if (!before(line)) {
                if ("ASSISTANT".equalsIgnoreCase(line.role()) && !line.modelText().isBlank()) return false;
                continue;
            }
            read = read || read(line.content());
        }
        return anyBefore(history) && (read || originalAttached.getAsBoolean());
    }

    private boolean read(String content) {
        if (content == null) return false;
        if (mentions(content) || DOCUMENT_READ.matcher(content).find()) return true;
        Matcher call = CALL.matcher(content);
        while (call.find()) if (cites(call.group(1))) return true;
        return false;
    }

    /** A line without a time is as old as can be. */
    private boolean before(HistoryLine line) {
        return lastMarked != null && (line.createdAt() == null || !line.createdAt().isAfter(lastMarked));
    }

    private boolean cites(String call) {
        if (call == null) return false;
        Matcher number = NUMBER.matcher(call);
        while (number.find()) if (ids.contains(number.group())) return true;
        return false;
    }

    private boolean mentions(String text) {
        return names.stream().anyMatch(name -> ProjectFileAccessService.mentions(text, name));
    }
}
