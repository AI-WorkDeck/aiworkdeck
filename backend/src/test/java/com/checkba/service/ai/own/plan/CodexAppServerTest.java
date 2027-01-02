// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.checkba.service.ai.ContextAssemblerService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CodexAppServerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path SCRATCH_BASE = Path.of(System.getProperty("java.io.tmpdir"), "awd-own-ai-plans");
    private static final String PYTHON3 = Files.isExecutable(Path.of("/opt/homebrew/bin/python3"))
            ? "/opt/homebrew/bin/python3" : "/usr/bin/python3";

    private Path testDir;
    private Path homeDir;
    private PlanPrograms planPrograms;
    private CodexAppServer server;

    @BeforeEach
    void setUp() throws IOException {
        Files.createDirectories(SCRATCH_BASE);
        testDir = SCRATCH_BASE.resolve("codex-" + UUID.randomUUID());
        homeDir = testDir.resolve("codex-home");
        Files.createDirectories(homeDir);
        planPrograms = new PlanPrograms();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.shutdown();
        }
        PlanProcessSupport.deleteQuietly(testDir);
    }

    private Path writeFakeCodex(String pythonBody) throws IOException {
        Path script = testDir.resolve("fake_codex.py");
        Files.writeString(script, pythonBody, StandardCharsets.UTF_8);
        return script;
    }

    private void registerFakeCodex(Path script) {
        registerFakeCodex(script, Map.of(), false);
    }

    private void registerFakeCodex(Path script, Map<String, String> env, boolean batch) {
        planPrograms.replaceAll(Map.of(
                PlanProvider.CHATGPT_PLAN,
                new PlanPrograms.ProgramInfo(
                        List.of(PYTHON3, "-u", script.toString()),
                        env,
                        batch,
                        homeDir.toString(),
                        "0.177.4",
                        PlanPrograms.PlanState.OK)
        ));
    }

    @Test
    void writesExactConfigTomlHandshakesListsModelsStreamsAndAutoDeclinesApprovals() throws Exception {
        Path recordFile = testDir.resolve("recorded.json");
        Path script = writeFakeCodex("""
                import json, os, sys

                recorded = {"argv": sys.argv[1:], "env_codex_home": os.environ.get("CODEX_HOME"),
                            "has_openai_key": "OPENAI_API_KEY" in os.environ, "requests": [], "approvals": []}
                def emit(obj):
                    sys.stdout.write(json.dumps(obj) + "\\n")
                    sys.stdout.flush()

                for raw in sys.stdin:
                    msg = json.loads(raw)
                    method = msg.get("method")
                    mid = msg.get("id")
                    if method is None and mid is not None:
                        recorded["approvals"].append(msg)
                        with open(r"%s", "w") as f:
                            json.dump(recorded, f)
                        continue
                    recorded["requests"].append(msg)
                    if method == "initialize":
                        emit({"id": mid, "result": {"server": "fake-codex"}})
                    elif method == "initialized":
                        pass
                    elif method == "model/list":
                        cursor = (msg.get("params") or {}).get("cursor")
                        if not cursor:
                            emit({"id": mid, "result": {
                                "data": [
                                    {"model": "gpt-6.2-sol", "displayName": "GPT-6.2 Sol", "isDefault": True, "inputModalities": ["text", "image"]},
                                    {"model": "hidden-m", "displayName": "Hidden", "hidden": True}
                                ],
                                "nextCursor": "p2"
                            }})
                        else:
                            emit({"id": mid, "result": {
                                "data": [{"model": "gpt-6-luna", "displayName": "GPT-6 Luna"}],
                                "nextCursor": None
                            }})
                    elif method == "thread/start":
                        emit({"id": mid, "result": {"thread": {"id": "thr_1"}}})
                        emit({"method": "thread/started", "params": {"thread": {"id": "thr_1"}}})
                    elif method == "thread/inject_items":
                        emit({"id": mid, "result": {}})
                    elif method == "turn/start":
                        emit({"id": mid, "result": {"turn": {"id": "turn_1", "status": "inProgress"}}})
                        emit({"method": "turn/started", "params": {"threadId": "thr_1", "turn": {"id": "turn_1"}}})
                        # Server-initiated approval request must be auto-declined!
                        emit({"id": 9001, "method": "item/commandExecution/requestApproval", "params": {"threadId": "thr_1"}})
                        emit({"method": "item/reasoning/summaryTextDelta", "params": {"threadId": "thr_1", "delta": "thinking..."}})
                        emit({"method": "item/agentMessage/delta", "params": {"threadId": "thr_1", "delta": "Hello "}})
                        emit({"method": "item/agentMessage/delta", "params": {"threadId": "thr_1", "delta": "world"}})
                        emit({"method": "thread/tokenUsage/updated", "params": {"threadId": "thr_1", "tokenUsage": {"last": {"inputTokens": 42, "outputTokens": 7}}}})
                        emit({"method": "turn/completed", "params": {"threadId": "thr_1", "turn": {"id": "turn_1", "status": "completed"}}})
                    with open(r"%s", "w") as f:
                        json.dump(recorded, f)
                """.formatted(recordFile.toString(), recordFile.toString()));

        registerFakeCodex(script);
        server = new CodexAppServer(planPrograms, Duration.ofSeconds(10), false);

        CodexAppServer.ModelCatalog catalog = server.listModels();
        assertEquals("gpt-6.2-sol", catalog.defaultModelId());
        assertEquals(2, catalog.models().size());
        assertTrue(catalog.models().get(0).vision());
        assertTrue(catalog.models().get(1).vision()); // missing inputModalities defaults to vision-capable

        // Verify config.toml content and owner-only permissions
        Path configToml = homeDir.resolve("config.toml");
        String toml = Files.readString(configToml, StandardCharsets.UTF_8);
        assertTrue(toml.contains("web_search = \"disabled\""));
        assertTrue(toml.contains("approval_policy = \"never\""));
        assertTrue(toml.contains("sandbox_mode = \"read-only\""));
        assertTrue(toml.contains("project_doc_max_bytes = 0"));
        assertTrue(toml.contains("include_permissions_instructions = false"));
        assertTrue(toml.contains("include_environment_context = false"));
        assertTrue(toml.contains("check_for_update_on_startup = false"));
        assertTrue(toml.contains("[agents]\nenabled = false"));
        assertTrue(toml.contains("[skills]\ninclude_instructions = false"));
        assertTrue(toml.contains("[analytics]\nenabled = false"));
        for (String feat : CodexAppServer.DISABLED_FEATURES) {
            assertTrue(toml.contains(feat + " = false"), "Missing disabled feature: " + feat);
        }
        assertFalse(toml.contains("code_mode_host"), "code_mode_host must NEVER be disabled");
        Set<PosixFilePermission> perms = Files.getPosixFilePermissions(configToml);
        assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms);

        String threadId = server.startThread(new CodexAppServer.ThreadStartRequest(
                "gpt-6.2-sol",
                "Stable" + ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR + "Volatile",
                "http://127.0.0.1:5269/internal/ai-plan/mcp",
                "awdp_secret_token"));
        assertEquals("thr_1", threadId);

        ObjectNode histItem = JSON.createObjectNode();
        histItem.put("type", "message");
        histItem.put("role", "assistant");
        histItem.putArray("content").addObject().put("type", "output_text").put("text", "prior");
        server.injectItems(threadId, List.of(histItem));

        StringBuilder text = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        AtomicInteger keepAlives = new AtomicInteger();
        AtomicReference<TokenUsage> usageRef = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);

        ObjectNode userInput = JSON.createObjectNode().put("type", "text").put("text", "Hi");
        server.startTurn(threadId, List.of(userInput), "gpt-6.2-sol", null, new CodexAppServer.TurnListener() {
            @Override public void onKeepAlive() { keepAlives.incrementAndGet(); }
            @Override public void onTextDelta(String delta) { text.append(delta); }
            @Override public void onReasoningDelta(String delta) { reasoning.append(delta); }
            @Override public void onCompleted(TokenUsage usage) { usageRef.set(usage); done.countDown(); }
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals("Hello world", text.toString());
        assertEquals("thinking...", reasoning.toString());
        assertTrue(keepAlives.get() >= 4);
        assertNotNull(usageRef.get());
        assertEquals(42, usageRef.get().inputTokenCount());
        assertEquals(7, usageRef.get().outputTokenCount());

        // Give fake codex a moment to receive the decline response for server request 9001
        Thread.sleep(150);
        var recorded = JSON.readTree(Files.readString(recordFile, StandardCharsets.UTF_8));
        assertEquals("app-server", recorded.path("argv").get(0).asText());
        assertEquals(1, recorded.path("argv").size());
        assertEquals(homeDir.toString(), recorded.path("env_codex_home").asText());
        assertFalse(recorded.path("has_openai_key").asBoolean());
        assertEquals("decline", recorded.path("approvals").get(0).path("result").asText());

        // Check thread/start payload stripped SYSTEM_VOLATILE_SEPARATOR and set required MCP fields
        String recordedStr = recorded.toString();
        assertFalse(recordedStr.contains(ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR));
        assertTrue(recordedStr.contains("\"clientInfo\":{\"name\":\"aiworkdeck\""));
        assertTrue(recordedStr.contains("\"tool_timeout_sec\":3600"));
        assertTrue(recordedStr.contains("\"required\":true"));
    }

    @Test
    void translatesEveryCodexErrorCodeWithoutLeakingRawErrorOrEmail() throws Exception {
        long futureReset = Instant.now().getEpochSecond() + 3600;
        Path script = writeFakeCodex("""
                import json, sys
                def emit(obj):
                    sys.stdout.write(json.dumps(obj) + "\\n")
                    sys.stdout.flush()
                for raw in sys.stdin:
                    msg = json.loads(raw)
                    method, mid = msg.get("method"), msg.get("id")
                    if method == "initialize":
                        emit({"id": mid, "result": {}})
                    elif method == "thread/start":
                        emit({"id": mid, "result": {"thread": {"id": "thr_err"}}})
                    elif method == "turn/start":
                        case = msg["params"]["input"][0]["text"]
                        emit({"id": mid, "result": {"turn": {"id": "t_" + case, "status": "inProgress"}}})
                        if case == "usage_limit":
                            emit({"method": "account/rateLimits/updated", "params": {
                                "rateLimits": {"limitId": "codex", "primary": {"usedPercent": 100, "resetsAt": %d}}
                            }})
                        info_map = {
                            "signed_out": "unauthorized",
                            "usage_limit": "usageLimitExceeded",
                            "rate_limited": "rateLimitExceeded",
                            "busy": "serverOverloaded",
                            "unreachable": {"httpConnectionFailed": {"httpStatusCode": None}},
                            "context": "contextWindowExceeded",
                            "model_unavailable": "modelNotFound",
                            "refused": "cyberPolicy",
                            "other": "badRequest"
                        }
                        emit({"method": "turn/completed", "params": {
                            "threadId": "thr_err",
                            "turn": {
                                "id": "t_" + case,
                                "status": "failed",
                                "error": {
                                    "message": "SECRET-EMAIL victim@example.com raw-body-token-123",
                                    "codexErrorInfo": info_map[case]
                                }
                            }
                        }})
                """.formatted(futureReset));

        registerFakeCodex(script);
        server = new CodexAppServer(planPrograms, Duration.ofSeconds(10), false);
        String threadId = server.startThread(new CodexAppServer.ThreadStartRequest("gpt-6.2-sol", "sys", null, null));

        Map<String, PlanErrorReason> cases = Map.of(
                "signed_out", PlanErrorReason.SIGNED_OUT,
                "usage_limit", PlanErrorReason.USAGE_LIMIT,
                "rate_limited", PlanErrorReason.RATE_LIMITED,
                "busy", PlanErrorReason.BUSY,
                "unreachable", PlanErrorReason.UNREACHABLE,
                "context", PlanErrorReason.CONTEXT,
                "model_unavailable", PlanErrorReason.MODEL_UNAVAILABLE,
                "refused", PlanErrorReason.REFUSED,
                "other", PlanErrorReason.OTHER
        );

        for (Map.Entry<String, PlanErrorReason> entry : cases.entrySet()) {
            AtomicReference<PlanErrorException> errRef = new AtomicReference<>();
            CountDownLatch latch = new CountDownLatch(1);
            server.startTurn(threadId, List.of(JSON.createObjectNode().put("type", "text").put("text", entry.getKey())),
                    "gpt-6.2-sol", null, new CodexAppServer.TurnListener() {
                        @Override public void onError(PlanErrorException error) { errRef.set(error); latch.countDown(); }
                    });
            assertTrue(latch.await(5, TimeUnit.SECONDS), "Timed out on case " + entry.getKey());
            PlanErrorException ex = errRef.get();
            assertNotNull(ex);
            assertEquals(entry.getValue(), ex.reason(), "Wrong reason for " + entry.getKey());
            assertFalse(ex.getMessage().contains("victim@example.com"));
            assertFalse(ex.getMessage().contains("raw-body-token-123"));
            if (entry.getValue() == PlanErrorReason.USAGE_LIMIT) {
                assertEquals(futureReset, ex.resetAtEpochSeconds());
                assertTrue(ex.taggedMessage().startsWith("AI_OWN_ACCOUNT:chatgpt-plan:usage_limit@" + futureReset + ": "));
            }
        }
    }

    @Test
    void handlesMidTurnCrashPartialJsonInterruptAndKillsEntireSubprocessTree() throws Exception {
        // 1. Mid-turn partial JSON + exit
        Path partialScript = writeFakeCodex("""
                import json, sys
                def emit(obj):
                    sys.stdout.write(json.dumps(obj) + "\\n")
                    sys.stdout.flush()
                for raw in sys.stdin:
                    msg = json.loads(raw)
                    method, mid = msg.get("method"), msg.get("id")
                    if method == "initialize":
                        emit({"id": mid, "result": {}})
                    elif method == "thread/start":
                        emit({"id": mid, "result": {"thread": {"id": "thr_p"}}})
                    elif method == "turn/start":
                        emit({"id": mid, "result": {"turn": {"id": "t_p", "status": "inProgress"}}})
                        sys.stdout.write('{"method":"item/agentMessage/delta","params":{"threadId":"thr_p","delta":"half')
                        sys.stdout.flush()
                        sys.exit(1)
                """);
        registerFakeCodex(partialScript);
        server = new CodexAppServer(planPrograms, Duration.ofSeconds(10), false);
        String tid = server.startThread(new CodexAppServer.ThreadStartRequest("gpt-6.2-sol", "sys", null, null));
        AtomicReference<PlanErrorException> partialErr = new AtomicReference<>();
        CountDownLatch partialLatch = new CountDownLatch(1);
        server.startTurn(tid, List.of(JSON.createObjectNode().put("type", "text").put("text", "go")),
                "gpt-6.2-sol", null, new CodexAppServer.TurnListener() {
                    @Override public void onError(PlanErrorException error) { partialErr.set(error); partialLatch.countDown(); }
                });
        assertTrue(partialLatch.await(5, TimeUnit.SECONDS));
        assertNotNull(partialErr.get());
        server.shutdown();

        // 2. Interrupt + grandchild subprocess tree termination on shutdown
        Path pidFile = testDir.resolve("grandchild.pid");
        Path treeScript = writeFakeCodex("""
                import json, subprocess, sys
                child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(60)"])
                with open(r"%s", "w") as f:
                    f.write(str(child.pid))
                def emit(obj):
                    sys.stdout.write(json.dumps(obj) + "\\n")
                    sys.stdout.flush()
                for raw in sys.stdin:
                    msg = json.loads(raw)
                    method, mid = msg.get("method"), msg.get("id")
                    if method == "initialize":
                        emit({"id": mid, "result": {}})
                    elif method == "thread/start":
                        emit({"id": mid, "result": {"thread": {"id": "thr_int"}}})
                    elif method == "turn/start":
                        emit({"id": mid, "result": {"turn": {"id": "t_int", "status": "inProgress"}}})
                    elif method == "turn/interrupt":
                        emit({"id": mid, "result": {}})
                        emit({"method": "turn/completed", "params": {"threadId": "thr_int", "turn": {"id": "t_int", "status": "interrupted"}}})
                """.formatted(pidFile.toString()));
        registerFakeCodex(treeScript);
        server = new CodexAppServer(planPrograms, Duration.ofSeconds(10), false);
        String tid2 = server.startThread(new CodexAppServer.ThreadStartRequest("gpt-6.2-sol", "sys", null, null));
        CountDownLatch interrupted = new CountDownLatch(1);
        CodexAppServer.TurnHandle handle = server.startTurn(
                tid2, List.of(JSON.createObjectNode().put("type", "text").put("text", "slow")),
                "gpt-6.2-sol", null, new CodexAppServer.TurnListener() {
                    @Override public void onInterrupted() { interrupted.countDown(); }
                });
        handle.interrupt();
        assertTrue(interrupted.await(5, TimeUnit.SECONDS));

        long grandchildPid = Long.parseLong(Files.readString(pidFile).trim());
        assertTrue(ProcessHandle.of(grandchildPid).map(ProcessHandle::isAlive).orElse(false),
                "Grandchild sleeper should be alive before shutdown");

        // Identical hand-over with restart:["chatgpt-plan"] (re-login / account switch) MUST kill the shared server AND its grandchild!
        planPrograms.replaceAll(Map.of(
                PlanProvider.CHATGPT_PLAN,
                new PlanPrograms.ProgramInfo(List.of(PYTHON3, "-u", treeScript.toString()), homeDir.toString(),
                        "0.177.4", PlanPrograms.PlanState.OK)
        ), java.util.Set.of(PlanProvider.CHATGPT_PLAN));
        assertFalse(server.isRunning());
        assertFalse(ProcessHandle.of(grandchildPid).map(ProcessHandle::isAlive).orElse(false),
                "Grandchild process must be terminated on identical plan hand-over / shutdown");
    }

    @Test
    void killsOrphanedGrandchildEvenWhenRootProcessExitsFirst() throws Exception {
        Path pidFile = testDir.resolve("orphan-codex.pid");
        Path script = writeFakeCodex("""
                import json, subprocess, sys
                child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(60)"])
                with open(r"%s", "w") as f:
                    f.write(str(child.pid))
                def emit(obj):
                    sys.stdout.write(json.dumps(obj) + "\\n")
                    sys.stdout.flush()
                for raw in sys.stdin:
                    msg = json.loads(raw)
                    method, mid = msg.get("method"), msg.get("id")
                    if method == "initialize":
                        emit({"id": mid, "result": {}})
                    elif method == "thread/start":
                        emit({"id": mid, "result": {"thread": {"id": "thr_orphan"}}})
                    elif method == "turn/start":
                        emit({"id": mid, "result": {"turn": {"id": "t_orphan", "status": "inProgress"}}})
                        # Root exits FIRST while grandchild sleeper is still alive!
                        sys.exit(1)
                """.formatted(pidFile.toString()));
        registerFakeCodex(script);
        server = new CodexAppServer(planPrograms, Duration.ofSeconds(10), false);
        String tid = server.startThread(new CodexAppServer.ThreadStartRequest("gpt-6.2-sol", "sys", null, null));
        CountDownLatch errLatch = new CountDownLatch(1);
        server.startTurn(tid, List.of(JSON.createObjectNode().put("type", "text").put("text", "boom")),
                "gpt-6.2-sol", null, new CodexAppServer.TurnListener() {
                    @Override public void onError(PlanErrorException error) { errLatch.countDown(); }
                });
        assertTrue(errLatch.await(5, TimeUnit.SECONDS));
        long orphanPid = Long.parseLong(Files.readString(pidFile).trim());
        assertFalse(ProcessHandle.of(orphanPid).map(ProcessHandle::isAlive).orElse(false),
                "Orphaned grandchild in process group must be terminated even after root exited first");
    }

    @Test
    void buildsSafeWindowsCommandsRejectsBatchMetacharactersAndScrubsEnv() {
        List<String> exeCmd = CodexAppServer.buildLaunchCommand(
                List.of("C:\\Users\\律师 张\\AppData\\Local\\Programs\\OpenAI\\Codex\\bin\\codex.exe"), false, true);
        assertEquals(List.of("C:\\Users\\律师 张\\AppData\\Local\\Programs\\OpenAI\\Codex\\bin\\codex.exe", "app-server"), exeCmd);

        List<String> cmdWrapper = CodexAppServer.buildLaunchCommand(
                List.of("C:\\Program Files\\Codex Tools\\codex.cmd"), true, true);
        assertEquals("cmd.exe", cmdWrapper.get(0));
        assertEquals("/d", cmdWrapper.get(1));
        assertEquals("/s", cmdWrapper.get(2));
        assertEquals("/c", cmdWrapper.get(3));
        assertTrue(cmdWrapper.get(4).contains("\"C:\\Program Files\\Codex Tools\\codex.cmd\" app-server"));

        // batch:true must reject every forbidden metacharacter (& | < > ^ " % !) -> BROKEN at launch
        for (String bad : new String[]{"&", "|", "<", ">", "^", "\"", "%", "!"}) {
            assertThrows(IllegalArgumentException.class, () -> CodexAppServer.buildLaunchCommand(
                    List.of("C:\\Program Files\\Codex" + bad + "Tools\\codex.cmd"), true, true),
                    "Should reject batch metacharacter: " + bad);
        }

        // Relative command rejected
        assertThrows(IllegalArgumentException.class,
                () -> CodexAppServer.buildLaunchCommand(List.of("codex"), false, false));

        // Env scrubbing keeps CODEX_CA_CERTIFICATE & CLAUDE_CODE_GIT_BASH_PATH, scrubs OPENAI_* & CLAUDE_SECURESTORAGE_CONFIG_DIR
        assertFalse(PlanProcessSupport.shouldScrubEnvKey("CODEX_CA_CERTIFICATE"));
        assertFalse(PlanProcessSupport.shouldScrubEnvKey("CLAUDE_CODE_GIT_BASH_PATH"));
        assertTrue(PlanProcessSupport.shouldScrubEnvKey("OPENAI_BASE_URL"));
        assertTrue(PlanProcessSupport.shouldScrubEnvKey("CLAUDE_SECURESTORAGE_CONFIG_DIR"));
        assertTrue(PlanProcessSupport.shouldScrubEnvKey("CODEX_HOME"));
    }
}
