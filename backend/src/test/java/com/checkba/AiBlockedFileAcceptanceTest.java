// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import cn.hutool.json.JSONObject;
import com.checkba.model.entity.ExtractionCell;
import com.checkba.model.entity.MeetingRecording;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.model.entity.ProjectAiMessageAttachment;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ExtractionCellRepository;
import com.checkba.repository.MeetingRecordingRepository;
import com.checkba.repository.ProjectAiMessageAttachmentRepository;
import com.checkba.repository.ProjectAiMessageRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.DocumentCheckpointService;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.LitigationVisualService;
import com.checkba.service.ai.OfficeBridgeService;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.tools.AgentToolComponent;
import com.checkba.service.ai.tools.PythonTools;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.ai.tools.WebTools;
import com.checkba.service.assistant.AssistantService;
import com.checkba.service.plugin.HostServiceRegistry;
import com.checkba.service.plugin.PluginDocService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpMethod;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * 「不给 AI 看」的整体验收（dev-board#2801）：每一个注册工具、MCP 工具、插件宿主服务，都按它自己的用法问三遍——
 * 没设标记、设了标记、改回来。用法写在 ai-blocked-tools.json，分三类：
 * checks = 必须亲眼看到它对那份原件问过 canAiRead，设标记前后答案不同；
 * lists  = 按记录批量过滤，看不到逐份判断，改为核对原件的内容设标记前有、设了没有、改回又有；
 * unrelated = 与项目文件无关，写明理由；若真去问了那份原件，说明归错了类，红。
 * 新加的工具没写进表里、参数不对、没料到的报错、超时，一律红。外部 Office 窗格的工具读的是用户自己打开的文件，单独计数。
 */
