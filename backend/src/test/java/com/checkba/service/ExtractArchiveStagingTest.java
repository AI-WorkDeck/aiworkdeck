// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.tools.FileTools;
import com.checkba.storage.LocalFileStorageService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * 解压先写暂存处，登记都做完才移到正式位置（dev-board#3044）：失败时盘上和库里都不留东西，别人的文件不动，
 * 从头到尾 AI 读不到。库、磁盘、对账、监听都是真的，只在存储的移动和写入上插检查。
 */
@SpringBootTest(properties = {
        "AWD_BACKEND_ACCESS_TOKEN=synthetic-test-launch",
        "spring.datasource.url=jdbc:h2:mem:extract-staging;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1"
})
@AutoConfigureMockMvc
@DirtiesContext
@ActiveProfiles("desktop")
class ExtractArchiveStagingTest {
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
    @Autowired ProjectFileAccessService access;
    @Autowired LocalProjectService localProjects;
    @Autowired ProjectStorageResolver resolver;
    @Autowired ExtractionStaging extractions;
    @Autowired FileTools tools;
    @Autowired PlatformTransactionManager transactions;
    @MockitoSpyBean LocalFileStorageService storage;

    private static int matters;
    private final ExecutorService other = Executors.newCachedThreadPool();
    private Path root;
    private long project;
    private long user;

    @AfterEach void stop() {
        other.shutdownNow();
        ProjectContextHolder.clear();
    }

    // ---- 失败后什么都不留 ----

    @Test void tooManyEntriesLeaveNothingBehind() throws Exception {
        open(entries(5005));
        assertRefused("5000");
        assertUntouched();
    }

