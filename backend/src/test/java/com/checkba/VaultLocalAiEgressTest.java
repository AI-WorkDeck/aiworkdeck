// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.service.ai.AgentOrchestrator;
import com.checkba.service.ai.PlatformAiChannel;
import com.checkba.service.ai.PlatformAiKeyService;
import com.checkba.service.ai.own.OwnAiAccounts;
import com.checkba.service.ai.own.OwnAiSelection;
import com.checkba.service.vault.VaultOnboardingService;
import com.checkba.service.vault.VaultService;
import com.checkba.version.CloudSyncService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * What a cloud AI really receives from the vault (dev-board#3009). A fake AI service on this computer records every
 * request; the notes carry marker words that occur nowhere else (text, file name, folder name), and each way the vault
 * reaches an AI is walked through its real entry point: first with the folder set to local AI only (nothing may arrive),
 * then without (it must arrive, so the check is known to see it). The service answers on 0.0.0.0, which the product does
 * not take for this computer, so to the product it is a cloud service; on 127.0.0.1 it is an Ollama.
 *
 * <p>Every address of the website, the phone relay and the model provider points at that service, and a request to
 * anywhere else is recorded, led to a closed port and fails the test.
 */
@SpringBootTest(properties = {
        "AWD_BACKEND_ACCESS_TOKEN=synthetic-test-launch",
        "spring.datasource.url=jdbc:h2:mem:vault-egress;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
@DirtiesContext
class VaultLocalAiEgressTest {
    private static final String TEXT = "ZQTEXTQZ", FILE = "ZQFILEQZ", FOLDER = "ZQFOLDERQZ", WORD = "ZQWORDQZ", OPEN = "ZQOPENQZ", ANSWER = "ZQANSWERQZ";
    private static final List<String> SECRET = List.of(TEXT, FILE, FOLDER, WORD, ANSWER);
    private static final String DIR = "Matters " + FOLDER;
    private static final String NOTE = DIR + "/" + FILE + " retainer.md";
    private static final String MOVED = DIR + "/to move.md";
    private static final Pattern SCRIPTED = Pattern.compile("TOOL:(\\w+):(\\{.*?\\}):END", Pattern.DOTALL);

    @TempDir
    static Path temp;
    private static String previousHome;
    private static HttpServer ai;
    private static final List<String> received = new CopyOnWriteArrayList<>();
    private static final ObjectMapper JSON = new ObjectMapper();

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> temp.resolve("data").toAbsolutePath().toString());
        registry.add("ai.plugins.dir", () -> temp.resolve("plugins").toAbsolutePath().toString());
        registry.add("ai.skills.dir", () -> temp.resolve("skills").toAbsolutePath().toString());
        for (String key : List.of("ai.account.base-url", "ai.account.sites.cn.base-url", "ai.account.sites.intl.base-url",
                "ai.account.sites.cn.registry-base-url", "ai.account.sites.intl.registry-base-url", "ai.account.sites.cn.packs-base-url",
                "ai.account.sites.intl.packs-base-url", "ai.account.sites.cn.telemetry-ingest-url", "ai.account.sites.intl.telemetry-ingest-url",
                "ai.account.sites.cn.feedback-ingest-url", "ai.account.sites.intl.feedback-ingest-url", "ai.plugins.registry-url", "ai.skills.registry-url",
                "ai.packs.base-urls", "ai.packs.revoked-url", "telemetry.ingest-url", "feedback.upload.url", "mobile.relay.base-url",
                "cloud.collab.base-url", "collab.directory.base-url", "ref.case.base-url", "external.qichacha.base-url", "external.tushare.base-url")) {
            registry.add(key, () -> "http://127.0.0.1:" + ai.getAddress().getPort() + "/other");
        }
        registry.add("ai.model.open-router.base-url", () -> "http://0.0.0.0:" + ai.getAddress().getPort());
        registry.add("network.proxy.auto-refresh", () -> "false");
    }

    /** Hosts outside this computer that something tried to reach. */
    private static final Set<String> outside = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static ProxySelector previousProxies;

    private static final class OnlyHere extends ProxySelector {
        @Override
        public List<Proxy> select(URI uri) {
            String host = String.valueOf(uri.getHost());
            if (Set.of("localhost", "127.0.0.1", "0.0.0.0", "[::1]", "::1").contains(host)) return List.of(Proxy.NO_PROXY);
            outside.add(host);
            return List.of(new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 1)));
        }

        @Override
        public void connectFailed(URI uri, java.net.SocketAddress address, IOException e) { }
    }

    @BeforeAll
    static void start() throws IOException {
        previousProxies = ProxySelector.getDefault();
        ProxySelector.setDefault(new OnlyHere());
        previousHome = System.getProperty("user.home");
        System.setProperty("user.home", temp.resolve("home").toAbsolutePath().toString());
        ai = HttpServer.create(new InetSocketAddress("0.0.0.0", 0), 0);
        ai.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "fake-ai"); t.setDaemon(true); return t; }));
        ai.createContext("/", VaultLocalAiEgressTest::answer);
        ai.start();
    }

    @AfterAll
    static void stop() {
        if (ai != null) ai.stop(0);
        ProxySelector.setDefault(previousProxies);
        if (previousHome != null) System.setProperty("user.home", previousHome);
    }

    /** Records the request, then answers: the tool call the question asks for, or a fixed text. */
    private static void answer(HttpExchange exchange) throws IOException {
        String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        received.add(raw);
        String path = exchange.getRequestURI().getPath();
        if (!path.endsWith("/chat/completions")) {
            boolean tags = path.equals("/api/tags");
            byte[] reply = (tags ? "{\"models\":[{\"name\":\"test-main:latest\"},{\"name\":\"test-aux:latest\"},"
                    + "{\"name\":\"test-remote:latest\",\"remote_model\":\"big\",\"remote_host\":\"https://ollama.com:443\"}]}" : "{}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(tags ? 200 : 404, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
            return;
        }
        JsonNode body = raw.startsWith("{") ? JSON.readTree(raw) : JSON.createObjectNode();
        JsonNode messages = body.path("messages");
        Map<String, Object> call = null;
        String lastUser = "";
        boolean answered = false;
        for (JsonNode m : messages) {
            if ("user".equals(m.path("role").asText())) {
                String text = m.path("content").isTextual() ? m.path("content").asText() : m.path("content").toString();
                if (SCRIPTED.matcher(text).find() || lastUser.isEmpty()) { lastUser = text; answered = false; }
            }
            if ("tool".equals(m.path("role").asText())) answered = true;
        }
        Matcher script = SCRIPTED.matcher(lastUser);
        if (!answered && body.has("tools") && script.find()) {
            call = Map.of("index", 0, "id", "call1", "type", "function",
                    "function", Map.of("name", script.group(1), "arguments", script.group(2)));
        }
        // An answer written after reading the notes carries its own marker, so what a conversation takes along is visible
        String said = raw.contains(TEXT) || raw.contains(ANSWER) ? "The cap is agreed " + ANSWER : "fine";
        String text = "{\"answer\":\"" + said + "\",\"title\":\"Sample\",\"category\":\"Sample\",\"summary\":\"fine\",\"points\":[\"fine\"],\"tags\":[\"sample\"]}";
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", call == null ? text : "");
        if (call != null) message.put("tool_calls", List.of(call));
        String finish = call == null ? "stop" : "tool_calls";
        byte[] out;
        if (body.path("stream").asBoolean()) {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            out = ("data: " + JSON.writeValueAsString(Map.of("id", "1", "choices", List.of(Map.of("index", 0, "delta", message))))
                    + "\n\ndata: " + JSON.writeValueAsString(Map.of("id", "1", "choices", List.of(Map.of("index", 0, "delta", Map.of(), "finish_reason", finish))))
                    + "\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
        } else {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            out = JSON.writeValueAsBytes(Map.of("id", "1", "object", "chat.completion", "model", "test-main",
                    "choices", List.of(Map.of("index", 0, "message", message, "finish_reason", finish)),
                    "usage", Map.of("prompt_tokens", 1, "completion_tokens", 1, "total_tokens", 2)));
        }
        exchange.sendResponseHeaders(200, out.length);
        exchange.getResponseBody().write(out);
        exchange.close();
    }

    @Autowired private MockMvc mvc;
    @Autowired private VaultService vault;
    @Autowired private VaultOnboardingService onboarding;
    @Autowired private OwnAiAccounts accounts;
    @Autowired private OwnAiSelection selection;
    @Autowired private AgentOrchestrator agent;
    @MockitoSpyBean private PlatformAiChannel platform;
    @MockitoSpyBean private CloudSyncService cloudSync;

    private int conversations;

    private interface Step { void run() throws Exception; }

    private JsonNode api(HttpMethod method, String path, Object body) throws Exception {
        var res = mvc.perform(request(method, path).header("X-AWD-Local-Token", "synthetic-test-launch")
                .contentType(APPLICATION_JSON).content(JSON.writeValueAsString(body))).andReturn();
        String text = new String(res.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
        return text.startsWith("{") ? JSON.readTree(text) : JSON.createObjectNode().put("status", res.getResponse().getStatus()).put("text", text);
    }

    private void use(String host) { use(host, "test-main"); }

    private void use(String host, String model) {
        accounts.replaceAll(Map.of("custom", new OwnAiAccounts.Account("synthetic", "http://" + host + ":" + ai.getAddress().getPort())));
        selection.setModels("custom", model, model.equals("test-main") ? "test-aux" : model);
        selection.setActive("custom");
    }

    private void quiet() throws InterruptedException {
        int last = -1;
        for (int same = 0, i = 0; same < 6 && i < 500; i++) {
            Thread.sleep(120);
            same = received.size() == last ? same + 1 : 0;
            last = received.size();
        }
    }

    private String ask(Long project, String conversation, String message, Map<String, Object> more) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("projectId", project, "conversationId", conversation, "message", message, "mode", "agent"));
        body.putAll(more);
        String answer = api(HttpMethod.POST, "/api/agent/chat", body).toString();
        for (int i = 0; i < 40 && agent.activeRunId(conversation) == null && received.isEmpty(); i++) Thread.sleep(50);
        for (int i = 0; i < 600 && agent.activeRunId(conversation) != null; i++) Thread.sleep(100);
        return answer;
    }

    /** Without the path the question itself, and the tool call it asks for, give: the lawyer typed that. */
    private static String withoutQuestion(String request) { return request.replace(NOTE, "that note").replace(MOVED, "that note"); }

    private String fresh() { return "egress" + ++conversations; }

    /** The marker words the service received while {@code step} ran, and how many requests came. */
    private Set<String> sent(String route, Map<String, Set<String>> table, Step step) throws Exception {
        received.clear();
        step.run();
        quiet();
        Set<String> found = new TreeSet<>();
        for (String request : received.stream().map(VaultLocalAiEgressTest::withoutQuestion).toList()) for (String marker : List.of(TEXT, FILE, FOLDER, WORD, OPEN, ANSWER)) if (request.contains(marker)) found.add(marker);
        System.out.println("EGRESS " + route + " | requests=" + received.size() + " | " + found);
        assertFalse(table.containsKey(route), route);
        table.put(route, found);
        return found;
    }

    private void seed() throws Exception {
        vault.create(DIR, "", true);
        vault.create(NOTE, "# Retainer\n\nThe indemnity cap is agreed. " + TEXT + "\n", false);
        vault.create(MOVED, "# To move\n\nThe indemnity cap elsewhere. " + TEXT + "\n", false);
        vault.create("Open", "", true);
        vault.create("Open/house style.md", "# House style\n\nHow we write an indemnity cap. " + OPEN + "\n", false);
        try (var doc = new XWPFDocument(); var out = Files.newOutputStream(vault.root().resolve(DIR).resolve(FILE + ".docx"))) {
            doc.createParagraph().createRun().setText("The indemnity cap of the signed copy. " + WORD);
            doc.write(out);
        }
    }

    private static String tool(String name, Object args) throws Exception {
        return "Please check. TOOL:" + name + ":" + JSON.writeValueAsString(args) + ":END";
    }

    @Test
    void nothingOfTheFolderReachesACloudAi() throws Exception {
        String address = "http://0.0.0.0:" + ai.getAddress().getPort();
        Mockito.doReturn(new PlatformAiKeyService.Resolved("synthetic", "f", null, "openrouter", address, null)).when(platform).connection();
        Mockito.doReturn("synthetic").when(platform).apiKey();
        Mockito.doReturn(address).when(platform).baseUrl(Mockito.any());
        Mockito.doReturn(false).when(platform).usesMachineKey(Mockito.any());
        Mockito.doAnswer(call -> { // what a published client assistant uploads, without a website
            received.add(new String(call.<byte[]>getArgument(3), StandardCharsets.UTF_8));
            return new CloudSyncService.RawResponse(200, "application/json", null, "{}".getBytes(StandardCharsets.UTF_8));
        }).when(cloudSync).proxyClientAgent(Mockito.anyLong(), Mockito.any(), Mockito.any(), Mockito.any());
        seed();
        use("0.0.0.0");
        Path matterDir = Files.createDirectories(temp.resolve("matter").toAbsolutePath());
        Files.writeString(matterDir.resolve("plain.txt"), "A plain file about the indemnity cap.");
        long matter = api(HttpMethod.POST, "/api/projects/open-local", Map.of("localRoot", matterDir.toString(), "name", "Sample")).path("data").path("projectId").asLong();
        assertTrue(matter > 0);

        assertEquals("invalid_request", api(HttpMethod.POST, "/api/vault/local-ai-folders", Map.of("folder", DIR, "on", "yes")).path("error").asText());
        System.out.println("  marked: " + api(HttpMethod.POST, "/api/vault/local-ai-folders", Map.of("folder", DIR, "on", true)));
        Map<String, Set<String>> closed = new LinkedHashMap<>();
        walk("closed", closed, matter, matterDir);
        onThisComputer(closed, matter);

        use("0.0.0.0");
        System.out.println("  lifted: " + api(HttpMethod.POST, "/api/vault/local-ai-folders", Map.of("folder", DIR, "on", false)));
        Map<String, Set<String>> open = new LinkedHashMap<>();
        walk("open", open, matter, matterDir);

        System.out.println("EGRESS TABLE (closed | open)");
        open.forEach((route, found) -> System.out.println("  " + route + " | " + closed.get(route) + " | " + found));
        assertAll(closed.entrySet().stream().map(e -> () -> assertTrue(e.getValue().stream().noneMatch(SECRET::contains), "closed: " + e.getKey() + " sent " + e.getValue())));
        // The same walk sees them once the setting is off, so an empty table above means something
        assertAll(open.entrySet().stream().filter(e -> !e.getKey().startsWith("first tidy-up") && !e.getKey().contains("version_"))
                .map(e -> () -> assertTrue(e.getValue().stream().anyMatch(SECRET::contains), "open: " + e.getKey() + " sent nothing")));
        assertTrue(closed.get("chat: excerpts and list added to a question").contains(OPEN), "other notes are still used");
        assertTrue(closed.get("vault page: ask").contains(OPEN), "other notes are still used");
        assertEquals(Set.of(), outside, "nothing here may leave this computer");
    }

    /** The folder is marked: a local AI may answer from it, and what it answered stays with a local AI. */
    private void onThisComputer(Map<String, Set<String>> closed, long matter) throws Exception {
        String moved = fresh();
        Map<String, Set<String>> local = new LinkedHashMap<>();
        use("127.0.0.1", "test-remote");
        sent("a cloud model of the Ollama on this computer", closed, () -> ask(matter, fresh(), "What is the indemnity cap?", Map.of()));
        use("127.0.0.1");
        assertTrue(sent("local: vault page", local, () -> api(HttpMethod.POST, "/api/vault/ask", Map.of("question", "What is the indemnity cap?"))).contains(TEXT));
        assertTrue(sent("local: chat", local, () -> ask(matter, moved, "What is the indemnity cap?", Map.of())).contains(TEXT), "a local AI may use the note");
        use("0.0.0.0");
        sent("same conversation: next step suggested", closed, () -> System.out.println("  " + api(HttpMethod.POST, "/api/ai/suggestions", Map.of("conversationId", moved, "modelId", "test-main"))));
        sent("same conversation: goes on in the cloud", closed, () -> ask(matter, moved, "Hello again.", Map.of()));
        JsonNode copy = api(HttpMethod.POST, "/api/ai/conversation/" + moved + "/fork", Map.of());
        System.out.println("  fork: " + copy);
        String copied = copy.findPath("conversationId").asText();
        assertFalse(copied.isEmpty());
        sent("copy of the conversation: goes on in the cloud", closed, () -> ask(matter, copied, "Hello again.", Map.of()));
    }

    private void walk(String run, Map<String, Set<String>> cloud, long matter, Path matterDir) throws Exception {
        sent("chat: excerpts and list added to a question", cloud, () -> ask(matter, fresh(), "What is the indemnity cap?", Map.of()));
        sent("chat: vault_search", cloud, () -> ask(matter, fresh(), tool("vault_search", Map.of("query", "indemnity cap")), Map.of()));
        sent("chat: vault_read", cloud, () -> ask(matter, fresh(), tool("vault_read", Map.of("path", NOTE)), Map.of()));
        sent("vault page: ask", cloud, () -> System.out.println("  " + api(HttpMethod.POST, "/api/vault/ask", Map.of("question", "What is the indemnity cap?"))));

        // A Word file of the vault opened on its own, then used in the chat
        JsonNode opened = api(HttpMethod.POST, "/api/projects/open-local-file", Map.of("path", vault.root().resolve(DIR).resolve(FILE + ".docx").toString()));
        System.out.println("  open file: " + opened);
        long loose = opened.path("data").path("projectId").asLong(), word = opened.path("data").path("file").path("id").asLong();
        Map<String, Object> shown = Map.of("activeContext", Map.of("id", String.valueOf(word), "name", FILE + ".docx", "isDir", false, "fileType", "docx"));
        sent("word file opened: shown document", cloud, () -> ask(loose, fresh(), "Please look at the open document.", shown));
        sent("word file opened: extract_file_text", cloud, () -> ask(loose, fresh(), tool("extract_file_text", Map.of("fileId", String.valueOf(word))), Map.of()));
        sent("word file opened: parties found (insight)", cloud, () -> System.out.println("  " + api(HttpMethod.POST, "/api/projects/" + loose + "/insight/parse", Map.of("docFileId", word))));
        sent("word file opened: deep review (insight)", cloud, () -> System.out.println("  " + api(HttpMethod.POST, "/api/projects/" + loose + "/insight/review",
                Map.of("docFileId", word, "deep", true, "paragraphs", List.of(Map.of("index", 0, "text", "The indemnity cap of the signed copy is agreed by both parties. " + WORD))))));

        // The vault opened as a matter
        JsonNode asMatter = api(HttpMethod.POST, "/api/projects/open-local", Map.of("localRoot", vault.root().toString(), "name", "Vault"));
        System.out.println("  open vault as a matter: " + asMatter);
        long vaultMatter = asMatter.path("data").path("projectId").asLong();
        sent("vault as a matter: plain question", cloud, () -> ask(vaultMatter, fresh(), "Hello.", Map.of()));
        for (var t : Map.<String, Object>of("list_files", Map.of("subPath", "."), "search_project_files", Map.of("fileNamePattern", "*retainer*"),
                "search_project_content", Map.of("query", "indemnity"), "read_file", Map.of("filePath", NOTE), "doc_list_project_files", Map.of("foldersOnly", false),
                "review_files", Map.of("question", "What is the indemnity cap?"), "version_history", Map.of("limit", 50), "version_changes", Map.of()).entrySet()) {
            sent("vault as a matter: " + t.getKey(), cloud, () -> ask(vaultMatter, fresh(), tool(t.getKey(), t.getValue()), Map.of()));
        }

        sent("vault as a matter: folders listed", cloud, () -> ask(vaultMatter, fresh(), tool("doc_list_project_files", Map.of("foldersOnly", true)), Map.of()));
        sent("vault as a matter: move_files, then read_file", cloud, () -> {
            ask(vaultMatter, fresh(), tool("move_files", Map.of("movesJson", JSON.writeValueAsString(List.of(Map.of("sourcePath", MOVED, "destPath", "Open/moved.md"))))), Map.of());
            ask(vaultMatter, fresh(), tool("read_file", Map.of("filePath", "Open/moved.md")), Map.of());
        }).remove(FOLDER); // the answer repeats the folder that the question named
        assertEquals(run.equals("open"), Files.exists(vault.root().resolve("Open/moved.md")), "moved by the AI: " + run);

        // Outside the chat
        String token = api(HttpMethod.POST, "/api/mcp-server/enable", Map.of()).path("token").asText();
        for (var t : Map.<String, Object>of("list_project_files", Map.of("projectId", vaultMatter), "search_project", Map.of("projectId", vaultMatter, "query", "indemnity")).entrySet()) {
            var res = mvc.perform(request(HttpMethod.POST, "/mcp").header("Authorization", "Bearer " + token).header("User-Agent", "claude-code/2.0.14 (cli)")
                    .contentType(APPLICATION_JSON).content(JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/call",
                            "params", Map.of("name", t.getKey(), "arguments", t.getValue()))))).andReturn();
            String text = new String(res.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
            Set<String> found = new TreeSet<>();
            for (String marker : SECRET) if (text.contains(marker)) found.add(marker);
            System.out.println("EGRESS mcp: " + t.getKey() + " | " + found);
            cloud.put("mcp: " + t.getKey(), found);
        }
        Map<String, Object> helper = Map.of("name", "Helper", "greeting", "Hi", "audience", "Client", "scope", "Questions about the engagement", "escalate", "Advice", "folders", List.of(DIR));
        sent("client assistant: test question", cloud, () -> System.out.println("  " + api(HttpMethod.POST, "/api/client-agent-builder/projects/" + matter + "/test",
                Map.of("definition", helper, "question", "What is the indemnity cap?"))));
        sent("client assistant: publish", cloud, () -> System.out.println("  " + api(HttpMethod.POST, "/api/client-agent-builder/projects/" + matter + "/publish", helper)));
        Path fromMatter = matterDir.resolve("to save " + run + ".docx");
        try (var doc = new XWPFDocument(); var out = Files.newOutputStream(fromMatter)) {
            doc.createParagraph().createRun().setText("A signed advice on the cap. " + WORD);
            doc.write(out);
        }
        long saved = api(HttpMethod.POST, "/api/projects/open-local-file", Map.of("path", fromMatter.toString())).path("data").path("file").path("id").asLong();
        sent("saving a file into the folder: summary", cloud, () -> System.out.println("  " + api(HttpMethod.POST, "/api/vault/import-file",
                Map.of("fileId", String.valueOf(saved), "folder", DIR, "name", "saved copy " + run))));

        // First tidy-up of a folder: the vault itself is refused; a link to it must not get around that
        Path source = Files.createDirectories(temp.resolve("source " + run).toAbsolutePath());
        Files.writeString(source.resolve("own.md"), "Something to organise.");
        Files.createSymbolicLink(source.resolve("linked"), vault.root().resolve(DIR));
        Files.createSymbolicLink(source.resolve("linked.md"), vault.root().resolve(NOTE));
        sent("first tidy-up: folder with links into the vault", cloud, () -> {
            System.out.println("  " + api(HttpMethod.POST, "/api/vault/onboarding/start", Map.of("path", source.toString())));
            for (int i = 0; i < 100 && "running".equals(onboarding.status().status()); i++) Thread.sleep(100);
        });
        sent("first tidy-up: the folder itself", cloud, () -> System.out.println("  " + api(HttpMethod.POST, "/api/vault/onboarding/start", Map.of("path", vault.root().resolve(DIR).toString()))));

        // Asked on this computer first, then the same conversation goes on with the cloud
        if (run.equals("closed")) return;
        String moved = fresh();
        use("127.0.0.1");
        sent("same conversation: first on this computer", new LinkedHashMap<>(), () -> ask(matter, moved, "What is the indemnity cap?", Map.of()));
        use("0.0.0.0");
        sent("same conversation: next step suggested", cloud, () -> api(HttpMethod.POST, "/api/ai/suggestions", Map.of("conversationId", moved, "modelId", "test-main")));
        sent("same conversation: goes on in the cloud", cloud, () -> ask(matter, moved, "Hello again.", Map.of()));
    }
}
