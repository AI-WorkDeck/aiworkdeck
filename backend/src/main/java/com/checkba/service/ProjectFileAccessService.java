// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.MeetingRecording;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.meeting.TranscriptSources;
import com.checkba.service.sensitive.SensitiveRecoveryKit;
import com.checkba.storage.ProjectStorageResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/** File visibility is always subordinate to current project membership. */
@Service
@RequiredArgsConstructor
public class ProjectFileAccessService {
    public static final String UNAVAILABLE_MESSAGE = "抱歉文件还在准备中，请联系您的律师。";

    private final ProjectMemberService members;
    private final UserRepository users;
    private final ProjectFileRepository files;
    /** Absent only in tests; then a file or transcript that depends on an attempt is refused. */
    @Autowired(required = false)
    private TranscriptSources transcripts;

    public static class FileAccessDeniedException extends IllegalArgumentException {
        public FileAccessDeniedException() { super(UNAVAILABLE_MESSAGE); }
    }

    public boolean isClient(Long projectId, Long userId) {
        if (projectId == null || userId == null) return true;
        if (members.isClient(projectId, userId)) return true;
        // A global customer account must not gain staff access through a default project role.
        return users.findById(userId)
                .map(user -> "CLIENT".equalsIgnoreCase(user.getRole()))
                .orElse(true);
    }

    public boolean canRead(ProjectFile file, Long userId) {
        if (file == null || userId == null || file.getProjectId() == null
                || Boolean.TRUE.equals(file.getIsDeleted())
                || !members.hasReadPermission(file.getProjectId(), userId)) return false;
        if (!isClient(file.getProjectId(), userId)) return true;
        // dev-board#2084: AI 助手文件（计划/任务清单）对客户一律不可读，即使被标过客户可见。
        Predicate<ProjectFile> open = openToClient(userId);
        return open.test(file) && sourcesOpen(file.getProjectId(), transcriptSources(file), open);
    }

    private Predicate<ProjectFile> openToClient(Long userId) {
        return f -> (Objects.equals(f.getUserId(), userId) || Boolean.TRUE.equals(f.getClientVisible()))
                && !AiAssistantFiles.contains(f, files);
    }

    /** Resolve project membership and role once for a single list/search request, never across requests. */
    public Predicate<ProjectFile> readFilterForProject(Long projectId, Long userId) {
        boolean readable = projectId != null && userId != null && members.hasReadPermission(projectId, userId);
        boolean client = readable && isClient(projectId, userId);
        Set<Long> aiAssistant = client ? AiAssistantFiles.subtreeIds(projectId, files) : Set.of();
        Predicate<ProjectFile> open = file -> (Objects.equals(file.getUserId(), userId)
                || Boolean.TRUE.equals(file.getClientVisible())) && !aiAssistant.contains(file.getId());
        return file -> readable && file != null && Objects.equals(projectId, file.getProjectId())
                && !Boolean.TRUE.equals(file.getIsDeleted())
                && (!client || open.test(file) && sourcesOpen(projectId, transcriptSources(file), open));
    }

    // ---- dev-board#484: a transcript may hold names taken from case materials, so it is only as open as they are. ----

    /** Every material behind these attempts, and behind those materials, still exists in this project and passes. */
    private boolean sourcesOpen(Long projectId, Collection<String> attemptIds, Predicate<ProjectFile> open) {
        return sourcesOpen(projectId, attemptIds, open, new HashSet<>());
    }

    private boolean sourcesOpen(Long projectId, Collection<String> attemptIds, Predicate<ProjectFile> open, Set<Long> seen) {
        if (attemptIds.isEmpty()) return true;
        Set<Long> ids = transcripts == null ? null : transcripts.materials(projectId, attemptIds).orElse(null);
        if (ids == null) return false;
        for (Long id : ids) {
            if (!seen.add(id)) continue;
            ProjectFile source = files.findById(id).orElse(null);
            if (source == null || Boolean.TRUE.equals(source.getIsDeleted()) || !Objects.equals(projectId, source.getProjectId())
                    || !open.test(source) || !sourcesOpen(projectId, transcriptSources(source), open, seen)) return false;
        }
        return true;
    }

