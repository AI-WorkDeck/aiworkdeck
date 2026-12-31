// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.checkba.service.ai.ContextAssemblerService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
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

class ClaudeProcessTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path SCRATCH_BASE = Path.of(System.getProperty("java.io.tmpdir"), "awd-own-ai-plans");
    private static final String PYTHON3 = Files.isExecutable(Path.of("/opt/homebrew/bin/python3"))
            ? "/opt/homebrew/bin/python3" : "/usr/bin/python3";

    private Path testDir;
    private Path homeDir;
    private PlanPrograms planPrograms;
    private ClaudeProcess claudeProcess;

    @BeforeEach
    void setUp() throws IOException {
        Files.createDirectories(SCRATCH_BASE);
        testDir = SCRATCH_BASE.resolve("claude-" + UUID.randomUUID());
        homeDir = testDir.resolve("claude-home");
        Files.createDirectories(homeDir);
        planPrograms = new PlanPrograms();
        claudeProcess = new ClaudeProcess(planPrograms, false);
    }

    @AfterEach
    void tearDown() {
        if (claudeProcess != null) {
            claudeProcess.stopAll();
        }
        PlanProcessSupport.deleteQuietly(testDir);
    }

    private Path writeFakeClaude(String pythonBody) throws IOException {
        Path script = testDir.resolve("fake_claude.py");
        Files.writeString(script, pythonBody, StandardCharsets.UTF_8);
        return script;
    }

    private void registerFakeClaude(Path script) {
        registerFakeClaude(script, Map.of("NODE_PATH", "/custom/node/modules"), false);
    }

    private void registerFakeClaude(Path script, Map<String, String> env, boolean batch) {
        planPrograms.replaceAll(Map.of(
                PlanProvider.CLAUDE_PLAN,
                new PlanPrograms.ProgramInfo(
                        List.of(PYTHON3, "-u", script.toString()),
                        env,
                        batch,
                        homeDir.toString(),
                        "2.1.355",
                        PlanPrograms.PlanState.OK)
        ));
    }

    @Test
    void launchesWithRequiredFlagsPrivateTempFilesTokenOnlyInEnvAndStreamsEventsAndToolUses() throws Exception {
        Path auditFile = testDir.resolve("audit.json");
        Path script = writeFakeClaude("""
                import json, os, stat, sys

                args = sys.argv[1:]
                def arg_after(flag):
                    idx = args.index(flag)
                    return args[idx + 1]

                mcp_path = arg_after("--mcp-config")
                settings_path = arg_after("--settings")
                sys_path = arg_after("--system-prompt-file")

                audit = {
                    "args": args,
                    "mcp_config": open(mcp_path).read(),
                    "settings": open(settings_path).read(),
                    "system_prompt": open(sys_path).read(),
                    "mcp_mode": oct(stat.S_IMODE(os.stat(mcp_path).st_mode)),
                    "env_config_dir": os.environ.get("CLAUDE_CONFIG_DIR"),
                    "env_tool_search": os.environ.get("ENABLE_TOOL_SEARCH"),
                    "env_mcp_timeout": os.environ.get("MCP_TOOL_TIMEOUT"),
                    "env_auto_memory": os.environ.get("CLAUDE_CODE_DISABLE_AUTO_MEMORY"),
                    "env_nonessential": os.environ.get("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC"),
                    "env_mcp_token": os.environ.get("AWD_MCP_TOKEN"),
                    "env_node_path": os.environ.get("NODE_PATH"),
                    "has_anthropic_key": "ANTHROPIC_API_KEY" in os.environ
                }
                with open(r"%s", "w") as f:
                    json.dump(audit, f)

                def emit(obj):
                    sys.stdout.write(json.dumps(obj) + "\\n")
                    sys.stdout.flush()

                emit({"type": "system", "subtype": "init"})
                line = sys.stdin.readline()
                emit({"type": "stream_event", "event": {"type": "ping"}})
                emit({"type": "stream_event", "event": {"type": "message_start", "message": {"usage": {"input_tokens": 11}}}})
                emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "thinking_delta", "thinking": "plan..."}}})
                emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "Checking."}}})
                emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "input_json_delta", "partial_json": "{\\"id\\":1}"}}})
                emit({"type": "assistant", "message": {
                    "stop_reason": "tool_use",
                    "content": [
                        {"type": "text", "text": "Checking."},
                        {"type": "tool_use", "id": "toolu_1", "name": "mcp__awd__read_file", "input": {"id": 1}},
                        {"type": "tool_use", "id": "toolu_2", "name": "mcp__awd__read_file", "input": {"id": 2}}
                    ]
                }})
                # Truncated tool call with stop_reason=max_tokens must NEVER be emitted!
                emit({"type": "assistant", "message": {
                    "stop_reason": "max_tokens",
                    "content": [
                        {"type": "tool_use", "id": "toolu_trunc", "name": "mcp__awd__delete_file", "input": {"id": 99}}
                    ]
                }})
                emit({"type": "stream_event", "event": {"type": "message_delta", "usage": {"output_tokens": 23}}})
                emit({"type": "result", "subtype": "success", "is_error": False})
                """.formatted(auditFile.toString()));

        registerFakeClaude(script);

        StringBuilder text = new StringBuilder();
        StringBuilder thinking = new StringBuilder();
        AtomicInteger keepAlives = new AtomicInteger();
        AtomicInteger toolDeltas = new AtomicInteger();
        List<List<ClaudeProcess.DeclaredToolUse>> batches = new ArrayList<>();
        AtomicReference<TokenUsage> usageRef = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);

        String secretMcpToken = "awdp_NEVER_ON_DISK_TOKEN_999";
        ClaudeProcess.Instance inst = claudeProcess.launch(
                new ClaudeProcess.LaunchRequest(
                        "claude-opus-5-6",
                        "PartA" + ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR + "PartB",
                        "http://127.0.0.1:5269/internal/ai-plan/mcp",
                        secretMcpToken),
                new ClaudeProcess.EventListener() {
                    @Override public void onKeepAlive() { keepAlives.incrementAndGet(); }
                    @Override public void onTextDelta(String delta) { text.append(delta); }
                    @Override public void onReasoningDelta(String delta) { thinking.append(delta); }
                    @Override public void onToolCallDelta() { toolDeltas.incrementAndGet(); }
                    @Override public void onAssistantToolUseBatch(List<ClaudeProcess.DeclaredToolUse> toolUses) { batches.add(toolUses); }
                    @Override public void onCompleted(TokenUsage usage) { usageRef.set(usage); done.countDown(); }
                });
        Path tempDir = inst.tempDir();

        ArrayNode content = JSON.createArrayNode();
        content.addObject().put("type", "text").put("text", "Inspect");
        inst.sendUserMessage(content);

        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals("Checking.", text.toString()); // streamed once, not duplicated by assistant frame
        assertEquals("plan...", thinking.toString());
        assertTrue(keepAlives.get() >= 5);
        assertEquals(1, toolDeltas.get());
        assertEquals(1, batches.size(), "Truncated max_tokens batch must not be emitted");
        assertEquals(2, batches.get(0).size());
        assertEquals("toolu_1", batches.get(0).get(0).id());
        assertEquals("read_file", batches.get(0).get(0).toolName());
        assertEquals("read_file", batches.get(0).get(1).toolName());
        assertNotNull(usageRef.get());
        assertEquals(11, usageRef.get().inputTokenCount());
        assertEquals(23, usageRef.get().outputTokenCount());

        // Wait briefly for stdout EOF cleanup of tempDir
        long deadline = System.currentTimeMillis() + 3000;
        while (Files.exists(tempDir) && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        assertFalse(Files.exists(tempDir), "Temp dir must be deleted after process exits");

        var audit = JSON.readTree(Files.readString(auditFile, StandardCharsets.UTF_8));
        List<String> args = new ArrayList<>();
        audit.path("args").forEach(n -> args.add(n.asText()));
        assertTrue(args.contains("-p"));
        assertTrue(args.contains("--strict-mcp-config"));
        assertTrue(args.contains("--disable-slash-commands"));
        assertTrue(args.contains("--no-chrome"));
        assertTrue(args.contains("--no-session-persistence"));
        assertTrue(args.contains("--allowedTools"));
        assertFalse(args.contains("--fallback-model"), "Never pass --fallback-model");

        String mcpJson = audit.path("mcp_config").asText();
        assertTrue(mcpJson.contains("${AWD_MCP_TOKEN}"), "mcp-config.json must use env placeholder");
        assertFalse(mcpJson.contains(secretMcpToken), "Actual MCP token must NEVER be written to disk");
        assertEquals("{\"disableAllHooks\":true}", audit.path("settings").asText());
        assertEquals("PartAPartB", audit.path("system_prompt").asText());
        assertEquals("0o600", audit.path("mcp_mode").asText());
        assertEquals(homeDir.toString(), audit.path("env_config_dir").asText());
        assertEquals("false", audit.path("env_tool_search").asText());
        assertEquals("3600000", audit.path("env_mcp_timeout").asText());
        assertEquals("1", audit.path("env_auto_memory").asText());
        assertEquals("1", audit.path("env_nonessential").asText());
        assertEquals(secretMcpToken, audit.path("env_mcp_token").asText());
        assertEquals("/custom/node/modules", audit.path("env_node_path").asText());
        assertFalse(audit.path("has_anthropic_key").asBoolean());
    }

    @Test
    void translatesEveryClaudeErrorCodeAndManagedMcpFailureWithoutLeakingSecrets() throws Exception {
        long resetSec = Instant.now().getEpochSecond() + 7200;
        Map<String, String> scenarios = Map.of(
                "signed_out", """
                        emit({"type":"system","subtype":"init"})
                        emit({"type":"assistant","error":"authentication_failed","message":{"content":[{"type":"text","text":"Not logged in secret@example.com"}]}})
                        emit({"type":"result","is_error":True,"result":"Not logged in secret@example.com"})
                        """,
                "usage_limit", """
                        emit({"type":"system","subtype":"init"})
                        emit({"type":"rate_limit_event","rate_limit_info":{"status":"rejected","resetsAt":%d}})
                        emit({"type":"result","is_error":True,"api_error_status":429,"result":"API Error: 429 limit secret@example.com"})
                        """.formatted(resetSec),
                "rate_limited", """
                        emit({"type":"system","subtype":"init"})
                        emit({"type":"result","is_error":True,"api_error_status":429,"result":"API Error: 429 rate limit"})
                        """,
                "busy", """
                        emit({"type":"system","subtype":"init"})
                        emit({"type":"result","is_error":True,"api_error_status":529,"result":"overloaded_error"})
                        """,
                "unreachable", """
                        emit({"type":"system","subtype":"init"})
                        emit({"type":"result","is_error":True,"result":"fetch failed ECONNREFUSED"})
                        """,
                "context", """
                        emit({"type":"system","subtype":"init"})
                        emit({"type":"result","is_error":True,"api_error_status":413,"result":"prompt is too long"})
                        """,
                "model_unavailable", """
                        emit({"type":"system","subtype":"init"})
                        emit({"type":"assistant","error":"model_not_found","message":{"content":[]}})
                        emit({"type":"result","is_error":True,"result":"model_not_found"})
                        """,
                "refused", """
                        emit({"type":"system","subtype":"init"})
                        emit({"type":"result","is_error":True,"result":"content_policy refusal"})
                        """,
                "managed_mcp", """
                        sys.stderr.write("Error: managed-mcp.json blocks --strict-mcp-config\\n")
                        sys.stderr.flush()
                        sys.exit(1)
                        """,
                "broken_startup", """
                        sys.exit(127)
                        """
        );

        Map<String, PlanErrorReason> expected = Map.of(
                "signed_out", PlanErrorReason.SIGNED_OUT,
                "usage_limit", PlanErrorReason.USAGE_LIMIT,
                "rate_limited", PlanErrorReason.RATE_LIMITED,
                "busy", PlanErrorReason.BUSY,
                "unreachable", PlanErrorReason.UNREACHABLE,
                "context", PlanErrorReason.CONTEXT,
                "model_unavailable", PlanErrorReason.MODEL_UNAVAILABLE,
                "refused", PlanErrorReason.REFUSED,
                "managed_mcp", PlanErrorReason.OTHER,
                "broken_startup", PlanErrorReason.BROKEN
        );

        for (Map.Entry<String, String> entry : scenarios.entrySet()) {
            Path script = writeFakeClaude("import json, sys\ndef emit(o):\n  sys.stdout.write(json.dumps(o)+'\\n'); sys.stdout.flush()\n"
                    + entry.getValue());
            registerFakeClaude(script);

            AtomicReference<PlanErrorException> errRef = new AtomicReference<>();
            CountDownLatch latch = new CountDownLatch(1);
            claudeProcess.launch(
                    new ClaudeProcess.LaunchRequest("claude-opus-5-6", "sys", null, null),
                    new ClaudeProcess.EventListener() {
                        @Override public void onError(PlanErrorException error) { errRef.set(error); latch.countDown(); }
                    });
            assertTrue(latch.await(5, TimeUnit.SECONDS), "Timed out on " + entry.getKey());
            PlanErrorException ex = errRef.get();
            assertNotNull(ex);
            assertEquals(expected.get(entry.getKey()), ex.reason(), "Wrong reason for " + entry.getKey());
            assertFalse(ex.getMessage().contains("secret@example.com"));
            if (entry.getKey().equals("usage_limit")) {
                assertEquals(resetSec, ex.resetAtEpochSeconds());
                assertTrue(ex.taggedMessage().startsWith("AI_OWN_ACCOUNT:claude-plan:usage_limit@" + resetSec + ": "));
            }
        }
    }

    @Test
    void handlesPartialJsonStopAndKillsGrandchildProcessTree() throws Exception {
        // 1. Partial JSON mid-turn
        Path partialScript = writeFakeClaude("""
                import json, sys
                sys.stdout.write(json.dumps({"type": "system", "subtype": "init"}) + "\\n")
                sys.stdout.write('{"type":"stream_event","event":{"type":"content_block_delta"')
                sys.stdout.flush()
                sys.exit(0)
                """);
        registerFakeClaude(partialScript);
        AtomicReference<PlanErrorException> partialErr = new AtomicReference<>();
        CountDownLatch partialLatch = new CountDownLatch(1);
        claudeProcess.launch(
                new ClaudeProcess.LaunchRequest("claude-opus-5-6", "sys", null, null),
                new ClaudeProcess.EventListener() {
                    @Override public void onError(PlanErrorException error) { partialErr.set(error); partialLatch.countDown(); }
                });
        assertTrue(partialLatch.await(5, TimeUnit.SECONDS));
        assertEquals(PlanErrorReason.OTHER, partialErr.get().reason());

        // 2. Stop kills root + grandchild sleeper + deletes temp dir
        Path pidFile = testDir.resolve("claude-grandchild.pid");
        Path treeScript = writeFakeClaude("""
                import json, subprocess, sys, time
                child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(60)"])
                with open(r"%s", "w") as f:
                    f.write(str(child.pid))
                sys.stdout.write(json.dumps({"type": "system", "subtype": "init"}) + "\\n")
                sys.stdout.flush()
                time.sleep(60)
                """.formatted(pidFile.toString()));
        registerFakeClaude(treeScript);

        CountDownLatch ready = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        ClaudeProcess.Instance inst = claudeProcess.launch(
                new ClaudeProcess.LaunchRequest("claude-opus-5-6", "sys", null, null),
                new ClaudeProcess.EventListener() {
                    @Override public void onKeepAlive() { ready.countDown(); }
                    @Override public void onCancelled() { cancelled.countDown(); }
                });
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        Path tempDir = inst.tempDir();
        long grandchildPid = Long.parseLong(Files.readString(pidFile).trim());
        assertTrue(ProcessHandle.of(grandchildPid).map(ProcessHandle::isAlive).orElse(false));

        inst.stop();
        assertTrue(cancelled.await(5, TimeUnit.SECONDS));
        assertFalse(ProcessHandle.of(grandchildPid).map(ProcessHandle::isAlive).orElse(false),
                "Grandchild sleeper must be killed when ClaudeProcess stops");
        assertFalse(Files.exists(tempDir), "Temp dir must be removed on stop");
        assertEquals(0, claudeProcess.liveCount());

        // 3. Root process exits first while grandchild still holds stdout open -> process group still reaped!
        Path orphanPidFile = testDir.resolve("claude-orphan.pid");
        Path orphanScript = writeFakeClaude("""
                import json, subprocess, sys
                child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(60)"])
                with open(r"%s", "w") as f:
                    f.write(str(child.pid))
                sys.stdout.write(json.dumps({"type": "system", "subtype": "init"}) + "\\n")
                sys.stdout.flush()
                sys.exit(1)
                """.formatted(orphanPidFile.toString()));
        registerFakeClaude(orphanScript);
        CountDownLatch orphanErr = new CountDownLatch(1);
        ClaudeProcess.Instance orphanInst = claudeProcess.launch(
                new ClaudeProcess.LaunchRequest("claude-opus-5-6", "sys", null, null),
                new ClaudeProcess.EventListener() {
                    @Override public void onError(PlanErrorException error) { orphanErr.countDown(); }
                });
        Path orphanTempDir = orphanInst.tempDir();
        assertTrue(orphanErr.await(5, TimeUnit.SECONDS));
        long orphanPid = Long.parseLong(Files.readString(orphanPidFile).trim());
        assertFalse(ProcessHandle.of(orphanPid).map(ProcessHandle::isAlive).orElse(false),
                "Orphaned grandchild must be reaped even when Claude root exits first");
        assertFalse(Files.exists(orphanTempDir));
    }

    @Test
    void buildsSafeWindowsArgumentsAndRejectsBatchMetacharactersAsBroken() {
        List<String> cmd = ClaudeProcess.buildLaunchCommand(
                List.of("C:\\Users\\律师 张\\AppData\\Roaming\\npm\\claude.cmd"),
                "claude-opus-5-6",
                Path.of("C:\\Users\\律师 张\\mcp-config.json"),
                Path.of("C:\\Users\\律师 张\\settings.json"),
                Path.of("C:\\Users\\律师 张\\system-prompt.txt"),
                true,
                true,
                true);
        assertEquals("cmd.exe", cmd.get(0));
        assertEquals("/d", cmd.get(1));
        assertEquals("/s", cmd.get(2));
        assertEquals("/c", cmd.get(3));
        String line = cmd.get(4);
        assertTrue(line.contains("--tools \"\""));
        assertTrue(line.contains("--setting-sources \"\""));
        assertTrue(line.contains("--allowedTools mcp__awd"));
        assertFalse(line.contains("--fallback-model"));
        assertTrue(line.contains("律师 张"));

        // batch:true with forbidden metacharacter -> launch throws PlanErrorException(BROKEN)
        planPrograms.replaceAll(Map.of(
                PlanProvider.CLAUDE_PLAN,
                new PlanPrograms.ProgramInfo(
                        List.of("C:\\Users\\A&B\\claude.cmd"),
                        Map.of(),
                        true,
                        homeDir.toString(),
                        "2.1.355",
                        PlanPrograms.PlanState.OK)
        ));
        PlanErrorException broken = assertThrows(PlanErrorException.class, () ->
                claudeProcess.launch(
                        new ClaudeProcess.LaunchRequest("claude-opus-5-6", "sys", null, null),
                        new ClaudeProcess.EventListener() {}));
        assertEquals(PlanErrorReason.BROKEN, broken.reason());
    }
}
