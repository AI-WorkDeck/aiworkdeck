// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.tools.FileTools;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.storage.LocalFileStorageService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.WorkSessionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * #2852 reproduction only. Every assertion describes the desired safe behavior, not the suspected bug.
 * Real H2 queries and local disk; no Spring application/server, editor, RAG, or external service starts.
 * Upload follows createFile -> ProjectFileContentService.upload (FileController's publication method).
 * AI calls the annotated six-argument FileTools.write_file entry directly, with null parent for root.
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:new-file-held-place;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
// upload rejects callers already in a transaction. Structural service calls below use real transactions.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class NewFileHeldPlaceReproTest {
    enum Kind { LOCAL_FOLDER, MANAGED }
    enum Old { R, U }
    enum Action {
        BLANK("新建文档.docx", "docx"), UPLOAD("合同.txt", "txt"), WRITE_FILE("合同.txt", "txt");
        final String name;
        final String type;
        Action(String name, String type) { this.name = name; this.type = type; }
    }

    private static final long USER = 1L;
    private static final AtomicLong PROJECT_IDS = new AtomicLong(285200);
    private static final byte[] OLD_TEXT = "OLD-旧内容\r\n保留原字节\u0000".getBytes(StandardCharsets.UTF_8);
    private static final String NEW_TEXT = "NEW-新内容\n上传或 AI 写入";
    private static final byte[] NEW = NEW_TEXT.getBytes(StandardCharsets.UTF_8);

    @TempDir Path temp;
    @Autowired ProjectFileRepository files;
    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager transactions;
    private TransactionTemplate transaction;
    private ProjectFileService service;
    private ProjectFileContentService content;
    private LocalFileStorageService storage;
    private ProjectStorageResolver resolver;
    private FileTools tools;
    private long projectId;
    private byte[] blank;
    private byte[] oldDocx;

    @AfterEach
    void clearContext() {
        ProjectContextHolder.clear();
        LangText.reset();
    }

    private void setUp(Kind kind) throws Exception {
        LangText.reset();
        projectId = PROJECT_IDS.incrementAndGet();
        transaction = new TransactionTemplate(transactions);
        Project project = new Project();
        project.setId(projectId);
        if (kind == Kind.LOCAL_FOLDER) project.setLocalRoot(temp.resolve("matter").toString());
        ProjectRepository projects = mock(ProjectRepository.class);
        when(projects.findById(projectId)).thenReturn(Optional.of(project));
        StorageProperties properties = new StorageProperties();
        properties.getLocal().setRootPath(temp.resolve("storage").toString());
        properties.getLocal().setTemplatePath(temp.resolve("missing.docx").toString());
        resolver = new ProjectStorageResolver(properties, projects);
        storage = new LocalFileStorageService(resolver);
        StorageServiceFactory factory = mock(StorageServiceFactory.class);
        when(factory.getStorageService()).thenReturn(storage);
        WorkSessionService sessions = mock(WorkSessionService.class);
        when(sessions.withFileContentWriteLock(anyLong(), any()))
                .thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(1)).get());
        service = new ProjectFileService(files, mock(com.checkba.service.ai.ProjectRagService.class),
                factory, sessions, mock(UserService.class), mock(com.checkba.service.quota.StageQuotaService.class),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.evidence.EvidenceLinkService.class));
        service.setStorageResolverForTest(resolver);
        ProjectMemberService members = mock(ProjectMemberService.class);
        when(members.hasWritePermission(projectId, USER)).thenReturn(true);
        content = new ProjectFileContentService(files, factory, members, mock(ProjectFileAccessService.class),
                resolver, sessions, transactions, mock(CloudStorageQuotaService.class));
        ReflectionTestUtils.setField(content, "entityManager", em);
        tools = new FileTools(service, files, mock(EditorBridgeService.class), null, resolver, null, null, null, null);
        ProjectContextHolder.setProjectId(String.valueOf(projectId));
        ProjectContextHolder.setUserId(USER);

        // A real packaged blank template is the byte-for-byte oracle, not an invented DOCX payload.
        storage.createFromTemplate(key("blank-oracle.docx"));
        blank = bytes(key("blank-oracle.docx"));
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(blank));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText("OLD-旧文档正文，不得被新建或上传覆盖");
            doc.write(out);
            oldDocx = out.toByteArray();
        }
    }

    @ParameterizedTest(name = "a-{1} blank / {0}")
    @CsvSource({"LOCAL_FOLDER,R", "MANAGED,R", "LOCAL_FOLDER,U", "MANAGED,U"})
    void blankPreservesHeldContent(Kind kind, Old old) throws Exception {
        held(kind, old, Action.BLANK);
    }

    @ParameterizedTest(name = "b-{1} upload / {0}")
    @CsvSource({"LOCAL_FOLDER,R", "MANAGED,R", "LOCAL_FOLDER,U", "MANAGED,U"})
    void uploadPreservesHeldContentAndRestoresOldBytes(Kind kind, Old old) throws Exception {
        held(kind, old, Action.UPLOAD);
    }

    @ParameterizedTest(name = "c-{1} write_file / {0}")
    @CsvSource({"LOCAL_FOLDER,R", "MANAGED,R", "LOCAL_FOLDER,U", "MANAGED,U"})
    void writeFilePreservesHeldContent(Kind kind, Old old) throws Exception {
        held(kind, old, Action.WRITE_FILE);
    }

    @ParameterizedTest @EnumSource(Kind.class)
    void activeBlankNameStillFailsWithoutChangingBytes(Kind kind) throws Exception {
        active(kind, Action.BLANK);
    }

    @ParameterizedTest @EnumSource(Kind.class)
    void activeUploadNameStillFailsWithoutChangingBytes(Kind kind) throws Exception {
        active(kind, Action.UPLOAD);
    }

    @ParameterizedTest @EnumSource(Kind.class)
    void freeBlankKeepsRequestedName(Kind kind) throws Exception { free(kind, Action.BLANK); }

    @ParameterizedTest @EnumSource(Kind.class)
    void freeUploadKeepsRequestedName(Kind kind) throws Exception { free(kind, Action.UPLOAD); }

    @ParameterizedTest @EnumSource(Kind.class)
    void freeWriteFileKeepsRequestedName(Kind kind) throws Exception { free(kind, Action.WRITE_FILE); }

    private void held(Kind kind, Old old, Action action) throws Exception {
        setUp(kind);
        byte[] original = original(action);
        Long oldId;
        if (old == Old.R) {
            ProjectFile previous = seed(action);
            oldId = previous.getId();
            tx(() -> { service.delete(oldId, USER); return null; });
            assertTrue(row(oldId).getIsDeleted(), "fixture must really be in the recycle bin");
        } else {
            oldId = null;
            storage.save(key(action.name), new ByteArrayInputStream(original));
            assertTrue(files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(projectId).isEmpty(),
                    "U fixture must have no project registration");
        }
        assertArrayEquals(original, bytes(key(action.name)), "fixture must retain its original bytes");
        Outcome outcome = run(action);
        byte[] oldAfterWrite = bytes(key(action.name));
        byte[] newAfterWrite = outcome.file == null ? null : bytes(outcome.file.getFilePath());
        String createdPath = outcome.file == null ? null : outcome.file.getFilePath();
        Restore restored = oldId == null ? null : restore(oldId, outcome.file);
        trace(kind, old.toString(), action, outcome, Arrays.equals(original, oldAfterWrite), restored, original);
        assertAll(
                () -> assertNull(outcome.error, "new file creation should succeed safely"),
                () -> assertNotNull(outcome.file, "new file must be registered"),
                () -> assertArrayEquals(expected(action), newAfterWrite, "new file must contain the requested bytes"),
                () -> assertArrayEquals(original, oldAfterWrite, "held original bytes must not change"),
                () -> assertNotEquals(key(action.name), createdPath, "new and held files must not share a path"),
                () -> { if (restored != null) assertNull(restored.error, "restore should complete after resolving the name conflict"); },
                () -> { if (restored != null) assertFalse(row(oldId).getIsDeleted(), "old row must be restored"); },
                () -> { if (restored != null) assertArrayEquals(original, restored.bytes, "restored file must contain the OLD bytes"); });
    }

    private void active(Kind kind, Action action) throws Exception {
        setUp(kind);
        ProjectFile previous = seed(action);
        Outcome outcome = run(action);
        byte[] after = bytes(previous.getFilePath());
        trace(kind, "LIVE", action, outcome, Arrays.equals(original(action), after), null, original(action));
        assertAll(
                () -> assertInstanceOf(IllegalArgumentException.class, outcome.error, "active same name must be rejected"),
                () -> assertNull(outcome.file, "rejected operation must not create a row"),
                () -> assertEquals(1, files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(projectId).size()),
                () -> assertArrayEquals(original(action), after, "active original bytes must not change"));
    }

    private void free(Kind kind, Action action) throws Exception {
        setUp(kind);
        Outcome outcome = run(action);
        trace(kind, "FREE", action, outcome, true, null, original(action));
        assertAll(
                () -> assertNull(outcome.error, "free name must succeed"),
                () -> assertNotNull(outcome.file),
                () -> assertEquals(action.name, outcome.file == null ? null : outcome.file.getName()),
                () -> assertEquals(key(action.name), outcome.file == null ? null : outcome.file.getFilePath()),
                () -> assertArrayEquals(expected(action), outcome.file == null ? null : bytes(outcome.file.getFilePath())));
    }

    private record Outcome(ProjectFile file, Exception error, String toolResult) {}

    private Outcome run(Action action) {
        ProjectFile created = null;
        String toolResult = null;
        try {
            if (action == Action.WRITE_FILE) {
                toolResult = tx(() -> tools.write_file(action.name, NEW_TEXT, projectId, null, "create", null));
                var json = new ObjectMapper().readTree(toolResult);
                if (!"success".equals(json.path("status").asText()) || !json.has("db_id")) {
                    throw new IllegalStateException("write_file did not return a registered file: " + toolResult);
                }
                created = row(json.get("db_id").asLong());
            } else {
                // ProjectFileController.createFile: no ConflictPolicy argument and no caller-supplied path.
                created = tx(() -> service.createFile(projectId, null, action.name, action.type,
                        action == Action.BLANK ? null : (long) NEW.length, null,
                        service.generateWpsFileId(projectId), USER));
                if (action == Action.UPLOAD) {
                    // ChatInterface.uploadFileContent sends offset=0, total size, and no mustExist/saveOrder.
                    content.upload(created.getId(), projectId, USER, new ByteArrayInputStream(NEW),
                            NEW.length, 0L, false, String.valueOf(NEW.length), null);
                }
            }
            return new Outcome(created, null, toolResult);
        } catch (Exception error) {
            return new Outcome(created, error, toolResult);
        }
    }

    private record Restore(String steps, Exception error, byte[] bytes) {}

    private Restore restore(Long oldId, ProjectFile created) {
        String steps = "direct restore";
        try {
            try {
                tx(() -> { service.restore(oldId, USER); return null; });
            } catch (IllegalArgumentException conflict) {
                steps = "first restore rejected: " + conflict.getMessage();
                if (created == null) throw conflict;
                String newName = "新文件已改名-" + created.getName();
                tx(() -> service.rename(created.getId(), newName, USER));
                steps += "; renamed new file to " + newName + "; retried restore";
                tx(() -> { service.restore(oldId, USER); return null; });
            }
            return new Restore(steps, null, bytes(row(oldId).getFilePath()));
        } catch (Exception error) {
            return new Restore(steps, error, null);
        }
    }

    private ProjectFile seed(Action action) {
        return tx(() -> service.createFileWithContent(projectId, null, action.name, action.type, USER,
                ProjectFileService.ConflictPolicy.FAIL, original(action), null));
    }

    private <T> T tx(Supplier<T> body) { return transaction.execute(status -> body.get()); }
    private ProjectFile row(Long id) { return files.findById(id).orElseThrow(); }
    private String key(String name) { return "projects/" + projectId + "/" + name; }
    private byte[] original(Action action) { return action == Action.BLANK ? oldDocx : OLD_TEXT; }
    private byte[] expected(Action action) { return action == Action.BLANK ? blank : NEW; }
    private byte[] bytes(String key) throws Exception {
        Path path = resolver.resolve(key);
        return Files.exists(path) ? Files.readAllBytes(path) : null;
    }

    private void trace(Kind kind, String state, Action action, Outcome outcome, boolean oldUnchanged,
                       Restore restored, byte[] original) {
        ProjectFile file = outcome.file;
        System.out.printf("REPRO kind=%s state=%s action=%s error=%s newName=%s key=%s disk=%s oldBytesUnchanged=%s restore=%s restoreError=%s restoredContent=%s toolResult=%s%n",
                kind, state, action, outcome.error, file == null ? null : file.getName(),
                file == null ? null : file.getFilePath(), file == null ? null : resolver.resolve(file.getFilePath()),
                oldUnchanged, restored == null ? "N/A" : restored.steps,
                restored == null ? null : restored.error,
                restored == null ? "N/A" : restored.bytes == null ? "MISSING/READ_FAILED"
                        : Arrays.equals(original, restored.bytes) ? "OLD"
                        : Arrays.equals(expected(action), restored.bytes) ? "NEW" : "OTHER",
                outcome.toolResult);
    }
}