    private static Set<String> transcriptSources(ProjectFile file) {
        String stored = file.getTranscriptSources();
        return stored == null || stored.isBlank() ? Set.of() : new LinkedHashSet<>(List.of(stored.split(",")));
    }

    /** Whether this reader may see text from this attempt; null is text from before attempts, which used no names. */
    public boolean canReadTranscript(Long projectId, String attemptId, Long userId) {
        return attemptId == null || !isClient(projectId, userId)
                || sourcesOpen(projectId, Set.of(attemptId), openToClient(userId));
    }

    /** {@link #canRead} for callers that hand out a file's text: for a recording that is its transcript. */
    public boolean canReadText(ProjectFile file, Long userId) {
        return canRead(file, userId) && (!isClient(file.getProjectId(), userId)
                || sourcesOpen(file.getProjectId(), mediaAttempts(file), openToClient(userId)));
    }

    public void requireReadText(ProjectFile file, Long userId) {
        if (!canReadText(file, userId)) throw new FileAccessDeniedException();
    }

    private Set<String> mediaAttempts(ProjectFile file) {
        return transcripts == null ? Set.of() : transcripts.attemptsOfMedia(file);
    }

    /** Call for every file written from a recording's transcript, in the transaction that creates it. */
    public void recordTranscriptSources(ProjectFile file, MeetingRecording meeting) {
        String attemptId = meeting.getTranscriptAttemptId();
        if (attemptId == null) return;
        Set<String> attempt = Set.of(attemptId);
        if (transcripts != null && transcripts.materials(meeting.getProjectId(), attempt).filter(Set::isEmpty).isPresent()) return;
        addTranscriptSources(file, attempt);
        files.updateTranscriptSources(file.getId(), file.getTranscriptSources());
        if (!sourcesOpen(meeting.getProjectId(), attempt, ProjectFileAccessService::canAiRead)) keepFromAi(file);
    }

    private static boolean addTranscriptSources(ProjectFile file, Collection<String> attemptIds) {
        Set<String> all = new LinkedHashSet<>(transcriptSources(file));
        if (!all.addAll(attemptIds)) return false;
        file.setTranscriptSources(String.join(",", all));
        return true;
    }

    private void keepFromAi(ProjectFile file) {
        file.setAiBlocked(true);
        file.setAiBlockedAt(java.time.LocalDateTime.now());
        storeAiBlock(file, files);
    }

    /** A material was just kept from the AI: so is every file that may hold a name taken from it. */
    private void keepDerivedFromAi(ProjectFile source) {
        for (ProjectFile file : files.findByProjectIdAndTranscriptSourcesIsNotNull(source.getProjectId())) {
            if (!canAiRead(file)) continue;
            Set<Long> ids = transcripts == null ? null
                    : transcripts.materials(file.getProjectId(), transcriptSources(file)).orElse(null);
            if (ids != null && !ids.contains(source.getId())) continue;
            keepFromAi(file);
            keepDerivedFromAi(file);
        }
    }

    public void requireRead(ProjectFile file, Long userId) {
        if (!canRead(file, userId)) throw new FileAccessDeniedException();
    }

    /** 可以往这个项目里加文件的人：有写权限的律师侧成员。 */
    public boolean canAddFiles(Long projectId, Long userId) {
        return projectId != null && userId != null && !isClient(projectId, userId) && members.hasWritePermission(projectId, userId);
    }

    public boolean canManageAccess(ProjectFile file, Long userId) {
        return canRead(file, userId) && !Boolean.TRUE.equals(file.getIsFolder())
                && !isClient(file.getProjectId(), userId)
                && members.hasWritePermission(file.getProjectId(), userId)
                && !AiAssistantFiles.contains(file, files);
    }