    @Test void aBrokenArchiveLeavesNothingBehind() throws Exception {
        byte[] zip = zip(entries(60));
        // 只弄坏第 30 条的压缩数据：包打得开、列得出，读到这一条才发现坏了
        String text = new String(zip, StandardCharsets.ISO_8859_1);
        String name = new String("云杉协议30.txt".getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        int at = text.indexOf(name);
        int extra = (zip[at - 2] & 0xff) | (zip[at - 1] & 0xff) << 8;
        zip[at + name.length() + extra] = 0x07; // deflate 里没有这种数据块
        open(zip);
        AtomicInteger written = countSaves();
        assertRefused("");
        assertTrue(written.get() > 5, "it must break part-way, not at the start: " + written);
        assertUntouched();
    }

    @Test void whatWasAlreadyInTheProjectStaysAsItWas() throws Exception {
        write("材料/附件/云杉协议1.txt", "律师自己的");
        write("材料/律师笔记.txt", "不许动");
        open(entries(5005));
        long folder = rowAtFolder("材料").getId();
        FileTime before = Files.getLastModifiedTime(root.resolve("材料/律师笔记.txt"));
        assertRefused("5000");
        assertUntouched("材料/附件/云杉协议1.txt", "材料/律师笔记.txt");
        assertEquals("律师自己的", Files.readString(root.resolve("材料/附件/云杉协议1.txt")));
        assertEquals("不许动", Files.readString(root.resolve("材料/律师笔记.txt")));
        assertEquals(before, Files.getLastModifiedTime(root.resolve("材料/律师笔记.txt")));
        assertEquals(folder, rowAtFolder("材料").getId());
    }

    /** 移过去之后、提交之前失败：只撤我们自己写的，这期间放进去或改过的留下。 */
    @Test void aFailureAfterTheMoveTakesBackOnlyOurOwnFiles() throws Exception {
        open(entries(6));
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            service.extractArchive(project, archive(), user);
            try {
                assertTrue(Files.exists(root.resolve("材料/附件/云杉协议1.txt")));
                write("材料/附件/律师放进来的.txt", "律师的");
                write("材料/云杉协议0.txt", "律师改过的");
            } catch (Exception e) { throw new AssertionError(e); }
            status.setRollbackOnly();
        });
        settle();
        assertUntouched("材料/附件/律师放进来的.txt", "材料/云杉协议0.txt");
        assertEquals("律师的", Files.readString(root.resolve("材料/附件/律师放进来的.txt")));
        assertEquals("律师改过的", Files.readString(root.resolve("材料/云杉协议0.txt")));
    }

    /** 解压期间用户在正式位置建了同名文件夹：不覆盖、不合并、不删。 */
    @Test void aFolderThatAppearsMeanwhileIsNotTouched() throws Exception {
        open(entries(6));
        doAnswer(call -> {
            write("材料/律师的.txt", "律师的");
            return call.callRealMethod();
        }).when(storage).moveNew(contains("/.awd/extract-"), anyString());
        assertRefused("同名");
        settle();
        assertUntouched("材料/律师的.txt");
        verify(storage, times(1)).moveNew(contains("/.awd/extract-"), anyString());
    }

    // ---- 移动时被占用 ----

    @Test void aBusyFolderIsTriedAgain() throws Exception {
        open(entries(6));
        AtomicInteger tries = busy(2);
        extract();
        assertEquals(3, tries.get());
        assertEquals(6, unpacked().size());
        assertNoStagingLeft();
    }

    @Test void aFolderThatStaysBusyIsGivenUpAsAWhole() throws Exception {
        open(entries(6));
        AtomicInteger tries = busy(Integer.MAX_VALUE);
        assertRefused("占用");
        assertTrue(tries.get() > 1 && tries.get() < 10, "tries: " + tries);
        assertUntouched();
        com.checkba.service.AppLanguageScope.run("en-US", () -> assertTrue(
                assertThrows(IllegalArgumentException.class, this::extract).getMessage().contains("antivirus")));
    }

    // ---- AI 读不到 ----

    @Test void theAiReadsNothingUntilItIsCommitted() throws Exception {
        open(entries(40));
        block(archive());
        AtomicInteger saves = new AtomicInteger();
        List<String> seen = new ArrayList<>();
        doAnswer(call -> {
            Object result = call.callRealMethod();
            if (((String) call.getArgument(0)).contains("/.awd/extract-") && saves.incrementAndGet() == 25) seen.addAll(aiSees());
            return result;
        }).when(storage).save(anyString(), any());
        doAnswer(call -> {
            Object result = call.callRealMethod();
            assertTrue(Files.exists(root.resolve("材料/附件/云杉协议1.txt")));
            seen.addAll(aiSees());
            return result;
        }).when(storage).moveNew(contains("/.awd/extract-"), anyString());
        extract();
        assertEquals(40, saves.get());
        assertEquals(List.of(), seen);
        assertEquals(List.of(), aiSees(), "the archive is kept from the AI, so its files are too");
        assertEquals(40, unpacked().size());
        assertTrue(unpacked().stream().noneMatch(ProjectFileAccessService::canAiRead));
        assertNoStagingLeft();
    }

    /** 同一套检查对没有标记的包：解压时读不到，解压完读得到。证明上一条不是因为检查本身什么都看不见。 */
    @Test void anUnmarkedArchiveIsReadableOnceItIsCommitted() throws Exception {
        open(entries(6));
        List<String> seen = new ArrayList<>();
        doAnswer(call -> {
            Object result = call.callRealMethod();
            seen.addAll(aiSees());
            return result;
        }).when(storage).moveNew(contains("/.awd/extract-"), anyString());
        extract();
        assertEquals(List.of(), seen);
        assertEquals(List.of("read_file", "list_files", "search_project_files", "on disk"), aiSees());
    }

    /** 查登记时还没提交、比对时已经提交了：手里那份名单不知道新标记，仍要挡住。 */
    @Test void aListReadBeforeTheCommitStillKeepsTheFilesOut() throws Exception {
        open(entries(6));
        block(archive());
        java.util.function.Predicate<Path>[] early = new java.util.function.Predicate[2];
        doAnswer(call -> {
            Object result = call.callRealMethod();
            other.submit(() -> {
                early[0] = access.aiBlockedOnDisk(project, resolver);
                early[1] = access.aiBlockedOnDisk(resolver);
            }).get(20, TimeUnit.SECONDS);
            return result;
        }).when(storage).moveNew(contains("/.awd/extract-"), anyString());
        extract();
        Path file = root.resolve("材料/附件/云杉协议1.txt");
        assertTrue(early[0].test(file));
        assertTrue(early[1].test(file));
    }

    @Test void toolsDoNotListInternalFolders() throws Exception {
        write(".awd/extract-别的电脑.tmp/云杉协议1.txt", "x");
        write(".git/云杉协议2.txt", "x");
        write("云杉协议3.txt", "x");
        open(entries(1));
        ProjectContextHolder.setProjectId(String.valueOf(project));
        ProjectContextHolder.setUserId(user);
        for (String dir : List.of(".awd", ".awd/extract-别的电脑.tmp", ".git", "./.AWD")) {
            assertFalse(tools.search_project_files("云杉协议*", dir, null).contains(".txt"), dir);
            assertFalse(tools.list_files(project, dir).contains(".txt"), dir);
        }
        assertTrue(tools.search_project_files("云杉协议*", null, null).contains("云杉协议3.txt"));
        assertTrue(tools.list_files(project, ".").contains("云杉协议3.txt"));
    }

    // ---- 登记与盘上一致 ----

    @Test void namesFoldersAndOrderAreKept() throws Exception {
        Map<String, String> in = new LinkedHashMap<>();
        in.put("docs/a.docx", "小写");
        in.put("docs/A.docx", "大写");
        in.put("空夹/", null);
        in.put("说明.txt", "说明");
        open(zip(in));
        ProjectFile top = extract();
        assertEquals("材料", top.getName());
        Map<String, String> found = new TreeMap<>();
        for (ProjectFile f : unpacked()) {
            found.put(f.getFilePath().substring(("projects/" + project + "/").length()), Files.readString(root.resolve(f.getFilePath().substring(("projects/" + project + "/").length()))));
        }
        boolean oneCase = Files.exists(root.resolve("材料/DOCS/a.docx"));
        assertEquals(new TreeMap<>(Map.of("材料/docs/a.docx", "小写", oneCase ? "材料/docs/A (1).docx" : "材料/docs/A.docx", "大写", "材料/说明.txt", "说明")), found);
        assertTrue(Files.isDirectory(root.resolve("材料/空夹")));
        ProjectFile docs = rowAtFolder("docs"), empty = rowAtFolder("空夹");
        assertEquals(top.getId(), docs.getParentId());
        assertTrue(docs.getSortOrder() < empty.getSortOrder());
        localProjects.reconcileProject(project);
        assertEquals(3, unpacked().size());
        assertEquals(1, live().stream().filter(f -> f.getName().equals("docs")).count());
    }

    // ---- 强行结束以后 ----

    @Test void leftoversOfAKilledRunAreClearedAtStartup() throws Exception {
        open(entries(1));
        // 一：还在写暂存处时被结束
        String half = "extract-" + UUID.randomUUID();
        write(".awd/" + half + ".tmp/云杉协议1.txt", "半途");
        write("归档/律师的.txt", "律师的");
        record(half, "归档", "no-such-uid", null);
        // 二：已经移过去、还没提交时被结束
        String moved = "extract-" + UUID.randomUUID();
        write("材料/附件/云杉协议1.txt", "我们的");
        write("材料/附件/律师放进来的.txt", "律师的");
        write("材料/云杉协议2.txt", "写完又被律师改过");
        record(moved, "材料", "no-such-uid", List.of("附件/云杉协议1.txt", "云杉协议2.txt"));
        write("材料/云杉协议2.txt", "律师改过，长度也变了");
        // 三：已经提交，只是记录没来得及删
        String done = "extract-" + UUID.randomUUID();
        write("定稿/云杉协议3.txt", "已提交");
        record(done, "定稿", files.findById(archive()).orElseThrow().getUid(), List.of("云杉协议3.txt"));
        // 四：没有记录的暂存目录，可能是同步盘上另一台电脑正在用的
        String foreign = "extract-" + UUID.randomUUID();
        write(".awd/" + foreign + ".tmp/别人的.txt", "别人的");
        // 五：另一个还活着的进程正在解压
        String running = "extract-" + UUID.randomUUID();
        write(".awd/" + running + ".tmp/正在写.txt", "正在写");
        ProcessHandle parent = ProcessHandle.current().parent().orElseThrow();
        record(running, "另一处", "no-such-uid", null, parent.pid(), parent.info().startInstant().map(java.time.Instant::toEpochMilli).orElse(0L));

        extractions.recover();

        assertEquals(Set.of(".awd/" + foreign + ".tmp/别人的.txt", ".awd/" + running + ".tmp/正在写.txt", "归档/律师的.txt",
                "材料/附件/律师放进来的.txt", "材料/云杉协议2.txt", "定稿/云杉协议3.txt", "材料.zip"), onDisk());
        assertEquals(Set.of(running + ".json"), records());
        Files.delete(records.resolve(running + ".json"));
    }

    @Test void aRecordPointingOutsideTheProjectDeletesNothing() throws Exception {
        open(entries(1));
        Path outside = temp.resolve("outside" + matters);
        Files.createDirectories(outside);
        Files.writeString(outside.resolve("别处.txt"), "别处");
        String name = "extract-" + UUID.randomUUID();
        write("律师的/甲.txt", "甲");
        record(name, "../outside" + matters, "no-such-uid", null);
        ObjectNode entry = (ObjectNode) om.readTree(records.resolve(name + ".json").toFile());
        entry.put("staging", "律师的");
        Files.write(records.resolve(name + ".json"), om.writeValueAsBytes(entry));
        extractions.recover();
        assertTrue(Files.exists(outside.resolve("别处.txt")));
        assertTrue(Files.exists(root.resolve("律师的/甲.txt")));
        Files.delete(records.resolve(name + ".json"));
        ((Map<?, ?>) ReflectionTestUtils.getField(extractions, "leftovers")).clear();
    }

    /** 清理时文件被占着：先不登记、不给 AI 看，之后清掉。 */
    @Test void whatCouldNotBeClearedYetIsNotRegistered() throws Exception {
        Assumptions.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        open(entries(6));
        Path held = root.resolve("材料/附件");
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            service.extractArchive(project, archive(), user);
            assertTrue(held.toFile().setWritable(false));
            status.setRollbackOnly();
        });
        try {
            assertTrue(Files.exists(held.resolve("云杉协议1.txt")));
            settle();
            localProjects.reconcileProject(project);
            assertEquals(List.of(), unpacked());
            assertTrue(access.aiBlockedOnDisk(project, resolver).test(held.resolve("云杉协议1.txt")));
        } finally {
            assertTrue(held.toFile().setWritable(true));
        }
        Thread.sleep(3200);
        localProjects.reconcileProject(project);
        settle();
        assertUntouched();
    }

    // ---- 工具 ----

    private Path records;

    private void record(String name, String target, String uid, List<String> own) throws Exception {
        record(name, target, uid, own, 999_999_999L, 1L);
    }

    private void record(String name, String target, String uid, List<String> own, long pid, long started) throws Exception {
        Map<String, ExtractionStaging.Stamp> stamps = null;
        if (own != null) {
            stamps = new LinkedHashMap<>();
            for (String file : own) {
                var a = Files.readAttributes(root.resolve(target).resolve(file), java.nio.file.attribute.BasicFileAttributes.class);
                stamps.put(file, new ExtractionStaging.Stamp(a.size(), a.lastModifiedTime().toMillis(), a.fileKey() == null ? null : a.fileKey().toString()));
            }
        }
        Files.createDirectories(records);
        Files.write(records.resolve(name + ".json"), om.writeValueAsBytes(new ExtractionStaging.Entry(project, resolver.projectRoot(project).toAbsolutePath().normalize().toString(),
                ".awd/" + name + ".tmp", target, uid, pid, started, own == null ? null : List.of("附件"), stamps)));
    }

    /** AI 的几种读法里，看得到解压内容的有哪些；在另一条线程上问，跟真的一样不在解压的事务里。 */
    private List<String> aiSees() throws Exception {
        return other.submit(() -> {
            List<String> seen = new ArrayList<>();
            ProjectContextHolder.setProjectId(String.valueOf(project));
            ProjectContextHolder.setUserId(user);
            try {
                List<String> places = new ArrayList<>(List.of("材料"));
                Path awd = root.resolve(".awd");
                if (Files.isDirectory(awd)) try (var list = Files.list(awd)) { list.forEach(p -> places.add(".awd/" + p.getFileName())); }
                var blocked = access.aiBlockedOnDisk(project, resolver);
                for (String place : places) {
                    String file = place + "/附件/云杉协议1.txt";
                    if (tools.read_file(file).contains("青禾示例")) seen.add("read_file");
                    if (tools.list_files(project, place + "/附件").contains("云杉协议1.txt")) seen.add("list_files");
                    if (tools.search_project_files("云杉协议*", place, null).contains("云杉协议1.txt")) seen.add("search_project_files");
                    if (Files.exists(root.resolve(file)) && !blocked.test(root.resolve(file))) seen.add("on disk");
                }
                return seen;
            } finally {
                ProjectContextHolder.clear();
            }
        }).get(60, TimeUnit.SECONDS);
    }

    private AtomicInteger busy(int times) {
        AtomicInteger tries = new AtomicInteger();
        doAnswer(call -> {
            if (tries.incrementAndGet() <= times) throw new StorageException("Failed to publish new file", new AccessDeniedException("busy"));
            return call.callRealMethod();
        }).when(storage).moveNew(contains("/.awd/extract-"), anyString());
        return tries;
    }

    private AtomicInteger countSaves() {
        AtomicInteger n = new AtomicInteger();
        doAnswer(call -> { n.incrementAndGet(); return call.callRealMethod(); }).when(storage).save(contains("/.awd/extract-"), any());
        return n;
    }

    private ProjectFile extract() { return service.extractArchive(project, archive(), user); }

    private void assertRefused(String message) throws Exception {
        String got = assertThrows(IllegalArgumentException.class, this::extract).getMessage();
        assertTrue(got.contains(message), got);
        settle();
    }

    /** 盘上和库里都只有压缩包和 {@code others}；再对一次账也一样。 */
    private void assertUntouched(String... others) throws Exception {
        Set<String> expected = new TreeSet<>(List.of(others));
        expected.add("材料.zip");
        assertEquals(expected, onDisk());
        if (others.length > 0) localProjects.reconcileProject(project); // 律师新放进来的，要先登记
        for (int i = 0; i < 2; i++) {
            assertEquals(expected, onDisk());
            assertNoStagingLeft();
            assertEquals(expected, live().stream().filter(f -> !f.getIsFolder())
                    .map(f -> f.getFilePath().substring(("projects/" + project + "/").length())).collect(Collectors.toCollection(TreeSet::new)));
            localProjects.reconcileProject(project);
        }
        if (others.length == 0) assertFalse(Files.exists(root.resolve("材料")));
        assertEquals(others.length == 0 ? 0 : 1, live().stream().filter(f -> f.getName().equals("材料")).count());
    }

    private void assertNoStagingLeft() throws Exception {
        Path awd = root.resolve(".awd");
        if (Files.isDirectory(awd)) try (var list = Files.list(awd)) { assertEquals(List.of(), list.filter(p -> p.getFileName().toString().startsWith("extract-")).toList()); }
        assertEquals(Set.of(), records());
    }

    private Set<String> records() throws Exception {
        if (!Files.isDirectory(records)) return Set.of();
        try (var list = Files.list(records)) { return list.map(p -> p.getFileName().toString()).collect(Collectors.toSet()); }
    }

    private Set<String> onDisk() throws Exception {
        try (var walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile).map(p -> root.relativize(p).toString().replace('\\', '/'))
                    .filter(p -> !p.equals(".awd/tree.json")) // 产品自己的文件树清单
                    .collect(Collectors.toCollection(TreeSet::new));
        }
    }

    private static Map<String, String> entries(int count) {
        Map<String, String> in = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) in.put((i % 2 == 0 ? "" : "附件/") + "云杉协议" + i + ".txt", "甲方：青禾示例有限公司 " + i + " " + UUID.randomUUID() + UUID.randomUUID());
        return in;
    }

    private static byte[] zip(Map<String, String> in) throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var out = new java.util.zip.ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            for (var e : in.entrySet()) {
                out.putNextEntry(new java.util.zip.ZipEntry(e.getKey()));
                if (e.getValue() != null) out.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    @BeforeEach void newRoot() throws Exception {
        root = Files.createDirectories(temp.resolve("x" + ++matters));
        records = resolver.globalRoot().resolve(".awd-extract");
    }

    private void open(Map<String, String> in) throws Exception { open(zip(in)); }

    private void open(byte[] zip) throws Exception {
        Files.write(root.resolve("材料.zip"), zip);
        project = api(HttpMethod.POST, "/api/projects/open-local", Map.of("localRoot", root.toString(), "name", "解压" + matters)).path("data").path("projectId").asLong();
        user = projects.findById(project).orElseThrow().getUserId();
        settle();
    }

    private void write(String rel, String text) throws Exception {
        Files.createDirectories(root.resolve(rel).getParent());
        Files.writeString(root.resolve(rel), text);
    }

    private List<ProjectFile> live() {
        return files.findByProjectId(project).stream().filter(f -> !Boolean.TRUE.equals(f.getIsDeleted())).toList();
    }
    private List<ProjectFile> unpacked() {
        return live().stream().filter(f -> !f.getIsFolder() && f.getFilePath().startsWith("projects/" + project + "/材料/")).toList();
    }
    private long archive() { return live().stream().filter(f -> f.getName().equals("材料.zip")).findFirst().orElseThrow().getId(); }
    private ProjectFile rowAtFolder(String name) { return live().stream().filter(f -> f.getIsFolder() && f.getName().equals(name)).findFirst().orElseThrow(); }

    private void settle() throws Exception {
        String last = null;
        long since = System.nanoTime();
        while (System.nanoTime() - since < 1_200_000_000L) {
            String now = live().stream().map(f -> f.getId() + f.getName() + f.getParentId()).sorted().collect(Collectors.joining(","));
            if (!now.equals(last)) { last = now; since = System.nanoTime(); }
            Thread.sleep(50);
        }
    }

    private void block(long id) throws Exception { api(HttpMethod.PUT, "/api/projects/" + project + "/files/" + id + "/ai-access", Map.of("aiBlocked", true)); }

    private JsonNode api(HttpMethod method, String path, Object body) throws Exception {
        var res = mvc.perform(request(method, path).header("X-AWD-Local-Token", "synthetic-test-launch")
                .contentType(APPLICATION_JSON).content(om.writeValueAsString(body))).andReturn().getResponse();
        assertEquals(200, res.getStatus(), path);
        JsonNode json = om.readTree(res.getContentAsByteArray());
        assertEquals(0, json.path("code").asInt(0), () -> path + " " + json);
        return json;
    }
}
