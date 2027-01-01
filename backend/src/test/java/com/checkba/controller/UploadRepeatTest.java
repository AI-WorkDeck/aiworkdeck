// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.Tag;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ContentServiceTestSupport;
import com.checkba.service.DocumentTextService;
import com.checkba.service.FileTagService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectFileContentService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.TagService;
import com.checkba.service.ai.AutoTaggingService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.ProjectRagService;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.storage.LocalFileStorageService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.ProjectRepoService;
import com.checkba.version.ProjectTreeManifestService;
import com.checkba.version.WorkSession;
import com.checkba.version.WorkSessionRepository;
import com.checkba.version.WorkSessionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * dev-board#3198: an upload that was already stored but whose answer was lost (HTTP 502) is sent once more.
 * Real file storage, real version repository and real auto-tagging; only the database and the model are stand-ins.
 */
class UploadRepeatTest {
    private static final String TEXT = "甲方与乙方就本项目的合作事宜达成如下约定。".repeat(8);
    private Path file;
    private FileController controller;
    private WorkSessionService versions;
    private ProjectRepoService repo;
    private final Map<Long, WorkSession> sessions = new HashMap<>();
    private final ChatLanguageModel model = mock(ChatLanguageModel.class);
    private final ProjectRagService index = mock(ProjectRagService.class);
    private final TokenUsageService usage = mock(TokenUsageService.class);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void prepare(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("projects/7"));
        Files.writeString(root.resolve("projects/7/first.txt"), "first");
        file = root.resolve("projects/7/note.txt");
        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(root.toAbsolutePath().toString());
        ProjectStorageResolver resolver = new ProjectStorageResolver(props, null);
        repo = new ProjectRepoService(resolver);
        repo.init(7L, "Tester", "tester@example.test");

        ProjectFileRepository files = mock(ProjectFileRepository.class);
        ProjectFile row = new ProjectFile();
        row.setId(11L); row.setProjectId(7L); row.setUserId(3L);
        row.setName("note.txt"); row.setFileType("txt"); row.setFilePath("projects/7/note.txt");
        when(files.findById(11L)).thenReturn(Optional.of(row));
        when(files.save(any())).thenAnswer(i -> i.getArgument(0));
        when(files.findByProjectId(7L)).thenReturn(new ArrayList<>());

        WorkSessionRepository sessionRows = mock(WorkSessionRepository.class);
        when(sessionRows.save(any(WorkSession.class))).thenAnswer(i -> {
            WorkSession s = i.getArgument(0);
            if (s.getId() == null) s.setId((long) sessions.size() + 1);
            sessions.put(s.getId(), s);
            return s;
        });
        when(sessionRows.findById(any())).thenAnswer(i -> Optional.ofNullable(sessions.get((Long) i.getArgument(0))));
        when(sessionRows.findFirstByProjectIdAndStatus(any(), any())).thenAnswer(i -> sessions.values().stream()
                .filter(s -> s.getStatus() == i.getArgument(1)).findFirst());
        when(sessionRows.findFirstByProjectIdAndStatusAndSessionType(any(), any(), any())).thenAnswer(i -> sessions.values().stream()
                .filter(s -> s.getStatus() == i.getArgument(1) && s.getSessionType() == i.getArgument(2)).findFirst());
        versions = new WorkSessionService(repo, new ProjectTreeManifestService(files, repo, new ObjectMapper(),
                mock(UserRepository.class), mock(ProjectRepository.class)), sessionRows, mock(TaskScheduler.class), files, event -> {});

        ProjectMemberService members = mock(ProjectMemberService.class);
        when(members.hasWritePermission(7L, 3L)).thenReturn(true);
        StorageServiceFactory factory = mock(StorageServiceFactory.class);
        when(factory.getStorageService()).thenReturn(new LocalFileStorageService(resolver));

        ChatModelFactory models = mock(ChatModelFactory.class);
        when(models.getAuxChatModel()).thenReturn(model);
        DocumentTextService text = mock(DocumentTextService.class);
        when(text.extractText(any())).thenAnswer(i -> Files.readString(file));
        // The model finds no tag it can use: nothing on the file says that it was already asked and paid for.
        when(model.generate(any(dev.langchain4j.data.message.ChatMessage[].class)))
                .thenReturn(Response.from(AiMessage.from(""), new TokenUsage(10, 0)));
        AutoTaggingService tagging = new AutoTaggingService(models, mock(TagService.class), mock(FileTagService.class), text, usage);
        ReflectionTestUtils.setField(tagging, "fileAccess", mock(ProjectFileAccessService.class));