    @Transactional
    public ProjectFile setClientVisible(ProjectFile file, Long userId, boolean visible) {
        requireRead(file, userId);
        if (isClient(file.getProjectId(), userId)
                || !members.hasWritePermission(file.getProjectId(), userId)) {
            throw new FileAccessDeniedException();
        }
        if (Boolean.TRUE.equals(file.getIsFolder())) {
            throw new IllegalArgumentException("请为具体文件设置客户访问权限");
        }
        if (visible && AiAssistantFiles.contains(file, files)) {
            throw new IllegalArgumentException(AiAssistantFiles.refusal());
        }
        if (visible) {
            Set<String> attempts = new HashSet<>(transcriptSources(file));
            attempts.addAll(mediaAttempts(file));
            // "Visible" is for every client of the case, so a client's own private upload does not count as open
            if (!sourcesOpen(file.getProjectId(), attempts,
                    f -> Boolean.TRUE.equals(f.getClientVisible()) && !AiAssistantFiles.contains(f, files))) {
                throw new IllegalArgumentException(LangText.of(
                        "这份文件或它的转写稿用到了客户看不到的案卷材料里的名字。请先确认那些材料可以给客户看，再设置这份文件。",
                        "This file or its transcript uses names from case materials the client cannot see. First make sure the client may see those materials, then set this file."));
            }
        }
        file.setClientVisible(visible);
        return files.save(file);
    }

    // ---- dev-board#2801: files the AI may not read. This is the only place that decides. ----

    /**
     * Places on the disk that only an AI on this computer may read: listed folders of the team vault (dev-board#3009).
     * Files are read without knowing which AI will see them, so in such a place they are kept from every AI.
     */
    public interface LocalAiPlaces {
        boolean covers(Path path);
        boolean covers(ProjectFile file);
        /** Whether files of this project can lie in such a place at all. */
        boolean concerns(Long projectId);
        /** Whether such a place lies in this project's folder, or the project's folder in such a vault. */
        boolean overlaps(Long projectId);
    }

    private static volatile LocalAiPlaces localAiPlaces;

    public static void setLocalAiPlaces(LocalAiPlaces places) {
        localAiPlaces = places;
    }

    public static void clearLocalAiPlaces(LocalAiPlaces places) {
        if (localAiPlaces == places) localAiPlaces = null;
    }

    /** Whether this project's folder has places that only an AI on this computer may read, so its history may name them. */
    public static boolean hasLocalAiPlace(Long projectId) {
        LocalAiPlaces places = localAiPlaces;
        return places != null && places.overlaps(projectId);
    }

    /** Whether the file or folder is kept from the AI by where it lies; then the folder's name is not listed either. */
    public static boolean inLocalAiPlace(ProjectFile file) {
        LocalAiPlaces places = localAiPlaces;
        return places != null && places.covers(file);
    }

    private static boolean inLocalAiPlace(Path path) {
        LocalAiPlaces places = localAiPlaces;
        return places != null && places.covers(path);
    }

    /** Independent of who is asking: a marked file, a mapping list and recovery material are never for the AI. */
    public static boolean canAiRead(ProjectFile file) {
        return file != null && !isAiMarked(file) && !inLocalAiPlace(file);
    }

    /** The file's own mark, wherever it lies: for code that stores or carries marks. Whether the AI may read is {@link #canAiRead}. */
    public static boolean isAiMarked(ProjectFile file) {
        return file != null && (Boolean.TRUE.equals(file.getAiBlocked()) || isRecoveryMaterial(file));
    }

    private static boolean isRecoveryMaterial(ProjectFile file) {
        return Boolean.TRUE.equals(file.getSensitiveMapping())
                || SensitiveRecoveryKit.isRecoveryFile(file.getName()) || SensitiveRecoveryKit.isRecoveryFile(file.getFilePath());
    }

    /** What the AI gets instead of the content; never names the original. */
    public static String aiBlockedNotice() {
        return LangText.of("这份文件已设为不给 AI 看，请用脱敏后的那份，或在文件上改回来。",
                "This file is set as not for the AI. Use the redacted copy, or change the setting on the file.");
    }

