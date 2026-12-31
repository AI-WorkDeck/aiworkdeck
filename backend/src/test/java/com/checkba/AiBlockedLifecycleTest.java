// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.ai.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/** What happens to the "keep from the AI" mark afterwards; each test backs a sentence of the help text (dev-board#2801). */
@SpringBootTest(properties = {
        "AWD_BACKEND_ACCESS_TOKEN=synthetic-test-launch",
        "spring.datasource.url=jdbc:h2:mem:ai-lifecycle;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1"
})
@AutoConfigureMockMvc
@DirtiesContext // stops the background version records before the temporary folder is removed
@ActiveProfiles("desktop")
class AiBlockedLifecycleTest {
    private static final String PARTY = "青禾示例有限公司";
    private static final String NAME = "云杉供货协议.txt";
    private static final String CONTENT = "甲方：" + PARTY + "\n第一条 付款。\n";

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
    @Autowired ToolRegistry registry;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRepository projects;
    @Autowired ProjectFileAccessService access;
    @Autowired com.checkba.repository.RememberedAiMarkRepository rememberedMarks;
    @Autowired com.checkba.service.LocalRootWatchService watch;
    @Autowired com.checkba.version.WorkSessionService sessions;
    @Autowired com.checkba.version.ProjectRepoService repos;
    @Autowired com.checkba.service.vault.VaultService vault;
    @Autowired com.checkba.service.vault.VaultKnowledgeService knowledge;
    @Autowired com.checkba.service.vault.VaultAiMarks vaultMarks;
    @Autowired com.checkba.service.clientagent.ClientAgentBuilderService clientAgents;

    private static int matters;
    private Path root;
    private long project;
    private long original;

    @BeforeEach void aMarkedOriginal() throws Exception {
        root = Files.createDirectories(temp.resolve("matter" + ++matters));
        Files.writeString(root.resolve(NAME), CONTENT);
        project = api(HttpMethod.POST, "/api/projects/open-local", Map.of("localRoot", root.toString(), "name", "案件" + matters))
                .path("data").path("projectId").asLong();
        original = only(NAME).getId();
        assertTrue(read(original).contains(PARTY));
        api(HttpMethod.PUT, "/api/projects/" + project + "/files/" + original + "/ai-access", Map.of("aiBlocked", true));
        assertFalse(read(original).contains(PARTY));
    }

    /** The vault is one for all tests here; a note left behind would look like a copy of the next test's file. */
    @org.junit.jupiter.api.AfterEach void emptyTheVault() throws Exception {
        for (var entry : vault.tree()) if (!entry.dir()) vault.delete(entry.path());
    }

    @Test void aCopyMadeInTheAppKeepsTheMark() throws Exception {
        long copy = api(HttpMethod.POST, path("/batch/copy"), Map.of("fileIds", List.of(original))).path("data").path("files").get(0).path("id").asLong();
        assertNotEquals(original, copy);
        assertFalse(ProjectFileAccessService.canAiRead(files.findById(copy).orElseThrow()));
        assertFalse(read(copy).contains(PARTY));
    }

    @Test void renamingKeepsTheMark() throws Exception {
        api(HttpMethod.PUT, path("/" + original + "/rename"), Map.of("name", "新名字.txt"));
        assertEquals("新名字.txt", files.findById(original).orElseThrow().getName());
        assertFalse(read(original).contains(PARTY));
    }

    @Test void aZipKeepsTheMarkAndSoDoesWhatIsUnpackedFromItInTheApp() throws Exception {
        long zip = api(HttpMethod.POST, path("/batch/zip"), Map.of("fileIds", List.of(original))).path("data").path("id").asLong();
        assertFalse(ProjectFileAccessService.canAiRead(files.findById(zip).orElseThrow()));
        api(HttpMethod.POST, path("/" + zip + "/archive/extract"), Map.of());
        var unpacked = files.findByProjectId(project).stream()
                .filter(f -> f.getName().endsWith(".txt") && f.getId() != original).toList();
        assertEquals(1, unpacked.size());
        assertFalse(read(unpacked.get(0).getId()).contains(PARTY));
    }