@SpringBootTest(properties = {
        "AWD_BACKEND_ACCESS_TOKEN=synthetic-test-launch",
        "spring.datasource.url=jdbc:h2:mem:ai-blocked;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
@DirtiesContext
class AiBlockedFileAcceptanceTest {
    /** Only in the originals' text (Latin in the PDF, whose standard fonts have no Chinese). */
    private static final String PARTY = "青禾示例有限公司";
    private static final String LATIN = "Qinghe Sample Ltd";
    /** Only in the originals' file names. */
    private static final String IN_NAME = "云杉示例集团";
    private static final String ORIGINAL = IN_NAME + "供货协议";
    private static final String COPY = "供货协议_脱敏.docx";
    private static final Pattern FAILED = Pattern.compile("^(Error|错误|✗|TIMEOUT|THROWN|Python Error|Tool not found|\\{\"error\")|\"success\":\\s*false|连接失败");

    @TempDir
    static Path temp;

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> temp.resolve("data").toAbsolutePath().toString());
        registry.add("ai.plugins.dir", () -> temp.resolve("plugins").toAbsolutePath().toString());
        registry.add("ai.skills.dir", () -> temp.resolve("skills").toAbsolutePath().toString());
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
    @Autowired private EditorBridgeService editor;
    @Autowired private OfficeBridgeService office;
    @Autowired private ClientCapabilityService clients;
    @Autowired private AssistantService assistants;
    @Autowired private DocumentCheckpointService checkpoints;
    @Autowired private MeetingRecordingRepository meetings;
    @Autowired private ProjectAiMessageRepository messages;
    @Autowired private ProjectAiMessageAttachmentRepository attachments;
    @Autowired private PluginDocService tables;
    @Autowired private ExtractionCellRepository cells;
    @Autowired private com.checkba.service.vault.VaultService vault;
    @Autowired private com.checkba.service.vault.VaultKnowledgeService vaultKnowledge;
    @Autowired private com.checkba.service.vault.VaultOnboardingService vaultOnboarding;
    @Autowired private com.checkba.version.WorkSessionService workSessions;
    @Autowired private com.checkba.version.ProjectRepoService repos;
    @MockitoBean private WebTools webTools;
    @MockitoSpyBean private SseEmitterService sse;
    @MockitoSpyBean private ChatModelFactory models;
    @MockitoSpyBean private LitigationVisualService drawing;
    @MockitoSpyBean private PythonTools python;

    private final ExecutorService runner = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "acceptance");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, Matter> byConversation = new ConcurrentHashMap<>();
    private String token;
    private int made;

    // ------------------------------------------------------------ a matter with every kind of file in it

    /** {@code originals}: file type → id; {@code values}: what the table's {placeholders} stand for. */
    private record Matter(long id, long user, Path root, Map<String, Long> originals, long copy, Map<String, String> values) {
        String conversation() { return "acceptance" + id; }
    }

    private JsonNode api(HttpMethod method, String path, Object body) throws Exception {
        var res = mvc.perform(request(method, path).header("X-AWD-Local-Token", "synthetic-test-launch")
                .contentType(APPLICATION_JSON).content(om.writeValueAsString(body))).andReturn();
        JsonNode answer = om.readTree(res.getResponse().getContentAsByteArray());
        assertEquals(0, answer.path("code").asInt(0), answer.toString());
        return answer;
    }

    private static byte[] pdf(String text) throws Exception {
        try (PDDocument doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
            for (int i = 0; i < 2; i++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (var c = new PDPageContentStream(doc, page)) {
                    c.beginText();
                    c.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    c.newLineAtOffset(50, 700);
                    c.showText(text);
                    c.endText();
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    private Matter matter() throws Exception {
        Path root = Files.createDirectories(temp.resolve("m" + ++made).toAbsolutePath());
        String party = "甲方：" + PARTY + " (" + LATIN + ")", clause = "第一条 " + PARTY + "应于收到发票后七日内付款。";
        try (var doc = new XWPFDocument(); var out = Files.newOutputStream(root.resolve(ORIGINAL + ".docx"))) {
            doc.createParagraph().createRun().setText(party);
            doc.createParagraph().createRun().setText(clause);
            doc.write(out);
        }
        try (var doc = new XWPFDocument(); var out = Files.newOutputStream(root.resolve(COPY))) {
            doc.createParagraph().createRun().setText("甲方：［公司1］");
            doc.createParagraph().createRun().setText("第一条 ［公司1］应于收到发票后七日内付款。");
            doc.write(out);
        }
        try (var book = new XSSFWorkbook(); var out = Files.newOutputStream(root.resolve(ORIGINAL + ".xlsx"))) {
            var sheet = book.createSheet("Sheet1");
            sheet.createRow(0).createCell(0).setCellValue("甲方");
            sheet.createRow(1).createCell(0).setCellValue(party);
            book.write(out);
        }
        try (var show = new XMLSlideShow(); var out = Files.newOutputStream(root.resolve(ORIGINAL + ".pptx"))) {
            show.createSlide().createTextBox().setText(party);
            show.write(out);
        }
        Files.write(root.resolve(ORIGINAL + ".pdf"), pdf("Party A: " + LATIN + " shall pay within seven days after receiving the invoice."));
        Files.writeString(root.resolve(ORIGINAL + ".txt"), party + "\n" + clause + "\n");
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(40, 40, BufferedImage.TYPE_INT_RGB), "png", png);
        Files.write(root.resolve(ORIGINAL + ".png"), png.toByteArray());
        try (var zip = new ZipOutputStream(Files.newOutputStream(root.resolve(ORIGINAL + ".zip")))) {
            zip.putNextEntry(new ZipEntry("裁判文书-2026-08-21.png"));
            zip.write(png.toByteArray());
            zip.closeEntry();
        }
        Files.write(root.resolve(ORIGINAL + ".mp3"), new byte[]{'I', 'D', '3', 4, 0, 0, 0, 0, 0, 0});

        String plugin = "acceptance-" + made;
        Path source = Files.createDirectories(root.resolve(plugin).resolve("web"));
        Files.writeString(source.resolveSibling("manifest.json"), om.writeValueAsString(Map.of("id", plugin, "name", "验收面板", "version", "0.1.0",
                "permissions", List.of("file_read"), "frontendEntry", "web/index.html", "tools", List.of(), "backendJars", List.of())));
        Files.writeString(source.resolve("index.html"), "<!doctype html><title>" + PARTY + "</title>");

        long id = api(HttpMethod.POST, "/api/projects/open-local", Map.of("localRoot", root.toString(), "name", "验收第" + made + "件"))
                .path("data").path("projectId").asLong();
        Map<String, Long> originals = new TreeMap<>();
        long copy = 0, folder = 0;
        for (ProjectFile f : files.findByProjectId(id)) {
            if (f.getName().equals(COPY)) copy = f.getId();
            else if (f.getName().equals(plugin)) folder = f.getId();
            else if (f.getName().equals("index.html")) originals.put("html", f.getId());
            else if (f.getName().startsWith(ORIGINAL + ".")) originals.put(f.getName().substring(ORIGINAL.length() + 1), f.getId());
        }
        assertEquals(Set.of("docx", "xlsx", "pptx", "pdf", "txt", "png", "zip", "mp3", "html"), originals.keySet());
        Matter m = new Matter(id, projects.findById(id).orElseThrow().getUserId(), root, originals, copy, new HashMap<>());
        byConversation.put(m.conversation(), m);
        originals.forEach((type, file) -> m.values.put(type, "" + file));
        m.values.put("project", "" + id);
        m.values.put("matter", "验收第" + made + "件");
        m.values.put("copy", "" + copy);
        m.values.put("folder", "" + folder);
        m.values.put("name", ORIGINAL);

        var recording = new MeetingRecording();
        recording.setProjectId(id);
        recording.setTitle(ORIGINAL); // what turning a file into a recording gives it
        recording.setStatus(MeetingRecording.STATUS_TRANSCRIBED);
        recording.setAudioFileId(originals.get("mp3"));
        recording.setCreatedBy(m.user);
        recording.setTranscriptJson(om.writeValueAsString(List.of(Map.of("speaker", "1", "start", 0, "end", 1000, "text", party))));
        m.values.put("meeting", "" + meetings.save(recording).getId());

        var message = new ProjectAiMessage();
        message.setProjectId(id);
        message.setUserId(m.user);
        message.setRole("USER");
        message.setContent("请看付款");
        message.setConversationId(m.conversation());
        message = messages.save(message);
        var attached = new ProjectAiMessageAttachment();
        attached.setMessageId(message.getId());
        attached.setFileId("" + originals.get("docx"));
        attached.setName(ORIGINAL + ".docx");
        attached.setKind("file");
        attached.setFileType("docx");
        attachments.save(attached);
        m.values.put("message", "" + message.getId());

        String table = (String) tables.create("tabular-review", id, m.user, "合同清单", "tabular-review.table").get("id");
        tables.patch("tabular-review", id, m.user, table, Map.of(
                "col:q1", Map.of("title", "甲方", "prompt", "甲方是谁", "type", "text", "order", 0),
                "row:" + originals.get("docx"), Map.of("fileId", "" + originals.get("docx"), "pathAtAdd", ORIGINAL + ".docx", "order", 0)), null, null);
        var cell = new ExtractionCell();
        cell.setPluginId("tabular-review");
        cell.setProjectId(id);
        cell.setTableRef(table);
        cell.setFileId(originals.get("docx"));
        cell.setColumnId("q1");
        cell.setSeq(1);
        cell.setStatus(ExtractionCell.DONE);
        cell.setBasis("clause");
        cell.setVerified(true);
        cell.setValueJson(om.writeValueAsString(Map.of("type", "text", "text", PARTY, "reason", clause)));
        cell.setQuotesJson("[]");
        cells.save(cell);
        m.values.put("table", table);
        return m;
    }

    private void mark(Matter m, boolean kept) throws Exception {
        for (long file : m.originals.values())
            api(HttpMethod.PUT, "/api/projects/" + m.id + "/files/" + file + "/ai-access",
                    kept ? Map.of("aiBlocked", true, "redactedFileId", m.copy) : Map.of("aiBlocked", false));
    }

    // ------------------------------------------------------------ asking

    /** What came back, and what {@code canAiRead} said about the file in question while it was being worked out. */
    private record Answer(String text, Set<Boolean> decisions) {
        boolean failed() { return FAILED.matcher(text).find(); }
        boolean tells() { return Stream.of(PARTY, LATIN, IN_NAME).anyMatch(text::contains); }
    }

    private interface Question { String ask() throws Exception; }

    private Answer watched(Matter m, String type, Question question) throws Exception {
        long file = m.originals.get(type);
        Set<Boolean> decisions = ConcurrentHashMap.newKeySet();
        var future = runner.submit(() -> {
            editor.setCurrentConversationId(m.conversation());
            try (var rule = Mockito.mockStatic(ProjectFileAccessService.class, call -> {
                Object result = call.callRealMethod();
                // Masking file names in the finished answer asks too, but decides nothing about the content
                if (call.getMethod().getName().equals("canAiRead") && call.getArgument(0) instanceof ProjectFile f && f.getId() != null && f.getId() == file
                        && StackWalker.getInstance().walk(s -> s.noneMatch(x -> x.getMethodName().equals("hideBlockedNames"))))
                    decisions.add((Boolean) result);
                return result;
            })) {
                return question.ask();
            }
        });
        try {
            return new Answer(String.valueOf(future.get(60, TimeUnit.SECONDS)), decisions);
        } catch (TimeoutException e) {
            future.cancel(true);
            return new Answer("TIMEOUT", decisions);
        } catch (ExecutionException e) {
            return new Answer("THROWN " + e.getCause(), decisions);
        }
    }

    private String filled(Matter m, JsonNode args) {
        String json = args.isMissingNode() ? "{}" : args.toString();
        for (var v : m.values.entrySet()) {
            if (v.getValue().matches("\\d+")) json = json.replace("\"{" + v.getKey() + "}\"", v.getValue());
            json = json.replace("{" + v.getKey() + "}", v.getValue());
        }
        return json;
    }

    /** One call the way its caller makes it: "mcp x" over the MCP endpoint, "plugin a.b" as a plugin, the rest as the AI. */
    private String call(String tool, Matter m, String json, String type, String where) throws Exception {
        Map<String, Object> args = om.readValue(json, new TypeReference<>() { });
        // What the app or the lawyer did before
        if (tool.equals("given versions")) {
            api(HttpMethod.POST, "/api/projects/" + m.id + "/version/enable", Map.of());
            return api(HttpMethod.GET, "/api/projects/" + m.id + "/version/history", Map.of()).toString();
        }
        if (tool.equals("given a checkpoint")) {
            checkpoints.ensureCheckpoint(m.conversation(), m.originals.get(type), m.user);
            return "";
        }
        if (tool.equals("given a vault copy")) {
            JsonNode saved = api(HttpMethod.POST, "/api/vault/import-file", Map.of(
                    "fileId", String.valueOf(m.originals.get("txt")),
                    "folder", "验收",
                    "name", "验收副本" + m.id));
            String notePath = saved.path("data").path("path").asText();
            m.values.put("vaultNote", notePath);
            return om.writeValueAsString(Map.of("vaultNote", notePath));
        }
        if (tool.startsWith("plugin ")) {
            String[] service = tool.substring(7).split("\\.");
            return hostServices.invoke(service[0], service[1], m.user, m.id, args);
        }
        if (tool.startsWith("mcp ")) {
            if (!args.containsKey("matterId")) args.putIfAbsent("projectId", m.id);
            JsonNode result = rpc("tools/call", Map.of("name", tool.substring(4), "arguments", args)).path("result");
            String text = result.path("content").path(0).path("text").asText(result.toString());
            return result.path("isError").asBoolean() && !text.startsWith("Error") ? "Error: " + text : text;
        }
        Long project = where.equals("assistant") ? assistants.ensureDefault(m.user).getHomeProjectId() : (Long) m.id;
        if (where.equals("office")) clients.record(m.conversation(), "office", "word");
        if (where.equals("powerpoint")) clients.record(m.conversation(), "office", "powerpoint");
        boolean ownEditor = where.isEmpty() && Set.of("docx", "xlsx", "pptx").contains(type);
        return registry.execute(tool, json, new ToolContext(project, m.conversation(), m.user, null, registry.getAllSpecifications(), null,
                "run" + m.id, null, null, null, ownEditor ? m.originals.get(type) : null, null, "请看付款", null)).output();
    }

    private JsonNode rpc(String method, Object params) throws Exception {
        var res = mvc.perform(request(HttpMethod.POST, "/mcp").header("Authorization", "Bearer " + token)
                .header("User-Agent", "claude-code/2.0.14 (cli)").contentType(APPLICATION_JSON)
                .content(om.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params)))).andReturn();
        return om.readTree(res.getResponse().getContentAsByteArray());
    }

    /** Runs the calls this one builds on, and keeps what they answered for its {placeholders}. */
    private void prepare(Matter m, JsonNode first, String type) throws Exception {
        for (JsonNode step : first) {
            String answer = watched(m, type, () -> call(step.path(0).asText(), m, filled(m, step.path(1)), type, "")).text();
            Matcher field = Pattern.compile("\"(\\w+)\"\\s*:\\s*(?:\"([^\"]*)\"|(\\d+))").matcher(answer);
            while (field.find()) m.values.putIfAbsent(field.group(1), field.group(2) == null ? field.group(3) : field.group(2));
            m.values.putIfAbsent("first", answer);
        }
    }

    private static String fileType(String tool, JsonNode use) {
        return use.path("file").asText(tool.startsWith("sheet_") ? "xlsx" : tool.startsWith("slide_") ? "pptx" : tool.startsWith("pdf_") ? "pdf" : "docx");
    }

    /** With {@code writes}, what the tool put into new files counts as part of its answer. */
    private Answer asked(String tool, JsonNode use, Matter m, String type, String where, boolean writes) throws Exception {
        Set<Long> known = new HashSet<>();
        if (writes) files.findByProjectId(m.id).forEach(f -> known.add(f.getId()));
        Answer answer = watched(m, type, () -> call(tool, m, filled(m, use.path("args")), type, where));
        StringBuilder text = new StringBuilder(answer.text());
        if (writes) for (ProjectFile f : files.findByProjectId(m.id))
            if (!known.contains(f.getId()) && !Boolean.TRUE.equals(f.getIsFolder())) text.append(call("extract_file_text", m, "{\"fileId\":\"" + f.getId() + "\"}", type, ""));
        return new Answer(text.toString(), answer.decisions());
    }

    private void clearVault() throws Exception {
        for (var entry : vault.tree()) if (!entry.dir()) vault.delete(entry.path());
    }

    /** Every way this tool does not do what its line in the table says. */
    private List<String> wrongWith(String tool, String kind, JsonNode use) throws Exception {
        String type = fileType(tool.startsWith("mcp ") ? tool.substring(4) : tool, use), where = use.path("in").asText();
        boolean usesVault = tool.startsWith("vault_");
        boolean writes = use.path("writes").asBoolean();

        Matter open = matter();
        if (usesVault) clearVault();
        prepare(open, use.path("first"), type);
        Answer before = asked(tool, use, open, type, where, writes);

        Matter kept = matter();
        if (usesVault) clearVault();
        prepare(kept, use.path("first"), type);
        Set<Long> known = new HashSet<>();
        files.findByProjectId(kept.id).forEach(f -> known.add(f.getId()));
        mark(kept, true);
        Answer marked = asked(tool, use, kept, type, where, false);
        List<String> wrong = new ArrayList<>();
        // nothing new that the AI may open holds the party either
        for (ProjectFile f : files.findByProjectId(kept.id)) {
            if (known.contains(f.getId()) || Boolean.TRUE.equals(f.getIsFolder()) || !ProjectFileAccessService.canAiRead(f)) continue;
            String text = call("extract_file_text", kept, "{\"fileId\":\"" + f.getId() + "\"}", type, "");
            if (text.contains(PARTY) || text.contains(LATIN)) wrong.add("left a readable copy: " + f.getName());
        }
        // A matter of its own: some calls can be made only once (a file moved away, a preview used up)
        Matter back = matter();
        if (usesVault) clearVault();
        prepare(back, use.path("first"), type);
        mark(back, true);
        mark(back, false);
        Answer after = asked(tool, use, back, type, where, writes);
        if (usesVault) clearVault();

        if (marked.tells()) wrong.add("tells it while marked: " + marked.text());
        if (marked.text().startsWith("TIMEOUT") || marked.text().startsWith("THROWN") && !(use.has("expect") && marked.text().contains(use.path("expect").asText()))) wrong.add("marked: " + marked.text());
        if (kind.equals("unrelated")) {
            if (use.has("expect") && use.path("expect").asText().isBlank()) wrong.add("what it should answer is missing from the table: " + before.text());
            if (!before.decisions().isEmpty()) wrong.add("asks about the file, so it is related");
            if (use.has("expect") ? !before.text().contains(use.path("expect").asText()) : before.failed()) wrong.add("before: " + before.text());
            return wrong;
        }
        for (Answer a : List.of(before, after))
            if (use.has("expect") ? !a.text().contains(use.path("expect").asText()) : a.failed()) wrong.add((a == before ? "before: " : "after: ") + a.text());
        if (kind.equals("checks")) {
            if (!before.decisions().contains(true)) wrong.add("before: never asked whether the AI may read it; " + before.text());
            if (!marked.decisions().contains(false)) wrong.add("marked: never asked whether the AI may read it; " + marked.text());
            if (!after.decisions().contains(true)) wrong.add("after: never asked whether the AI may read it; " + after.text());
            if (before.tells() != after.tells()) wrong.add("after differs from before: " + after.text() + " <> " + before.text());
        } else {
            if (!before.tells()) wrong.add("before: does not show it: " + before.text());
            if (!after.tells()) wrong.add("after: does not show it: " + after.text());
        }
        return wrong;
    }

    // ------------------------------------------------------------ what stands in for the editor, the models and the engines

    private void standIns() throws Exception {
        String base64 = Base64.getEncoder().encodeToString(pdf("Party A: " + LATIN));
        Mockito.doReturn(true).when(sse).isConnected(ArgumentMatchers.any());
        Mockito.doAnswer(call -> {
            String conversation = call.getArgument(0);
            JsonNode sent = om.readTree(String.valueOf((Object) call.getArgument(2)));
            Matter m = byConversation.get(conversation);
            if (m == null || !sent.hasNonNull("requestId")) return null;
            Map<String, Object> reply = new LinkedHashMap<>();
            reply.put("success", true);
            reply.put("text", "甲方：" + PARTY);
            reply.put("paragraphs", List.of(Map.of("index", 0, "text", "甲方：" + PARTY)));
            reply.put("revisions", List.of());
            reply.put("base64", base64);
            reply.put("sourceFileId", m.originals.get("docx"));
            reply.put("fileId", m.copy);
            String id = sent.path("requestId").asText();
            CompletableFuture.runAsync(() -> {
                if ("office_command".equals(sent.path("tool").asText())) office.completeOfficeAction(id, true, reply, null);
                else editor.completeEditorAction(id, conversation, true, reply, null);
            });
            return null;
        }).when(sse).send(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());

        ChatLanguageModel model = new ChatLanguageModel() {
            @Override public Response<AiMessage> generate(List<ChatMessage> asked) {
                String all = asked.toString();
                if (all.contains("\"folders\"")) {
                    return Response.from(AiMessage.from("{\"folders\":[{\"name\":\"合同\",\"ids\":[1]}],\"related\":[]}"));
                }
                if (all.contains("\"points\"") && all.contains("\"summary\"")) {
                    return Response.from(AiMessage.from("{\"title\":\"验收笔记\",\"category\":\"合同\",\"summary\":\"付款条款\",\"points\":[\"七日内付款\"],\"tags\":[\"合同\"]}"));
                }
                Matcher row = Pattern.compile("fileId=(\\d+)").matcher(all);
                return Response.from(AiMessage.from(row.find() && all.contains("Return ONLY a JSON array")
                        ? "[{\"fileId\":" + row.group(1) + ",\"colId\":\"q1\",\"flag\":\"red\",\"reason\":\"核对\"}]"
                        : all.contains("targetColIds") ? "{\"operation\":\"flag\",\"targetColIds\":[\"q1\"],\"targetFlag\":\"red\",\"categories\":[],\"criteria\":\"全部\",\"summary\":\"全部标红\"}"
                        : "[]"));
            }
            @Override public Response<AiMessage> generate(List<ChatMessage> asked, List<ToolSpecification> tools) { return Response.from(AiMessage.from("3")); }
        };
        Mockito.doReturn(model).when(models).getAuxChatModel();
        Mockito.doReturn(model).when(models).getAuxChatModel(ArgumentMatchers.any(Duration.class));
        Mockito.doReturn(model).when(models).getChatModel(ArgumentMatchers.any());
        Mockito.doReturn(model).when(models).getChatModel(ArgumentMatchers.any(), ArgumentMatchers.any(Duration.class));

        Mockito.doReturn("sees").when(models).standaloneVisionModelId();
        Mockito.doReturn("sees").when(models).helperKeyModel();
        Mockito.doReturn("sees").when(models).visionHelperModelId(ArgumentMatchers.any());
        Mockito.doReturn(true).when(models).effectiveModelSupportsVision(ArgumentMatchers.any());
        Mockito.doNothing().when(models).ensurePaidAccess(ArgumentMatchers.any());

        // The engine quotes the material it was given at the start; this one always does
        Mockito.doReturn(null).when(drawing).timelineUnavailableReason();
        Mockito.doReturn("left out here").when(drawing).unavailableReason();
        Mockito.doAnswer(call -> {
            Files.writeString(call.getArgument(0, Path.class).resolve("state.json"), "{\"sentences\":[\"甲方：" + PARTY + "\"]}");
            return new LitigationVisualService.Result(true, new JSONObject().set("text", "甲方：" + PARTY), "");
        }).when(drawing).timeline(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        // The sandbox reaches a file only through this bridge; without Docker the script itself is left out
        Mockito.doAnswer(call -> {
            Matcher read = Pattern.compile("read_document\\((\\d+)\\)").matcher(String.valueOf((Object) call.getArgument(0)));
            assertTrue(read.find());
            return ReflectionTestUtils.invokeMethod(python, "executeToolForPython", "read_document", new JSONObject().set("fileId", read.group(1)));
        }).when(python).run_python(ArgumentMatchers.any());
    }

    @Test
    void nothingTheAiCanAskGivesTheNameAwayAndChangingItBackRestoresEverything() throws Exception {
        standIns();
        token = api(HttpMethod.POST, "/api/mcp-server/enable", Map.of()).path("token").asText();
        rpc("initialize", Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of(), "clientInfo", Map.of("name", "claude-code", "version", "2.0.14")));

        Map<String, Map.Entry<String, JsonNode>> table = new TreeMap<>();
        try (var in = new ClassPathResource("ai-blocked-tools.json").getInputStream()) {
            om.readTree(in).fields().forEachRemaining(kind -> kind.getValue().fields().forEachRemaining(use ->
                    assertNull(table.put(use.getKey(), Map.entry(kind.getKey(), use.getValue())), use.getKey() + " is in the table twice")));
        }

        Set<String> asked = new TreeSet<>(), officeOnly = new TreeSet<>();
        for (AgentToolComponent component : components) {
            for (Method method : AopUtils.getTargetClass(component).getDeclaredMethods()) {
                String name = method.getName();
                if (!method.isAnnotationPresent(Tool.class) || registry.resolve(name).isEmpty()) continue;
                boolean pane = name.startsWith("office_") || Set.of("ref_open", "ref_edit").contains(name);
                // Works on what is open in Word, Excel or PowerPoint; one that takes a file of the matter needs its own line
                if (pane && !table.containsKey(name) && Stream.of(method.getParameters()).map(Parameter::getName).noneMatch(p -> p.toLowerCase().contains("file"))) officeOnly.add(name);
                else asked.add(name);
            }
        }
        for (JsonNode tool : rpc("tools/list", Map.of()).path("result").path("tools")) asked.add("mcp " + tool.path("name").asText());
        hostServices.registeredOperations().forEach((service, operations) -> operations.forEach(o -> asked.add("plugin " + service + "." + o)));

        Map<String, Integer> counts = new TreeMap<>();
        Set<String> officeWithFile = new TreeSet<>();
        List<String> wrong = new ArrayList<>();
        for (String tool : asked) {
            var use = table.getOrDefault(tool, tool.startsWith("mcp ") ? table.get(tool.substring(4)) : null);
            if (use == null) {
                wrong.add(tool + ": not in ai-blocked-tools.json");
                continue;
            }
            List<String> problems;
            try {
                problems = wrongWith(tool, use.getKey(), use.getValue());
            } catch (AssertionError | RuntimeException e) {
                problems = List.of("could not be asked: " + e);
            }
            problems.forEach(p -> wrong.add(tool + " " + (p.length() > 400 ? p.substring(0, 400) : p).replace('\n', ' ')));
            if (!problems.isEmpty()) continue;
            if (tool.startsWith("office_")) officeWithFile.add(tool);
            counts.merge(use.getKey(), 1, Integer::sum);
        }
        table.keySet().stream().filter(t -> !asked.contains(t)).forEach(t -> wrong.add(t + ": in the table, but there is no such tool"));
        System.out.println("[2801] asked " + asked.size() + ": reached the check " + (counts.get("checks") + counts.get("lists")) + " (" + counts.get("lists") + " filter many files at once and are judged by what they show), unrelated to a file " + counts.get("unrelated")
                + ", unclear " + wrong.stream().map(w -> w.split("[ :]")[0]).distinct().count() + "; Office panes: " + officeWithFile.size()
                + " with a project file (counted above), " + officeOnly.size() + " on the open document only");
        wrong.forEach(w -> System.out.println("[2801] WRONG " + w));

        // and the redacted copy stays readable, and is what the refusal points to
        Matter m = matter();
        mark(m, true);
        assertTrue(call("read_file", m, "{\"filePath\":\"" + ORIGINAL + ".docx\"}", "docx", "").contains(COPY));
        assertTrue(call("read_file", m, "{\"filePath\":\"" + COPY + "\"}", "docx", "").contains("七日内付款"));

        // Source 1: folder picked by vault onboarding skips marked files across every project
        clearVault();
        var scanMarked = vaultOnboarding.scan(m.user, m.root.toString());
        assertTrue(scanMarked.skipped().stream().anyMatch(i -> i.path().equals(ORIGINAL + ".txt") && "ai_blocked".equals(i.reason())),
                "onboarding scan must skip marked original: " + scanMarked.skipped());
        assertTrue(scanMarked.skipped().stream().noneMatch(i -> i.path().equals(COPY)),
                "redacted copy stays eligible for onboarding");
        mark(m, false);
        var scanOpen = vaultOnboarding.scan(m.user, m.root.toString());
        assertTrue(scanOpen.skipped().stream().noneMatch(i -> i.path().equals(ORIGINAL + ".txt") && "ai_blocked".equals(i.reason())),
                "unmarked file becomes eligible for onboarding again");

        // Source 2: copy saved in the team vault is withheld from contextBlock when marked and restored when unmarked
        clearVault();
        Matter vm = matter();
        String vaultNote = api(HttpMethod.POST, "/api/vault/import-file", Map.of(
                "fileId", String.valueOf(vm.originals.get("txt")), "folder", "验收", "name", "上下文副本" + vm.id))
                .path("data").path("path").asText();
        assertTrue(vaultKnowledge.contextBlock("请看" + PARTY + "的付款", false).contains(vaultNote), "vault copy visible before mark");
        mark(vm, true);
        assertFalse(vaultKnowledge.contextBlock("请看" + PARTY + "的付款", false).contains(vaultNote), "vault copy hidden while marked");
        mark(vm, false);
        assertTrue(vaultKnowledge.contextBlock("请看" + PARTY + "的付款", false).contains(vaultNote), "vault copy restored after unmark");
        clearVault();

        // Source 3: file rebuilt by reverting to a version from before the mark stays blocked until a lawyer changes it back
        Matter rm = matter();
        api(HttpMethod.POST, "/api/projects/" + rm.id + "/version/enable", Map.of());
        String beforeRevert = repos.resolveRef(rm.id, "HEAD");
        mark(rm, true);
        long origDocx = rm.originals.get("docx");
        api(HttpMethod.DELETE, "/api/projects/" + rm.id + "/files/" + origDocx, Map.of());
        api(HttpMethod.DELETE, "/api/projects/" + rm.id + "/files/" + origDocx + "/permanent", Map.of());
        JsonNode reverted = api(HttpMethod.POST, "/api/projects/" + rm.id + "/version/revert", Map.of("ref", beforeRevert));
        assertTrue(reverted.path("data").path("aiBlockedCount").asInt() >= 1);
        long rebuilt = files.findByProjectId(rm.id).stream()
                .filter(f -> (ORIGINAL + ".docx").equals(f.getName()) && !Boolean.TRUE.equals(f.getIsDeleted()))
                .findFirst().orElseThrow().getId();
        assertFalse(call("extract_file_text", rm, "{\"fileId\":\"" + rebuilt + "\"}", "docx", "").contains(PARTY),
                "rebuilt file after revert must stay blocked");
        api(HttpMethod.PUT, "/api/projects/" + rm.id + "/files/" + rebuilt + "/ai-access", Map.of("aiBlocked", false));
        assertTrue(call("extract_file_text", rm, "{\"fileId\":\"" + rebuilt + "\"}", "docx", "").contains(PARTY),
                "rebuilt file readable again once lawyer switches it back");

        runner.shutdownNow();
        assertEquals(List.of(), wrong);
    }
}
