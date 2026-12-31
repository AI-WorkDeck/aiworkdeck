// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.model.dto.ProjectFileBatchRequest;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LocalProjectService;
import com.checkba.service.LocalRootWatchService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectFileService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * 本地文件夹项目：应用写盘还没提交时，文件夹对账已经看得到磁盘上的新文件。同一位置只能有一条登记，
 * 「不给 AI 看」的标记一刻也不能丢（dev-board#3044）。对账与监听都是真的。
 */
@SpringBootTest(properties = {
        "AWD_BACKEND_ACCESS_TOKEN=synthetic-test-launch",
        "spring.datasource.url=jdbc:h2:mem:single-row;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1"
})
@AutoConfigureMockMvc
@DirtiesContext
@ActiveProfiles("desktop")
class LocalFolderSingleRowTest {
    @TempDir static Path temp;
    private static String previousHome;

    @DynamicPropertySource static void storage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> temp.resolve("data").toString());
    }
    @BeforeAll static void isolateHome() {
        previousHome = System.getProperty("user.home");
        System.setProperty("user.home", temp.resolve("home").toString());
    }
    @AfterAll static void restoreHome() { System.setProperty("user.home", previousHome); }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper om;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRepository projects;
    @Autowired ProjectFileService service;
    @Autowired LocalProjectService localProjects;
    @Autowired LocalRootWatchService watch;
    @Autowired PlatformTransactionManager transactions;

    private static int matters;
    private final ExecutorService other = Executors.newCachedThreadPool();
    private Path root;
    private long project;
    private long user;

    @AfterEach void stop() { other.shutdownNow(); }

    // ---- 真实解压 + 真实监听，按时间撞 ----

    @Test void unpackingNeverShowsASecondOrUnmarkedRow() throws Exception {
        for (int round = 0; round < Integer.getInteger("single.row.rounds", 3); round++) {
            for (boolean markOriginals : new boolean[]{false, true}) {
                newRoot();
                if (markOriginals) {
                    for (int i = 0; i < 300; i++) write("原件/" + name(i), body(i));
                } else zip(root.resolve("材料.zip"), 300);
                open();
                long zip;
                if (markOriginals) {
                    for (ProjectFile f : live()) if (!f.getIsFolder()) block(f.getId());
                    zip = api(HttpMethod.POST, path("/batch/zip"), Map.of("fileIds", List.of(row("原件").getId())))
                            .path("data").path("id").asLong();
                } else {
                    zip = row("材料.zip").getId();
                    block(zip);
                }
                settle();
                Set<Long> before = live().stream().map(ProjectFile::getId).collect(Collectors.toSet());
                Queue<String> seen = new ConcurrentLinkedQueue<>();
                boolean[] stop = {false};
                Thread sampler = new Thread(() -> {
                    while (!stop[0]) {
                        List<ProjectFile> now = live();
                        now.stream().filter(f -> !f.getIsFolder() && !before.contains(f.getId()))
                                .filter(ProjectFileAccessService::canAiRead).findFirst()
                                .ifPresent(f -> seen.add("AI can read " + f.getFilePath()));
                        duplicates(now).stream().findFirst().ifPresent(d -> seen.add("twice " + d));
                        try { Thread.sleep(10); } catch (InterruptedException e) { return; }
                    }
                });
                sampler.start();
                api(HttpMethod.POST, path("/" + zip + "/archive/extract"), Map.of());
                settle();
                stop[0] = true;
                sampler.join();
                assertEquals(Set.of(), new HashSet<>(seen), "round " + round + " markOriginals=" + markOriginals);
                List<ProjectFile> added = live().stream().filter(f -> !f.getIsFolder() && !before.contains(f.getId())).toList();
                assertEquals(300, added.size());
                assertTrue(added.stream().noneMatch(ProjectFileAccessService::canAiRead));
                assertSingleRows();
            }
        }
    }

    // ---- 对账正好落在应用没提交的事务中间 ----

    @Test void reconcilingInsideAnUnfinishedUnpackLeavesOneMarkedRowEach() throws Exception {
        newRoot();
        zip(root.resolve("材料.zip"), 5);
        open();
        long zip = row("材料.zip").getId();
        block(zip);
        whileUncommitted(() -> service.extractArchive(project, zip, user));
        assertEquals(6, live().stream().filter(f -> !f.getIsFolder()).count());
        assertTrue(live().stream().filter(f -> !f.getIsFolder()).noneMatch(ProjectFileAccessService::canAiRead));
        settle();
        assertSingleRows();
    }

    @Test void reconcilingInsideAnUnfinishedFolderCopyLeavesOneMarkedRowEach() throws Exception {
        newRoot();
        write("原件/子夹/甲.txt", "甲");
        open();
        block(rowAt("原件/子夹/甲.txt").getId());
        ProjectFileBatchRequest copy = new ProjectFileBatchRequest();
        copy.setFileIds(List.of(row("原件").getId()));
        whileUncommitted(() -> service.batchCopy(project, copy, user));
        List<ProjectFile> rows = live().stream().filter(f -> f.getName().equals("甲.txt")).toList();
        assertEquals(2, rows.size());
        assertTrue(rows.stream().noneMatch(ProjectFileAccessService::canAiRead));
        settle();
        assertSingleRows();
    }

    @Test void reconcilingInsideUnfinishedFolderCreationLeavesOneRowEach() throws Exception {
        newRoot();
        open();
        whileUncommitted(() -> {
            long deep = service.ensureFolderPath(project, user, List.of("录音", "十二月")).getId();
            service.createFileWithContent(project, deep, "纪要.txt", "txt", user, ProjectFileService.ConflictPolicy.FAIL, "纪要".getBytes(StandardCharsets.UTF_8), null);
            service.saveArtifactFile(project, "conv-" + project, "计划", "计划", user);
        });
        settle();
        assertSingleRows();
    }

    @Test void reconcilingInsideAnUnfinishedRenameOrMoveKeepsIdsAndMarks() throws Exception {
        newRoot();
        write("合同/甲.txt", "甲方");
        write("合同/乙.txt", "乙");
        write("归档/旧.txt", "旧的一份");
        open();
        long marked = rowAt("合同/甲.txt").getId(), folder = row("合同").getId(), archive = row("归档").getId();
        block(marked);
        whileUncommitted(() -> service.rename(folder, "合同定稿", user));
        assertPlace(marked, "合同定稿/甲.txt");
        whileUncommitted(() -> service.move(folder, archive, null, user));
        assertPlace(marked, "归档/合同定稿/甲.txt");
        whileUncommitted(() -> service.rename(marked, "甲（终稿）.txt", user));
        assertPlace(marked, "归档/合同定稿/甲（终稿）.txt");
        whileUncommitted(() -> service.move(marked, null, null, user));
        assertPlace(marked, "甲（终稿）.txt");
        assertEquals(folder, row("合同定稿").getId());
    }

    @Test void aRolledBackFolderStillGetsRegisteredFromDisk() throws Exception {
        newRoot();
        open();
        watch.stopWatch(project); // 只剩「让开后补一轮」能登记它
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            service.createFolder(project, null, "半途", user);
            try {
                write("半途/留下.txt", "律师自己放进来的");
                reconcileElsewhere();
            } catch (Exception e) { throw new AssertionError(e); }
            assertTrue(files.findByProjectIdAndFilePathAndIsDeletedFalse(project, "projects/" + project + "/半途/留下.txt").isEmpty(),
                    "the folder belongs to an unfinished transaction");
            status.setRollbackOnly();
        });
        settle();
        assertNotNull(rowAt("半途/留下.txt"));
        assertSingleRows();
    }

    /** 对账读完清单之后、落库之前，应用整套写完并提交：对账手里的清单是旧的。 */
    @Test void rowsCommittedAfterTheReconcileReadItsListAreNotAddedAgain() throws Exception {
        newRoot();
        open();
        int[] reads = {0};
        ProjectFileRepository writingAfterEachRead = (ProjectFileRepository) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{ProjectFileRepository.class}, (proxy, method, args) -> {
                    Object result;
                    try { result = method.invoke(files, args); }
                    catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
                    if (method.getName().equals("findByProjectId")) {
                        int n = ++reads[0];
                        other.submit(() -> {
                            long folder = service.createFolder(project, null, "新夹" + n, user).getId();
                            for (Long parent : Arrays.asList(null, folder)) {
                                block(service.createFileWithContent(project, parent, "甲" + n + ".txt", "txt", user,
                                        ProjectFileService.ConflictPolicy.FAIL, "甲".getBytes(StandardCharsets.UTF_8), null).getId());
                            }
                            return null;
                        }).get(30, TimeUnit.SECONDS);
                    }
                    return result;
                });
        ReflectionTestUtils.setField(localProjects, "projectFileRepository", writingAfterEachRead);
        try {
            localProjects.reconcileProject(project);
        } finally {
            ReflectionTestUtils.setField(localProjects, "projectFileRepository", files);
        }
        assertTrue(reads[0] > 0);
        assertSingleRows();
        assertTrue(live().stream().filter(f -> !f.getIsFolder()).noneMatch(ProjectFileAccessService::canAiRead));
    }

    // ---- 对账抢先登记了，应用随后登记同一份 ----

    @Test void registeringAFileTheReconcileAlreadyFoundReusesItsRow() throws Exception {
        newRoot();
        open();
        write("现场.jpg", "照片");
        write("合同（已复敏）.txt", "原文");
        localProjects.reconcileProject(project);
        ProjectFile photo = rowAt("现场.jpg"), restored = rowAt("合同（已复敏）.txt");
        ProjectFile a = service.registerFile(project, null, "现场.jpg", "jpg", 6L, photo.getFilePath(), "{\"k\":1}", user);
        ProjectFile b = service.createAiBlockedFile(project, null, "合同（已复敏）.txt", "txt", 6L, restored.getFilePath(), "wps-x", user);
        assertEquals(photo.getId(), a.getId());
        assertEquals("{\"k\":1}", files.findById(a.getId()).orElseThrow().getMetaJson());
        assertEquals(restored.getId(), b.getId());
        assertFalse(ProjectFileAccessService.canAiRead(files.findById(b.getId()).orElseThrow()));
        assertEquals("原文", Files.readString(root.resolve("合同（已复敏）.txt")));
        assertSingleRows();
    }

    @Test void twoCallersEnsuringTheSameFolderGetTheSameRow() throws Exception {
        newRoot();
        open();
        for (int i = 0; i < 15; i++) {
            List<String> segments = List.of("甲" + i, "乙");
            CyclicBarrier start = new CyclicBarrier(3);
            List<Future<Long>> ids = new ArrayList<>();
            for (int t = 0; t < 2; t++) ids.add(other.submit(() -> {
                start.await();
                return service.ensureFolderPath(project, user, segments).getId();
            }));
            Future<?> reconcile = other.submit(() -> { start.await(); return localProjects.reconcileProject(project); });
            assertEquals(ids.get(0).get(30, TimeUnit.SECONDS), ids.get(1).get(30, TimeUnit.SECONDS));
            reconcile.get(30, TimeUnit.SECONDS);
        }
        settle();
        assertSingleRows();
    }

    @Test void oldRowsWithoutAPathCanStillBeRenamedAndMoved() throws Exception {
        newRoot();
        open();
        ProjectFile old = new ProjectFile();
        old.setProjectId(project);
        old.setUserId(user);
        old.setIsFolder(false);
        old.setIsDeleted(false);
        old.setName("旧记录.txt");
        old.setFileType("txt");
        old.setSortOrder(0);
        old.setCreatedAt(java.time.LocalDateTime.now());
        old.setUpdatedAt(old.getCreatedAt());
        long id = files.save(old).getId(), folder = service.createFolder(project, null, "归档", user).getId();
        service.rename(id, "改名.txt", user);
        service.move(id, folder, null, user);
        ProjectFile after = files.findById(id).orElseThrow();
        assertEquals("改名.txt", after.getName());
        assertEquals(folder, after.getParentId());
    }

    // ---- 以前已经多出来的行 ----

    private ProjectFile twinOf(ProjectFile first) {
        ProjectFile twin = new ProjectFile();
        twin.setProjectId(project);
        twin.setUserId(user);
        twin.setIsFolder(false);
        twin.setIsDeleted(false);
        twin.setParentId(first.getParentId());
        twin.setName(first.getName());
        twin.setFileType("txt");
        twin.setFileSize(first.getFileSize());
        twin.setFilePath(first.getFilePath());
        twin.setCreatedAt(first.getCreatedAt());
        twin.setUpdatedAt(first.getUpdatedAt());
        twin.setSortOrder(0);
        return twin;
    }

    @Autowired com.checkba.service.ProjectAiMessageService messages;
    @Autowired com.checkba.repository.ProjectAiMessageRepository messageRows;
    @Autowired com.checkba.repository.ProjectAiMessageAttachmentRepository attachmentRows;
    @Autowired com.checkba.service.ai.memory.MemoryManager memory;
    @Autowired com.checkba.repository.MemoryEntryRepository memoryRows;
    @Autowired com.checkba.repository.RememberedAiMarkRepository remembered;

    /** 早的没标、晚的有标，早的进过对话也抽过记忆，后来还经那条读过一次：并成一条之后 AI 都读不到。 */
    @Test void joiningKeepsTheOldestRowAndTheAiStillCannotReadWhatCameFromIt() throws Exception {
        newRoot();
        write("重复.txt", "原文");
        open();
        ProjectFile first = rowAt("重复.txt");
        ProjectFile twin = twinOf(first);
        twin.setAiBlocked(true);
        twin.setAiBlockedAt(java.time.LocalDateTime.now().minusDays(2));
        twin.setClientVisible(true);
        twin.setMetaJson("{\"source\":\"synthetic\"}");
        long marked = files.save(twin).getId();
        // 对话附的是没标的那条，时间在另一条标记之后：那时 AI 真的读到了
        attach("before-join", first.getId());
        // 另一处引用着被去掉的那条
        attach("other-row", marked);
        for (long source : List.of(first.getId(), marked)) {
            com.checkba.model.entity.MemoryEntry entry = new com.checkba.model.entity.MemoryEntry();
            entry.setProjectId(project);
            entry.setMemoryType("FACT");
            entry.setMemoryKey("k" + source);
            entry.setMemoryValue("原文里的一句");
            entry.setSourceFileId(source);
            memoryRows.save(entry);
        }

        localProjects.reconcileProject(project);

        assertEquals(List.of(first.getId()), live().stream().map(ProjectFile::getId).toList());
        ProjectFile kept = live().get(0);
        assertFalse(ProjectFileAccessService.canAiRead(kept));
        assertEquals(false, kept.getClientVisible(), "only one of the rows was shared with the client");
        assertEquals("{\"source\":\"synthetic\"}", kept.getMetaJson());
        assertEquals("原文", Files.readString(root.resolve("重复.txt")));
        assertTrue(messages.attachedBeforeMark("before-join", List.of(kept)));
        assertTrue(messages.attachedBeforeMark("other-row", List.of(kept)), "the attachment of the dropped row points to the kept one");
        assertEquals(List.of(), memory.hybridSearch(project, "", null, 10));
        assertTrue(memoryRows.findAll().stream().filter(m -> Objects.equals(m.getProjectId(), project))
                .allMatch(m -> first.getId().equals(m.getSourceFileId())));
    }

    private void attach(String conversation, long file) {
        com.checkba.model.entity.ProjectAiMessage message = new com.checkba.model.entity.ProjectAiMessage();
        message.setProjectId(project);
        message.setUserId(user);
        message.setConversationId(conversation);
        message.setRole("user");
        message.setContent("看一下");
        message.setCreatedAt(java.time.LocalDateTime.now().minusDays(1));
        long id = messageRows.save(message).getId();
        com.checkba.model.entity.ProjectAiMessageAttachment attachment = new com.checkba.model.entity.ProjectAiMessageAttachment();
        attachment.setMessageId(id);
        attachment.setFileId(String.valueOf(file));
        attachment.setName("重复.txt");
        attachmentRows.save(attachment);
    }

    /** 对账看着像没了、复查时又在：不能留下「它有标」的记忆，否则律师改回以后标记会自己冒出来。 */
    @Test void aFileThatTurnsOutToBeThereLeavesNoRememberedMark() throws Exception {
        newRoot();
        write("在不在.txt", "原文");
        open();
        ProjectFile file = rowAt("在不在.txt");
        block(file.getId());
        Path away = temp.resolve("away-" + project);
        Files.move(root.resolve("在不在.txt"), away);
        CountDownLatch held = new CountDownLatch(1), go = new CountDownLatch(1);
        Future<?> app = other.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            service.reserveNewPath("projects/" + project + "/在不在.txt");
            held.countDown();
            try { go.await(20, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IllegalStateException(e); }
        }));
        assertTrue(held.await(20, TimeUnit.SECONDS));
        localProjects.reconcileProject(project);
        assertEquals(1, live().size(), "the app is busy with it: it stays registered");
        assertEquals(List.of(), remembered.findByProjectIdAndFileUidIsNull(project));
        go.countDown();
        app.get(20, TimeUnit.SECONDS);
        localProjects.reconcileProject(project);
        assertEquals(1, remembered.findByProjectIdAndFileUidIsNull(project).size(), "really gone: remembered");
        Files.move(away, root.resolve("在不在.txt"));
        localProjects.reconcileProject(project);
        assertFalse(ProjectFileAccessService.canAiRead(rowAt("在不在.txt")));
    }

    /** 直接叫它撤下时也一样：应用正占着、或文件其实还在，都不撤，也不先把「它没了」记下来。 */
    @Test void aRowThatStaysIsNeverRememberedAsGone() throws Exception {
        newRoot();
        write("在不在.txt", "原文");
        open();
        long id = rowAt("在不在.txt").getId();
        block(id);
        String at = "projects/" + project + "/在不在.txt";
        List<ProjectFile> asked = new ArrayList<>();
        whileHeld(at, () -> assertNotEquals(Boolean.TRUE, new TransactionTemplate(transactions).execute(
                tx -> service.forgetVanished(project, id, at, user, row -> true, asked::add)), "the app is busy with it"));
        assertEquals(List.of(), asked);
        assertNotEquals(Boolean.TRUE, new TransactionTemplate(transactions).execute(
                tx -> service.forgetVanished(project, id, at, user, row -> false, asked::add)), "it is still there");
        assertEquals(List.of(), asked);
        assertEquals(1, live().size());
    }

    // ---- 占路径 ----

    /** 同一位置写成反斜杠、多余斜杠或只差大小写，都算同一条；比项目目录还短的路径不能让对账空转。 */
    @Test void aHeldPathIsRecognisedHoweverItIsWrittenAndNeverSpins() throws Exception {
        newRoot();
        open();
        String root = "projects/" + project;
        whileHeld(root + "/案卷/Contract.txt", () -> {
            for (String same : List.of(root + "/案卷/contract.TXT", root + "\\案卷\\Contract.txt", root + "//案卷/Contract.txt/")) {
                assertTrue(service.pathHeld(project, same), same);
                assertTrue(busyElsewhere(same), same);
            }
            assertFalse(busyElsewhere(root + "/案卷/另一份.txt"));
        });
        whileHeld(root + "\\案卷\\乙.txt", () -> assertTrue(busyElsewhere(root + "/案卷/乙.txt")));
        for (String shorter : List.of("p", root)) whileHeld(shorter, () -> assertTrue(busyElsewhere(shorter), shorter));
    }

    /** 上面的文件夹正被占用时，对账不能自己占着里面的路径不放：占着的那一方接下来还要用它。 */
    @Test void backingOffFromAHeldFolderLeavesItsFilesFree() throws Exception {
        newRoot();
        open();
        String folder = "projects/" + project + "/案卷";
        whileHeld(folder, () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            assertTrue(service.pathBusy(project, folder + "/甲.txt"));
            assertFalse(heldFor(folder + "/甲.txt"), "the reconcile kept a claim it backed off from");
        }));
    }

    /** 两笔改名互换位置占路径：按同一顺序占，不会互相等到超时。 */
    @Test void twoRenamesOverTheSamePathsDoNotWaitForEachOther() throws Exception {
        newRoot();
        write("甲.txt", "甲");
        write("乙.txt", "乙");
        open();
        long a = rowAt("甲.txt").getId(), b = rowAt("乙.txt").getId();
        for (int i = 0; i < 20; i++) {
            CyclicBarrier start = new CyclicBarrier(2);
            List<Future<String>> both = new ArrayList<>();
            for (long[] pair : new long[][]{{a, 0}, {b, 1}}) both.add(other.submit(() -> {
                start.await();
                try { service.rename(pair[0], pair[1] == 0 ? "乙.txt" : "甲.txt", user); return "renamed"; }
                catch (IllegalArgumentException e) { return e.getMessage(); }
            }));
            for (Future<String> f : both) {
                String said = f.get(30, TimeUnit.SECONDS);
                assertTrue(said.contains("同名") || said.contains("already exists"), said);
            }
        }
    }

    // ---- 改名没有成功、正好在对账 ----

    /** 应用把归档里的丁改名并移到根下、还没提交；律师同时在访达里删了大小相同的甲。对账不能把甲这一行认到新位置上去。 */
    @Test void aReconcileDuringARenameThatRollsBackDoesNotMoveAnotherRowThere() throws Exception {
        for (boolean commits : new boolean[]{false, true}) {
            newRoot();
            write("甲.txt", "同样长");
            write("归档/丁.txt", "一样长");
            open();
            watch.stopWatch(project);
            long gone = rowAt("甲.txt").getId(), renamed = rowAt("归档/丁.txt").getId();
            block(renamed);
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                service.rename(renamed, "乙.txt", user);
                service.move(renamed, null, null, user);
                try {
                    Files.delete(root.resolve("甲.txt"));
                    reconcileElsewhere();
                    assertEquals(List.of(), other.submit(() -> live().stream()
                            .filter(f -> f.getName().equals("乙.txt")).toList()).get(30, TimeUnit.SECONDS));
                } catch (Exception e) { throw new AssertionError(e); }
                if (!commits) status.setRollbackOnly();
            });
            settle();
            localProjects.reconcileProject(project);
            assertPlace(renamed, commits ? "乙.txt" : "归档/丁.txt");
            assertTrue(files.findById(gone).isEmpty());
            assertSingleRows();
        }
    }

    /** 文件夹改名与移动回滚：对账让开，回滚后编号、标记、位置都还是原来的。 */
    @Test void aReconcileDuringAFolderRenameThatRollsBackKeepsEveryRow() throws Exception {
        newRoot();
        write("合同/甲.txt", "甲方");
        write("归档/旧.txt", "旧");
        open();
        long marked = rowAt("合同/甲.txt").getId(), folder = row("合同").getId(), archive = row("归档").getId();
        block(marked);
        for (Runnable change : List.<Runnable>of(() -> service.rename(folder, "定稿", user),
                () -> service.move(folder, archive, null, user), () -> service.rename(marked, "乙.txt", user),
                () -> service.move(marked, archive, null, user))) {
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                change.run();
                try { reconcileElsewhere(); } catch (Exception e) { throw new AssertionError(e); }
                status.setRollbackOnly();
            });
            settle();
            assertPlace(marked, "合同/甲.txt");
            assertEquals(folder, row("合同").getId());
            assertSingleRows();
        }
    }

    // ---- 辅助 ----

    /** 另一个没提交的事务占着 path 时跑 body。 */
    private void whileHeld(String path, Runnable body) throws Exception {
        CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        Future<?> holder = other.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            service.reserveNewPath(path);
            held.countDown();
            try { release.await(60, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }));
        assertTrue(held.await(30, TimeUnit.SECONDS));
        try { body.run(); } finally { release.countDown(); }
        holder.get(30, TimeUnit.SECONDS);
    }
    /** 像对账那样在自己的事务里问；5 秒内必须有答案。 */
    private boolean busyElsewhere(String path) {
        try {
            return other.submit(() -> new TransactionTemplate(transactions).execute(status -> service.pathBusy(project, path)))
                    .get(5, TimeUnit.SECONDS);
        } catch (TimeoutException e) { throw new AssertionError("still spinning on " + path); }
        catch (Exception e) { throw new AssertionError(e); }
    }
    private boolean heldFor(String path) {
        try { return other.submit(() -> {
            // 文件夹本身也被占着，所以只看这一条：别的事务能不能直接占到它
            return new TransactionTemplate(transactions).execute(status -> {
                try { service.reserveNewPath(path); return false; } catch (IllegalArgumentException e) { return true; }
            });
        }).get(30, TimeUnit.SECONDS); } catch (Exception e) { throw new AssertionError(e); }
    }

    /** work 做完、还没提交时，另一个线程完整跑一轮对账；提交后再跑一轮。 */
    private void whileUncommitted(Runnable work) throws Exception {
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            work.run();
            try { reconcileElsewhere(); } catch (Exception e) { throw new AssertionError(e); }
        });
        assertEquals(List.of(), duplicates(live()));
        localProjects.reconcileProject(project);
        assertSingleRows();
    }

    private void reconcileElsewhere() throws Exception {
        other.submit(() -> localProjects.reconcileProject(project)).get(30, TimeUnit.SECONDS);
    }

    private void assertPlace(long id, String rel) throws Exception {
        ProjectFile f = files.findById(id).orElseThrow(() -> new AssertionError("row is gone: " + rel));
        assertEquals("projects/" + project + "/" + rel, f.getFilePath());
        assertFalse(ProjectFileAccessService.canAiRead(f));
        assertTrue(Files.exists(root.resolve(rel)));
    }

    /** 每个磁盘文件、文件夹恰好一条登记，登记的文件都在磁盘上。 */
    private void assertSingleRows() throws Exception {
        List<ProjectFile> rows = live();
        assertEquals(List.of(), duplicates(rows));
        TreeSet<String> onDisk = new TreeSet<>();
        try (var walk = Files.walk(root)) {
            walk.filter(Files::isRegularFile).map(p -> root.relativize(p).toString().replace('\\', '/'))
                    .filter(p -> Arrays.stream(p.split("/")).noneMatch(s -> s.startsWith("."))).forEach(onDisk::add);
        }
        TreeSet<String> registered = rows.stream().filter(f -> !f.getIsFolder())
                .map(f -> f.getFilePath().substring(("projects/" + project + "/").length())).collect(Collectors.toCollection(TreeSet::new));
        assertEquals(onDisk, registered);
    }

    private static List<String> duplicates(List<ProjectFile> rows) {
        Map<String, Long> count = rows.stream().collect(Collectors.groupingBy(f -> f.getParentId() + "/" + f.getName(), Collectors.counting()));
        rows.stream().filter(f -> !f.getIsFolder()).collect(Collectors.groupingBy(ProjectFile::getFilePath, Collectors.counting())).forEach(count::put);
        return count.entrySet().stream().filter(e -> e.getValue() > 1).map(Map.Entry::getKey).sorted().toList();
    }

    /** 监听防抖最多 500ms；行连续两秒不再变化就算停了。 */
    private void settle() throws Exception {
        String last = null;
        long since = System.nanoTime();
        while (System.nanoTime() - since < 2_000_000_000L) {
            String now = live().stream().map(f -> f.getId() + f.getName() + f.getParentId()).sorted().collect(Collectors.joining(","));
            if (!now.equals(last)) { last = now; since = System.nanoTime(); }
            Thread.sleep(50);
        }
    }

    private void newRoot() throws Exception { root = Files.createDirectories(temp.resolve("m" + ++matters)); }
    private void write(String rel, String text) throws Exception {
        Files.createDirectories(root.resolve(rel).getParent());
        Files.writeString(root.resolve(rel), text);
    }
    private void open() throws Exception {
        project = api(HttpMethod.POST, "/api/projects/open-local", Map.of("localRoot", root.toString(), "name", "案件" + matters))
                .path("data").path("projectId").asLong();
        user = projects.findById(project).orElseThrow().getUserId();
    }
    private static String name(int i) { return "云杉协议" + i + ".txt"; }
    private static String body(int i) { return "甲方：青禾示例有限公司\n第" + i + "条 付款。\n" + "正文 ".repeat(2000 + i * 7); }
    private static void zip(Path to, int count) throws Exception {
        try (var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(to), StandardCharsets.UTF_8)) {
            for (int i = 0; i < count; i++) {
                out.putNextEntry(new java.util.zip.ZipEntry(i % 2 == 0 ? name(i) : "附件/" + name(i)));
                out.write(body(i).getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
    }
    private List<ProjectFile> live() {
        return files.findByProjectId(project).stream().filter(f -> !Boolean.TRUE.equals(f.getIsDeleted())).toList();
    }
    private ProjectFile row(String name) {
        return live().stream().filter(f -> f.getName().equals(name)).findFirst().orElseThrow(() -> new AssertionError("no row " + name));
    }
    private ProjectFile rowAt(String rel) {
        return live().stream().filter(f -> ("projects/" + project + "/" + rel).equals(f.getFilePath())).findFirst()
                .orElseThrow(() -> new AssertionError("no row at " + rel));
    }
    private void block(long id) throws Exception { api(HttpMethod.PUT, path("/" + id + "/ai-access"), Map.of("aiBlocked", true)); }
    private String path(String rest) { return "/api/projects/" + project + "/files" + rest; }
    private JsonNode api(HttpMethod method, String path, Object body) throws Exception {
        var res = mvc.perform(request(method, path).header("X-AWD-Local-Token", "synthetic-test-launch")
                .contentType(APPLICATION_JSON).content(om.writeValueAsString(body))).andReturn().getResponse();
        assertEquals(200, res.getStatus(), path);
        JsonNode json = om.readTree(res.getContentAsByteArray());
        assertEquals(0, json.path("code").asInt(0), () -> path + " " + json);
        return json;
    }
}
