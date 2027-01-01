// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.RememberedAiMark;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.RememberedAiMarkRepository;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.mobile.ProjectCatalogService;
import com.checkba.storage.ProjectStorageResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Notes in the vault that are copies of a file the AI may not read (dev-board#2801). Everything that hands notes to a
 * model asks {@link #current()}; the lawyer's own views do not. A note counts as a copy only when that is certain:
 * the uid of its source file, the ids it was saved with on this computer, or the very same bytes.
 * Whatever merely looks alike is reported by {@link #copiesOf} and stays readable.
 */
@Service
@RequiredArgsConstructor
public class VaultAiMarks {

    private final VaultService vault;
    private final VaultReviewService review;
    private final ProjectFileRepository files;
    private final RememberedAiMarkRepository remembered;
    private final ProjectStorageResolver storage;
    private final ProjectFileAccessService access;
    private final ProjectRepository projects;
    private final ProjectCatalogService catalog;
    private VaultLocalAiFolders localAiFolders;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setLocalAiFolders(VaultLocalAiFolders localAiFolders) {
        this.localAiFolders = localAiFolders;
    }

    public record Note(String path, String title) {}

    public record Copies(List<Note> same, List<Note> maybe) {}

    record Origin(Long projectId, String name, LocalDateTime createdAt) {}

    /**
     * What is kept from the AI right now; equal for as long as nobody changes a mark.
     *
     * @param localOnly folders only an AI on this computer may read (dev-board#3009)
     */
    public record Marks(Set<String> uids, Set<String> contents, Map<Long, Origin> origins, String me, VaultLocalAiFolders.Folders localOnly) {

        Marks(Set<String> uids, Set<String> contents, Map<Long, Origin> origins, String me) {
            this(uids, contents, origins, me, VaultLocalAiFolders.Folders.NONE);
        }

        /** For any AI that is not known to run on this computer. */
        public boolean blocks(VaultService.NoteView note) {
            return blocks(note, false);
        }

        /** @param onThisComputer the model has been checked ({@code LocalModelCheck}); never guess it */
        public boolean blocks(VaultService.NoteView note, boolean onThisComputer) {
            return !onThisComputer && localOnly.covers(note.path()) || isCopy(note);
        }

        private boolean isCopy(VaultService.NoteView note) {
            if (uids.isEmpty() && origins.isEmpty()) return false;
            if (contents.contains(note.revision())) return true;
            Map<String, String> props = VaultReview.props(note.content());
            String uid = props.get(VaultReview.SOURCE_UID);
            if (uid != null && !uid.isBlank()) return Arrays.stream(uid.split(",")).anyMatch(uids::contains);
            Origin origin = originOf(props);
            return origin != null && (origin.name().equals(sourceName(props))
                    || me != null && me.equals(props.get(VaultReview.SAVED_BY)) && savedAfter(origin.createdAt(), props));
        }

        private Origin originOf(Map<String, String> props) {
            Long file = VaultReviewService.longOrNull(props.get(VaultReview.SOURCE_FILE));
            Origin origin = file == null ? null : origins.get(file);
            return origin != null && Objects.equals(origin.projectId(),
                    VaultReviewService.longOrNull(props.get(VaultReview.SOURCE_PROJECT))) ? origin : null;
        }

        /** Ids start over in a new database, so an older note with the same id came from another file. */
        private static boolean savedAfter(LocalDateTime created, Map<String, String> props) {
            try {
                String saved = props.get(VaultReview.SAVED_AT);
                return created != null && saved != null && !Instant.parse(saved).isBefore(created.atZone(ZoneId.systemDefault()).toInstant());
            } catch (DateTimeParseException e) {
                return false;
            }
        }
    }

    public Marks current() {
        List<ProjectFile> blocked = files.findAllAiBlockedCandidates().stream()
                .filter(ProjectFileAccessService::isKeptFromAi).toList();
        Marks marks = marks(blocked);
        // Deleted for good while marked: the copy in the vault is still a copy
        for (RememberedAiMark mark : remembered.findByFileUidIsNotNull()) {
            if (!mark.getFileUid().isBlank()) marks.uids().add(mark.getFileUid());
        }
        if (localAiFolders == null) return marks;
        return new Marks(marks.uids(), marks.contents(), marks.origins(), marks.me(), localAiFolders.current());
    }

    /** The copies of one file, for the lawyer who has just kept it from the AI. */
    public Copies copiesOf(ProjectFile file) throws IOException {
        List<Note> same = new ArrayList<>();
        List<Note> maybe = new ArrayList<>();
        if (vault.rootIfPresent() == null) return new Copies(same, maybe);
        Marks marks = marks(List.of(file));
        Marks all = current();
        for (VaultService.Entry e : vault.tree()) {
            if (e.dir() || !VaultLinkIndex.isNote(e.path())) continue;
            VaultService.NoteView note;
            try {
                note = vault.read(e.path());
            } catch (IOException | RuntimeException unreadable) {
                continue; // nor can the AI read it
            }
            Note found = new Note(e.path(), stem(e.path()));
            if (marks.isCopy(note)) same.add(found);
            else if (!all.isCopy(note) && looksLike(note, file, marks)) maybe.add(found);
        }
        return new Copies(same, maybe);
    }

    /**
     * For a folder the lawyer picks anywhere on the disk: whether a file in it is one of any project's files the AI
     * may not read, or lies where such a file was before it went missing from a local folder.
     */
    public Predicate<Path> onDisk() {
        Predicate<Path> marked = access.aiBlockedOnDisk(storage);
        Set<Path> missing = new HashSet<>();
        for (RememberedAiMark mark : remembered.findAll()) {
            if (mark.getFileUid() != null || !files.findByProjectIdAndFilePathAndIsDeletedFalse(
                    mark.getProjectId(), mark.getFilePath()).isEmpty()) continue;
            try {
                missing.add(ProjectFileAccessService.real(storage.resolve(mark.getFilePath())));
            } catch (RuntimeException unresolved) {
                // nothing at that place on this computer
            }
        }
        return path -> marked.test(path) || !missing.isEmpty() && missing.contains(ProjectFileAccessService.real(path));
    }

    /** The project file at a place on the disk, so that a note made from it can be told by its uid; null for any other file. */
    public ProjectFile fileAt(Path path) {
        ProjectFile found = files.findFirstByExternalPathAndIsDeletedFalse(path.toString()).orElse(null);
        Path real = ProjectFileAccessService.real(path);
        for (Project project : found != null ? List.<Project>of() : projects.findAll()) {
            Path root = ProjectFileAccessService.real(storage.projectRoot(project.getId()));
            if (!real.startsWith(root) || real.equals(root)) continue;
            String key = "projects/" + project.getId() + "/" + root.relativize(real).toString().replace('\\', '/');
            found = files.findByProjectIdAndFilePathAndIsDeletedFalse(project.getId(), key).stream().findFirst()
                    .or(() -> files.findByProjectIdAndFilePathAndIsDeletedFalse(project.getId(), VaultPaths.nfc(key)).stream().findFirst())
                    .orElse(null);
            if (found != null) break;
        }
        if (found != null) catalog.ensureFileUid(found);
        return found;
    }

    private static boolean looksLike(VaultService.NoteView note, ProjectFile file, Marks marks) {
        Map<String, String> props = VaultReview.props(note.content());
        return marks.originOf(props) != null || file.getName().equalsIgnoreCase(sourceName(props))
                || stem(note.path()).replaceFirst(" \\d+$", "").equals(stem(file.getName())); // a second one of a name gets a number
    }

    private Marks marks(List<ProjectFile> blocked) {
        Set<String> uids = new HashSet<>();
        Set<String> contents = new HashSet<>();
        Map<Long, Origin> origins = new HashMap<>();
        for (ProjectFile f : blocked) {
            if (f.getUid() != null && !f.getUid().isBlank()) uids.add(f.getUid());
            String name = VaultPaths.nfc(f.getName() == null ? "" : f.getName());
            origins.put(f.getId(), new Origin(f.getProjectId(), name, f.getCreatedAt()));
            if (VaultLinkIndex.isNote(name)) {
                String content = contentOf(f);
                if (content != null) contents.add(content);
            }
        }
        return new Marks(uids, contents, origins, blocked.isEmpty() ? null : review.team().me());
    }

    private String contentOf(ProjectFile file) {
        try {
            if (Boolean.TRUE.equals(file.getIsDeleted()) && !files.findByProjectIdAndFilePathAndIsDeletedFalse(
                    file.getProjectId(), file.getFilePath()).isEmpty()) return null; // another file has taken its place
            Path path = storage.resolve(file.getFilePath());
            return Files.size(path) > VaultService.MAX_NOTE_BYTES ? null : VaultService.hash(Files.readAllBytes(path));
        } catch (IOException | RuntimeException notHere) {
            return null; // nothing on this computer to compare with
        }
    }

    /** The file name a note gives as its source: the last part of the path, whoever wrote the note. */
    private static String sourceName(Map<String, String> props) {
        String source = props.getOrDefault(VaultReview.SOURCE, props.getOrDefault("source", ""));
        return VaultPaths.nfc(source.substring(source.lastIndexOf('/') + 1).trim());
    }

    private static String stem(String path) {
        String base = VaultPaths.nfc(VaultLinkIndex.baseName(path));
        int dot = base.lastIndexOf('.');
        return (dot > 0 ? base.substring(0, dot) : base).toLowerCase(Locale.ROOT);
    }
}
