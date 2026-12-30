// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.MeetingRecording;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.meeting.TranscriptSources;
import com.checkba.service.sensitive.SensitiveRecoveryKit;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.service.mobile.CaptureFolderNames;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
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
    @Autowired(required = false)
    private ProjectRepository projects;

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
        Set<TranscriptSources.Material> materials = materials(projectId, attemptIds);
        if (materials == null) return false;
        for (TranscriptSources.Material material : materials) {
            if (!seen.add(material.fileId())) continue;
            ProjectFile source = files.findById(material.fileId()).orElse(null);
            if (source == null || Boolean.TRUE.equals(source.getIsDeleted()) || !Objects.equals(projectId, source.getProjectId())
                    || !open.test(source) || !sourcesOpen(projectId, transcriptSources(source), open, seen)) return false;
        }
        return true;
    }

    /** Null when it cannot be told, which is a refusal. */
    private Set<TranscriptSources.Material> materials(Long projectId, Collection<String> attemptIds) {
        return attemptIds.isEmpty() ? Set.of() : transcripts == null ? null : transcripts.materials(projectId, attemptIds).orElse(null);
    }

    private static Set<String> transcriptSources(ProjectFile file) { return list(file.getTranscriptSources()); }

    private static Set<String> transcriptRecordings(ProjectFile file) { return list(file.getTranscriptRecordings()); }

    private static boolean madeFromTranscript(ProjectFile file) {
        return !transcriptSources(file).isEmpty() || !transcriptRecordings(file).isEmpty();
    }

    private static Set<String> list(String stored) {
        return stored == null || stored.isBlank() ? Set.of() : new LinkedHashSet<>(List.of(stored.split(",")));
    }

    /** What keeps a transcript from the AI: a file, or null when the source cannot be told or has no row. */
    private record Blocker(ProjectFile file, boolean recording) {}

    /**
     * The first source the AI may not read now, or null. The recordings come first; one that is deleted for good is
     * past, see {@link #beforePurge}. The materials are judged where they are, so {@code projectId} is null for a file
     * that may be a copy from another case.
     */
    private Blocker aiBlocker(Long projectId, Collection<String> attemptIds, Collection<String> recordings, Set<Long> seen) {
        for (String recording : recordings) {
            ProjectFile audio = files.findById(Long.valueOf(recording)).orElse(null);
            if (audio != null && !ownAiRead(audio)) return new Blocker(audio, true);
        }
        Set<TranscriptSources.Material> materials = materials(projectId, attemptIds);
        if (materials == null) return new Blocker(null, false);
        for (TranscriptSources.Material material : materials) {
            if (!seen.add(material.fileId())) continue;
            ProjectFile source = files.findById(material.fileId()).orElse(null);
            if (source == null || !Objects.equals(source.getProjectId(), material.projectId())) return new Blocker(null, false);
            if (Boolean.TRUE.equals(source.getIsDeleted()) || !ownAiRead(source)) return new Blocker(source, false);
            Blocker deeper = aiBlocker(null, transcriptSources(source), transcriptRecordings(source), seen);
            if (deeper != null) return deeper;
        }
        return null;
    }

    private Blocker aiBlocker(ProjectFile file) {
        return aiBlocker(null, transcriptSources(file), transcriptRecordings(file), new HashSet<>());
    }

    /** Public because {@link #canAiRead} reaches this bean from outside, where a proxied bean's private methods see no fields. */
    public boolean sourcesOpenToAi(ProjectFile file) {
        return aiBlocker(file) == null;
    }

    /** Whether this reader may see text from this attempt; null is text from before attempts, which used no names. */
    public boolean canReadTranscript(Long projectId, String attemptId, Long userId) {
        if (projectId == null || userId == null || !members.hasReadPermission(projectId, userId)) return false;
        return attemptId == null || !isClient(projectId, userId)
                || sourcesOpen(projectId, Set.of(attemptId), openToClient(userId));
    }

    /** {@link #canRead} for callers that hand out a file's text: for a recording that is its transcript. */
    public boolean canReadText(ProjectFile file, Long userId) {
        return canRead(file, userId) && (!isClient(file.getProjectId(), userId)
                || sourcesOpen(file.getProjectId(), mediaAttempts(file, false), openToClient(userId)));
    }

    public void requireReadText(ProjectFile file, Long userId) {
        if (!canReadText(file, userId)) throw new FileAccessDeniedException();
    }

    private Set<String> mediaAttempts(ProjectFile file, boolean upcoming) {
        return transcripts == null ? Set.of() : transcripts.attemptsOfMedia(file, upcoming);
    }

    /**
     * Whether what this file was made from is open to every client of the case, so that the file may be. A client's own
     * private upload does not count as open. Sharing a file asks this, and so does a chat that takes only shared files.
     */
    public boolean openToEveryClient(ProjectFile file) {
        if (AiAssistantFiles.contains(file, files)) return false;
        Set<String> attempts = new HashSet<>(transcriptSources(file));
        attempts.addAll(mediaAttempts(file, true));
        return sourcesOpen(file.getProjectId(), attempts,
                f -> Boolean.TRUE.equals(f.getClientVisible()) && !AiAssistantFiles.contains(f, files));
    }

    /**
     * Call first in a transaction that writes a file from a transcript, as {@link #setAiBlocked} does: one of the two
     * then sees what the other wrote. On the cloud the account row is locked before the project, see CloudStorageQuotaService.
     */
    public void lockSources(Long projectId) {
        if (projects != null) projects.lockForImWrite(projectId);
    }

    /** Call for every file written from a recording's transcript, in the transaction that creates it. */
    public void recordTranscriptSources(ProjectFile file, MeetingRecording meeting) {
        String attemptId = meeting.getTranscriptAttemptId();
        Set<String> attempts = attemptId == null ? Set.of() : Set.of(attemptId);
        Set<TranscriptSources.Material> materials = materials(meeting.getProjectId(), attempts);
        if (materials != null && materials.isEmpty()) attempts = Set.of();
        Long audio = meeting.getAudioFileId();
        Set<String> recordings = audio == null ? Set.of() : Set.of(audio.toString());
        if (attempts.isEmpty() && recordings.isEmpty()) return;
        addSources(file, attempts, recordings);
        files.updateTranscriptSources(file.getId(), file.getTranscriptSources(), file.getTranscriptRecordings());
        if (aiBlocker(meeting.getProjectId(), attempts, recordings, new HashSet<>()) != null
                || audio != null && !files.existsById(audio) && files.wasRecordingKeptFromAi(audio)) keepFromAi(file);
    }

    private static boolean addSources(ProjectFile file, Collection<String> attemptIds, Collection<String> recordings) {
        Set<String> attempts = new LinkedHashSet<>(transcriptSources(file)), audio = new LinkedHashSet<>(transcriptRecordings(file));
        boolean added = attempts.addAll(attemptIds);
        if (added) file.setTranscriptSources(String.join(",", attempts));
        if (!audio.addAll(recordings)) return added;
        file.setTranscriptRecordings(String.join(",", audio));
        return true;
    }

    /** For two rows that turn out to be one file. True when the remaining row changed; its own columns are not stored here. */
    public static boolean mergeInto(ProjectFile kept, ProjectFile duplicate) {
        boolean marks = !isAiMarked(kept) && isAiMarked(duplicate);
        if (marks) inheritAiBlock(kept, duplicate);
        return addSources(kept, transcriptSources(duplicate), transcriptRecordings(duplicate)) || marks;
    }

    /**
     * Call before the row of a file is deleted for good. Lawyers delete large recordings and keep the transcript: if the
     * AI could not read the recording, it does not get the transcript or anything written from it either, in any case.
     */
    public static void beforePurge(ProjectFile file, ProjectFileRepository files) {
        if (file == null || file.getId() == null || Boolean.TRUE.equals(file.getIsFolder()) || ownAiRead(file)) return;
        storeAiBlock(file, files); // the recording's row first, then what was made from it: the order of setAiBlocked
        files.keepMadeFromRecording("%," + file.getId() + ",%", java.time.LocalDateTime.now());
        files.keepTranscriptsOfRecording(file.getId());
    }

    private void keepFromAi(ProjectFile file) {
        file.setAiBlocked(true);
        file.setAiBlockedAt(java.time.LocalDateTime.now());
        storeAiBlock(file, files);
    }

    /** A material or a recording was just kept from the AI: so is every file of this case that holds words from it. */
    private void keepDerivedFromAi(ProjectFile source) {
        for (ProjectFile file : files.findMadeFromTranscripts(source.getProjectId())) {
            if (isAiMarked(file)) continue;
            Set<TranscriptSources.Material> materials = materials(null, transcriptSources(file));
            if (materials != null && materials.stream().noneMatch(m -> source.getId().equals(m.fileId()))
                    && !transcriptRecordings(file).contains(String.valueOf(source.getId()))) continue;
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
        if (visible && !openToEveryClient(file)) {
            throw new IllegalArgumentException(LangText.of(
                    "这份文件或它的转写稿用到了客户看不到的案卷材料里的名字。请先确认那些材料可以给客户看，再设置这份文件。",
                    "This file or its transcript uses names from case materials the client cannot see. First make sure the client may see those materials, then set this file."));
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
        /** Whether this project's folder itself lies in such a place, so that everything in the project does. */
        boolean coversProject(Long projectId);
        /** Whether something new at this path in the project's folder would lie in such a place. */
        boolean coversIn(Long projectId, String relative);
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

    /**
     * Whether photos and recordings from a phone would land in a place that only an AI on this computer may read, so
     * they must not come through the cloud. Null when this computer cannot say.
     */
    public static Boolean capturesRestricted(Long projectId) {
        LocalAiPlaces places = localAiPlaces;
        if (places == null) return null;
        if (places.coversProject(projectId)) return true;
        for (var kind : List.of(CaptureFolderNames.Kind.MEDIA, CaptureFolderNames.Kind.AUDIO)) {
            for (String folder : kind.aliases()) if (places.coversIn(projectId, folder + "/capture")) return true;
        }
        return false;
    }

    private static boolean inLocalAiPlace(Path path) {
        LocalAiPlaces places = localAiPlaces;
        return places != null && places.covers(path);
    }

    private static volatile ProjectFileAccessService sourceRules;

    /** Who answers for files made from a transcript; without one they are refused. Returns the one before, for tests to put back. */
    public static ProjectFileAccessService decideSources(ProjectFileAccessService access) {
        ProjectFileAccessService previous = sourceRules;
        sourceRules = access;
        return previous;
    }

    @PostConstruct void decideSources() { sourceRules = this; }

    @PreDestroy void stopDeciding() { if (sourceRules == this) sourceRules = null; }

    /**
     * Independent of who is asking: a marked file, a mapping list and recovery material are never for the AI. What was
     * made from a transcript is judged by its sources as they are now, whether or not a mark reached the file.
     */
    public static boolean canAiRead(ProjectFile file) {
        return ownAiRead(file) && sourcesAllowAi(file);
    }

    /** By the file's own mark and place, without what it was made from. */
    private static boolean ownAiRead(ProjectFile file) {
        return file != null && !isAiMarked(file) && !inLocalAiPlace(file);
    }

    private static boolean sourcesAllowAi(ProjectFile file) {
        if (!madeFromTranscript(file)) return true;
        ProjectFileAccessService rules = sourceRules;
        return rules != null && rules.sourcesOpenToAi(file);
    }

    /** Kept from the AI by its mark or by what it was made from, wherever it lies: for copies outside the project. */
    public static boolean isKeptFromAi(ProjectFile file) {
        return file != null && (isAiMarked(file) || !sourcesAllowAi(file));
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
        return aiBlocker(projectId, Set.of(attemptId), Set.of(), new HashSet<>()) == null ? null : LangText.of(
                "这份转写稿用过的案卷材料里，有不给 AI 看的，或者已经找不到的，所以转写稿也先不给 AI 看。",
                "This transcript used names from case materials that are not for the AI or can no longer be found, so it is not given to the AI either.");
    }

    /** The same for a file made from a transcript that carries no mark itself. */
    private static String sourceNotice() {
        return LangText.of("这份文件来自录音的转写稿，那段录音或转写稿用过的案卷材料现在不给 AI 看，或者已经找不到，所以这份文件也先不给 AI 看。",
                "This file comes from the transcript of a recording. The recording, or a case material the transcript took names from, is not for the AI or can no longer be found, so this file is not given to the AI either.");
    }

    /** Tells a lawyer what to open first. A file of a case the lawyer is not in is not named. */
    private String sourcesFirst(Blocker blocker, Long userId) {
        ProjectFile source = blocker.file();
        if (source == null) {
            return LangText.of("这份文件用过的案卷材料里，有一份已经找不到了，无法确认它能不能给 AI 看，所以这份文件也不能放开。",
                    "One of the case materials this file took names from can no longer be found. Whether the AI may see it cannot be confirmed, so this file cannot be opened to the AI.");
        }
        boolean named = members.hasReadPermission(source.getProjectId(), userId) && !isClient(source.getProjectId(), userId);
        String zh = named ? "《" + source.getName() + "》" : blocker.recording() ? "另一个案卷的一段录音" : "另一个案卷的一份材料";
        String en = named ? "\"" + source.getName() + "\"" : blocker.recording() ? "a recording of another case" : "a material of another case";
        if (blocker.recording()) {
            return LangText.of("这份文件来自录音" + (named ? "" : "：") + zh + "，录音现在不给 AI 看。请先让录音可以给 AI 看，再设置这份文件。",
                    "This file comes from a recording: " + en + ". The recording is not for the AI. First let the AI see the recording, then set this file.");
        }
        if (Boolean.TRUE.equals(source.getIsDeleted())) {
            return LangText.of("这份文件用到了" + zh + "里的名字，那份材料现在在回收站里。请先把它从回收站恢复，再设置这份文件。",
                    "This file uses names from " + en + ", which is in the recycle bin. First restore it, then set this file.");
        }
        return LangText.of("这份文件用到了" + zh + "里的名字，那份材料现在不给 AI 看。请先让它可以给 AI 看，再设置这份文件。",
                "This file uses names from " + en + ", which is not for the AI. First let the AI see that material, then set this file.");
    }

    /** On the bean itself: seen from outside, a proxied bean's own fields are empty. */
    public String transcriptRefusal(Long audioFileId) {
        ProjectFile audio = files.findById(audioFileId).orElse(null);
        if (audio != null) return aiRefusal(audio);
        return !files.wasRecordingKeptFromAi(audioFileId) ? null : LangText.of(
                "这段录音删除之前设为不给 AI 看，所以它的转写稿也不给 AI 看。需要给 AI 看时，请先导出转写稿，再在导出的文件上改。",
                "This recording was set as not for the AI before it was deleted, so its transcript is not given to the AI either. To let the AI see it, export the transcript and change the setting on that file.");
    }

    // ---- dev-board#484: what may leave for a transcription service. ----

    /**
     * Whether this recording may be handed to a transcription service now; null, or what to tell the lawyer. Ask again
     * right before every send: a queue or a conversion can take minutes, and the answer then is the one that counts.
     *
     * <p>The answer is the same for every service, the one on this computer included: what the AI may not read is not
     * transcribed. Whatever cannot be told is a refusal, and a refusal never means "send it somewhere else".
     */
    public String sendRefusal(Long projectId, Long audioFileId, Long operator) {
        try {
            if (!canAddFiles(projectId, operator)) {
                return LangText.of("你现在没有修改这个案卷的权限，录音没有送去转写。",
                        "You currently have no permission to change this matter, so the recording was not sent for transcription.");
            }
            ProjectFile audio = audioFileId == null ? null : files.findById(audioFileId).orElse(null);
            if (audio == null || !Objects.equals(audio.getProjectId(), projectId)) {
                return LangText.of("这个案卷里找不到这段录音，没有送去转写。请刷新文件列表后重试。",
                        "This recording can no longer be found in this matter, so it was not sent for transcription. Refresh the file list and try again.");
            }
            if (Boolean.TRUE.equals(audio.getIsDeleted())) {
                return LangText.of("这段录音在回收站里，没有送去转写。恢复录音后可以重试。",
                        "This recording is in the recycle bin, so it was not sent for transcription. Restore it and try again.");
            }
            if (canAiRead(audio)) return null;
            if (!isAiMarked(audio) && inLocalAiPlace(audio)) {
                return LangText.of("这段录音在知识库里设为“只用本机 AI”的文件夹中，没有送去转写。目前这里的录音也还不能在本机转写；需要转写时，可以把它移到别的文件夹。",
                        "This recording is in a knowledge base folder set to local AI only, so it was not sent for transcription. For now it cannot be transcribed on this computer either. To transcribe it, move it to another folder.");
            }
            return LangText.of("这段录音已设为不给 AI 看，没有送去转写。需要转写时，请先在录音上改为可以给 AI 看。",
                    "This recording is set as not for the AI, so it was not sent for transcription. To transcribe it, first let the AI see the recording.");
        } catch (RuntimeException unknown) {
            return sendUnknown();
        }
    }

    /** The same where the check itself may not be there; without it nothing is sent. */
    public static String sendRefusal(ProjectFileAccessService access, Long projectId, Long audioFileId, Long operator) {
        return access == null ? sendUnknown() : access.sendRefusal(projectId, audioFileId, operator);
    }

    /**
     * Whether speech recorded for this project may go to the dictation service now; null, or what to tell the user. The
     * project comes from the caller, so it counts only when this user is really in it. There is no file here to ask about.
     */
    public String dictationRefusal(Long projectId, Long userId) {
        try {
            if (projectId == null) {
                return LangText.of("请先选择案卷，再用语音输入。", "Choose a matter first, then use voice input.");
            }
            if (!members.hasReadPermission(projectId, userId)) {
                return LangText.of("你现在没有这个案卷的权限，语音没有送出。",
                        "You currently have no access to this matter, so the speech was not sent.");
            }
            LocalAiPlaces places = localAiPlaces;
            if (places != null && places.coversProject(projectId)) {
                return LangText.of("这个案卷在知识库里设为“只用本机 AI”的文件夹中，语音没有送出。请直接打字。",
                        "This matter is in a knowledge base folder set to local AI only, so the speech was not sent. Please type instead.");
            }
            return null;
        } catch (RuntimeException unknown) {
            return dictationUnknown();
        }
    }

    /** The same where the check itself may not be there; without it nothing is sent. */
    public static String dictationRefusal(ProjectFileAccessService access, Long projectId, Long userId) {
        return access == null ? dictationUnknown() : access.dictationRefusal(projectId, userId);
    }

    private static String dictationUnknown() {
        return LangText.of("现在无法确认这个案卷能不能用语音输入，所以语音没有送出。请稍后重试。",
                "Whether voice input may be used in this matter cannot be confirmed right now, so the speech was not sent. Please try again later.");
    }

    private static String sendUnknown() {
        return LangText.of("现在无法确认这段录音能不能送去转写，所以没有送出。请稍后重试。",
                "Whether this recording may be sent for transcription cannot be confirmed right now, so it was not sent. Please try again later.");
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
        if (file != null && !isAiMarked(file)) return inLocalAiPlace(file) ? localAiPlaceNotice() : sourceNotice();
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
        String attempts = derived.getTranscriptSources(), recordings = derived.getTranscriptRecordings();
        inheritAiBlock(derived, sources);
        if (!Objects.equals(attempts, derived.getTranscriptSources()) || !Objects.equals(recordings, derived.getTranscriptRecordings())) {
            files.updateTranscriptSources(derived.getId(), derived.getTranscriptSources(), derived.getTranscriptRecordings());
        }
        if (java.util.Arrays.stream(sources).allMatch(s -> s == null || ownAiRead(s))) return;
        storeAiBlock(derived, files);
    }

    /**
     * Copies, comparisons, conversions and archives carry the same words as their sources. For a file not stored yet:
     * the mark goes in with the new row, and so do the transcripts the words came from.
     */
    public static void inheritAiBlock(ProjectFile derived, ProjectFile... sources) {
        for (ProjectFile source : sources) {
            if (source != null) addSources(derived, transcriptSources(source), transcriptRecordings(source));
            if (source == null || ownAiRead(source)) continue; // what only its sources keep from the AI, they do for the copy too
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
        lockSources(file.getProjectId());
        if (!blocked) {
            Blocker blocker = aiBlocker(file);
            if (blocker != null) throw new IllegalArgumentException(sourcesFirst(blocker, userId));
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