    @Test void aFileTakenOutAndImportedAgainIsANewFileWithoutTheMark() throws Exception {
        Path outside = Files.createDirectories(temp.resolve("out" + matters)).resolve("导出的协议.txt");
        Files.copy(root.resolve(NAME), outside);
        long again = api(HttpMethod.POST, path("/import-local"), Map.of("sourcePath", outside.toString())).path("data").path("id").asLong();
        assertTrue(read(again).contains(PARTY), "the lawyer has to set it again");
        assertFalse(read(original).contains(PARTY));
    }

    @Test void theRecycleBinKeepsTheMarkButDeletingForGoodRemovesIt() throws Exception {
        api(HttpMethod.DELETE, path("/" + original), Map.of());
        api(HttpMethod.POST, path("/" + original + "/restore"), Map.of());
        assertFalse(read(original).contains(PARTY));

        api(HttpMethod.DELETE, path("/" + original), Map.of());
        api(HttpMethod.DELETE, path("/" + original + "/permanent"), Map.of());
        assertTrue(files.findById(original).isEmpty());
        Path back = Files.createDirectories(temp.resolve("back" + matters)).resolve(NAME);
        Files.writeString(back, CONTENT);
        long again = api(HttpMethod.POST, path("/import-local"), Map.of("sourcePath", back.toString())).path("data").path("id").asLong();
        assertTrue(read(again).contains(PARTY));
    }

    @Test void goingBackToAVersionFromBeforeTheMarkBringsTheFileBackMarked() throws Exception {
        api(HttpMethod.PUT, path("/" + original + "/ai-access"), Map.of("aiBlocked", false));
        files.updateAiBlock(original, null, null, null, null, false); // as before anybody set it
        api(HttpMethod.POST, "/api/projects/" + project + "/version/enable", Map.of());
        sessions.commitNow(project, projects.findById(project).orElseThrow().getUserId(), "律师", "原稿");
        String before = repos.resolveRef(project, "HEAD");
        api(HttpMethod.PUT, path("/" + original + "/rename"), Map.of("name", "后来的名字.txt"));
        api(HttpMethod.PUT, path("/" + original + "/ai-access"), Map.of("aiBlocked", true));
        api(HttpMethod.DELETE, path("/" + original), Map.of());
        api(HttpMethod.DELETE, path("/" + original + "/permanent"), Map.of());
        assertTrue(files.findById(original).isEmpty());

        JsonNode revertRes = api(HttpMethod.POST, "/api/projects/" + project + "/version/revert", Map.of("ref", before));
        assertEquals(1, revertRes.path("data").path("aiBlockedCount").asInt());
        long back = only(NAME).getId();
        assertNotEquals(original, back);
        assertEquals(CONTENT, Files.readString(root.resolve(NAME)));
        assertFalse(read(back).contains(PARTY));
        assertTrue(files.findById(back).orElseThrow().getAiBlocked(), "stored, so the file list shows it");

        api(HttpMethod.PUT, path("/" + back + "/ai-access"), Map.of("aiBlocked", false));
        assertTrue(read(back).contains(PARTY), "the lawyer can still take it off");
        JsonNode revertAfterAllow = api(HttpMethod.POST, "/api/projects/" + project + "/version/revert", Map.of("ref", before));
        assertEquals(0, revertAfterAllow.path("data").path("aiBlockedCount").asInt());
        assertTrue(read(only(NAME).getId()).contains(PARTY), "and going back once more does not undo that");
    }

