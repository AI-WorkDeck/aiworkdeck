// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.exception.ProjectDeletedException;
import com.checkba.model.entity.AgentTodoList;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.SystemSetting;
import com.checkba.repository.AgentTodoListRepository;
import com.checkba.repository.ProjectAiMessageRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.SystemSettingRepository;
import com.checkba.service.ai.EditLedgerFiles;
import com.checkba.service.ai.ProjectRagService;
import com.checkba.service.mobile.MobileDirectoryPurgeMarkers;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.ProjectRepoService;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.event.spi.EventSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 删案卷：库外的内容（目录、设置、向量、内存缓存）一样不留，删除同时进来的写入不留孤儿、不把目录建回来，
 * 中途出错什么都不丢，没删成的记着再删（dev-board#3020）。
 */
@SpringBootTest(properties =
        "spring.datasource.url=jdbc:h2:mem:project-delete-cleanup;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1")
@ActiveProfiles("desktop")
class ProjectDeleteCleanupTest {
    private static String previousHome;

    /** 插件材料在 user.home 下的数据目录里：换成这次运行自己的，在 IDE 里跑也删不到真实用户的。 */
    @org.junit.jupiter.api.BeforeAll static void ownHome() throws Exception {
        previousHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createTempDirectory(Files.createDirectories(Path.of("target")).toAbsolutePath(), "home-").toString());
    }

    @org.junit.jupiter.api.AfterAll static void restoreHome() { System.setProperty("user.home", previousHome); }

    /** 案卷编号每次从头数，存储目录不能和上一次运行、也不能和同时在跑的 PostgreSQL 那一遍共用。 */
    @org.springframework.test.context.DynamicPropertySource
    static void ownStorage(org.springframework.test.context.DynamicPropertyRegistry registry) throws Exception {
        Path root = Files.createDirectories(Path.of("target")).toAbsolutePath();
        Path own = Files.createTempDirectory(root, "delete-cleanup-");
        registry.add("storage.local.root-path", own::toString);
    }

    /** 每分钟的清扫和自动任务由用例自己叫，不让它们插进来。 */
    @org.springframework.test.context.bean.override.mockito.MockitoBean(name = "taskScheduler") org.springframework.scheduling.TaskScheduler clock;
    /** 自备钥匙那条路上的中转存储：不连真的。 */
    @org.springframework.test.context.bean.override.mockito.MockitoBean com.checkba.service.meeting.MeetingOssClient bucket;

    @Autowired ProjectService projectService;
    @Autowired ProjectCleanupService cleanups;
    @Autowired com.checkba.repository.ProjectCleanupRepository records;
    @Autowired ProjectFileService fileService;
    @Autowired ProjectAiMessageService messageService;
    @Autowired ProjectRepository projects;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectAiMessageRepository messages;
    @Autowired AgentTodoListRepository todos;
    @Autowired SystemSettingRepository settings;
    @Autowired SystemSettingService systemSettings;
    @Autowired ProjectStorageResolver storage;
    @Autowired StorageServiceFactory storages;
    @Autowired ProjectRepoService repos;
    @Autowired EditLedgerFiles editLedger;
    @Autowired com.checkba.service.aigc.AigcLabelLedger labels;
    @Autowired ProjectRagService rag;
    @Autowired MobileDirectoryPurgeMarkers purgeMarkers;
    @Autowired @Qualifier("memoryEmbeddingStore") EmbeddingStore<TextSegment> vectors;
    @Autowired com.checkba.service.ocr.OcrExportService ocrExport;
    @Autowired com.checkba.repository.MobileCaptureOrganizationRepository captures;
    @Autowired com.checkba.service.mobile.MobileCaptureOrganizationService captureNames;
    @Autowired com.checkba.repository.UserRepository users;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @PersistenceContext EntityManager entityManager;

    // ---- 库外的内容 ----

    @Test void originalsCheckpointsAndEditRecordsGoWithTheCaseAndOnlyWithIt() throws Exception {
        long gone = project(), kept = project();
        String goneTalk = talk(gone), keptTalk = talk(kept);
        List<Path> goneFiles = outsideTheDatabase(gone, goneTalk), keptFiles = outsideTheDatabase(kept, keptTalk);

        projectService.deleteProject(gone);

        for (Path file : goneFiles) assertFalse(Files.exists(file), file + " 还在");
        for (Path file : keptFiles) assertTrue(Files.exists(file), file + " 被误删");
    }

    /** 同一段对话在别的案卷里也有消息时，它的检查点和改动记录还有人用。 */
    @Test void aConversationThatAlsoBelongsToAnotherCaseKeepsItsFiles() throws Exception {
        long gone = project(), kept = project();
        String shared = talk(gone);
        message(kept, shared);
        List<Path> ofTheTalk = ofConversation(shared);

        projectService.deleteProject(gone);

        for (Path file : ofTheTalk) assertTrue(Files.exists(file), file + " 被误删");
    }

    /** AI 生成的文件的编号对回哪段对话（dev-board#3049），也随案卷删；别处还在用的那段对话留着。 */
    @Test void labelRecordsOfItsConversationsGoWithTheCase() throws Exception {
        long gone = project(), kept = project();
        String goneTalk = talk(gone), keptTalk = talk(kept), shared = talk(gone);
        message(kept, shared);
        String a = UUID.randomUUID().toString(), b = UUID.randomUUID().toString(), c = UUID.randomUUID().toString();
        labels.add(a, 9000L, goneTalk, "write-docx");
        labels.add(b, 9000L, keptTalk, "write-docx");
        labels.add(c, 9000L, shared, "write-docx");

        projectService.deleteProject(gone);

        assertNull(labels.find(a));
        assertEquals(keptTalk, labels.find(b).conversationId());
        assertEquals(shared, labels.find(c).conversationId());
    }

    /** 识别过的扫描件文字按文件内容存一份，两个案卷有同一份扫描件时共用（dev-board#3063）。 */
    @Test void recognizedTextGoesWithTheLastCaseThatUsesIt() {
        long gone = project(), kept = project();
        byte[] own = scan(), shared = scan();
        recognized().put(gone, own, "v", "synthetic");
        recognized().put(gone, shared, "v", "synthetic");
        recognized().get(kept, shared, "v");

        projectService.deleteProject(gone);
        assertFalse(recognizedTextIsKept(own));
        assertTrue(recognizedTextIsKept(shared), "另一个案卷还在用");

        projectService.deleteProject(kept);
        assertFalse(recognizedTextIsKept(shared));
    }

    @Test void recognizedTextThatCouldNotBeDeletedIsDeletedLater() throws Exception {
        long id = project();
        byte[] scan = scan();
        recognized().put(id, scan, "v", "synthetic");
        Path entry = recognizedFile(scan);
        Files.delete(entry);
        Files.createDirectories(entry.resolve("in-the-way"));

        projectService.deleteProject(id);
        overdue(id);
        cleanups.sweep();
        assertEquals(1, registered(id), "没删成却忘了");

        Files.delete(entry.resolve("in-the-way"));
        Files.delete(entry);
        Files.writeString(entry, "synthetic");
        overdue(id);
        cleanups.sweep();
        assertFalse(Files.exists(entry));
        assertEquals(0, registered(id));
    }

    /** 识别要好几分钟：案卷删掉以后才写进来的，由每分钟的清扫和每天那一遍删。 */
    @Test void recognizedTextThatArrivesLateIsSweptAway() {
        long soon = project(), muchLater = project(), kept = project();
        byte[] first = scan(), second = scan(), live = scan();
        projectService.deleteProject(soon);
        recognized().put(soon, first, "v", "synthetic");
        cleanups.sweep();
        assertFalse(recognizedTextIsKept(first));

        projectService.deleteProject(muchLater);
        overdue(muchLater);
        cleanups.sweep();
        assertEquals(0, registered(muchLater));
        recognized().put(muchLater, second, "v", "synthetic");
        recognized().put(kept, live, "v", "synthetic");
        cleanups.sweepRecognizedText();
        assertFalse(recognizedTextIsKept(second));
        assertTrue(recognizedTextIsKept(live));
    }

    /** 手机把资料直接传进云端案卷时，取的名字、标签记在 deviceId 为 cloud 的行里（dev-board#3063）。 */
    @Test void namesGivenToCapturesGoWithTheCloudCase() {
        long gone = project(), kept = project();
        capture("cloud", gone);
        capture("cloud", kept);
        capture("dev-a", gone); // 某台电脑上恰好同号的案卷

        projectService.deleteProject(gone);

        assertEquals(List.of("cloud " + kept, "dev-a " + gone), jdbc.queryForList(
                "select device_id || ' ' || project_key from mobile_capture_organization where project_key in (?, ?) order by device_id",
                String.class, String.valueOf(gone), String.valueOf(kept)));
    }

    /** 名字是边传边取的：案卷正在删时进来的，等删完再说「项目不存在」，不留下一行名字。 */
    @Test void aCaptureNamedWhileItsCloudCaseIsBeingDeletedLeavesNothing() throws Exception {
        var owner = new com.checkba.model.entity.User();
        owner.setUsername("capture-" + UUID.randomUUID()); owner.setDisplayName("synthetic"); owner.setPassword("synthetic");
        owner.setRole("USER"); owner.setSubscriptionType("FREE"); owner.setCreatedAt(LocalDateTime.now()); owner.setUpdatedAt(LocalDateTime.now());
        owner = users.saveAndFlush(owner);
        long user = owner.getId();
        Project mine = projects.findById(project()).orElseThrow();
        mine.setUserId(user);
        long gone = projects.saveAndFlush(mine).getId();
        var photo = new org.springframework.mock.web.MockMultipartFile("file", "source.jpg", "image/jpeg", scan());
        // 这个账户没买云空间、也不真的叫模型：两样都换掉，只看案卷这一道
        Object space = ReflectionTestUtils.getField(captureNames, "quota"), engine = ReflectionTestUtils.getField(captureNames, "engine");
        ReflectionTestUtils.setField(captureNames, "quota", org.mockito.Mockito.mock(com.checkba.service.mobile.CloudStorageQuotaService.class));
        ReflectionTestUtils.setField(captureNames, "engine", org.mockito.Mockito.mock(com.checkba.service.mobile.MobileCaptureOrganizationEngine.class,
                call -> new com.checkba.service.mobile.MobileCaptureOrganizationEngine.Result("ready", "synthetic.jpg", List.of(), java.util.Map.of())));
        CountDownLatch deleting = new CountDownLatch(1), release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> deletion = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                projectService.deleteProject(gone);
                entityManager.flush();
                deleting.countDown();
                try {
                    assertTrue(release.await(8, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }));
            assertTrue(deleting.await(20, TimeUnit.SECONDS));
            Future<?> naming = pool.submit(() -> captureNames.prepare(user, "cloud", String.valueOf(gone),
                    UUID.randomUUID().toString(), "source.jpg", "image", null, photo, true));
            assertThrows(TimeoutException.class, () -> naming.get(700, TimeUnit.MILLISECONDS), "没有等案卷删完");
            release.countDown();
            deletion.get(20, TimeUnit.SECONDS);
            var refused = assertThrows(java.util.concurrent.ExecutionException.class, () -> naming.get(20, TimeUnit.SECONDS));
            assertEquals(LangText.of("项目不存在或无权限", "Project not found or access denied"), refused.getCause().getMessage());
        } finally {
            release.countDown();
            ReflectionTestUtils.setField(captureNames, "quota", space);
            ReflectionTestUtils.setField(captureNames, "engine", engine);
            pool.shutdownNow();
        }
        assertEquals(0, jdbc.queryForObject("select count(*) from mobile_capture_organization where project_key = ?",
                Integer.class, String.valueOf(gone)));
    }

    private void capture(String device, long project) {
        var row = new com.checkba.model.entity.MobileCaptureOrganization();
        row.setUserId(9000L); row.setClientMediaId(UUID.randomUUID().toString()); row.setDeviceId(device); row.setProjectKey(String.valueOf(project));
        row.setOriginalName("source.m4a"); row.setFileName("synthetic.m4a"); row.setMediaType("audio"); row.setFileSize(3);
        row.setState("ready"); row.setRuleVersion("test"); row.setStartedAt(LocalDateTime.now());
        captures.save(row);
    }

    private com.checkba.service.ocr.OcrResultCache recognized() {
        Object target = org.springframework.test.util.AopTestUtils.getTargetObject(ocrExport);
        return (com.checkba.service.ocr.OcrResultCache) ReflectionTestUtils.getField(target, "cache");
    }

    private static byte[] scan() { return UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8); }

    /** 直接看磁盘：读一次缓存会把读的案卷也记上。 */
    private boolean recognizedTextIsKept(byte[] scan) { return Files.exists(recognizedFile(scan)); }

    private Path recognizedFile(byte[] scan) {
        return ReflectionTestUtils.invokeMethod(recognized(), "file", scan, "v");
    }

    /** 数据保护评估插件的材料；没删成的下一次清扫接着删，删除时还在跑的评估写回来的也删。 */
    @Test void assessmentsOfTheCaseGoAndAreNotFollowedThroughLinks() throws Exception {
        long gone = project(), kept = project();
        Path root = com.checkba.brand.BrandConfig.get().dataDir().resolve("plugin-data").resolve("dpia-workbench");
        Path mine = assessment(root, 1, gone), colleague = assessment(root, 2, gone), other = assessment(root, 1, kept);
        Path outside = Files.createTempDirectory(Path.of("target").toAbsolutePath(), "outside-");
        Files.writeString(outside.resolve("keep.txt"), "keep");
        Files.createSymbolicLink(mine.resolve("exports"), outside);
        Path linked = Files.createDirectories(root.resolve("u3")).resolve("p" + gone);
        Files.createSymbolicLink(linked, outside);
        // 注销时授权的云端清理提交之前就删，照这份清单逐个删。
        assertTrue(cleanups.otherDirectories(gone).containsAll(List.of(mine, colleague, linked)));
        assertFalse(cleanups.otherDirectories(gone).contains(other));

        projectService.deleteProject(gone);

        for (Path dir : List.of(mine, colleague, linked)) assertFalse(Files.exists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS), dir + " 还在");
        assertTrue(Files.exists(other.resolve("state.json")), "别的案卷的被误删");
        assertTrue(Files.exists(outside.resolve("keep.txt")), "跟着链接删到了外面");

        assessment(root, 1, gone);
        cleanups.sweep();
        assertFalse(Files.exists(mine), "晚到的又留下了");
        assertTrue(Files.exists(other.resolve("state.json")));
    }

    /** 会议插件的本机清单删不掉时（文件被占用等）：删除照样成立，如实说还有一份，之后的清扫接着删（dev-board#3032）。 */
    @Test void aMeetingListThatCannotBeRemovedYetIsReportedAndRetried() throws Exception {
        long gone = project(), kept = project();
        Path users = com.checkba.brand.BrandConfig.get().dataDir().resolve("plugin-data/tencent-meeting/users");
        Path held = Files.createDirectories(users.resolve("31/projects/" + gone)), other = Files.createDirectories(users.resolve("32/projects/" + kept));
        for (Path dir : List.of(held, other)) Files.writeString(dir.resolve("state.json"), "{}");
        var writable = Files.getPosixFilePermissions(held);
        Files.setPosixFilePermissions(held, java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"));
        try {
            projectService.deleteProject(gone);
            assertTrue(Files.exists(held.resolve("state.json")));
            assertTrue(cleanups.pluginFilesLeft(gone));
            cleanups.sweep();
            assertTrue(cleanups.pluginFilesLeft(gone));
        } finally {
            Files.setPosixFilePermissions(held, writable);
        }
        cleanups.sweep();
        assertFalse(Files.exists(held));
        assertFalse(cleanups.pluginFilesLeft(gone));
        assertTrue(Files.exists(other.resolve("state.json")));
        projectService.deleteProject(kept);
        assertFalse(cleanups.pluginFilesLeft(kept));
    }

    /** 插件任务比清扫的十分钟还晚写完：清掉写回来的，再照看十分钟；没删成的也会再试。 */
    @Test void whatAPluginWritesLongAfterTheDeletionIsRemovedToo() throws Exception {
        long gone = project();
        projectService.deleteProject(gone);
        records.deleteAll(); // the ten minutes are over
        Path users = com.checkba.brand.BrandConfig.get().dataDir().resolve("plugin-data/tencent-meeting/users");
        Path late = Files.createDirectories(users.resolve("33/projects/" + gone));
        Files.writeString(late.resolve("state.json"), "{}");

        cleanups.cameLate(gone);

        assertFalse(Files.exists(late));
        Files.createDirectories(late);
        cleanups.sweep();
        assertFalse(Files.exists(late));
        assertTrue(records.existsById(gone));
    }

    // ---- Windows 不让删只读的版本库对象（dev-board#3137） ----

    @Test void readOnlyRepositoriesGoWithTheCaseAndOnlyWithIt() throws Exception {
        long gone = project(), kept = project();
        List<Path> goneRepos = repositories(gone), keptRepos = repositories(kept);
        try (var disk = new com.checkba.storage.WindowsLikeDisk()) {
            projectService.deleteProject(gone);
            for (Path file : disk.cleared) assertTrue(goneRepos.stream().anyMatch(file::startsWith), file + " 不是这个案卷的");
        }
        for (Path dir : goneRepos) assertFalse(Files.exists(dir), dir + " 还在");
        for (Path dir : keptRepos) assertFalse(dir.resolve("objects/ab/cd").toFile().canWrite());
    }

    /** 被别的程序占着的：先每分钟试，之后一小时一次，警告也跟着少；松开以后接着删掉。 */
    @Test void aRepositoryInUseIsTriedLessAndLessOften() throws Exception {
        long gone = project();
        Path dir = repositories(gone).get(0);
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ProjectCleanupService.class);
        var seen = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        seen.start();
        logger.addAppender(seen);
        try (var disk = new com.checkba.storage.WindowsLikeDisk()) {
            disk.inUse.add(dir.resolve("objects/ab/cd"));
            projectService.deleteProject(gone);
            int perTry = disk.refused.getAndSet(0);
            for (int minute = 0; minute < 180; minute++) cleanups.sweep();
            assertEquals(12, disk.refused.get() / perTry, "三个小时里：头十分钟十次，之后每小时一次");
            assertEquals(2, seen.list.stream().filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN
                    && e.getFormattedMessage().endsWith("project=" + gone)).count());

            disk.inUse.clear();
            for (int minute = 0; minute < 60; minute++) cleanups.sweep();
        } finally {
            logger.detachAppender(seen);
        }
        assertFalse(Files.exists(dir));
        assertEquals(1, registered(gone));
        overdue(gone);
        cleanups.sweep();
        assertEquals(0, registered(gone));
    }

    /** 还没删成就换了数据库、又换回来：同号的位置上已经是另一个案卷的版本库。 */
    @Test void aRepositoryThatNowBelongsToAnotherCaseIsNotSwept() throws Exception {
        long gone = project();
        List<Path> dirs = repositories(gone);
        projectService.deleteProject(gone);
        for (Path dir : dirs) assertFalse(Files.exists(dir));
        repositories(gone, "another");

        overdue(gone);
        cleanups.sweep();

        for (Path dir : dirs) assertTrue(Files.exists(dir.resolve("objects/ab/cd")), dir + " 被误删");
        assertEquals(0, registered(gone));
    }

    /** 版本库和项目记忆库：对象只读，config 里写着归属。 */
    private List<Path> repositories(long project) throws Exception {
        return repositories(project, projects.findById(project).orElseThrow().getUid());
    }

    private List<Path> repositories(long project, String owner) throws Exception {
        List<Path> dirs = List.of(repos.gitDir(project), storage.globalRoot().resolve("repos/project-" + project + "-memory.git"));
        for (Path dir : dirs) {
            Path object = Files.createDirectories(dir.resolve("objects/ab")).resolve("cd");
            Files.writeString(object, "object");
            assertTrue(object.toFile().setReadOnly());
            Files.writeString(dir.resolve("config"), "[awd]\n\tprojectUid = " + owner + "\n");
        }
        return dirs;
    }

    // ---- 自备钥匙转写时放在用户自己存储空间里的录音（dev-board#3032） ----

    @Test void recordingsLeftInTheOwnBucketAreRemovedAndOnlyThose() throws Exception {
        long gone = project(), kept = project();
        long own = recording(gone, "BYOK", null), old = recording(gone, null, "task-1"), other = recording(gone, "PLATFORM", null);
        recording(kept, "BYOK", null);
        ownBucket(true);
        try {
            projectService.deleteProject(gone);
            cleanups.sweep();

            List<String> removed = removedFromTheBucket(gone);
            assertTrue(removedFromTheBucket(kept).isEmpty(), "别的案卷的被误删");
            for (long id : new long[]{own, old}) for (String type : List.of("mp3", "webm", "m4a"))
                assertTrue(removed.contains("awd-meetings/" + gone + "/" + id + "." + type), type + " " + removed);
            assertTrue(removed.stream().noneMatch(key -> key.startsWith("awd-meetings/" + gone + "/" + other + ".")), "没走过这条路的也去删了");
        } finally {
            ownBucket(false);
        }
    }

    @Test void aRecordingThatCannotBeRemovedFromTheBucketIsTriedAgain() throws Exception {
        long gone = project();
        recording(gone, "BYOK", null);
        ownBucket(true);
        org.mockito.Mockito.doThrow(new java.io.IOException("offline")).when(bucket).delete(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        try {
            projectService.deleteProject(gone);
            overdue(gone);
            cleanups.sweep();
            assertEquals(1, registered(gone), "没删成却忘了");

            org.mockito.Mockito.reset(bucket);
            cleanups.sweep();
            assertEquals(3, removedFromTheBucket(gone).size());
            assertEquals(0, registered(gone));
        } finally {
            ownBucket(false);
        }
    }

    /** 钥匙被清掉了就没法删：不去连，也不当作删完。 */
    @Test void withoutTheKeysTheRecordingStaysOnTheList() throws Exception {
        long gone = project();
        recording(gone, "BYOK", null);
        projectService.deleteProject(gone);
        overdue(gone);
        cleanups.sweep();
        assertEquals(List.of(), removedFromTheBucket(gone));
        assertEquals(1, registered(gone));
    }

    @Test void aCopyUploadedLongAfterTheDeletionIsRememberedToo() throws Exception {
        long gone = project(), kept = project();
        projectService.deleteProject(gone);
        records.deleteAll(); // the ten minutes are over
        ownBucket(true);
        try {
            cleanups.recordingLeft(kept, "awd-meetings/" + kept + "/1.mp3");
            cleanups.recordingLeft(gone, "awd-meetings/" + gone + "/1.mp3");
            cleanups.recordingLeft(gone, "awd-meetings/" + gone + "/2.mp3");
            assertEquals(0, registered(kept), "案卷还在");
            cleanups.sweep();
            assertEquals(java.util.Set.of("awd-meetings/" + gone + "/1.mp3", "awd-meetings/" + gone + "/2.mp3"), java.util.Set.copyOf(removedFromTheBucket(gone)));
            assertEquals(List.of(), removedFromTheBucket(kept));
        } finally {
            ownBucket(false);
        }
    }

    private long recording(long project, String provider, String task) {
        ProjectFile audio = files.save(file(project));
        jdbc.update("update project_file set file_path = ? where id = ?", "projects/" + project + "/files/" + audio.getId() + ".m4a", audio.getId());
        var meeting = new com.checkba.model.entity.MeetingRecording();
        meeting.setProjectId(project);
        meeting.setTitle("synthetic");
        meeting.setStatus(com.checkba.model.entity.MeetingRecording.STATUS_RECORDED);
        meeting.setCreatedBy(9000L);
        meeting.setAudioFileId(audio.getId());
        meeting.setTingwuTaskId(task);
        return new TransactionTemplate(transactions).execute(status -> {
            entityManager.persist(meeting);
            if (provider != null) entityManager.persist(com.checkba.model.entity.MeetingTranscriptAttempt.start(meeting, provider, null));
            return meeting.getId();
        });
    }

    private void ownBucket(boolean on) {
        for (String key : List.of("meeting.asr.access-key-id", "meeting.asr.access-key-secret", "meeting.asr.app-key", "meeting.oss.bucket", "meeting.oss.endpoint"))
            systemSettings.set(key, on ? "synthetic" : "");
    }

    @SuppressWarnings("unchecked")
    private List<String> removedFromTheBucket(long project) {
        return org.mockito.Mockito.mockingDetails(bucket).getInvocations().stream().filter(call -> call.getMethod().getName().equals("delete"))
                .flatMap(call -> ((List<String>) call.getArgument(1)).stream())
                .filter(key -> key.startsWith("awd-meetings/" + project + "/")).toList(); // 别的用例删掉的案卷也还在照看期里
    }

    private static Path assessment(Path root, long user, long project) throws Exception {
        Path dir = Files.createDirectories(root.resolve("u" + user).resolve("p" + project));
        Files.writeString(dir.resolve("state.json"), "{}");
        return dir;
    }

    @Test void settingsKeptPerCaseGoWithTheCase() {
        long gone = project(), kept = project();
        for (long id : new long[]{gone, kept}) {
            setting("meeting.auto-interview.project." + id);
            setting("ai.bw.proj.p" + id);
            setting("plugin-project." + id + ".some-plugin.choice");
        }
        setting("plugin-project." + gone + "0.some-plugin.choice"); // 编号只是开头相同

        projectService.deleteProject(gone);

        assertEquals(List.of("plugin-project." + gone + "0.some-plugin.choice"), settingsOf(gone));
        assertEquals(3, settingsOf(kept).size());
    }

    @Test void vectorsOfTheCaseGoAndPersonalOnesStay() {
        long gone = project(), kept = project();
        vector("case-" + gone, gone, "project");
        vector("old-" + gone, gone, null);
        vector("mine-" + gone, gone, "user");
        vector("case-" + kept, kept, "project");

        projectService.deleteProject(gone);

        List<String> left = vectors.search(EmbeddingSearchRequest.builder().queryEmbedding(Embedding.from(new float[]{1, 0, 0}))
                .maxResults(1000).minScore(0.0).build()).matches().stream().map(m -> m.embedded().text()).toList();
        assertFalse(left.contains("case-" + gone));
        assertFalse(left.contains("old-" + gone));
        assertTrue(left.contains("mine-" + gone), "对本人所有案件生效的那条被误删");
        assertTrue(left.contains("case-" + kept));
    }

    @SuppressWarnings("unchecked")
    @Test void searchCacheOfTheCaseIsForgottenAndNotFilledAgain() {
        long gone = project();
        Map<String, ContentRetriever> cache = (Map<String, ContentRetriever>) ReflectionTestUtils.getField(rag, "retrieverCache");
        cache.put(String.valueOf(gone), query -> List.of());

        projectService.deleteProject(gone);
        assertFalse(cache.containsKey(String.valueOf(gone)));

        rag.getRetrieverForProject(String.valueOf(gone));
        assertFalse(cache.containsKey(String.valueOf(gone)), "删掉之后又缓存了一份");
    }

    // ---- 删除的同时有人上传、提问 ----

    @Test void uploadsAndQuestionsDuringTheDeletionLeaveNothing() throws Exception {
        for (int round = 0; round < 4; round++) {
            long gone = project();
            storages.getStorageService().save("projects/" + gone + "/before.txt", bytes("before"));
            ExecutorService pool = Executors.newFixedThreadPool(31);
            List<String> unclear = java.util.Collections.synchronizedList(new ArrayList<>());
            try {
                List<Future<?>> all = new ArrayList<>();
                for (int i = 0; i < 30; i++) {
                    int n = i;
                    all.add(pool.submit(() -> {
                        Thread.sleep(n * 5L);
                        try {
                            if (n % 3 == 0) messageService.saveUserAndAssistantMessage(String.valueOf(gone), 9000L, "race-" + gone + "-" + n, "问", "答");
                            else if (n % 3 == 1) fileService.createFolder(gone, null, "folder-" + n, 9000L);
                            else fileService.createFileWithContent(gone, null, "race-" + n + ".txt", "txt", 9000L,
                                    ProjectFileService.ConflictPolicy.FAIL, "synthetic".getBytes(StandardCharsets.UTF_8), null);
                        } catch (RuntimeException refused) {
                            unclear.add(String.valueOf(refused));
                        }
                        return null;
                    }));
                }
                all.add(pool.submit(() -> { Thread.sleep(20); deleteUntilDone(gone); return null; }));
                for (Future<?> one : all) one.get(60, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
            assertFalse(projects.existsById(gone));
            assertAll("round " + round + " " + unclear,
                    () -> assertEquals(0, count("project_file", gone)),
                    () -> assertEquals(0, count("project_ai_message", gone)),
                    () -> assertFalse(Files.exists(managed(gone)), "目录又被建回来了"));
        }
    }

    /** 核对已过、还没提交完的写入：删除等它提交，再一起删掉。 */
    @Test void theDeletionWaitsForAWriteThatIsBeingCommitted() throws Exception {
        long gone = project();
        CountDownLatch committing = new CountDownLatch(1), release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> write = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                files.saveAndFlush(file(gone));
                // 排在闸的核对之后、数据库提交之前
                entityManager.unwrap(EventSource.class).getActionQueue().registerProcess(session -> {
                    committing.countDown();
                    try {
                        assertTrue(release.await(8, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                });
            }));
            assertTrue(committing.await(20, TimeUnit.SECONDS));
            Future<?> deletion = pool.submit(() -> projectService.deleteProject(gone));
            assertThrows(TimeoutException.class, () -> deletion.get(700, TimeUnit.MILLISECONDS), "没有等那笔写入");
            release.countDown();
            write.get(20, TimeUnit.SECONDS);
            deletion.get(20, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertFalse(projects.existsById(gone));
        assertEquals(0, count("project_file", gone));
    }

    /** 不等到提交：后面可能还有上传、调模型这些收不回来的动作。 */
    @Test void aLateRowIsRefusedWhenItIsInsertedNotOnlyAtTheCommit() {
        long gone = project();
        projectService.deleteProject(gone);
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            status.setRollbackOnly();
            Throwable refused = assertThrows(RuntimeException.class, () -> files.saveAndFlush(file(gone)));
            assertTrue(ProjectDeletedException.in(refused) != null, chain(refused));
        });
    }

    /** 写到一半案卷被删，清目录的那一遍已经走过：自己把刚写的收走，不报成功。 */
    @Test void aFileFinishedAfterTheDeletionTakesItselfAway() {
        long gone = project();
        var during = new java.io.FilterInputStream(bytes("late")) {
            @Override public int read(byte[] b, int off, int len) throws java.io.IOException {
                storage.markDeleted(gone);
                return super.read(b, off, len);
            }
        };
        assertThrows(RuntimeException.class, () -> storages.getStorageService().save("projects/" + gone + "/late.txt", during));
        assertFalse(Files.exists(managed(gone)));
    }

    @Test void aWriteThatArrivesAfterTheDeletionIsRefusedAndRebuildsNothing() {
        long gone = project();
        projectService.deleteProject(gone);

        assertThrows(RuntimeException.class, () -> storages.getStorageService().save("projects/" + gone + "/late.txt", bytes("late")));
        assertThrows(RuntimeException.class, () -> storages.getStorageService().append("projects/" + gone + "/late.txt", bytes("late")));
        assertThrows(RuntimeException.class, () -> storages.getStorageService().createFromTemplate("projects/" + gone + "/late.docx"));
        assertFalse(Files.exists(managed(gone)));
        Throwable refused = assertThrows(RuntimeException.class, () -> files.save(file(gone)));
        assertTrue(chain(refused).contains("案卷已删除") || chain(refused).contains("deleted"), chain(refused));
        assertEquals(0, count("project_file", gone));
    }

    // ---- 中途出错 ----

    @Test void aFailureHalfwayKeepsTheCaseItsFilesItsHistoryAndTheCloudCopies() throws Exception {
        long id = project();
        String talk = talk(id);
        storages.getStorageService().save("projects/" + id + "/contract.txt", bytes("contract"));
        var object = repos.objects().put(id, bytes("old version"));
        List<Path> outside = outsideTheDatabase(id, talk);
        setting("ai.bw.proj.p" + id);

        assertThrows(IllegalStateException.class, () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            projectService.deleteProject(id);
            throw new IllegalStateException("halfway");
        }));

        assertTrue(projects.existsById(id));
        assertEquals(1, count("project_ai_message", id));
        assertEquals(1, settingsOf(id).size());
        assertEquals("contract", Files.readString(managed(id).resolve("contract.txt")));
        assertTrue(Files.exists(repos.objects().path(id, object.sha256())), "历史版本没了");
        for (Path file : outside) assertTrue(Files.exists(file), file + " 没了");
        assertFalse(purgeMarkers.pending().contains(id), "案卷还在，却已通知云端清除");
        assertFalse(repos.objects().pendingCloudPurges().contains(id), "案卷还在，却已通知云端清除历史版本");
        assertEquals(0, registered(id));
        // 回滚之后照常使用
        files.save(file(id));
        storages.getStorageService().save("projects/" + id + "/after.txt", bytes("after"));
        projectService.deleteProject(id);
        assertFalse(projects.existsById(id));
    }

    // ---- 没删成的记着再删 ----

    @Test void whatCouldNotBeDeletedIsRememberedAndDeletedLater() throws Exception {
        long id = project();
        Path objects = repos.objects().projectRoot(id), outside = Files.createTempDirectory("awd-delete-protected-");
        Files.writeString(outside.resolve("keep.txt"), "keep");
        Files.createDirectories(objects.getParent());
        Files.createSymbolicLink(objects, outside);

        projectService.deleteProject(id);
        assertFalse(projects.existsById(id), "文件删不掉不该让案卷回来");
        overdue(id);
        cleanups.sweep();
        assertEquals("keep", Files.readString(outside.resolve("keep.txt")));
        assertEquals(1, registered(id), "没删成却忘了");

        Files.delete(objects);
        Files.createDirectories(objects.resolve("sha256"));
        Files.writeString(objects.resolve("sha256/leftover"), "synthetic");
        overdue(id);
        cleanups.sweep();
        assertFalse(Files.exists(objects));
        assertEquals(0, registered(id));
    }

    /** 上一次运行没删完就退出：只凭登记的那一行也要删得到。 */
    @Test void leftoversOfAnEarlierRunAreDeletedFromTheRecordAlone() throws Exception {
        long gone = project(), kept = project();
        String goneTalk = talk(gone), keptTalk = talk(kept);
        long goneFile = files.save(file(gone)).getId();
        projectService.deleteProject(gone);
        List<Path> goneFiles = outsideTheDatabase(gone, goneTalk), keptFiles = outsideTheDatabase(kept, keptTalk);
        todo(goneTalk); todo(keptTalk);
        jdbc.update("insert into project_file_text_cache (file_id, file_mtime, file_size, source, text_chars, created_at) values (?, 1, 1, 'x', 0, now())", goneFile);

        cleanups.sweep();

        for (Path file : goneFiles) assertFalse(Files.exists(file), file + " 还在");
        for (Path file : keptFiles) assertTrue(Files.exists(file), file + " 被误删");
        assertTrue(todos.findByConversationId(goneTalk).isEmpty());
        assertTrue(todos.findByConversationId(keptTalk).isPresent());
        assertEquals(0, jdbc.queryForObject("select count(*) from project_file_text_cache where file_id = ?", Integer.class, goneFile));
        assertEquals(1, registered(gone), "刚删完的案卷要再盯一阵");
    }

    /** 群聊和助手私聊的消息、附件、成员只记会话编号：删完以后才落库的，也凭登记删得到（dev-board#3032）。 */
    @Test void lateRowsOfTheCasesChatsGoAndThoseOfOtherChatsStay() {
        long gone = project(), kept = project();
        List<String> goneChats = List.of(chat(gone, null), chat(null, gone)), keptChats = List.of(chat(kept, null), chat(null, kept), chat(null, null));
        projectService.deleteProject(gone);
        for (String chat : goneChats) member(chat);
        for (String chat : keptChats) member(chat);
        cleanups.sweep();
        for (String chat : goneChats) assertEquals(0, members(chat));
        for (String chat : keptChats) assertEquals(1, members(chat));
    }

    private String chat(Long projectId, Long agentProjectId) {
        String id = java.util.UUID.randomUUID().toString();
        jdbc.update("insert into im_conversation (id, title, type, owner_id, created_at, project_id, agent_project_id) values (?, 'synthetic', 'GROUP', 1, now(), ?, ?)",
                id, projectId, agentProjectId);
        return id;
    }

    private void member(String chat) {
        jdbc.update("insert into im_member (conversation_id, user_id, role, last_read_id, joined_at) values (?, 1, 'OWNER', 0, now())", chat);
    }

    private int members(String chat) {
        return jdbc.queryForObject("select count(*) from im_member where conversation_id = ?", Integer.class, chat);
    }

    /** 编号在删除时记下；之后同一段对话在别的案卷里又有了消息，它的东西就不再是被删案卷的。 */
    @Test void aConversationThatMovedOnBeforeTheSweepKeepsItsRowsAndFiles() throws Exception {
        long gone = project(), kept = project();
        String talk = talk(gone);
        projectService.deleteProject(gone);
        message(kept, talk);
        todo(talk);
        List<Path> ofTheTalk = ofConversation(talk);
        cleanups.sweep();
        assertTrue(todos.findByConversationId(talk).isPresent());
        for (Path file : ofTheTalk) assertTrue(Files.exists(file), file + " 被误删");
    }

    /** 晚到的消息还记在被删案卷名下时，不算别处在用：检查点照删，不能拖到登记划掉都没删。 */
    @Test void aLateMessageOfTheDeletedCaseDoesNotKeepItsFiles() throws Exception {
        long gone = project();
        String talk = talk(gone);
        projectService.deleteProject(gone);
        jdbc.update("insert into project_ai_message (project_id, user_id, role, content, conversation_id, created_at) values (?, 9000, 'USER', 'late', ?, ?)",
                gone, talk, LocalDateTime.now());
        List<Path> ofTheTalk = ofConversation(talk);
        overdue(gone);
        cleanups.sweep();
        for (Path file : ofTheTalk) assertFalse(Files.exists(file), file + " 还在");
        assertEquals(0, registered(gone));
    }

    /** 官方云上不在案卷目录里的旧文件：提交后马上删，不等下一次清扫；别的案卷也在用的那一份留着。 */
    @Test void storedObjectsOutsideTheCaseGoAtTheCommitUnlessAnotherCaseUsesThem() {
        var quota = org.mockito.Mockito.mock(com.checkba.service.mobile.CloudStorageQuotaService.class);
        org.mockito.Mockito.when(quota.isEnabled()).thenReturn(true);
        Object target = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(projectService);
        Object before = ReflectionTestUtils.getField(target, "cloudStorageQuota");
        long gone = project(), kept = project();
        String mine = "old/" + UUID.randomUUID() + ".docx", shared = "old/" + UUID.randomUUID() + ".docx", sharedById = UUID.randomUUID().toString();
        for (String key : List.of(mine, shared, sharedById)) storages.getStorageService().save(key, bytes(key));
        stored(gone, mine, null); stored(gone, shared, null); stored(gone, sharedById, null);
        stored(kept, shared, null); stored(kept, null, sharedById);
        stored(kept, "projects/" + kept + "/own.docx", mine); // 有路径的行不按这个编号取文件
        ReflectionTestUtils.setField(projectService, "cloudStorageQuota", quota);
        try {
            projectService.deleteProject(gone);
        } finally {
            ReflectionTestUtils.setField(projectService, "cloudStorageQuota", before);
        }
        assertFalse(storages.getStorageService().exists(mine));
        assertTrue(storages.getStorageService().exists(shared));
        assertTrue(storages.getStorageService().exists(sharedById));
        cleanups.sweep();
        assertTrue(storages.getStorageService().exists(shared));
        assertTrue(storages.getStorageService().exists(sharedById));
    }

    private void stored(long project, String path, String wpsId) {
        ProjectFile f = file(project);
        f.setFilePath(path); f.setWpsFileId(wpsId == null ? UUID.randomUUID().toString() : wpsId);
        files.save(f);
    }

    /** 官方云上旧文件的存储键不在案卷目录下，登记里逐个列着。 */
    @Test void storedObjectsListedInTheRecordAreDeleted() {
        long gone = project();
        String mine = "legacy-" + gone + ".docx", other = "legacy-" + gone + "-other.docx";
        storages.getStorageService().save("old/" + mine, bytes("mine"));
        storages.getStorageService().save("old/" + other, bytes("other"));
        projectService.deleteProject(gone);
        assertEquals(1, jdbc.update("update project_cleanup set payload = replace(payload, '\"keys\":[]', '\"keys\":[\"old/" + mine + "\"]') "
                + "where project_id = ? and payload like '%\"keys\":[]%'", gone));
        cleanups.sweep();
        assertFalse(Files.exists(storage.resolve("old/" + mine)));
        assertTrue(Files.exists(storage.resolve("old/" + other)));
    }

    @Test void aRecordForACaseThatIsStillThereDeletesNothing() throws Exception {
        long alive = project(), gone = project();
        String talk = talk(alive);
        storages.getStorageService().save("projects/" + alive + "/contract.txt", bytes("contract"));
        List<Path> outside = outsideTheDatabase(alive, talk);
        projectService.deleteProject(gone);
        jdbc.update("update project_cleanup set project_id = ? where project_id = ?", alive, gone);
        cleanups.sweep();
        assertTrue(Files.exists(managed(alive).resolve("contract.txt")));
        assertEquals(1, count("project_ai_message", alive));
        for (Path file : outside) assertTrue(Files.exists(file));
        assertEquals(0, registered(alive));
    }

    /** 用户自己的文件夹只解绑：晚到的写入和之后的清扫都不碰它。 */
    @Test void theUsersOwnFolderIsNeverTouched() throws Exception {
        Path folder = Files.createTempDirectory("awd-own-folder-");
        Files.writeString(folder.resolve("mine.txt"), "mine");
        long id = project();
        Project project = projects.findById(id).orElseThrow();
        project.setLocalRoot(folder.toString());
        projects.save(project);
        storage.invalidate(id);

        projectService.deleteProject(id);
        assertThrows(RuntimeException.class, () -> storages.getStorageService().save("projects/" + id + "/late.txt", bytes("late")));
        overdue(id);
        cleanups.sweep();

        try (var left = Files.list(folder)) {
            assertEquals(List.of("mine.txt"), left.map(p -> p.getFileName().toString()).toList());
        }
        assertFalse(Files.exists(storage.globalRoot().resolve("projects").resolve(String.valueOf(id))));
    }

    /** 用户选的文件夹恰好就是应用给这个案卷的目录：仍是用户的，一个字节都不删。 */
    @Test void aFolderOfTheUsersThatOverlapsTheManagedOneIsKept() throws Exception {
        long id = project();
        Files.createDirectories(managed(id));
        Files.writeString(managed(id).resolve("mine.txt"), "mine");
        Project project = projects.findById(id).orElseThrow();
        project.setLocalRoot(managed(id).toString());
        projects.save(project);
        storage.invalidate(id);

        projectService.deleteProject(id);
        overdue(id);
        cleanups.sweep();
        assertEquals("mine", Files.readString(managed(id).resolve("mine.txt")));
    }

    // ---- 辅助 ----

    private void deleteUntilDone(long id) { projectService.deleteProject(id); }

    private long project() {
        Project p = new Project();
        p.setName("Synthetic"); p.setProjectType("BLANK"); p.setListedCompanyName(""); p.setTargetCompanyName("");
        p.setUserId(9000L); p.setCreatedAt(LocalDateTime.now()); p.setUpdatedAt(LocalDateTime.now());
        return projects.save(p).getId();
    }

    private String talk(long project) {
        String conversation = UUID.randomUUID().toString();
        message(project, conversation);
        return conversation;
    }

    private void message(long project, String conversation) {
        ProjectAiMessage m = new ProjectAiMessage();
        m.setProjectId(project); m.setUserId(9000L); m.setRole("USER"); m.setContent("synthetic");
        m.setConversationId(conversation); m.setCreatedAt(LocalDateTime.now());
        messages.save(m);
    }

    private ProjectFile file(long project) {
        ProjectFile f = new ProjectFile();
        f.setProjectId(project); f.setIsFolder(false); f.setName(UUID.randomUUID() + ".txt"); f.setSortOrder(0);
        f.setUserId(9000L); f.setIsDeleted(false);
        return f;
    }

    private void todo(String conversation) {
        AgentTodoList t = new AgentTodoList();
        t.setConversationId(conversation); t.setTodosJson("[]"); t.setUpdatedAt(LocalDateTime.now());
        todos.save(t);
    }

    private void setting(String key) {
        SystemSetting s = new SystemSetting();
        s.setKey(key); s.setValue("synthetic");
        settings.save(s);
    }

    private List<String> settingsOf(long project) {
        return settings.findAll().stream().map(SystemSetting::getKey)
                .filter(k -> k.equals("meeting.auto-interview.project." + project) || k.equals("ai.bw.proj.p" + project)
                        || k.startsWith("plugin-project." + project)).sorted().toList();
    }

    private void vector(String text, long project, String scope) {
        Metadata data = new Metadata();
        data.put("projectId", String.valueOf(project));
        if (scope != null) data.put("scope", scope);
        vectors.add(Embedding.from(new float[]{1, 0, 0}), TextSegment.from(text, data));
    }

    /** 案卷在主目录之外留下的文件。 */
    private List<Path> outsideTheDatabase(long project, String conversation) throws Exception {
        List<Path> all = new ArrayList<>(ofConversation(conversation));
        Path original = storage.globalRoot().resolve("retained-originals").resolve(String.valueOf(project)).resolve("entry/original.bin");
        Files.createDirectories(original.getParent());
        all.add(Files.writeString(original, "synthetic"));
        return all;
    }

    private List<Path> ofConversation(String conversation) throws Exception {
        String key = "checkpoints/" + conversation + "/1_1";
        storages.getStorageService().save(key, bytes("synthetic"));
        ReflectionTestUtils.invokeMethod(editLedger, "write", 9000L, conversation, 1L, "{}".getBytes(StandardCharsets.UTF_8));
        Path ledger = ReflectionTestUtils.invokeMethod(editLedger, "fileOf", 9000L, conversation, 1L);
        assertTrue(Files.exists(ledger));
        return List.of(storage.resolve(key), ledger);
    }

    private Path managed(long project) { return storage.globalRoot().resolve("projects").resolve(String.valueOf(project)); }

    private int count(String table, long project) {
        return jdbc.queryForObject("select count(*) from " + table + " where project_id = ?", Integer.class, project);
    }

    private int registered(long project) { return count("project_cleanup", project); }

    /** 登记满了观察期，下一遍全部成功就可以划掉。 */
    private void overdue(long project) {
        jdbc.update("update project_cleanup set created_at = ? where project_id = ?", LocalDateTime.now().minusHours(1), project);
    }

    private static ByteArrayInputStream bytes(String text) { return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)); }

    private static String chain(Throwable t) {
        StringBuilder all = new StringBuilder();
        for (; t != null; t = t.getCause()) all.append(t).append('\n');
        return all.toString();
    }
}
