// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.checkba.util.ProductIdentity;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonSchemaElementHelper;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Internal MCP Streamable HTTP endpoint ({@code POST /internal/ai-plan/mcp}) used exclusively by
 * locally launched subscription CLIs (Codex app-server / Claude Code).
 *
 * <p><strong>Invariant:</strong> this endpoint NEVER executes tools itself. Every {@code tools/call}
 * is handed back to the active {@link PlanMcpRegistry.Session} bridge so {@code AgentOrchestrator}
 * runs {@code ToolAccessPolicy}, {@code confirmationGate}, and {@code ToolRegistry.execute} unchanged.
 *
 * <p>Security boundaries:
 * <ul>
 *   <li>Only active in {@code security.local-mode=true}.</li>
 *   <li>Rejects non-loopback peers and any request carrying an {@code Origin} header (HTTP 403).</li>
 *   <li>Requires a per-conversation random Bearer token issued by {@link PlanMcpRegistry} (HTTP 401).</li>
 *   <li>Rejects cross-conversation {@code Mcp-Session-Id} headers and mismatched {@code _meta} scopes.</li>
 *   <li>Never logs tokens, user emails, tool arguments, or tool output text.</li>
 * </ul>
 */
@RestController
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
@Slf4j
public class PlanMcpEndpoint {

    public static final String PATH = "/internal/ai-plan/mcp";
    static final String SESSION_HEADER = "Mcp-Session-Id";
    static final int MAX_BODY_BYTES = 16 * 1024 * 1024;
    static final Duration DEFAULT_TOOL_WAIT_TIMEOUT = Duration.ofSeconds(3600);
    static final List<String> SUPPORTED_PROTOCOL_VERSIONS = List.of("2025-06-18", "2025-03-26", "2024-11-05");

    private final PlanMcpRegistry registry;
    private final ObjectMapper objectMapper;
    private final long toolWaitTimeoutMs;
    private final AtomicInteger localPort = new AtomicInteger(-1);

    @Autowired
    public PlanMcpEndpoint(PlanMcpRegistry registry, ObjectMapper objectMapper) {
        this(registry, objectMapper, DEFAULT_TOOL_WAIT_TIMEOUT);
    }