    /** Another computer that cloned the repo has no local RememberedAiMark rows, so the mark comes from version history. */
    @Test void goingBackOnAnotherComputerWithoutLocalRememberedMarksKeepsTheMark() throws Exception {
        api(HttpMethod.PUT, path("/" + original + "/ai-access"), Map.of("aiBlocked", false));
        files.updateAiBlock(original, null, null, null, null, false);
        api(HttpMethod.POST, "/api/projects/" + project + "/version/enable", Map.of());
        Long userId = projects.findById(project).orElseThrow().getUserId();
        sessions.commitNow(project, userId, "律师", "原稿");
        String before = repos.resolveRef(project, "HEAD");

        api(HttpMethod.PUT, path("/" + original + "/ai-access"), Map.of("aiBlocked", true));
        sessions.commitNow(project, userId, "律师", "设为不给AI看");
        api(HttpMethod.DELETE, path("/" + original), Map.of());
        api(HttpMethod.DELETE, path("/" + original + "/permanent"), Map.of());
        sessions.commitNow(project, userId, "律师", "彻底删除");
        // Simulate another computer: wipe all local RememberedAiMark rows
        rememberedMarks.deleteAll();
        rememberedMarks.flush();

        JsonNode revertRes = api(HttpMethod.POST, "/api/projects/" + project + "/version/revert", Map.of("ref", before));
        assertEquals(1, revertRes.path("data").path("aiBlockedCount").asInt());
        long back = only(NAME).getId();
        assertFalse(read(back).contains(PARTY), "history between ref and HEAD still carried the mark");
        assertTrue(files.findById(back).orElseThrow().getAiBlocked());
    }

    /** The team vault holds a second copy once a file was saved there; the note carries the uid of the file it came from. */
    @Test void aCopySavedInTheTeamVaultIsKeptFromTheAiToo() throws Exception {
        allow(original);
        String note = saveToVault("知识库副本" + matters);
        assertVaultReads(note, true);

        block(original);
        assertVaultReads(note, false);
        assertEquals(List.of(note), copies("same"));
        assertEquals(List.of(), copies("maybe"));
        assertTrue(vault.read(note).content().contains(PARTY), "the lawyer still reads it");

        allow(original);
        assertVaultReads(note, true);
        block(original);
        api(HttpMethod.DELETE, path("/" + original), Map.of());
        assertVaultReads(note, false);
        api(HttpMethod.DELETE, path("/" + original + "/permanent"), Map.of());
        assertVaultReads(note, false);
    }

    /** Notes saved before the uid was written: the ids they carry only mean something on the computer that saved them. */
    @Test void anOlderCopyIsRecognisedByItsIdsAndOtherwiseOnlyPointedOut() throws Exception {
        allow(original);
        String saved = saveToVault("旧副本" + matters);
        String old = vault.read(saved).content().replaceAll("(?m)^awd-source-uid:.*\n", "");
        vault.delete(saved);
        String mine = vault.create("旧/本机存的" + matters + ".md", old, false).path();
        String theirs = vault.create("旧/同事存的" + matters + ".md", old.replace("awd-review:", "awd-saved-by: someone-else\nawd-review:")
                .replaceAll("(?m)^awd-source:.*\n", ""), false).path();
        String sameName = vault.create("旧/" + matters + "/" + NAME.replace(".txt", ".md"), "甲方：" + PARTY, false).path();
        String unrelated = vault.create("旧/无关" + matters + ".md", "云杉木材介绍，" + PARTY, false).path();
        block(original);
        assertVaultReads(mine, false);
        for (String readable : List.of(theirs, sameName, unrelated)) assertVaultReads(readable, true);
        assertEquals(List.of(mine), copies("same"));
        assertEquals(java.util.Set.of(theirs, sameName), java.util.Set.copyOf(copies("maybe")));
    }

