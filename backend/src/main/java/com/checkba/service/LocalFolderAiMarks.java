// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.RememberedAiMark;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.RememberedAiMarkRepository;
import com.checkba.storage.ProjectStorageResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Files in a local folder are moved, renamed and edited by other programs, and a check of the folder then replaces
 * rows. This keeps the mark "not for the AI" (dev-board#2801) on the file through that.
 */
@Component
@RequiredArgsConstructor
class LocalFolderAiMarks {
    private final RememberedAiMarkRepository remembered;
    private final ProjectFileRepository files;
    private final ProjectStorageResolver storage;

    /** The same place for a file system that ignores letter case; on others two such names share a mark, which is the safe side. */
    private static String place(String path) {
        return path == null ? "" : ProjectFileService.foldPath(ProjectFileAccessService.pathKey(path));
    }

    private static boolean live(ProjectFile file) {
        return !Boolean.TRUE.equals(file.getIsDeleted()) && !Boolean.TRUE.equals(file.getIsFolder());
    }

    /** {@code byId}: every row of the project as it was when the folder was read. */
    Vanishing vanishing(Long projectId, Map<Long, ProjectFile> byId) {
        return new Vanishing(projectId, byId);
    }

    /** Rows that one check of a folder forgets. */
    final class Vanishing {
        private final Long projectId;
        private final Map<Long, ProjectFile> byId;
        private final Map<Long, List<ProjectFile>> originals = new HashMap<>();
        private final Map<String, List<RememberedAiMark>> marks = new HashMap<>();

        private Vanishing(Long projectId, Map<Long, ProjectFile> byId) {
            this.projectId = projectId;
            this.byId = byId;
            for (ProjectFile f : byId.values()) {
                if (live(f) && f.getAiRedactedFileId() != null) originals.computeIfAbsent(f.getAiRedactedFileId(), k -> new ArrayList<>()).add(f);
            }
            for (RememberedAiMark mark : remembered.findByProjectIdAndFileUidIsNull(projectId)) {
                marks.computeIfAbsent(place(mark.getFilePath()), k -> new ArrayList<>()).add(mark);
            }
        }

        /**
         * In the transaction that forgets this row (and with a folder all rows under it), once it is certain that it
         * goes: a mark remembered for a file that stays would come back after a lawyer has removed it.
         */
        void forget(ProjectFile gone) {
            if (Boolean.TRUE.equals(gone.getIsFolder())) {
                for (ProjectFile child : files.findByProjectIdAndParentId(projectId, gone.getId())) forget(child);
                return;
            }
            // What was last known about a place replaces what was known before, also when it was "the AI may read it"
            replace(gone, live(gone) && ProjectFileAccessService.isAiMarked(gone));
            for (ProjectFile original : originals.getOrDefault(gone.getId(), List.of())) {
                if (ProjectFileAccessService.isAiMarked(original)) replace(original, true);
            }
        }

        private void replace(ProjectFile f, boolean marked) {
            if (f.getFilePath() == null) return;
            List<RememberedAiMark> outdated = marks.remove(place(f.getFilePath()));
            if (outdated != null) remembered.deleteAllInBatch(outdated);
            if (!marked) return;
            ProjectFile copy = byId.get(f.getAiRedactedFileId());
            RememberedAiMark mark = new RememberedAiMark();
            mark.setProjectId(projectId);
            mark.setFilePath(f.getFilePath());
            mark.setFileSize(f.getFileSize());
            mark.setBlockedAt(f.getAiBlockedAt());
            mark.setRedactedFileId(f.getAiRedactedFileId());
            mark.setRedactedPath(copy == null ? null : copy.getFilePath());
            marks.computeIfAbsent(place(f.getFilePath()), k -> new ArrayList<>()).add(remembered.save(mark));
        }
    }

    public Check check(Long projectId, List<ProjectFile> rows, Map<Long, ProjectFile> vanished) {
        return new Check(projectId, rows.stream().filter(f -> live(f) && ProjectFileAccessService.isAiMarked(f)).toList(), vanished);
    }

    /** One check of a folder. */
    final class Check {
        private final Long projectId;
        private final List<ProjectFile> kept;
        private final Map<Long, ProjectFile> vanished;
        private final Map<String, RememberedAiMark> marks = new HashMap<>();

        private Check(Long projectId, List<ProjectFile> kept, Map<Long, ProjectFile> vanished) {
            this.projectId = projectId;
            this.kept = kept;
            this.vanished = vanished;
            for (RememberedAiMark mark : remembered.findByProjectIdAndFileUidIsNull(projectId)) marks.put(place(mark.getFilePath()), mark);
        }

        /** Called for files found on disk without a row, after renamed files have been recognised and before the rows are stored. */
        void mark(ProjectFile found) {
            RememberedAiMark mark = marks.get(place(found.getFilePath()));
            if (mark != null) {
                found.setAiBlocked(true);
                found.setAiBlockedAt(mark.getBlockedAt());
                found.setAiRedactedFileId(mark.getRedactedFileId());
                return;
            }
            for (ProjectFile f : kept) {
                // Only the letter case or the Unicode form of the name changed: the old row still finds the file
                if (place(f.getFilePath()).equals(place(found.getFilePath())) && sameOnDisk(f, found)) {
                    ProjectFileAccessService.inheritAiBlock(found, f);
                    return;
                }
            }
            String foundExt = LocalProjectService.extensionOf(found.getName());
            Long foundSize = found.getFileSize();
            boolean nonEmpty = foundSize != null && foundSize > 0;
            for (ProjectFile f : vanished.values()) {
                // Renamed (or moved) and edited at once, or moved and renamed unchanged: mark until a lawyer says otherwise
                if (ProjectFileAccessService.isAiMarked(f)
                        && Objects.equals(LocalProjectService.extensionOf(f.getName()), foundExt)
                        && (Objects.equals(f.getParentId(), found.getParentId()) || found.getName().equals(f.getName())
                                || nonEmpty && Objects.equals(f.getFileSize(), foundSize))) {
                    ProjectFileAccessService.inheritAiBlock(found, f);
                    found.setAiBlockGuessed(true);
                    return;
                }
            }
            if (nonEmpty) {
                for (ProjectFile f : kept) {
                    // Duplicated outside the app: same extension and non-zero size as a marked file still in place
                    if (Objects.equals(LocalProjectService.extensionOf(f.getName()), foundExt)
                            && Objects.equals(f.getFileSize(), foundSize)) {
                        ProjectFileAccessService.inheritAiBlock(found, f);
                        found.setAiBlockGuessed(true);
                        return;
                    }
                }
                for (RememberedAiMark rememberedMark : marks.values()) {
                    // Moved away and brought back under another name: same extension and non-zero size
                    if (Objects.equals(extensionOfPath(rememberedMark.getFilePath()), foundExt)
                            && Objects.equals(rememberedMark.getFileSize(), foundSize)) {
                        found.setAiBlocked(true);
                        found.setAiBlockedAt(rememberedMark.getBlockedAt());
                        found.setAiRedactedFileId(rememberedMark.getRedactedFileId());
                        found.setAiBlockGuessed(true);
                        return;
                    }
                }
            }
        }

        private static String extensionOfPath(String filePath) {
            if (filePath == null) return "";
            int slash = Math.max(filePath.lastIndexOf('/'), filePath.lastIndexOf('\\'));
            return LocalProjectService.extensionOf(slash >= 0 ? filePath.substring(slash + 1) : filePath);
        }

        private boolean sameOnDisk(ProjectFile a, ProjectFile b) {
            try {
                return Files.isSameFile(storage.resolve(a.getFilePath()), storage.resolve(b.getFilePath()));
            } catch (IOException | RuntimeException gone) {
                return false;
            }
        }

        /** At the end: files that came back find each other again, and what has been given back is no longer remembered. */
        void finish() {
            if (marks.isEmpty()) return;
            Map<String, ProjectFile> byPlace = new HashMap<>();
            Set<Long> ids = new HashSet<>();
            for (ProjectFile f : files.findByProjectId(projectId)) {
                ids.add(f.getId());
                if (live(f) && !vanished.containsKey(f.getId())) byPlace.put(place(f.getFilePath()), f);
            }
            for (RememberedAiMark mark : marks.values()) {
                ProjectFile back = byPlace.get(place(mark.getFilePath()));
                if (back == null) continue;
                boolean copyMissing = mark.getRedactedPath() != null && !ids.contains(mark.getRedactedFileId())
                        && Objects.equals(back.getAiRedactedFileId(), mark.getRedactedFileId());
                if (copyMissing && ProjectFileAccessService.isAiMarked(back)) {
                    ProjectFile copy = byPlace.get(place(mark.getRedactedPath()));
                    if (copy == null) continue; // still away
                    back.setAiRedactedFileId(copy.getId());
                    ProjectFileAccessService.storeAiBlock(back, files);
                }
                remembered.delete(mark);
            }
        }
    }
}