    /** The same for a file kept from the AI by its folder: there is nothing to change on the file. */
    public static String localAiPlaceNotice() {
        return LangText.of("这份文件在知识库里设为“只用本机 AI”的文件夹中，不给 AI 看。目前本机 AI 也只能读其中的笔记，不能读 Word、PDF 等文件。",
                "This file is in a knowledge base folder set to local AI only, so it is not given to the AI. For now, a local AI can read only the notes there, not Word, PDF or other files.");
    }

    /** The same for the versions of a project that holds such a folder. */
    public static String localAiHistoryNotice() {
        return LangText.of("这个项目里有知识库设为“只用本机 AI”的文件夹，版本记录不给 AI 看。",
                "This project holds a knowledge base folder set to local AI only, so its version history is not given to the AI.");
    }

    /** Moved out by an AI or a plugin, a file would lose the protection of its folder; renamed, the folder would be missing. */
    public static void requireNotLocalAiPlace(ProjectFile file) {
        if (inLocalAiPlace(file)) {
            throw new IllegalArgumentException(LangText.of("它在知识库里设为“只用本机 AI”的文件夹中，只能由你自己移动或改名。",
                    "It is in a knowledge base folder set to local AI only, so only you can move or rename it."));
        }
    }

    /** What the AI gets when nobody can tell whether the file is kept from it. */
    public static String noRecordNotice() {
        return LangText.of("找不到这份文件的记录，先不给 AI 看。请刷新文件列表后重试。",
                "There is no record of this file, so it is not given to the AI. Refresh the file list and try again.");
    }

    /** The same by id, for callers that only know which file is open. An id without a record is refused; null is no file. */
    public String aiRefusal(Long fileId) {
        if (fileId == null) return null;
        ProjectFile file = files.findById(fileId).orElse(null);
        return file == null ? noRecordNotice() : aiRefusal(file);
    }

    /** By id where the check itself may not be there; without it the file is refused. */
    public static String aiRefusal(ProjectFileAccessService access, Long fileId) {
        if (fileId == null) return null;
        return access == null ? noRecordNotice() : access.aiRefusal(fileId);
    }

    /**
     * For a transcript, whose mark is on its recording. Lawyers delete large recordings and keep the transcript, so a
     * recording that no longer has a record does not stop it.
     */
    public static String aiRefusalOfTranscript(ProjectFileAccessService access, Long audioFileId) {
        if (audioFileId == null) return null;
        if (access == null) return noRecordNotice();
        return access.transcriptRefusal(audioFileId);
    }

    /** The same for a recording's current text, which also depends on the materials its names came from. */
    public static String aiRefusalOfTranscript(ProjectFileAccessService access, MeetingRecording meeting) {
        String refusal = aiRefusalOfTranscript(access, meeting.getAudioFileId());
        if (refusal != null || meeting.getTranscriptAttemptId() == null) return refusal;
        if (access == null) return noRecordNotice();
        return access.transcriptSourceRefusal(meeting.getProjectId(), meeting.getTranscriptAttemptId());
    }

    /** On the bean itself, like {@link #transcriptRefusal}. */
    public String transcriptSourceRefusal(Long projectId, String attemptId) {
        return sourcesOpen(projectId, Set.of(attemptId), ProjectFileAccessService::canAiRead) ? null : LangText.of(
                "这份转写稿用过的案卷材料里，有不给 AI 看的，或者已经找不到的，所以转写稿也先不给 AI 看。",
                "This transcript used names from case materials that are not for the AI or can no longer be found, so it is not given to the AI either.");
    }

    /** On the bean itself: seen from outside, a proxied bean's own fields are empty. */
    public String transcriptRefusal(Long audioFileId) {
        return files.findById(audioFileId).map(this::aiRefusal).orElse(null);
    }

    /** Projects with a file that was kept from the AI at this time or later. */
    public List<Long> projectsMarkedSince(java.time.LocalDateTime since) {
        return files.findProjectsMarkedSince(since);
    }