    public PlanMcpEndpoint(PlanMcpRegistry registry, ObjectMapper objectMapper, Duration toolWaitTimeout) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        Duration effective = (toolWaitTimeout == null || toolWaitTimeout.isZero() || toolWaitTimeout.isNegative())
                ? DEFAULT_TOOL_WAIT_TIMEOUT : toolWaitTimeout;
        this.toolWaitTimeoutMs = effective.toMillis();
    }

    @EventListener
    public void onWebServerInitialized(WebServerInitializedEvent event) {
        if (event != null && event.getWebServer() != null) {
            int port = event.getWebServer().getPort();
            if (port > 0) {
                localPort.compareAndSet(-1, port);
            }
        }
    }

    /** Returns the bound loopback URL for this endpoint, or null if not yet known. */
    public String endpointUrl() {
        int port = localPort.get();
        return port > 0 ? "http://127.0.0.1:" + port + PATH : null;
    }

    /** Exposed for tests or custom server bindings. */
    public void setLocalPort(int port) {
        localPort.set(port);
    }

    public record HttpReply(int status, Map<String, String> headers, Object body) {
    }

    @RequestMapping(value = PATH, method = {RequestMethod.GET, RequestMethod.DELETE})
    public ResponseEntity<Void> unsupported() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .header(HttpHeaders.ALLOW, "POST")
                .build();
    }

    @PostMapping(value = PATH, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Object> mcp(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @RequestHeader(value = HttpHeaders.ORIGIN, required = false) String origin,
            @RequestHeader(value = SESSION_HEADER, required = false) String mcpSessionId,
            HttpServletRequest request) throws IOException {
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build();
        }
        byte[] rawBody = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (rawBody.length > MAX_BODY_BYTES) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build();
        }
        HttpReply reply = handlePost(request.getRemoteAddr(), origin, auth, mcpSessionId, rawBody);
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(reply.status());
        for (Map.Entry<String, String> h : reply.headers().entrySet()) {
            builder.header(h.getKey(), h.getValue());
        }
        if (reply.body() == null) {
            return builder.build();
        }
        return builder.contentType(MediaType.APPLICATION_JSON).body(reply.body());
    }

    /**
     * Framework-independent MCP Streamable HTTP handler so Spring MVC and embedded test servers run
     * identical validation and bridging logic.
     */
    public HttpReply handlePost(String remoteAddr, String origin, String authorization,
                                String mcpSessionId, byte[] rawBody) {
        if (!isLoopback(remoteAddr)) {
            return new HttpReply(HttpStatus.FORBIDDEN.value(), Map.of(), null);
        }
        if (origin != null && !origin.isEmpty()) {
            return new HttpReply(HttpStatus.FORBIDDEN.value(), Map.of(), null);
        }
        String token = extractBearerToken(authorization);
        Optional<PlanMcpRegistry.Session> sessionOpt = registry.authenticate(token);
        if (sessionOpt.isEmpty()) {
            return new HttpReply(
                    HttpStatus.UNAUTHORIZED.value(),
                    Map.of(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"aiworkdeck-plan-mcp\""),
                    null);
        }
        PlanMcpRegistry.Session session = sessionOpt.get();
        if (mcpSessionId != null && !mcpSessionId.isBlank()
                && !session.mcpSessionId().equals(mcpSessionId.trim())) {
            // Reject any attempt to attach a session header belonging to a different conversation.
            return new HttpReply(HttpStatus.FORBIDDEN.value(), Map.of(), null);
        }
        if (rawBody == null || rawBody.length > MAX_BODY_BYTES) {
            return new HttpReply(HttpStatus.PAYLOAD_TOO_LARGE.value(), Map.of(), null);
        }

        JsonNode message;
        try {
            message = objectMapper.readTree(new String(rawBody, StandardCharsets.UTF_8));
        } catch (JsonProcessingException e) {
            return new HttpReply(HttpStatus.BAD_REQUEST.value(), Map.of(), jsonRpcError(null, -32700, "Parse error"));
        }
        if (message == null || !message.isObject()) {
            return new HttpReply(HttpStatus.BAD_REQUEST.value(), Map.of(), jsonRpcError(null, -32600, "Invalid Request"));
        }
        if (!message.has("method")) {
            // Client JSON-RPC response/ack without method
            return new HttpReply(HttpStatus.ACCEPTED.value(), Map.of(), null);
        }
        if (!message.get("method").isTextual()) {
            return new HttpReply(HttpStatus.BAD_REQUEST.value(), Map.of(), jsonRpcError(null, -32600, "Invalid Request"));
        }

        JsonNode id = message.get("id");
        String method = message.get("method").asText();
        if (id == null || id.isNull()) {
            // JSON-RPC notifications (notifications/initialized, notifications/cancelled, ...)
            return new HttpReply(HttpStatus.ACCEPTED.value(), Map.of(), null);
        }

        Map<String, String> responseHeaders = new LinkedHashMap<>();
        Object result;
        switch (method) {
            case "initialize" -> {
                result = initializeResult(message.path("params").path("protocolVersion").asText(""));
                responseHeaders.put(SESSION_HEADER, session.mcpSessionId());
            }
            case "ping" -> result = Map.of();
            case "tools/list" -> result = Map.of("tools", encodeToolList(session.offeredTools()));
            case "tools/call" -> {
                ToolCallOutcome outcome = handleToolCall(session, message.path("params"));
                if (outcome.httpStatus() != 200) {
                    return new HttpReply(outcome.httpStatus(), Map.of(), outcome.errorPayload(id));
                }
                if (outcome.rpcErrorCode() != 0) {
                    return new HttpReply(HttpStatus.OK.value(), Map.of(),
                            jsonRpcError(id, outcome.rpcErrorCode(), outcome.rpcErrorMessage()));
                }
                result = outcome.result();
            }
            default -> {
                return new HttpReply(HttpStatus.OK.value(), Map.of(),
                        jsonRpcError(id, -32601, "Method not found: " + method));
            }
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jsonrpc", "2.0");
        body.put("id", id);
        body.put("result", result);
        return new HttpReply(HttpStatus.OK.value(), responseHeaders, body);
    }

    private Map<String, Object> initializeResult(String requestedVersion) {
        String version = SUPPORTED_PROTOCOL_VERSIONS.contains(requestedVersion)
                ? requestedVersion : SUPPORTED_PROTOCOL_VERSIONS.get(0);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", version);
        result.put("capabilities", Map.of("tools", Map.of("listChanged", false)));
        result.put("serverInfo", Map.of(
                "name", "awd",
                "title", ProductIdentity.PRODUCT_NAME,
                "version", ProductIdentity.version()
        ));
        return result;
    }

    private List<Map<String, Object>> encodeToolList(List<ToolSpecification> specs) {
        List<Map<String, Object>> tools = new ArrayList<>(specs.size());
        for (ToolSpecification spec : specs) {
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("name", spec.name());
            if (spec.description() != null && !spec.description().isBlank()) {
                tool.put("description", spec.description());
            }
            Map<String, Object> schema = spec.parameters() == null
                    ? new LinkedHashMap<>(Map.of("type", "object", "properties", Map.of()))
                    : new LinkedHashMap<>(JsonSchemaElementHelper.toMap(spec.parameters()));
            schema.putIfAbsent("type", "object");
            schema.putIfAbsent("properties", Map.of());
            tool.put("inputSchema", schema);
            tools.add(tool);
        }
        return tools;
    }

    private record ToolCallOutcome(int httpStatus, int rpcErrorCode, String rpcErrorMessage, Map<String, Object> result) {
        static ToolCallOutcome ok(Map<String, Object> result) {
            return new ToolCallOutcome(200, 0, null, result);
        }

        static ToolCallOutcome rpcError(int code, String message) {
            return new ToolCallOutcome(200, code, message, null);
        }

        static ToolCallOutcome forbidden() {
            return new ToolCallOutcome(HttpStatus.FORBIDDEN.value(), 0, null, null);
        }

        Object errorPayload(JsonNode id) {
            return rpcErrorCode == 0 ? null : jsonRpcError(id, rpcErrorCode, rpcErrorMessage);
        }
    }

    private ToolCallOutcome handleToolCall(PlanMcpRegistry.Session session, JsonNode params) {
        if (params == null || !params.isObject() || !params.path("name").isTextual()) {
            return ToolCallOutcome.rpcError(-32602, "Invalid params");
        }
        String name = params.get("name").asText();
        JsonNode argsNode = params.get("arguments");
        if (argsNode != null && !argsNode.isNull() && !argsNode.isObject()) {
            return ToolCallOutcome.rpcError(-32602, "Invalid params: arguments must be a JSON object");
        }

        JsonNode meta = params.get("_meta");
        if (meta != null && meta.isObject() && violatesConversationScope(session, meta)) {
            return ToolCallOutcome.forbidden();
        }

        if (!session.offersTool(name)) {
            return ToolCallOutcome.ok(mcpToolResult("Tool is not available in this conversation: " + name, true));
        }

        String argsJson;
        try {
            argsJson = (argsNode == null || argsNode.isNull()) ? "{}" : objectMapper.writeValueAsString(argsNode);
        } catch (JsonProcessingException e) {
            return ToolCallOutcome.rpcError(-32602, "Invalid arguments");
        }

        String callerToolUseId = extractCallerToolUseId(meta);
        log.debug("Plan MCP tools/call forwarded session={} tool={}", session.sessionId(), name);

        CompletableFuture<PlanMcpRegistry.PlanToolResult> future =
                session.dispatchToBridge(name, argsJson, callerToolUseId);
        try {
            PlanMcpRegistry.PlanToolResult outcome = future.get(toolWaitTimeoutMs, TimeUnit.MILLISECONDS);
            if (outcome == null) {
                return ToolCallOutcome.ok(mcpToolResult("Empty tool result", true));
            }
            return ToolCallOutcome.ok(mcpToolResult(outcome.text(), outcome.isError()));
        } catch (TimeoutException e) {
            future.cancel(false);
            return ToolCallOutcome.ok(mcpToolResult("Tool call timed out waiting for result", true));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(false);
            return ToolCallOutcome.ok(mcpToolResult("Tool call interrupted", true));
        } catch (ExecutionException e) {
            return ToolCallOutcome.ok(mcpToolResult("Tool call did not complete", true));
        }
    }

    private static boolean violatesConversationScope(PlanMcpRegistry.Session session, JsonNode meta) {
        JsonNode conv = meta.get("conversationId");
        if (conv != null && conv.isTextual() && !conv.asText().isBlank()
                && !session.conversationId().equals(conv.asText().trim())) {
            return true;
        }
        JsonNode uid = meta.get("userId");
        if (uid != null && !uid.isNull() && session.userId() != null) {
            String presented = uid.isIntegralNumber() ? Long.toString(uid.asLong()) : uid.asText("").trim();
            if (!presented.isEmpty() && !Long.toString(session.userId()).equals(presented)) {
                return true;
            }
        }
        JsonNode pid = meta.get("projectId");
        if (pid != null && !pid.isNull() && session.projectId() != null) {
            String presented = pid.isIntegralNumber() ? Long.toString(pid.asLong()) : pid.asText("").trim();
            if (!presented.isEmpty() && !Long.toString(session.projectId()).equals(presented)) {
                return true;
            }
        }
        return false;
    }

    static String extractCallerToolUseId(JsonNode meta) {
        if (meta == null || !meta.isObject()) return null;
        for (String key : List.of("claudecode/toolUseId", "toolUseId", "tool_use_id", "callId", "call_id")) {
            JsonNode v = meta.get(key);
            if (v != null && v.isTextual() && !v.asText().isBlank()) {
                return v.asText().trim();
            }
        }
        return null;
    }

    private static Map<String, Object> mcpToolResult(String text, boolean isError) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(Map.of("type", "text", "text", text == null ? "" : text)));
        result.put("isError", isError);
        return result;
    }

    private static Map<String, Object> jsonRpcError(JsonNode id, int code, String message) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("id", id);
        response.put("error", Map.of("code", code, "message", message));
        return response;
    }

    private static String extractBearerToken(String authorization) {
        if (authorization == null) return null;
        if (!authorization.regionMatches(true, 0, "Bearer ", 0, 7)) return null;
        String token = authorization.substring(7).trim();
        return token.isEmpty() ? null : token;
    }

    private static boolean isLoopback(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank()) return false;
        try {
            return InetAddress.getByName(remoteAddr.trim()).isLoopbackAddress();
        } catch (Exception e) {
            return false;
        }
    }
}
