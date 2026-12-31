// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectFileService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The visible label on files the AI wrote in a project (dev-board#3062). The AI is never stopped to ask: the files are
 * written with the label, the page asks afterwards, and a user who wants none may have it taken out of that last batch.
 */
@Service
public class VisibleLabelFiles {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(VisibleLabelFiles.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** Older files are not "just now" any more. */
    private static final Duration RECENT = Duration.ofDays(7);
    private static final int MAX_FILE = 200 * 1024 * 1024;

    private final VisibleLabelService labels;
    private final AigcLabelLedger ledger;
    private final ProjectFileRepository rows;
    private final ProjectFileService files;

    public VisibleLabelFiles(VisibleLabelService labels, AigcLabelLedger ledger, ProjectFileRepository rows, ProjectFileService files) {
        this.labels = labels;
        this.ledger = ledger;
        this.rows = rows;
        this.files = files;
    }

    /**
     * {@code ask}: the AI made files with the label and the account has not answered yet. {@code files}: those of the
     * last batch in this project that still have it, only once the account asked for none.
     */
    public Map<String, Object> made(Long projectId, Long userId) {
        Map<String, Object> view = new LinkedHashMap<>();
        boolean ask = labels.unanswered() && !batch(userId).isEmpty();
        view.put("ask", ask);
        view.put("files", !ask && labels.enabled() && labels.turnedOff() ? labelled(projectId, userId).stream()
                .map(f -> Map.of("id", f.getId(), "name", f.getName())).toList() : List.of());
        view.put("termsVersion", labels.enabled() ? labels.termsVersion() : "");
        view.put("text", AigcVisibleMark.TEXT);
        return view;
    }

    /** Takes the label, and nothing else, out of these files of the last batch; returns the ones that changed. */
    public List<Long> remove(Long projectId, Set<Long> fileIds, Long userId) {
        List<Long> done = new ArrayList<>();
        if (!labels.enabled() || !labels.turnedOff()) return done;
        for (ProjectFile file : labelled(projectId, userId)) {
            if (!fileIds.contains(file.getId())) continue;
            try {
                byte[] bytes = files.getFileBytes(file.getId(), MAX_FILE), plain = AigcVisibleMark.remove(bytes, file.getFileType());
                if (plain == bytes) continue;
                files.overwriteBinaryContent(projectId, file.getId(), plain, userId);
                done.add(file.getId());
            } catch (IOException | RuntimeException e) {
                log.warn("[AIGC] visible label kept on a file: {}", e.getClass().getSimpleName());
            }
        }
        return done;
    }

    private List<AigcLabelLedger.Entry> batch(Long userId) {
        return ledger.lastLabelledFiles(userId, Instant.now().minus(RECENT));
    }

    private List<ProjectFile> labelled(Long projectId, Long userId) {
        List<AigcLabelLedger.Entry> batch = batch(userId);
        if (batch.isEmpty()) return List.of();
        Set<String> numbers = batch.stream().map(AigcLabelLedger.Entry::id).collect(Collectors.toSet());
        // The row of a file is written before its bytes.
        LocalDateTime since = LocalDateTime.ofInstant(AigcLabelLedger.madeAt(batch.get(0)).minus(Duration.ofHours(1)), ZoneId.systemDefault());
        List<ProjectFile> found = new ArrayList<>();
        for (ProjectFile file : rows.findByProjectIdAndIsFolderFalseAndIsDeletedFalseAndCreatedAtAfter(projectId, since)) {
            if (!AigcVisibleMark.supports(file.getFileType())) continue;
            try {
                byte[] bytes = files.getFileBytes(file.getId(), MAX_FILE);
                if (numbers.contains(number(AigcFileMark.read(bytes, file.getFileType()))) && AigcVisibleMark.on(bytes, file.getFileType())) found.add(file);
            } catch (IOException | RuntimeException e) {
                log.warn("[AIGC] a file could not be checked for the visible label: {}", e.getClass().getSimpleName());
            }
        }
        return found;
    }

    private static String number(String record) throws IOException {
        return record == null ? "" : JSON.readTree(record).path("ProduceID").asText();
    }
}