    /** Null when the AI may read the file; otherwise the notice plus the redacted copy, if there is one. */
    public String aiRefusal(ProjectFile file) {
        return aiRefusal(file, files);
    }

    public static String aiRefusal(ProjectFile file, ProjectFileRepository files) {
        if (canAiRead(file)) return null;
        if (file != null && !isAiMarked(file)) return localAiPlaceNotice();
        ProjectFile copy = redactedCopy(file, files);
        if (copy == null) return aiBlockedNotice();
        return aiBlockedNotice() + LangText.of("脱敏后的文件：" + copy.getName() + "（fileId=" + copy.getId() + "）",
                " Redacted copy: " + copy.getName() + " (fileId=" + copy.getId() + ")");
    }

    /** The redacted copy to use instead; null when there is none the AI may read. */
    private static ProjectFile redactedCopy(ProjectFile file, ProjectFileRepository files) {
        ProjectFile copy = file == null || file.getAiRedactedFileId() == null ? null
                : files.findById(file.getAiRedactedFileId()).orElse(null);
        return copy == null || Boolean.TRUE.equals(copy.getIsDeleted()) || !canAiRead(copy)
                || !Objects.equals(copy.getProjectId(), file.getProjectId()) ? null : copy;
    }

    /** The same copy as "id/name" for the lawyer's chat notice, which opens it on a click; null without one. */
    public String redactedCopyRef(Long fileId) {
        ProjectFile copy = fileId == null ? null : redactedCopy(files.findById(fileId).orElse(null), files);
        return copy == null ? null : copy.getId() + "/" + copy.getName();
    }

    /** This project's files the AI may not read, recycle bin included. */
    public List<ProjectFile> aiBlockedFiles(Long projectId) {
        return aiBlockedFiles(projectId, files);
    }

    public static List<ProjectFile> aiBlockedFiles(Long projectId, ProjectFileRepository files) {
        LocalAiPlaces places = localAiPlaces;
        if (places == null || !places.concerns(projectId)) return files.findAiBlockedCandidates(projectId).stream().filter(f -> !canAiRead(f)).toList();
        return files.findByProjectId(projectId).stream().filter(f -> !Boolean.TRUE.equals(f.getIsFolder()) && !canAiRead(f)).toList(); // its files carry no mark
    }

    /**
     * Last cover for names in what a tool answers: lists, tasks and history print file names from many places.
     * A name inside a longer one stays, so blocking 合同.docx does not touch 采购合同.docx.
     */
    public String hideBlockedNames(Long projectId, String text) {
        return hideBlockedNames(projectId, text, files);
    }

    public static String hideBlockedNames(Long projectId, String text, ProjectFileRepository files) {
        if (projectId == null || text == null || text.isEmpty()) return text;
        List<String> names = aiBlockedFiles(projectId, files).stream().map(ProjectFile::getName)
                .filter(n -> n != null && !n.isBlank()).distinct().toList();
        return hideNames(text, names);
    }

    /**
     * Replaces any whole occurrence of the given file names with {@link #aiBlockedName()}, longest name first so a
     * shorter name never eats part of a longer one. Shortened/partial names are left alone.
     */
    public static String hideNames(String text, java.util.Collection<String> names) {
        if (text == null || text.isEmpty() || names == null || names.isEmpty()) return text;
        List<String> ordered = names.stream().filter(n -> n != null && !n.isBlank()).distinct()
                .sorted(java.util.Comparator.comparingInt(String::length).reversed()).toList();
        String hidden = text;
        for (String name : ordered) {
            hidden = wholeName(name).matcher(hidden).replaceAll(java.util.regex.Matcher.quoteReplacement(aiBlockedName()));
        }
        return hidden;
    }

    /** Whether the text names this file, not just a longer name that contains it. */
    public static boolean mentions(String text, String name) {
        return text != null && text.contains(name) && wholeName(name).matcher(text).find();
    }