    @Test void aMarkdownFileCopiedIntoTheVaultAsItIsIsRecognisedByItsContent() throws Exception {
        Path outside = Files.createDirectories(temp.resolve("md" + matters)).resolve("办案笔记.md");
        Files.writeString(outside, "# 办案笔记 " + matters + "\n" + CONTENT);
        long file = api(HttpMethod.POST, path("/import-local"), Map.of("sourcePath", outside.toString())).path("data").path("id").asLong();
        String note = vault.create("随手/另起的名字" + matters + ".md", Files.readString(outside), false).path();
        assertVaultReads(note, true);
        block(file);
        assertVaultReads(note, false);
        vault.write(note, "# 重写过\n甲方：" + PARTY, vault.read(note).revision());
        assertVaultReads(note, true);
    }

    /** The first-time setup of the vault reads any folder of the disk, and that may be the folder of a project. */
    @Test void aFolderPickedFromTheDiskIsCheckedAgainstTheFilesOfEveryProject() throws Exception {
        stopFollowingTheFolder(); // otherwise the file below may be listed before it is looked up (dev-board#3128)
        Path plain = Files.writeString(root.resolve("普通材料.txt"), "普通材料");
        assertTrue(vaultMarks.onDisk().test(root.resolve(NAME)));
        assertFalse(vaultMarks.onDisk().test(plain));
        assertEquals(original, vaultMarks.fileAt(root.resolve(NAME)).getId());
        assertNotNull(files.findById(original).orElseThrow().getUid(), "so that the note can carry it");
        assertNull(vaultMarks.fileAt(plain), "not in the list of the project yet");

        api(HttpMethod.DELETE, path("/" + original), Map.of());
        assertTrue(vaultMarks.onDisk().test(root.resolve(NAME)), "still on disk while in the recycle bin");
        Path outside = Files.writeString(Files.createDirectories(temp.resolve("loose" + matters)).resolve("单独打开.txt"), CONTENT);
        ProjectFile loose = new ProjectFile();
        loose.setProjectId(project);
        loose.setUserId(projects.findById(project).orElseThrow().getUserId());
        loose.setName("单独打开.txt");
        loose.setExternalPath(outside.toString());
        loose.setFilePath("projects/" + project + "/loose/x/单独打开.txt");
        loose.setIsFolder(false);
        loose.setIsDeleted(false);
        loose.setSortOrder(0);
        loose.setAiBlocked(true);
        loose.setCreatedAt(java.time.LocalDateTime.now());
        loose.setUpdatedAt(java.time.LocalDateTime.now());
        loose = files.saveAndFlush(loose);
        assertTrue(vaultMarks.onDisk().test(outside));
        assertEquals(loose.getId(), vaultMarks.fileAt(outside).getId());
        loose.setIsDeleted(true);
        files.saveAndFlush(loose);
        assertTrue(vaultMarks.onDisk().test(outside), "off the list, still on the disk");
        api(HttpMethod.POST, path("/" + original + "/restore"), Map.of());
        allow(original);
        files.updateAiBlock(loose.getId(), false, null, null, null, false);
        assertFalse(vaultMarks.onDisk().test(outside));
        assertFalse(vaultMarks.onDisk().test(root.resolve(NAME)));
    }