        controller = new FileController();
        ReflectionTestUtils.setField(controller, "projectFileRepository", files);
        ReflectionTestUtils.setField(controller, "projectMemberService", members);
        ReflectionTestUtils.setField(controller, "fileAccess", mock(ProjectFileAccessService.class));
        ReflectionTestUtils.setField(controller, "storageResolver", mock(ProjectStorageResolver.class));
        ReflectionTestUtils.setField(controller, "storageServiceFactory", factory);
        ReflectionTestUtils.setField(controller, "workSessionService", versions);
        ReflectionTestUtils.setField(controller, "projectRagService", index);
        ReflectionTestUtils.setField(controller, "autoTaggingService", tagging);
        ReflectionTestUtils.setField(controller, "taskExecutor", (java.util.concurrent.Executor) Runnable::run);
        ReflectionTestUtils.setField(controller, "contentService", ContentServiceTestSupport.create(files, factory, members,
                mock(ProjectFileAccessService.class), mock(ProjectStorageResolver.class), versions));
    }

    @Test
    void theFirstPartArrivingLateDoesNotCutTheLaterPartsOff() throws Exception {
        ok(send("one-", 0L, null, null, null));
        ok(send("two-", 4L, null, null, null));
        ok(send("three", 8L, null, null, null));
        ok(send("one-", 0L, null, null, null));
        assertEquals("one-two-three", Files.readString(file));
    }

    @Test
    void aLaterPartIsComparedByContentNotOnlyByLength() throws Exception {
        ok(send("one-", 0L, null, null, null));
        ok(send("two-", 4L, null, null, null));
        ok(send("two-", 4L, null, null, null));
        var other = send("XXXX", 4L, null, null, null);
        assertEquals(409, other.getStatusCode().value());
        assertEquals("UPLOAD_CONTENT_MISMATCH", other.getBody().get("reason"));
        assertEquals("one-two-", Files.readString(file));

        ok(send("three", 8L, null, null, null));
        ok(send("two-", 4L, null, null, null));
        assertEquals("UPLOAD_OFFSET_MISMATCH", send("gap", 40L, null, null, null).getBody().get("reason"));
        assertEquals("one-two-three", Files.readString(file));
    }

    @Test
    void theLastPartSentTwiceCountsOnce() throws Exception {
        String total = String.valueOf(bytes(TEXT + TEXT));
        long half = bytes(TEXT);
        ok(send(TEXT, 0L, null, null, null));
        clearInvocations(index, model, usage);
        ok(send(TEXT, half, total, null, null));
        int records = recordChange();
        ok(send(TEXT, half, total, null, null));

        assertEquals(records, recordChange(), "one version record");
        assertEquals(TEXT + TEXT, Files.readString(file));
        verify(index, times(1)).refreshProjectKnowledgeIncremental(anyString(), anyString());
        verify(model, times(1)).generate(any(dev.langchain4j.data.message.ChatMessage[].class));
        verify(usage, times(1)).recordUsage(any(), any(), any(), any(), any());
    }

    /** The recording stops while its newest part, stored but answered with 502, waits to be sent again. */
    @Test
    void aPartThatTurnsOutToBeTheLastFinishesTheFileOnce() throws Exception {
        String total = String.valueOf(bytes(TEXT + TEXT));
        long half = bytes(TEXT);
        ok(send(TEXT, 0L, null, null, null));
        ok(send(TEXT, half, null, null, null));
        clearInvocations(index, model);
        ok(send(TEXT, half, total, null, null));
        ok(send(TEXT, half, total, null, null));
        verify(index, times(1)).refreshProjectKnowledgeIncremental(anyString(), anyString());
        verify(model, times(1)).generate(any(dev.langchain4j.data.message.ChatMessage[].class));
        assertEquals(TEXT + TEXT, Files.readString(file));
    }

    @Test
    void aRepeatAfterTheWorkWasFinishedOpensNoNewWork() throws Exception {
        String total = String.valueOf(bytes(TEXT));
        ok(send(TEXT, 0L, total, null, null));
        recordChange();
        versions.endSession(7L, 3L, "Tester", "done");
        int known = sessions.size(), records = records();
        ok(send(TEXT, 0L, total, null, null));
        ok(send(TEXT, null, null, "editor-a", "1"));
        assertEquals(known, sessions.size(), "no empty new work session");
        assertEquals(records, records());
    }

    /** Office documents and plain text use the same whole-file save. */
    @Test
    void aWholeSaveSentAgainLeavesOneFileOneRecordAndOneCharge() throws Exception {
        ok(send(TEXT, null, null, "editor-a", "1"));
        int records = recordChange();
        ok(send(TEXT, null, null, "editor-a", "2"));

        assertEquals(records, recordChange());
        assertEquals(TEXT, Files.readString(file));
        try (var list = Files.list(file.getParent())) {
            assertEquals(List.of("first.txt", "note.txt"), list.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString()).filter(n -> !n.startsWith(".")).sorted().toList());
        }
        verify(model, times(1)).generate(any(dev.langchain4j.data.message.ChatMessage[].class));
        verify(usage, times(1)).recordUsage(any(), any(), any(), any(), any());
    }

    @Test
    void anOlderSaveArrivingLateChangesNothing() throws Exception {
        ok(send("newer", null, null, "editor-a", "2"));
        assertEquals("STALE_SAVE", send("older", null, null, "editor-a", "1").getBody().get("reason"));
        assertEquals("newer", Files.readString(file));
    }

    /** A whole file in one part still replaces a longer old one, even when the old one starts with it. */
    @Test
    void aShorterWholeFileStillReplacesTheOldOne() throws Exception {
        ok(send("one-two-three", null, null, null, null));
        ok(send("one-", 0L, "4", null, null));
        assertEquals("one-", Files.readString(file));
        ok(send("one-two", null, null, null, null));
        ok(send("one", null, null, null, null));
        assertEquals("one", Files.readString(file));
    }

    private static long bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    /** What the delayed autosave does; returns the number of version records. */
    private int recordChange() {
        versions.commitNow(7L, 3L, "Tester", null);
        return records();
    }

    private int records() {
        return repo.log(7L, "HEAD", 100).size();
    }

    private static void ok(ResponseEntity<Map<String, Object>> answer) {
        assertEquals(200, answer.getStatusCode().value(), String.valueOf(answer.getBody()));
    }

    private ResponseEntity<Map<String, Object>> send(String body, Long offset, String total, String session, String seq) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContentType("application/octet-stream");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        if (total != null) request.addHeader("X-File-Total-Size", total);
        if (session != null) request.setParameter("saveSession", session);
        if (seq != null) request.setParameter("saveSeq", seq);
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session")).thenReturn(3L);
            return controller.uploadFile("11", null, offset, "session", null, request);
        }
    }
}