    private static java.util.regex.Pattern wholeName(String name) {
        return java.util.regex.Pattern.compile("(?<![\\p{L}\\p{N}])" + java.util.regex.Pattern.quote(name)
                + (name.contains(".") ? "(?![A-Za-z0-9])" : "(?![\\p{L}\\p{N}])"));
    }

    /** What stands in for the name of a file the AI may not read. */
    public static String aiBlockedName() {
        return LangText.of("一份不给 AI 看的文件", "a file kept from the AI");
    }

    /** Storage paths of this project's blocked files, recycle bin included, for code that walks the disk. */
    public Set<String> aiBlockedPaths(Long projectId) {
        List<ProjectFile> blocked = aiBlockedFiles(projectId).stream().filter(f -> f.getFilePath() != null).toList();
        Set<String> paths = blocked.stream().map(ProjectFile::getFilePath).collect(Collectors.toSet());
        // A blocked file in the recycle bin whose place a new file has taken: what lies on disk is the new file
        Set<String> live = blocked.stream().filter(f -> !Boolean.TRUE.equals(f.getIsDeleted()))
                .map(ProjectFile::getFilePath).collect(Collectors.toSet());
        if (!live.containsAll(paths)) {
            for (ProjectFile f : files.findByProjectId(projectId)) {
                if (!Boolean.TRUE.equals(f.getIsDeleted()) && canAiRead(f)) {
                    if (!live.contains(f.getFilePath())) paths.remove(f.getFilePath());
                }
            }
        }
        return paths;
    }

    /** {@link #aiBlockedPaths} as a test for files found on disk: real paths, so letter case and links do not matter. */
    public Predicate<Path> aiBlockedOnDisk(Long projectId, ProjectStorageResolver storage) {
        Set<Path> blocked = new HashSet<>();
        for (String key : aiBlockedPaths(projectId)) {
            try {
                blocked.add(real(storage.resolve(key)));
            } catch (RuntimeException unresolved) {
                // the row points at nothing on this machine, so there is nothing to read either
            }
        }
        return path -> SensitiveRecoveryKit.isRecoveryFile(path.getFileName().toString()) || inLocalAiPlace(path)
                || !blocked.isEmpty() && blocked.contains(real(path));
    }

    /** The same for every project on this computer, for a folder the lawyer picks from the disk. */
    public Predicate<Path> aiBlockedOnDisk(ProjectStorageResolver storage) {
        Predicate<Path> any = path -> false;
        Set<Path> loose = new HashSet<>();
        Set<Long> projects = new HashSet<>();
        for (ProjectFile file : files.findAllAiBlockedCandidates()) {
            if (canAiRead(file)) continue;
            if (projects.add(file.getProjectId())) any = any.or(aiBlockedOnDisk(file.getProjectId(), storage));
            // A file opened by itself stays where it is when it leaves the list, unless it was opened again since
            String outside = file.getExternalPath();
            if (outside != null && !outside.isBlank() && (!Boolean.TRUE.equals(file.getIsDeleted())
                    || files.findFirstByProjectIdAndExternalPathAndIsDeletedFalse(file.getProjectId(), outside).isEmpty())) {
                loose.add(real(Path.of(outside)));
            }
        }
        return any.or(ProjectFileAccessService::inLocalAiPlace).or(path -> !loose.isEmpty() && loose.contains(real(path)));
    }

    /** {@link #aiRefusal(ProjectFile)} for a blocked file found by its path. */
    public String aiRefusalOnDisk(Long projectId, ProjectStorageResolver storage, Path path) {
        for (ProjectFile file : aiBlockedFiles(projectId)) {
            try {
                if (file.getFilePath() != null && !Boolean.TRUE.equals(file.getIsDeleted())
                        && real(storage.resolve(file.getFilePath())).equals(real(path))) return aiRefusal(file);
            } catch (RuntimeException unresolved) {
                // not on this machine, so not the file being read
            }
        }
        if (inLocalAiPlace(path)) return localAiPlaceNotice();
        return aiBlockedNotice();
    }

