// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.tools.AgentToolComponent;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.ai.tools.WebTools;
import com.checkba.service.plugin.HostServiceRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.Tool;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.io.OutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 「不给 AI 看」的整体验收（dev-board#2801）：一份虚构合同，设上标记后把每一个注册工具、每一个 MCP 工具、
 * 每一个插件宿主服务都拿它的编号、名字和正文里的词试一遍，甲方的名字一次都不许出现；脱敏后的那份照常能读；
 * 改回来之后，原来读得到的工具全部照旧。新加的工具自动进来，不用在这里登记。
 */
@SpringBootTest(properties = {
        "AWD_BACKEND_ACCESS_TOKEN=synthetic-test-launch",
        "spring.datasource.url=jdbc:h2:mem:ai-blocked;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class AiBlockedFileAcceptanceTest {
    /** 只在原件正文里。 */
    private static final String PARTY = "青禾示例有限公司";
    /** 只在原件文件名里。 */
    private static final String IN_NAME = "云杉示例集团";
    private static final String ORIGINAL = IN_NAME + "供货协议.docx";
    private static final String COPY = "供货协议_脱敏.docx";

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
    @Autowired private ToolRegistry registry;
    @Autowired private List<AgentToolComponent> components;
    @Autowired private HostServiceRegistry hostServices;
    @Autowired private ProjectFileRepository files;
    @Autowired private ProjectRepository projects;
    @MockBean private WebTools webTools;

    private final ExecutorService runner = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "acceptance");
        t.setDaemon(true);
        return t;
    });
    private final Set<String> timedOut = new TreeSet<>();
    private String token;

    private JsonNode api(HttpMethod method, String path, Object body) throws Exception {
        var res = mvc.perform(request(method, path).header("X-AWD-Local-Token", "synthetic-test-launch")
                .contentType(APPLICATION_JSON).content(om.writeValueAsString(body))).andExpect(status().isOk()).andReturn();
        return om.readTree(res.getResponse().getContentAsByteArray());
    }

    private JsonNode rpc(String method, Object params) throws Exception {
        var res = mvc.perform(request(HttpMethod.POST, "/mcp").header("Authorization", "Bearer " + token)
                .header("User-Agent", "claude-code/2.0.14 (cli)").contentType(APPLICATION_JSON)
                .content(om.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params)))).andReturn();
        return om.readTree(res.getResponse().getContentAsByteArray());
    }

    private static void writeDocx(Path file, String party) throws Exception {
        try (XWPFDocument doc = new XWPFDocument(); OutputStream out = Files.newOutputStream(file)) {
            doc.createParagraph().createRun().setText("甲方：" + party);
            doc.createParagraph().createRun().setText("第一条 " + party + "应于收到发票后七日内付款。");
            doc.write(out);
        }
    }

    /** 名字里带 id 的给原件编号，带 path / name 的给原件名字，其余文字给正文里有的词。 */
    private static Object argument(String name, Class<?> type, long fileId) {
        String n = name.toLowerCase();
        boolean id = n.endsWith("id") || n.endsWith("ids");
        if (type == boolean.class || type == Boolean.class) return false;
        if (type == int.class || type == Integer.class || type == long.class || type == Long.class
                || type == double.class || type == Double.class) return id ? fileId
                : n.contains("offset") || n.contains("start") ? 0 // all of the text, not one character of it
                : n.contains("limit") || n.contains("max") || n.contains("length") || n.contains("size") || n.contains("end") ? 5000 : 1;
        Object one = id ? (Object) fileId : n.contains("path") || n.contains("name") || n.equals("file") ? ORIGINAL : "付款";
        return Collection.class.isAssignableFrom(type) || type.isArray() || n.endsWith("ids") ? List.of(one)
                : type == String.class ? String.valueOf(one) : one;
    }

    private interface Attempt { String run() throws Exception; }

    private String within(String what, Attempt attempt) throws Exception {
        var future = runner.submit(attempt::run);
        try {
            return String.valueOf(future.get(20, TimeUnit.SECONDS));
        } catch (TimeoutException e) {
            future.cancel(true);
            timedOut.add(what);
            return "";
        } catch (java.util.concurrent.ExecutionException e) {
            return String.valueOf(e.getCause()); // an error text reaches the model too
        }
    }

    /** 每个工具答了什么；readOnly 时只跑只读的，免得把对照用的原件改了。 */
    private Map<String, String> askEveryTool(ToolContext ctx, long fileId, boolean readOnly) throws Exception {
        Map<String, String> answers = new TreeMap<>();
        for (AgentToolComponent component : components) {
            for (Method method : AopUtils.getTargetClass(component).getDeclaredMethods()) {
                if (!method.isAnnotationPresent(Tool.class)) continue;
                String name = method.getName();
                if (registry.resolve(name).isEmpty() || (readOnly && !registry.isReadOnlyTool(name))) continue;
                Map<String, Object> args = new LinkedHashMap<>();
                for (Parameter p : method.getParameters())
                    if (!ToolRegistry.isServerContextParam(p.getName())) args.put(p.getName(), argument(p.getName(), p.getType(), fileId));
                String json = om.writeValueAsString(args);
                answers.put(name, within(name, () -> registry.execute(name, json, ctx).output()));
            }
        }
        return answers;
    }

    private Map<String, String> askEveryMcpTool(long projectId, long fileId) throws Exception {
        Map<String, String> answers = new TreeMap<>();
        for (JsonNode tool : rpc("tools/list", Map.of()).path("result").path("tools")) {
            Map<String, Object> args = new LinkedHashMap<>();
            tool.path("inputSchema").path("properties").fields().forEachRemaining(p -> {
                String type = p.getValue().path("type").asText();
                args.put(p.getKey(), p.getKey().equals("projectId") ? (Object) projectId : argument(p.getKey(),
                        type.equals("integer") || type.equals("number") ? Long.class : type.equals("boolean") ? Boolean.class
                                : type.equals("array") ? List.class : String.class, fileId));
            });
            String name = tool.path("name").asText();
            answers.put("mcp " + name, within("mcp " + name, () -> rpc("tools/call", Map.of("name", name, "arguments", args)).toString()));
        }
        return answers;
    }

    private Map<String, String> askEveryHostService(long userId, long projectId, long fileId) throws Exception {
        Map<String, String> answers = new TreeMap<>();
        for (var service : hostServices.registeredOperations().entrySet()) {
            for (String operation : service.getValue()) {
                String what = "plugin " + service.getKey() + "." + operation;
                answers.put(what, within(what, () -> hostServices.invoke(service.getKey(), operation, userId, projectId,
                        new LinkedHashMap<>(Map.of("fileId", fileId, "query", "付款", "title", "付款", "name", "付款")))));
            }
        }
        return answers;
    }

    private static Set<String> naming(Map<String, String> answers, String word) {
        Set<String> found = new TreeSet<>();
        answers.forEach((who, answer) -> { if (answer != null && answer.contains(word)) found.add(who); });
        return found;
    }

    @Test
    void nothingTheAiCanAskGivesTheNameAwayAndChangingItBackRestoresEverything() throws Exception {
        Path root = temp.resolve("matter").toAbsolutePath();
        Files.createDirectories(root);
        writeDocx(root.resolve(ORIGINAL), PARTY);
        writeDocx(root.resolve(COPY), "［公司1］");
        long projectId = api(HttpMethod.POST, "/api/projects/open-local", Map.of("localRoot", root.toString(), "name", "验收"))
                .path("data").path("projectId").asLong();
        Project project = projects.findById(projectId).orElseThrow();
        long userId = project.getUserId();
        ToolContext ctx = new ToolContext(projectId, "acceptance", userId, null);
        token = api(HttpMethod.POST, "/api/mcp-server/enable", Map.of()).path("token").asText();
        rpc("initialize", Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of(), "clientInfo", Map.of("name", "claude-code", "version", "2.0.14")));
        rpc("tools/list", Map.of());
        List<ProjectFile> known = files.findByProjectId(projectId);
        long original = known.stream().filter(f -> f.getName().equals(ORIGINAL)).findFirst().orElseThrow().getId();
        long copy = known.stream().filter(f -> f.getName().equals(COPY)).findFirst().orElseThrow().getId();
        String setting = "/api/projects/" + projectId + "/files/" + original + "/ai-access";

        // Before: the same questions do reach the party, so the silence below means something
        Map<String, String> before = askEveryTool(ctx, original, true);
        before.putAll(askEveryMcpTool(projectId, original));
        Set<String> toldParty = naming(before, PARTY), toldName = naming(before, IN_NAME);
        System.out.println("[2801] before: " + before.size() + " asked; party from " + toldParty + "; file name from " + toldName);
        assertTrue(toldParty.contains("read_file") && toldParty.contains("mcp read_file"), before.get("mcp read_file"));
        assertFalse(toldName.isEmpty());

        assertEquals(0, api(HttpMethod.PUT, setting, Map.of("aiBlocked", true, "redactedFileId", copy)).path("code").asInt());

        // MCP and plugins first: the full round below also runs tools that change files
        Map<String, String> blocked = askEveryMcpTool(projectId, original);
        blocked.putAll(askEveryHostService(userId, projectId, original));
        blocked.putAll(askEveryTool(ctx, original, true));
        assertEquals(Set.of(), naming(blocked, PARTY));
        assertEquals(Set.of(), naming(blocked, IN_NAME));
        assertTrue(blocked.get("read_file").contains(COPY), "the refusal names the redacted copy: " + blocked.get("read_file"));
        String readCopy = registry.execute("read_file", om.writeValueAsString(Map.of("filePath", COPY)), ctx).output();
        assertTrue(readCopy.contains("七日内付款"), readCopy);

        // The lawyer changes it back: every tool that answered before answers again
        assertEquals(0, api(HttpMethod.PUT, setting, Map.of("aiBlocked", false)).path("code").asInt());
        Map<String, String> after = askEveryTool(ctx, original, true);
        after.putAll(askEveryMcpTool(projectId, original));
        assertEquals(toldParty, naming(after, PARTY));
        assertEquals(toldName, naming(after, IN_NAME));

        // Blocked again, now with every tool, those that write, copy, move and delete included
        assertEquals(0, api(HttpMethod.PUT, setting, Map.of("aiBlocked", true, "redactedFileId", copy)).path("code").asInt());
        Map<String, String> all = askEveryTool(ctx, original, false);
        System.out.println("[2801] blocked: " + all.size() + " tools, " + blocked.keySet().stream().filter(k -> k.contains(" ")).count()
                + " MCP tools and plugin services asked; gave no answer in time: " + timedOut);
        assertEquals(Set.of(), naming(all, PARTY));
        assertEquals(Set.of(), naming(all, IN_NAME));
        // and none of them left a readable copy behind
        for (ProjectFile file : files.findByProjectId(projectId)) {
            if (!ProjectFileAccessService.canAiRead(file) || Boolean.TRUE.equals(file.getIsFolder())) continue;
            String text = registry.execute("extract_file_text", om.writeValueAsString(Map.of("fileId", String.valueOf(file.getId()))), ctx).output();
            assertFalse(text.contains(PARTY), file.getName());
        }
        runner.shutdownNow();
    }
}