    /** dev-board#484: nothing is marked on the export itself; everything that asks for blocked files must find it all the same. */
    @Test void aTranscriptWhoseRecordingIsKeptFromTheAiIsBlockedEverywhereAndStaysSoWhenTheRecordingIsDeleted() throws Exception {
        ProjectFileAccessService previous = ProjectFileAccessService.decideSources(access);
        try {
            Path text = Files.writeString(root.resolve("转写稿.txt"), "转写正文");
            long export = api(HttpMethod.POST, path("/import-local"), Map.of("sourcePath", Files.writeString(Files.createDirectories(
                    temp.resolve("t" + matters)).resolve("导出稿.txt"), "转写正文").toString())).path("data").path("id").asLong();
            assertTrue(read(export).contains("转写正文"));
            files.updateTranscriptSources(export, null, String.valueOf(original));
            assertNull(files.findById(export).orElseThrow().getAiBlocked());
            assertFalse(read(export).contains("转写正文"));
            assertTrue(access.aiBlockedFiles(project).stream().anyMatch(f -> f.getId() == export));
            assertTrue(vaultMarks.onDisk().test(root.resolve("导出稿.txt"))); assertFalse(vaultMarks.onDisk().test(text));
            String uid = files.findById(export).orElseThrow().getUid();
            assertNotNull(uid); assertTrue(vaultMarks.current().uids().contains(uid));
            allow(original); assertTrue(read(export).contains("转写正文"));
            long zip = api(HttpMethod.POST, path("/batch/zip"), Map.of("fileIds", List.of(export))).path("data").path("id").asLong();
            assertEquals(String.valueOf(original), files.findById(zip).orElseThrow().getTranscriptRecordings());
            files.updateAiBlock(original, true, java.time.LocalDateTime.now(), null, null, false);
            assertFalse(ProjectFileAccessService.canAiRead(files.findById(zip).orElseThrow()));
            api(HttpMethod.DELETE, path("/" + original), Map.of());
            api(HttpMethod.DELETE, path("/" + original + "/permanent"), Map.of());
            assertTrue(files.findById(original).isEmpty());
            assertFalse(read(export).contains("转写正文"));
            assertFalse(ProjectFileAccessService.canAiRead(files.findById(zip).orElseThrow()));
            allow(export); assertTrue(read(export).contains("转写正文"));
        } finally { ProjectFileAccessService.decideSources(previous); }
    }

    /** Version history hides both the current name and earlier names of a marked file in returned commit titles. */
    @Test void versionHistoryHidesOldFileNameInEarlierCommitTitles() throws Exception {
        api(HttpMethod.POST, "/api/projects/" + project + "/version/enable", Map.of());
        Long userId = projects.findById(project).orElseThrow().getUserId();
        Files.writeString(root.resolve(NAME), CONTENT + "第二条 补充。\n");
        sessions.commitNow(project, userId, "律师", "修改了 " + NAME);
        api(HttpMethod.PUT, path("/" + original + "/rename"), Map.of("name", "新名字.txt"));
        sessions.commitNow(project, userId, "律师", "改名为 新名字.txt");

        ToolContext context = new ToolContext(project, "ver-title-" + project, userId, null, List.of(), null, "run", null, null, null, null, null, "看版本历史", null);
        String out = registry.execute("version_history", "{\"limit\":20,\"includeAuto\":true}", context).output();
        assertFalse(out.contains(NAME), "earlier name in commit title must be hidden: " + out);
        assertFalse(out.contains("新名字.txt"), "current name in commit title must be hidden: " + out);
        assertTrue(out.contains(ProjectFileAccessService.aiBlockedName()), out);
    }

    /** Redacting a file under a matter/folder whose name carries a replaced party name points both out without persisting terms. */
    @Test void redactionPointsOutMatterAndFolderNamesThatCarryAReplacedTerm() throws Exception {
        Path matterDir = Files.createDirectories(temp.resolve("exposed" + ++matters));
        Path subDir = Files.createDirectories(matterDir.resolve(PARTY + "材料"));
        Files.writeString(subDir.resolve("协议.txt"), CONTENT);
        long pid = api(HttpMethod.POST, "/api/projects/open-local",
                Map.of("localRoot", matterDir.toString(), "name", PARTY + "诉云杉案")).path("data").path("projectId").asLong();
        long fileId = files.findByProjectId(pid).stream()
                .filter(f -> "协议.txt".equals(f.getName())).findFirst().orElseThrow().getId();
        var res = mvc.perform(request(HttpMethod.POST, "/api/sensitive/desensitize")
                .header("X-AWD-Local-Token", "synthetic-test-launch")
                .contentType(APPLICATION_JSON)
                .content(om.writeValueAsString(Map.of("fileId", fileId, "strategies", List.of("COMPANY"), "mode", "MASK"))))
                .andReturn().getResponse();
        assertEquals(200, res.getStatus());
        JsonNode body = om.readTree(res.getContentAsByteArray());
        List<String> exposed = new java.util.ArrayList<>();
        body.path("exposedNames").forEach(n -> exposed.add(n.asText()));
        assertTrue(exposed.contains(PARTY + "诉云杉案"), "matter name with replaced term must be pointed out: " + body);
        assertTrue(exposed.contains(PARTY + "材料"), "folder name with replaced term must be pointed out: " + body);
    }