    /** Letter case and links resolved where the file exists. */
    public static Path real(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException missing) {
            return path.toAbsolutePath().normalize();
        }
    }

    /**
     * One spelling per place, so that a slash too many, "./" or another Unicode form of the same name cannot get
     * around a comparison of paths.
     */
    public static String pathKey(String path) {
        if (path == null) return null;
        return java.util.Arrays.stream(java.text.Normalizer.normalize(path, java.text.Normalizer.Form.NFC).split("/"))
                .filter(part -> !part.isEmpty() && !".".equals(part)).collect(Collectors.joining("/"));
    }

    /** Writes the mark this object carries to its row. A row that is not stored yet gets it when it is saved. */
    public static void storeAiBlock(ProjectFile file, ProjectFileRepository files) {
        files.updateAiBlock(file.getId(), file.getAiBlocked(), file.getAiBlockedAt(), file.getAiRedactedFileId(),
                file.getAiBlockGuessed(), false);
    }

    /** {@link #inheritAiBlock(ProjectFile, ProjectFile...)} for a file that already has its row. */
    public static void inheritAiBlock(ProjectFileRepository files, ProjectFile derived, ProjectFile... sources) {
        String before = derived.getTranscriptSources();
        inheritAiBlock(derived, sources);
        if (!Objects.equals(before, derived.getTranscriptSources())) {
            files.updateTranscriptSources(derived.getId(), derived.getTranscriptSources());
        }
        if (java.util.Arrays.stream(sources).allMatch(s -> s == null || canAiRead(s))) return;
        storeAiBlock(derived, files);
    }

    /**
     * Copies, comparisons, conversions and archives carry the same words as their sources. For a file not stored yet:
     * the mark goes in with the new row, and so do the transcripts the words came from.
     */
    public static void inheritAiBlock(ProjectFile derived, ProjectFile... sources) {
        for (ProjectFile source : sources) {
            if (source != null) addTranscriptSources(derived, transcriptSources(source));
            if (source == null || canAiRead(source)) continue;
            derived.setAiBlocked(true);
            derived.setAiBlockedAt(source.getAiBlockedAt()); // a moved conversation read the original before then
            if (derived.getAiRedactedFileId() == null && Objects.equals(derived.getProjectId(), source.getProjectId())) {
                derived.setAiRedactedFileId(source.getAiRedactedFileId());
            }
        }
    }

    /** Lawyers with write access only; no AI tool may call this. */
    @Transactional
    public ProjectFile setAiBlocked(ProjectFile file, Long userId, boolean blocked, Long redactedFileId) {
        requireRead(file, userId);
        if (isClient(file.getProjectId(), userId) || !members.hasWritePermission(file.getProjectId(), userId)) {
            throw new FileAccessDeniedException();
        }
        if (Boolean.TRUE.equals(file.getIsFolder())) {
            throw new IllegalArgumentException(LangText.of("请在具体文件上设置", "Set this on a file, not a folder"));
        }
        if (isRecoveryMaterial(file)) {
            throw new IllegalArgumentException(LangText.of("恢复材料和脱敏映射表始终不给 AI 看", "Recovery material and mapping lists are never available to the AI"));
        }
        if (redactedFileId != null) {
            ProjectFile copy = files.findById(redactedFileId).orElse(null);
            if (Objects.equals(redactedFileId, file.getId()) || !canRead(copy, userId)
                    || !Objects.equals(copy.getProjectId(), file.getProjectId()) || Boolean.TRUE.equals(copy.getIsFolder())) {
                throw new IllegalArgumentException(LangText.of("脱敏后的文件不存在", "The redacted copy does not exist"));
            }
            file.setAiRedactedFileId(redactedFileId);
        }
        if (blocked && !Boolean.TRUE.equals(file.getAiBlocked())) file.setAiBlockedAt(java.time.LocalDateTime.now());
        file.setAiBlocked(blocked);
        file.setAiBlockGuessed(null); // a lawyer has decided
        storeAiBlock(file, files);
        if (blocked) keepDerivedFromAi(file);
        return file;
    }
}
