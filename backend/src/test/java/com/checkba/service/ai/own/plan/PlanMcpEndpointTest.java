// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class PlanMcpEndpointTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static ToolSpecification sampleTool(String name) {
        return ToolSpecification.builder()
                .name(name)
                .description("Test tool " + name)
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("path", "File path")
                        .required("path")
                        .build())
                .build();
    }

    @Test
    void rejectsNonLoopbackOriginHeaderAndInvalidOrRevokedTokens() throws Exception {
        PlanMcpRegistry registry = new PlanMcpRegistry();
        PlanMcpEndpoint endpoint = new PlanMcpEndpoint(registry, JSON, Duration.ofSeconds(5));
        AtomicInteger callbackCalls = new AtomicInteger();

        PlanMcpRegistry.Session session = registry.registerSession(
                "conv-1", 10L, 20L, List.of(sampleTool("read_doc")),
                inv -> {
                    callbackCalls.incrementAndGet();
                    inv.future().complete(new PlanMcpRegistry.PlanToolResult("ok", false));
                });
        assertTrue(registry.verifyToken(session.token()));
        assertFalse(session.toString().contains(session.token()));

        byte[] ping = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}".getBytes(StandardCharsets.UTF_8);
        String validAuth = "Bearer " + session.token();

        // Non-loopback peer -> 403
        assertEquals(403, endpoint.handlePost("192.168.1.50", null, validAuth, null, ping).status());
        // Origin present -> 403
        assertEquals(403, endpoint.handlePost("127.0.0.1", "http://evil.example", validAuth, null, ping).status());
        assertEquals(403, endpoint.handlePost("127.0.0.1", "http://127.0.0.1:5269", validAuth, null, ping).status());
        // Missing / wrong token -> 401
        assertEquals(401, endpoint.handlePost("127.0.0.1", null, null, null, ping).status());
        assertEquals(401, endpoint.handlePost("127.0.0.1", null, "Basic abc", null, ping).status());
        assertEquals(401, endpoint.handlePost("127.0.0.1", null, "Bearer awdp_wrong", null, ping).status());
        // Valid loopback without Origin -> 200
        assertEquals(200, endpoint.handlePost("127.0.0.1", null, validAuth, null, ping).status());
        assertEquals(200, endpoint.handlePost("::1", null, validAuth, null, ping).status());
        // GET / DELETE -> 405 Allow: POST
        var unsupported = endpoint.unsupported();
        assertEquals(405, unsupported.getStatusCode().value());
        assertEquals("POST", unsupported.getHeaders().getFirst("Allow"));

        // Revoke session -> immediately rejected with 401
        registry.revokeConversation("conv-1");
        assertFalse(registry.verifyToken(session.token()));
        assertEquals(401, endpoint.handlePost("127.0.0.1", null, validAuth, null, ping).status());
        assertEquals(0, callbackCalls.get());
    }

    @Test
    void enforcesConversationIsolationAndNeverExecutesToolsItself() throws Exception {
        PlanMcpRegistry registry = new PlanMcpRegistry();
        PlanMcpEndpoint endpoint = new PlanMcpEndpoint(registry, JSON, Duration.ofSeconds(5));

        AtomicReference<PlanMcpRegistry.PlanToolInvocation> capturedA = new AtomicReference<>();
        CountDownLatch arrivedA = new CountDownLatch(1);
        AtomicInteger callsB = new AtomicInteger();

        PlanMcpRegistry.Session sessionA = registry.registerSession(
                "conv-A", 101L, 501L, List.of(sampleTool("tool_a")),
                inv -> {
                    capturedA.set(inv);
                    arrivedA.countDown();
                });
        PlanMcpRegistry.Session sessionB = registry.registerSession(
                "conv-B", 202L, 502L, List.of(sampleTool("tool_b")),
                inv -> {
                    callsB.incrementAndGet();
                    inv.future().complete(new PlanMcpRegistry.PlanToolResult("b-ok", false));
                });

        // Initialize returns Mcp-Session-Id bound to session A
        byte[] initReq = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}"
                .getBytes(StandardCharsets.UTF_8);
        var initReply = endpoint.handlePost("127.0.0.1", null, "Bearer " + sessionA.token(), null, initReq);
        assertEquals(200, initReply.status());
        assertEquals(sessionA.mcpSessionId(), initReply.headers().get(PlanMcpEndpoint.SESSION_HEADER));

        // Cross-conversation Mcp-Session-Id -> 403
        byte[] listReq = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}".getBytes(StandardCharsets.UTF_8);
        assertEquals(403, endpoint.handlePost(
                "127.0.0.1", null, "Bearer " + sessionA.token(), sessionB.mcpSessionId(), listReq).status());

        // tools/list for A sees ONLY tool_a
        var listReplyA = endpoint.handlePost(
                "127.0.0.1", null, "Bearer " + sessionA.token(), sessionA.mcpSessionId(), listReq);
        assertEquals(200, listReplyA.status());
        String listJsonA = JSON.writeValueAsString(listReplyA.body());
        assertTrue(listJsonA.contains("\"tool_a\""));
        assertFalse(listJsonA.contains("\"tool_b\""));

        // Session A calling tool_b (not offered to A) returns isError=true without calling bridge A or B
        byte[] callBFromA = """
                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"tool_b","arguments":{"path":"x"}}}
                """.getBytes(StandardCharsets.UTF_8);
        var wrongToolReply = endpoint.handlePost(
                "127.0.0.1", null, "Bearer " + sessionA.token(), sessionA.mcpSessionId(), callBFromA);
        assertEquals(200, wrongToolReply.status());
        assertTrue(JSON.writeValueAsString(wrongToolReply.body()).contains("\"isError\":true"));
        assertNull(capturedA.get());
        assertEquals(0, callsB.get());

        // Cross-conversation _meta scope -> 403
        byte[] crossMeta = """
                {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"tool_a","arguments":{"path":"x"},"_meta":{"conversationId":"conv-B"}}}
                """.getBytes(StandardCharsets.UTF_8);
        assertEquals(403, endpoint.handlePost(
                "127.0.0.1", null, "Bearer " + sessionA.token(), sessionA.mcpSessionId(), crossMeta).status());
        assertNull(capturedA.get());

        // Valid tools/call on A suspends until the external orchestrator loop resolves its CompletableFuture!
        byte[] callA = """
                {"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"tool_a","arguments":{"path":"contract.docx"},"_meta":{"claudecode/toolUseId":"toolu_123"}}}
                """.getBytes(StandardCharsets.UTF_8);
        var exec = Executors.newSingleThreadExecutor();
        try {
            Future<PlanMcpEndpoint.HttpReply> pendingHttp = exec.submit(() ->
                    endpoint.handlePost("127.0.0.1", null, "Bearer " + sessionA.token(), sessionA.mcpSessionId(), callA));
            assertTrue(arrivedA.await(2, TimeUnit.SECONDS));
            // Endpoint must NOT have resolved the call on its own!
            assertFalse(pendingHttp.isDone());

            PlanMcpRegistry.PlanToolInvocation inv = capturedA.get();
            assertEquals("conv-A", inv.conversationId());
            assertEquals(101L, inv.userId());
            assertEquals(501L, inv.projectId());
            assertEquals("tool_a", inv.toolName());
            assertEquals("{\"path\":\"contract.docx\"}", inv.argumentsJson());
            assertEquals("toolu_123", inv.callerToolUseId());
            assertFalse(inv.toString().contains("contract.docx"));

            // Now simulate orchestrator completing the tool after policy/confirmation checks
            inv.future().complete(new PlanMcpRegistry.PlanToolResult("clause-3-text", false));
            PlanMcpEndpoint.HttpReply finalReply = pendingHttp.get(2, TimeUnit.SECONDS);
            assertEquals(200, finalReply.status());
            String respJson = JSON.writeValueAsString(finalReply.body());
            assertTrue(respJson.contains("clause-3-text"));
            assertTrue(respJson.contains("\"isError\":false"));
            assertEquals(0, callsB.get());
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    void revokingSessionUnblocksInFlightToolCallImmediately() throws Exception {
        PlanMcpRegistry registry = new PlanMcpRegistry();
        PlanMcpEndpoint endpoint = new PlanMcpEndpoint(registry, JSON, Duration.ofSeconds(30));
        CountDownLatch arrived = new CountDownLatch(1);
        PlanMcpRegistry.Session session = registry.registerSession(
                "conv-revoke", 1L, 2L, List.of(sampleTool("slow_tool")),
                inv -> arrived.countDown());

        byte[] call = """
                {"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"slow_tool","arguments":{"path":"a"}}}
                """.getBytes(StandardCharsets.UTF_8);
        var exec = Executors.newSingleThreadExecutor();
        try {
            Future<PlanMcpEndpoint.HttpReply> pending = exec.submit(() ->
                    endpoint.handlePost("127.0.0.1", null, "Bearer " + session.token(), null, call));
            assertTrue(arrived.await(2, TimeUnit.SECONDS));
            assertFalse(pending.isDone());

            registry.revokeSession(session);
            PlanMcpEndpoint.HttpReply reply = pending.get(2, TimeUnit.SECONDS);
            assertEquals(200, reply.status());
            assertTrue(JSON.writeValueAsString(reply.body()).contains("\"isError\":true"));
        } finally {
            exec.shutdownNow();
        }
    }
}
