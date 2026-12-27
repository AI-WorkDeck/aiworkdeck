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
    @Autowired com.checkba.version.WorkSessionService sessions;
    @Autowired com.checkba.version.ProjectRepoService repos;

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

        api(HttpMethod.POST, "/api/projects/" + project + "/version/revert", Map.of("ref", before));
        long back = only(NAME).getId();
        assertNotEquals(original, back);
        assertEquals(CONTENT, Files.readString(root.resolve(NAME)));
        assertFalse(read(back).contains(PARTY));
        assertTrue(files.findById(back).orElseThrow().getAiBlocked(), "stored, so the file list shows it");

        api(HttpMethod.PUT, path("/" + back + "/ai-access"), Map.of("aiBlocked", false));
        assertTrue(read(back).contains(PARTY), "the lawyer can still take it off");
        api(HttpMethod.POST, "/api/projects/" + project + "/version/revert", Map.of("ref", before));
        assertTrue(read(only(NAME).getId()).contains(PARTY), "and going back once more does not undo that");
    }

    /** A version title is stored text: only the name the file has now can be recognised in it. */
    @Test void anOldFileNameInATitleIsNotHidden() throws Exception {
        api(HttpMethod.PUT, path("/" + original + "/rename"), Map.of("name", "新名字.txt"));
        String shown = access.hideBlockedNames(project, "修改了 新名字.txt；修改了 " + NAME);
        assertFalse(shown.contains("新名字.txt"), shown);
        assertTrue(shown.contains(NAME), shown);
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

    private JsonNode api(HttpMethod method, String path, Object body) throws Exception {
        var res = mvc.perform(request(method, path).header("X-AWD-Local-Token", "synthetic-test-launch")
                .contentType(APPLICATION_JSON).content(om.writeValueAsString(body))).andReturn().getResponse();
        JsonNode json = om.readTree(res.getContentAsByteArray());
        assertEquals(200, res.getStatus(), path);
        assertEquals(0, json.path("code").asInt(0), () -> path + " " + json);
        return json;
    }
}
