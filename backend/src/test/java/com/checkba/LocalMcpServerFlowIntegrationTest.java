// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.service.ai.tools.WebTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 本机 MCP 服务器的整条 HTTP 链路（dev-board#1942）：开启 → initialize → tools/list →
 * read_file 取 version → propose_revision（坏 edit 逐条报错、不落库；好 edit 落成待审）→
 * 桌面端 /api/revisions/pending 看得见、署名为客户端名 → 接受交出原样 edits。
 * 修订痕迹（w:ins/w:del）由编辑器落入，见 frontend/tests/lowa-e2e/mcp-pending-revision.mjs。
 */
@SpringBootTest(properties = {
        "AWD_BACKEND_ACCESS_TOKEN=synthetic-test-launch",
        "spring.datasource.url=jdbc:h2:mem:mcp-flow;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class LocalMcpServerFlowIntegrationTest {
    @TempDir
    static Path temp;

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> temp.resolve("data").toAbsolutePath().toString());
    }

    private static String previousHome;

    @BeforeAll
    static void isolateHome() {
        previousHome = System.getProperty("user.home");
        System.setProperty("user.home", temp.resolve("home").toAbsolutePath().toString());
    }

    @AfterAll
    static void restoreHome() {
        if (previousHome != null) System.setProperty("user.home", previousHome);
    }

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper om;

    @MockBean private WebTools webTools;

    private String token;
    private int nextId = 1;

    private JsonNode api(String method, String path) throws Exception {
        var builder = method.equals("POST") ? post(path).contentType(APPLICATION_JSON) : get(path);
        var res = mvc.perform(builder.header("X-AWD-Local-Token", "synthetic-test-launch")).andExpect(status().isOk()).andReturn();
        return om.readTree(res.getResponse().getContentAsByteArray());
    }

    private JsonNode rpc(String method, Map<String, Object> params) throws Exception {
        String body = om.writeValueAsString(Map.of("jsonrpc", "2.0", "id", nextId++, "method", method, "params", params));
        var res = mvc.perform(post("/mcp").header("Authorization", "Bearer " + token)
                        .header("User-Agent", "claude-code/2.0.14 (cli)")
                        .contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn();
        JsonNode node = om.readTree(res.getResponse().getContentAsByteArray());
        assertFalse(node.has("error"), node.toString());
        return node.path("result");
    }

    private JsonNode call(String tool, Map<String, Object> args) throws Exception {
        return rpc("tools/call", Map.of("name", tool, "arguments", args));
    }

    private JsonNode payload(JsonNode callResult) throws Exception {
        assertFalse(callResult.path("isError").asBoolean(), callResult.toString());
        return om.readTree(callResult.path("content").get(0).path("text").asText());
    }

    private static void writeDocx(Path file) throws Exception {
        try (XWPFDocument doc = new XWPFDocument(); OutputStream out = Files.newOutputStream(file)) {
            doc.createParagraph().createRun().setText("第一条 甲方应于收到发票后七日内付款。");
            doc.createParagraph().createRun().setText("第二条 甲方应于交货后验收。");
            doc.createParagraph().createRun().setText("第三条 本协议自双方签字之日起生效。");
            doc.write(out);
        }
    }

    @Test
    void mcpClientProposesARevisionThatTheDesktopCanReviewAndAccept() throws Exception {
        Path root = temp.resolve("matter").toAbsolutePath();
        Files.createDirectories(root);
        writeDocx(root.resolve("供货协议.docx"));
        var res = mvc.perform(post("/api/projects/open-local").header("X-AWD-Local-Token", "synthetic-test-launch").contentType(APPLICATION_JSON)
                        .content(om.writeValueAsString(Map.of("localRoot", root.toString(), "name", "MCP synthetic matter"))))
                .andExpect(status().isOk()).andReturn();
        long projectId = om.readTree(res.getResponse().getContentAsByteArray()).path("data").path("projectId").asLong();
        assertTrue(projectId > 0);

        // Off by default: the endpoint does not exist until the user enables it.
        mvc.perform(post("/mcp").header("X-AWD-Local-Token", "synthetic-test-launch").contentType(APPLICATION_JSON).content("{}")).andExpect(status().isNotFound());
        JsonNode enabled = api("POST", "/api/mcp-server/enable");
        token = enabled.path("token").asText();
        assertTrue(token.startsWith("awdm_"), enabled.toString());

        String ping = "{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"ping\"}";
        mvc.perform(post("/mcp").contentType(APPLICATION_JSON).content(ping)).andExpect(status().isForbidden());
        mvc.perform(post("/mcp").header("Authorization", "Bearer awdm_wrong").contentType(APPLICATION_JSON).content(ping))
                .andExpect(status().isForbidden());
        mvc.perform(post("/mcp").header("Authorization", "Bearer " + token).header("Origin", "http://evil.example")
                .contentType(APPLICATION_JSON).content(ping)).andExpect(status().isForbidden());

        JsonNode init = rpc("initialize", Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of(),
                "clientInfo", Map.of("name", "claude-code", "version", "2.0.14")));
        assertEquals("2025-06-18", init.path("protocolVersion").asText());
        JsonNode listed = rpc("tools/list", Map.of());
        JsonNode propose = null;
        for (JsonNode t : listed.path("tools")) if (t.path("name").asText().equals("propose_revision")) propose = t;
        assertNotNull(propose, listed.toString());
        assertFalse(propose.path("annotations").path("readOnlyHint").asBoolean());

        JsonNode files = payload(call("list_project_files", Map.of("projectId", projectId)));
        JsonNode docx = null;
        for (JsonNode f : files.path("files")) if (f.path("name").asText().endsWith(".docx")) docx = f;
        assertNotNull(docx, files.toString());
        long fileId = docx.path("fileId").asLong();
        JsonNode read = payload(call("read_file", Map.of("fileId", fileId)));
        assertTrue(read.path("text").asText().contains("七日内付款"), read.toString());
        String version = read.path("version").asText();

        // Stale base: refused, nothing queued.
        JsonNode stale = call("propose_revision", Map.of("fileId", fileId, "baseVersion", "0-0",
                "edits", List.of(Map.of("find", "七日内", "replace", "十五日内"))));
        assertTrue(stale.path("isError").asBoolean(), stale.toString());

        // Ambiguous and missing finds: one clear line per bad edit, nothing queued.
        JsonNode bad = call("propose_revision", Map.of("fileId", fileId, "baseVersion", version, "edits", List.of(
                Map.of("find", "七日内", "replace", "十五日内"),
                Map.of("find", "甲方", "replace", "买方"),
                Map.of("find", "丙方", "replace", "卖方"))));
        assertTrue(bad.path("isError").asBoolean(), bad.toString());
        String badText = bad.path("content").get(0).path("text").asText();
        assertFalse(badText.contains("edits[0]"), badText);
        assertTrue(badText.contains("edits[1]") && badText.contains("edits[2]"), badText);
        assertEquals(0, api("GET", "/api/revisions/pending?fileId=" + fileId).path("data").path("revisions").size());

        // Another project's id or a non-integer never reaches the file system.
        assertTrue(call("propose_revision", Map.of("fileId", 999999, "baseVersion", version,
                "edits", List.of(Map.of("find", "a", "replace", "b")))).path("isError").asBoolean());
        assertTrue(call("read_file", Map.of("fileId", "../../etc/passwd")).path("isError").asBoolean());

        JsonNode queued = payload(call("propose_revision", Map.of("fileId", fileId, "baseVersion", version, "edits", List.of(
                Map.of("find", "七日内", "replace", "十五日内", "reason", "账期与框架协议一致"),
                Map.of("find", "第二条 甲方", "replace", "第二条 买方")))));
        assertEquals("PENDING", queued.path("status").asText(), queued.toString());

        JsonNode pending = api("GET", "/api/revisions/pending?projectId=" + projectId).path("data").path("revisions");
        assertEquals(1, pending.size(), pending.toString());
        assertEquals("mcp:claude-code", pending.get(0).path("source").asText());
        assertEquals(2, pending.get(0).path("edits").size());

        JsonNode accepted = api("POST", "/api/revisions/pending/" + pending.get(0).path("id").asLong() + "/accept");
        assertEquals(0, accepted.path("code").asInt(), accepted.toString());
        assertEquals("十五日内", accepted.path("data").path("edits").get(0).path("replace").asText());
        assertEquals(0, accepted.path("data").path("appliedCount").asInt());
    }
}
