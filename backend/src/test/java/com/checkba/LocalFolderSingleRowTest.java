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

    @Test void oldDuplicatesCollapseOntoTheMarkedRowAndTheFileStays() throws Exception {
        newRoot();
        write("重复.txt", "原文");
        open();
        ProjectFile first = rowAt("重复.txt");
        ProjectFile twin = new ProjectFile();
        twin.setProjectId(project);
        twin.setUserId(user);
        twin.setIsFolder(false);
        twin.setIsDeleted(false);
        twin.setName(first.getName());
        twin.setFileType("txt");
        twin.setFileSize(first.getFileSize());
        twin.setFilePath(first.getFilePath());
        twin.setCreatedAt(first.getCreatedAt());
        twin.setUpdatedAt(first.getUpdatedAt());
        twin.setSortOrder(0);
        twin.setAiBlocked(true);
        long marked = files.save(twin).getId();
        localProjects.reconcileProject(project);
        assertEquals(List.of(marked), live().stream().map(ProjectFile::getId).toList());
        assertFalse(ProjectFileAccessService.canAiRead(live().get(0)));
        assertEquals("原文", Files.readString(root.resolve("重复.txt")));
    }

    // ---- 辅助 ----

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