    private void allow(long id) throws Exception { api(HttpMethod.PUT, path("/" + id + "/ai-access"), Map.of("aiBlocked", false)); }
    private void block(long id) throws Exception { api(HttpMethod.PUT, path("/" + id + "/ai-access"), Map.of("aiBlocked", true)); }

    private String saveToVault(String name) throws Exception {
        return api(HttpMethod.POST, "/api/vault/import-file", Map.of("fileId", String.valueOf(original), "folder", "存入", "name", name))
                .path("data").path("path").asText();
    }

    private List<String> copies(String kind) throws Exception {
        List<String> paths = new java.util.ArrayList<>();
        api(HttpMethod.GET, "/api/vault/copies?fileId=" + original, Map.of()).path("data").path(kind).forEach(n -> paths.add(n.path("path").asText()));
        return paths;
    }

    /** Every way the AI gets at a note: the two tools, what goes along with each question, and the client assistant. */
    private void assertVaultReads(String note, boolean readable) throws Exception {
        long user = projects.findById(project).orElseThrow().getUserId();
        ToolContext context = new ToolContext(project, "life" + project, user, null, List.of(), null, "run", null, null, null, null, null, "请看付款", null);
        String folder = note.substring(0, note.indexOf('/'));
        var agent = com.checkba.service.clientagent.ClientAgentDefinition.from(Map.of("folders", List.of(folder)));
        assertEquals(readable, registry.execute("vault_read", om.writeValueAsString(Map.of("path", note)), context).output().contains(PARTY), "vault_read");
        assertEquals(readable, knowledge.search(PARTY, 20).stream().anyMatch(e -> e.path().equals(note)), "vault_search");
        assertEquals(readable, knowledge.contextBlock("请看青禾示例有限公司的付款", false).contains(note), "each question");
        assertEquals(readable, clientAgents.snapshot(agent).docs().stream().anyMatch(d -> d.path().equals(note)), "client assistant");
    }

    private ProjectFile only(String name) {
        var found = files.findByProjectId(project).stream().filter(f -> f.getName().equals(name)).toList();
        assertEquals(1, found.size());
        return found.get(0);
    }

    private String path(String rest) { return "/api/projects/" + project + "/files" + rest; }

    private String read(long id) {
        long user = projects.findById(project).orElseThrow().getUserId();
        return registry.execute("extract_file_text", "{\"fileId\":\"" + id + "\"}", new ToolContext(project, "life" + project, user, null,
                List.of(), null, "run", null, null, null, null, null, "请看付款", null)).output();
    }

    /** Ends the folder watch, then waits for a comparison already running: they all run on this one thread. */
    private void stopFollowingTheFolder() throws Exception {
        watch.stopWatch(project);
        ((java.util.concurrent.ExecutorService) org.springframework.test.util.ReflectionTestUtils.getField(watch, "executor"))
                .submit(() -> { }).get();
    }

    private JsonNode api(HttpMethod method, String path, Object body) throws Exception {
        var res = mvc.perform(request(method, path).header("X-AWD-Local-Token", "synthetic-test-launch")
                .contentType(APPLICATION_JSON).content(om.writeValueAsString(body))).andReturn().getResponse();
        JsonNode json = om.readTree(res.getContentAsByteArray());
        assertEquals(200, res.getStatus(), path);
        assertEquals(0, json.path("code").asInt(0), () -> path + " " + json);
        return json;
    }
}
